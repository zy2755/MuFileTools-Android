package com.mutools.filetools.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.mutools.filetools.Host
import com.mutools.filetools.R
import com.mutools.filetools.core.CsvEncoding
import com.mutools.filetools.core.CsvOut
import com.mutools.filetools.core.CsvTable
import com.mutools.filetools.core.Outputs
import com.mutools.filetools.core.SheetConvert
import com.mutools.filetools.core.SheetSource
import com.mutools.filetools.core.Sharing
import com.mutools.filetools.core.XlsxTable
import com.mutools.filetools.databinding.SheetConvPageBinding
import com.mutools.filetools.util.Prefs
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「表格转换」：CSV / TSV ⇄ XLSX 双向（桌面版工具四的安卓移植）。
 *
 * 界面上做了三件用户最先会怀疑的事：
 *  1. **先给预览**。编码猜错、分隔符认错、工作表选错，从"这一格一格的表"里一眼就能看出来；
 *     光把原文 echo 一遍是看不出来的。
 *  2. **把识别结果显示出来**（UTF-8 · 逗号 , / 工作表「Sheet1」），不让人猜。
 *  3. **改编码/分隔符会立刻重读**，不用删了重加。
 *
 * 方向不让人选，看后缀就知道：.csv/.tsv/.txt 往 xlsx 转，.xlsx/.xlsm 往 csv 转。
 * 同一个列表里可以混着放两种文件，各按各的后缀走 —— 所以选项区会跟着**当前选中**
 * 的那个文件切换语义（「编码」↔「输出编码」、「首行当表头」↔「每张表各出一个」）。
 *
 * 落盘两条路：选了输出目录就批量写进去；没选目录、只转一个文件时走系统「另存为」。
 * 后者就是 [Host.launchCreate] —— 之前那个 `else -> createIco` 的坑也在这里露出来。
 */
class SheetConvPage(
    private val activity: AppCompatActivity,
    private val host: Host,
    container: ViewGroup,
) {
    val binding = SheetConvPageBinding.inflate(activity.layoutInflater)

    /** 一个待转文件。`source` 是读好的表头信息，`error` 非空表示这个文件读不开。 */
    private class Item(val uri: Uri, val name: String) {
        var source: SheetSource? = null
        var error: String? = null
    }

    private val items = ArrayList<Item>()
    private var selected = -1

    private var running = false

    /**
     * 取消标志。用标志而不是 `job.cancel()`：取消是我自己的意图，
     * 而 Job 被取消后所有 `withContext(Main)` 都会立刻抛出，
     * 界面就永远停在"正在取消"上了。让转换自己走到行边界停下，才收得干净。
     */
    @Volatile
    private var cancelFlag = false

    private var job: Job? = null
    private var loadJob: Job? = null
    private var lastOutputs: List<Pair<Uri, String>> = emptyList()
    private var lastResultMsg = ""

    private val resultSheet by lazy {
        ResultSheet(activity, binding.resultSheet) { items -> shareItems(items) }
    }

    /** 当前选项区在按哪个方向显示。决定编码/分隔符下拉里各位置的含义。 */
    private var dirMode = SheetConvert.Dir.CSV2XLSX

    // 两套参数各记各的：来回切方向不该把用户选好的东西冲掉
    private var encIn = CsvEncoding.AUTO
    private var delimIn = "auto"
    private var encOut = CsvOut.ENC_BOM
    private var delimOut = ','

    init {
        container.addView(binding.root)
        setup()
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()

    private fun getString(res: Int) = activity.getString(res)

    private fun fmt(res: Int, vararg args: Any) = activity.getString(res, *args)

    private fun num(v: Long): String = String.format(Locale.CHINA, "%,d", v)

    // ------------------------------------------------------------ 初始化

    private fun setup() {
        binding.btnPickCsv.setOnClickListener { host.pickCsv() }
        binding.btnPickDirSheet.setOnClickListener { host.pickTree() }
        binding.btnSheetRun.setOnClickListener { start() }

        applyDir(SheetConvert.Dir.CSV2XLSX, force = true)
        onTreeChanged()
        renderAll()
    }

    /**
     * 把选项区切到某个方向。正向的「自动识别」在反向没有对应项，
     * 所以两套数组分开，位置含义也不一样。
     */
    private fun applyDir(dir: SheetConvert.Dir, force: Boolean = false) {
        if (!force && dirMode == dir) return
        dirMode = dir
        val csvSrc = dir == SheetConvert.Dir.CSV2XLSX

        buildChipRow(
            binding.listSheetEnc,
            activity.resources.getStringArray(if (csvSrc) R.array.sc_encodings else R.array.sc_enc_out),
            if (csvSrc) encInPos() else encOutPos(),
        ) { position ->
            if (dirMode == SheetConvert.Dir.CSV2XLSX) {
                encIn = when (position) {
                    1 -> CsvEncoding.UTF8
                    2 -> CsvEncoding.GB18030
                    else -> CsvEncoding.AUTO
                }
            } else {
                encOut = when (position) {
                    1 -> CsvOut.ENC_UTF8
                    2 -> CsvOut.ENC_GB
                    else -> CsvOut.ENC_BOM
                }
            }
            if (items.isNotEmpty() && !running) reloadAll()
        }

        buildChipRow(
            binding.listSheetDelim,
            activity.resources.getStringArray(if (csvSrc) R.array.sc_delims else R.array.sc_delims_out),
            if (csvSrc) delimInPos() else delimOutPos(),
        ) { position ->
            if (dirMode == SheetConvert.Dir.CSV2XLSX) {
                delimIn = when (position) {
                    1 -> ","
                    2 -> "\t"
                    3 -> ";"
                    4 -> "|"
                    else -> "auto"
                }
            } else {
                delimOut = when (position) {
                    1 -> '\t'
                    2 -> ';'
                    3 -> '|'
                    else -> ','
                }
            }
            if (items.isNotEmpty() && !running) reloadAll()
        }

        binding.lblSheetEnc.text = getString(if (csvSrc) R.string.sc_enc else R.string.sc_enc_out)
        binding.lblSheetDelim.text = getString(if (csvSrc) R.string.sc_delim else R.string.sc_delim_out)

        // 「首行当表头 / 智能识别」是正向的活；反向的源头已经是结构化的，这两项无从谈起
        binding.chkSheetHeader.visibility = if (csvSrc) View.VISIBLE else View.GONE
        binding.chkSheetInfer.visibility = if (csvSrc) View.VISIBLE else View.GONE
        binding.chkSheetMulti.visibility = if (csvSrc) View.GONE else View.VISIBLE

        binding.btnSheetRun.text = getString(if (csvSrc) R.string.sc_run else R.string.sc_run_csv)
    }

    private fun buildChipRow(
        container: LinearLayout,
        labels: Array<String>,
        selected: Int,
        onPick: (Int) -> Unit,
    ) {
        container.removeAllViews()
        labels.forEachIndexed { i, label ->
            container.addView(TextView(activity).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColorStateList(activity, R.color.seg_text))
                background = ContextCompat.getDrawable(activity, R.drawable.bg_seg_button)
                setPadding(dp(12), 0, dp(12), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)
                ).apply { marginEnd = dp(6) }
                isSelected = i == selected
                isClickable = true
                setOnClickListener {
                    for (k in 0 until container.childCount) {
                        container.getChildAt(k).isSelected = k == i
                    }
                    onPick(i)
                }
            })
        }
    }

    private fun encInPos() = when (encIn) {
        CsvEncoding.UTF8 -> 1
        CsvEncoding.GB18030 -> 2
        else -> 0
    }

    private fun delimInPos() = when (delimIn) {
        "," -> 1
        "\t" -> 2
        ";" -> 3
        "|" -> 4
        else -> 0
    }

    private fun encOutPos() = when (encOut) {
        CsvOut.ENC_UTF8 -> 1
        CsvOut.ENC_GB -> 2
        else -> 0
    }

    private fun delimOutPos() = when (delimOut) {
        '\t' -> 1
        ';' -> 2
        '|' -> 3
        else -> 0
    }

    private fun outDirName(): String? = Prefs.outTree(activity)?.let {
        runCatching { DocumentFile.fromTreeUri(activity, Uri.parse(it))?.name }.getOrNull()
    }

    fun onTreeChanged() {
        binding.txtSheetOutDir.text = outDirName() ?: getString(R.string.not_chosen)
    }

    fun clearDocs() {
        clearAll()
    }

    // ------------------------------------------------------------ 加 / 删文件

    /**
     * 选择器回来的一批文件。扩展名不对的直接挡掉，重复添加的忽略 ——
     * 同一份转两次只会得到「订单(1).xlsx」，没有意义。
     */
    fun onFilesAdded(uris: List<Uri>) {
        if (running) {
            toast(getString(R.string.sc_cancelling))
            return
        }
        val added = ArrayList<Item>()
        // 一次勾一堆文件时，逐个 toast 会被互相盖掉，最后只剩一条 —— 先收集再汇总
        val bad = ArrayList<String>()
        val oldXls = ArrayList<String>()
        var dup = 0
        for (uri in uris) {
            val name = nameOf(uri)
            val ext = name.substringAfterLast('.', "").lowercase()
            // .xls 单独给一句话：用户看到"不支持"会以为是工具不行，其实是格式太老
            if (ext == "xls") {
                oldXls += name
                continue
            }
            if (SheetConvert.dirOf(name) == null) {
                bad += name
                continue
            }
            if (items.any { it.uri == uri }) {
                dup++
                continue
            }
            runCatching {
                activity.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            added += Item(uri, name)
        }
        when {
            oldXls.size == 1 -> toast(fmt(R.string.sc_xls_hint, oldXls[0]))
            oldXls.size > 1 -> toast(fmt(R.string.sc_xls_hint, "${oldXls.size} 个 .xls"))
            bad.size == 1 -> toast(fmt(R.string.sc_bad_ext, bad[0]))
            bad.size > 1 -> toast(fmt(R.string.sc_bad_ext_many, bad.size))
            added.isEmpty() && dup > 0 -> toast(getString(R.string.sc_duplicate))
        }
        if (added.isEmpty()) return

        items.addAll(added)
        selected = items.size - 1
        clearLastOutput()      // 文件列表变了，上次的「分享」已经不对应当前队列
        renderAll()
        loadSources(added)
    }

    private fun clearAll() {
        if (running) {
            toast(getString(R.string.sc_cancelling))
            return
        }
        loadJob?.cancel()
        items.forEach { it.source?.close() }
        items.clear()
        selected = -1
        clearLastOutput()
        renderAll()
    }

    /** 上次转换的产物只对当时的文件有意义，列表一改就该收起分享入口。 */
    private fun clearLastOutput() {
        lastOutputs = emptyList()
        lastResultMsg = ""
        resultSheet.dismiss()
    }

    private fun removeAt(index: Int) {
        if (running || index !in items.indices) return
        val item = items.removeAt(index)
        item.source?.close()
        clearLastOutput()
        when {
            items.isEmpty() -> selected = -1
            index == selected -> selected = index.coerceAtMost(items.size - 1)
            index < selected -> selected--
        }
        renderAll()
        toast(fmt(R.string.sc_removed, item.name))
    }

    private fun select(index: Int) {
        if (index == selected) return
        selected = index
        renderFiles()
        renderPreview()
        updateHeader()
    }

    /** 读编码 / 分隔符 / 预览。读到一半被取消（换了选项、删了文件）就不往上写。 */
    private fun loadSources(targets: List<Item>) {
        if (targets.isEmpty()) return
        val opts = currentOptions()
        loadJob?.cancel()
        loadJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            for (item in targets) {
                var src: SheetSource? = null
                var err: String? = null
                try {
                    src = when (SheetConvert.dirOf(item.name)) {
                        SheetConvert.Dir.XLSX2CSV -> XlsxTable.open(activity, item.uri)
                        else -> CsvTable.open(activity, item.uri, opts.encoding, opts.delimiter)
                    }
                } catch (e: Exception) {
                    err = e.message ?: e.javaClass.simpleName
                }
                withContext(Dispatchers.Main) {
                    if (items.none { it === item }) {     // 读的时候被移除了
                        src?.close()
                        return@withContext
                    }
                    item.source?.close()
                    item.source = src
                    item.error = err
                    renderAll()
                }
            }
        }
    }

    /** 选项变了：全部重读，别让预览停在旧编码上。 */
    private fun reloadAll() {
        if (running || items.isEmpty()) return
        loadJob?.cancel()
        items.forEach {
            it.source?.close()
            it.source = null
            it.error = null
        }
        renderAll()
        loadSources(items.toList())
    }

    // ------------------------------------------------------------ 渲染

    private fun renderAll() {
        renderFiles()
        renderPreview()
        updateHeader()
    }

    private fun selectedItem(): Item? = items.getOrNull(selected)

    private fun renderFiles() {
        binding.listSheetFiles.removeAllViews()
        items.forEachIndexed { i, item -> binding.listSheetFiles.addView(fileRow(i, item)) }
    }

    private fun fileRow(index: Int, item: Item): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(4), dp(8))
            isClickable = true
            isFocusable = true
            background = ContextCompat.getDrawable(activity, R.drawable.bg_seg_button)
            isSelected = index == selected
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { if (index > 0) topMargin = dp(6) }
        }

        val iconWrap = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            background = ContextCompat.getDrawable(activity, R.drawable.bg_tile_small)
            backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.tile_green_soft))
        }
        iconWrap.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_file)
            imageTintList = ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.tile_green))
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        })
        row.addView(iconWrap)

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(10) }
        }

        val name = TextView(activity).apply {
            text = item.name
            textSize = 14f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setTextColor(ContextCompat.getColor(activity, R.color.text))
        }
        val meta = TextView(activity).apply {
            text = metaOf(item)
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(
                ContextCompat.getColor(
                    activity, if (item.error != null) R.color.tile_red else R.color.muted
                )
            )
        }

        val remove = TextView(activity).apply {
            text = "✕"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.muted))
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            contentDescription = fmt(R.string.sc_remove_one, item.name)
            setOnClickListener { removeAt(index) }
        }

        column.addView(name)
        column.addView(meta)
        row.addView(column)
        row.addView(remove)
        row.setOnClickListener { select(index) }
        return row
    }

    private fun metaOf(item: Item): String {
        item.error?.let { return it }
        val src = item.source ?: return getString(R.string.sc_loading)
        // CSV 给「UTF-8 · 逗号 ,」，XLSX 给「工作表「Sheet1」· 2 张表」—— 各自说清最要紧的事
        return if (src.previewTruncated) {
            fmt(R.string.sc_meta_truncated, src.metaLabel, src.preview.size)
        } else {
            fmt(R.string.sc_meta, src.metaLabel, src.preview.size)
        }
    }

    private fun renderPreview() {
        binding.tablePreview.removeAllViews()
        binding.txtSheetMore.visibility = View.GONE

        val src = selectedItem()?.source
        if (src == null || src.preview.isEmpty()) {
            binding.scrollPreview.visibility = View.GONE
            return
        }
        binding.scrollPreview.visibility = View.VISIBLE

        val cols = src.preview.maxOfOrNull { it.size } ?: 0
        val shownCols = minOf(cols, PREVIEW_COLS)
        val rows = src.preview.take(PREVIEW_ROWS)

        rows.forEachIndexed { r, line ->
            val rowView = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (c in 0 until shownCols) {
                rowView.addView(cell(line.getOrNull(c) ?: "", header = r == 0, odd = r % 2 == 1))
            }
            binding.tablePreview.addView(rowView)
        }

        if (src.previewTruncated || cols > shownCols) {
            binding.txtSheetMore.visibility = View.VISIBLE
            binding.txtSheetMore.text = fmt(R.string.sc_preview_more, rows.size, shownCols)
        }
    }

    /**
     * 一个格子：固定列宽 + 1dp 右下间距，父容器铺 border 色 ——
     * 这样间距就自然成了网格线，不用给每格画边框。
     */
    private fun cell(text: String, header: Boolean, odd: Boolean): TextView {
        val tv = TextView(activity).apply {
            this.text = text
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(30)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setTextColor(
                ContextCompat.getColor(activity, if (header) R.color.text else R.color.muted)
            )
            setTypeface(null, if (header) Typeface.BOLD else Typeface.NORMAL)
            setBackgroundColor(
                ContextCompat.getColor(
                    activity,
                    when {
                        header -> R.color.surface_sunk
                        odd -> R.color.surface_alt
                        else -> R.color.surface
                    }
                )
            )
        }
        val lp = LinearLayout.LayoutParams(
            dp(CELL_WIDTH_DP), LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, 0, dp(1), dp(1))
        tv.layoutParams = lp
        return tv
    }

    private fun updateHeader() {
        val has = items.isNotEmpty()
        binding.txtSheetHint.visibility = if (has) View.GONE else View.VISIBLE

        val current = selectedItem()
        // 不再写「当前 xxx」：下面那张卡片已经高亮了当前文件，再写一遍只是把
        // 有限的一行宽度挤爆（400dp 宽的机器上会从中间省略，看着像文件名坏了）。
        binding.txtSheetCount.text = when {
            !has -> ""
            current != null -> fmt(R.string.sc_summary_files, items.size) + " · " + current.name
            else -> fmt(R.string.sc_summary_files, items.size)
        }

        // 方向由后缀决定。混着放的时候说「各按各的」，别假装只有一个方向
        val dirs = items.mapNotNull { SheetConvert.dirOf(it.name) }.toSet()
        binding.txtSheetDir.text = when {
            !has -> getString(R.string.sc_dir_empty)
            dirs.size > 1 -> fmt(R.string.sc_dir_mix, items.size)
            dirs.singleOrNull() == SheetConvert.Dir.XLSX2CSV -> fmt(R.string.sc_dir_xlsx, items.size)
            else -> fmt(R.string.sc_dir_csv, items.size)
        }

        // 选项区跟着「当前选中的那个文件」走；没选中就看第一个
        val mode = current?.let { SheetConvert.dirOf(it.name) }
            ?: items.firstOrNull()?.let { SheetConvert.dirOf(it.name) }
            ?: SheetConvert.Dir.CSV2XLSX
        applyDir(mode)

        if (!running) {
            binding.btnSheetRun.text = if (items.size > 1) {
                fmt(R.string.sc_run_many, items.size)
            } else {
                getString(if (mode == SheetConvert.Dir.XLSX2CSV) R.string.sc_run_csv else R.string.sc_run)
            }
            binding.btnSheetRun.isEnabled = true
        }
    }

    // ------------------------------------------------------------ 转换

    /**
     * 两套参数一起给。正向的文件只会读 encoding/delimiter/header/infer，
     * 反向的只会读 outEncoding/outDelimiter/allSheets —— 混着放也不会用错。
     */
    private fun currentOptions() = SheetConvert.Options(
        encoding = encIn,
        delimiter = delimIn,
        header = binding.chkSheetHeader.isChecked,
        infer = binding.chkSheetInfer.isChecked,
        outEncoding = encOut,
        outDelimiter = delimOut,
        allSheets = binding.chkSheetMulti.isChecked,
    )

    private fun start() {
        if (running) {
            requestCancel()
            return
        }
        if (items.isEmpty()) {
            toast(getString(R.string.sc_need_files))
            host.pickCsv()
            return
        }
        val opts = currentOptions()
        val tree = outTree()
        if (tree != null) {
            runBatch(tree, opts)
            return
        }
        // 没选目录时，只有「一个文件、而且最终只落一个文件」才走「另存为」。
        // 一个多表工作簿勾了「每张各出一个」时产物不止一个，再让用户去另存为
        // 就是把他往坑里带 —— 另存为只能存一张，另一张必然丢。
        val planned = items.sumOf { item ->
            val n = item.source?.sheetNames?.size ?: 1
            if (opts.allSheets) maxOf(1, n) else 1
        }
        if (items.size == 1 && planned == 1) {
            val item = items[0]
            val dir = SheetConvert.dirOf(item.name)
            // 建文档的 MIME 必须跟目标格式对上：给 xlsx 开一个 .csv 文档，
            // 或者反过来，系统会按 MIME 决定扩展名，名字对不上就打不开
            val mime = if (dir == SheetConvert.Dir.XLSX2CSV) "text/csv" else Outputs.MIME_XLSX
            host.launchCreate(mime, SheetConvert.suggestName(item.name, dir)) { uri ->
                if (uri == null) {
                    toast(getString(R.string.sc_save_as_cancel))
                } else {
                    runSingle(uri, item, opts)
                }
            }
            return
        }
        toast(getString(R.string.sc_need_dir_many))
        host.pickTree()
    }

    private fun runSingle(target: Uri, item: Item, opts: SheetConvert.Options) {
        beginRun(1)
        job = activity.lifecycleScope.launch(Dispatchers.IO) {
            val outcome = try {
                SheetConvert.saveToUri(
                    ctx = activity,
                    target = target,
                    input = item.uri,
                    inputName = item.name,
                    opts = opts,
                    onProgress = { rows ->
                        // 这个回调是非挂起的，不能 withContext，直接切主线程
                        activity.runOnUiThread { showProgress(item.name, rows, 0, 1) }
                    },
                    isActive = { !cancelFlag },
                )
            } catch (_: CancellationException) {
                null
            }
            withContext(Dispatchers.Main) {
                endRun(if (outcome == null) emptyList() else listOf(outcome))
            }
        }
    }

    private fun runBatch(tree: DocumentFile, opts: SheetConvert.Options) {
        val inputs = items.map { it.uri to it.name }
        beginRun(inputs.size)
        if (inputs.size > 1) {
            // 多个文件：进度条按"第几个"走，比"读了多少行"更让人有底
            binding.progressSheet.isIndeterminate = false
            binding.progressSheet.max = inputs.size
            binding.progressSheet.setProgressCompat(0, false)
        }
        job = activity.lifecycleScope.launch(Dispatchers.IO) {
            val outcomes = SheetConvert.saveAll(
                ctx = activity,
                tree = tree,
                inputs = inputs,
                opts = opts,
                onProgress = { i, total, name, rows ->
                    activity.runOnUiThread {
                        if (total > 1) binding.progressSheet.setProgressCompat(i, true)
                        showProgress(name, rows, i, total)
                    }
                },
                isActive = { !cancelFlag },
            )
            withContext(Dispatchers.Main) { endRun(outcomes) }
        }
    }

    private fun beginRun(total: Int) {
        running = true
        cancelFlag = false
        resultSheet.dismiss()
        binding.btnSheetRun.text = getString(R.string.sc_cancel)
        binding.btnSheetRun.isEnabled = true
        binding.progressSheet.visibility = View.VISIBLE
        binding.progressSheet.isIndeterminate = true
        binding.txtSheetProgress.visibility = View.VISIBLE
        binding.txtSheetProgress.text = if (total > 1) fmt(R.string.sc_summary_files, total) else ""
        setInputsEnabled(false)
    }

    private fun requestCancel() {
        if (!running) return
        cancelFlag = true
        binding.btnSheetRun.isEnabled = false
        binding.txtSheetProgress.text = getString(R.string.sc_cancelling)
    }

    private fun endRun(outcomes: List<SheetConvert.Outcome>) {
        running = false
        job = null
        binding.progressSheet.visibility = View.GONE
        binding.txtSheetProgress.visibility = View.GONE
        binding.progressSheet.isIndeterminate = true
        setInputsEnabled(true)
        updateHeader()

        val ok = outcomes.filter { it.ok }
        val bad = outcomes.filter { !it.ok }
        lastOutputs = ok.mapNotNull { o -> o.uri?.let { it to o.outName } }

        val msg = when {
            outcomes.isEmpty() -> getString(R.string.sc_cancelled)
            ok.size == 1 && bad.isEmpty() -> fmt(R.string.sc_done_one, ok[0].outName)
            ok.isNotEmpty() -> fmt(R.string.sc_done_many, ok.size, bad.size)
            else -> fmt(R.string.sc_failed, bad.first().error ?: "")
        }
        if (lastOutputs.isNotEmpty()) {
            lastResultMsg = msg
            resultSheet.show(msg, lastOutputs, outDirName())
        } else {
            toast(msg)
        }

        // 只有"顺利一个不差"才不打扰；有问题、有警告、或被取消时给一份清单
        val noisy = bad.isNotEmpty() || ok.any { it.warnings.isNotEmpty() } ||
            (cancelFlag && ok.isNotEmpty())
        if (noisy) showReport(outcomes)
    }

    private fun showProgress(name: String, rows: Long, index: Int, total: Int) {
        binding.txtSheetProgress.text = if (total <= 1) {
            fmt(R.string.sc_progress_rows, name, num(rows))
        } else {
            fmt(R.string.sc_progress_files, index + 1, total, name, num(rows))
        }
    }

    private fun showReport(outcomes: List<SheetConvert.Outcome>) {
        val sb = StringBuilder()
        outcomes.forEach { o ->
            if (sb.isNotEmpty()) sb.append("\n\n")
            if (o.ok) {
                sb.append(fmt(R.string.sc_report_ok, o.outName, o.detail))
                o.warnings.forEach { w -> sb.append('\n').append(fmt(R.string.sc_report_warn, w)) }
            } else {
                sb.append(fmt(R.string.sc_report_skip, o.sourceName, o.error ?: ""))
            }
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.sc_report_title)
            .setMessage(sb.toString())
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun shareItems(items: List<Pair<Uri, String>>) {
        if (items.isEmpty() || !Sharing.share(activity, items, Outputs.mimeOf(items.first().second))) {
            toast(getString(R.string.share_failed))
        }
    }

    private fun setInputsEnabled(on: Boolean) {
        binding.btnPickCsv.isEnabled = on
        binding.chkSheetHeader.isEnabled = on
        binding.chkSheetInfer.isEnabled = on
        binding.chkSheetMulti.isEnabled = on
        binding.btnPickDirSheet.isEnabled = on
        listOf(binding.listSheetEnc, binding.listSheetDelim).forEach { row ->
            for (i in 0 until row.childCount) {
                val v = row.getChildAt(i)
                v.isEnabled = on
                v.alpha = if (on) 1f else 0.45f
            }
        }
    }

    // ------------------------------------------------------------ 工具

    private fun outTree(): DocumentFile? = Prefs.outTree(activity)?.let {
        runCatching { DocumentFile.fromTreeUri(activity, Uri.parse(it)) }.getOrNull()
    }

    private fun nameOf(uri: Uri): String {
        var n: String? = null
        runCatching {
            activity.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) n = c.getString(0) }
        }
        return n ?: uri.lastPathSegment?.substringAfterLast('/') ?: "表格.csv"
    }

    // ------------------------------------------------------------ 状态

    fun dismissResult(): Boolean = resultSheet.dismiss()

    fun save(state: Bundle) {
        state.putStringArray("sc_uris", items.map { it.uri.toString() }.toTypedArray())
        state.putStringArray("sc_names", items.map { it.name }.toTypedArray())
        // 产物也要存。转屏会重建 Activity（manifest 没声明 configChanges），
        // 只存文件列表的话，转回来结果面板就没了 —— 文件其实还在。
        state.putStringArray("sc_out_uris", lastOutputs.map { it.first.toString() }.toTypedArray())
        state.putStringArray("sc_out_names", lastOutputs.map { it.second }.toTypedArray())
        state.putString("sc_out_msg", lastResultMsg)
        // 选项同理：编码、分隔符是用户手动挑过的，转个屏回默认太气人
        state.putString("sc_enc_in", encIn)
        state.putString("sc_delim_in", delimIn)
        state.putString("sc_enc_out", encOut)
        state.putString("sc_delim_out", delimOut.toString())
        state.putBoolean("sc_header", binding.chkSheetHeader.isChecked)
        state.putBoolean("sc_infer", binding.chkSheetInfer.isChecked)
        state.putBoolean("sc_multi", binding.chkSheetMulti.isChecked)
    }

    fun restore(state: Bundle) {
        state.getString("sc_enc_in")?.let { encIn = it }
        state.getString("sc_delim_in")?.let { delimIn = it }
        state.getString("sc_enc_out")?.let { encOut = it }
        state.getString("sc_delim_out")?.firstOrNull()?.let { delimOut = it }
        if (state.containsKey("sc_header")) {
            binding.chkSheetHeader.isChecked = state.getBoolean("sc_header")
        }
        if (state.containsKey("sc_infer")) {
            binding.chkSheetInfer.isChecked = state.getBoolean("sc_infer")
        }
        if (state.containsKey("sc_multi")) {
            binding.chkSheetMulti.isChecked = state.getBoolean("sc_multi")
        }

        val outUris = state.getStringArray("sc_out_uris")
        if (!outUris.isNullOrEmpty()) {
            val outNames = state.getStringArray("sc_out_names")
            lastOutputs = outUris.mapIndexed { i, s -> Uri.parse(s) to (outNames?.getOrNull(i) ?: "") }
            lastResultMsg = state.getString("sc_out_msg") ?: ""
            resultSheet.show(lastResultMsg, lastOutputs, outDirName())
        }

        val uris = state.getStringArray("sc_uris") ?: return
        if (uris.isEmpty()) return
        val names = state.getStringArray("sc_names")
        uris.forEachIndexed { i, s ->
            val uri = Uri.parse(s)
            items += Item(uri, names?.getOrNull(i) ?: nameOf(uri))
        }
        selected = 0
        renderAll()
        loadSources(items.toList())
    }

    fun close() {
        resultSheet.dismiss()
        job?.cancel()
        loadJob?.cancel()
        items.forEach { it.source?.close() }
    }

    private companion object {
        /** 预览：表头 + 6 行，最多 8 列。再多就看不清了，也没必要。 */
        const val PREVIEW_ROWS = 7
        const val PREVIEW_COLS = 8
        const val CELL_WIDTH_DP = 96
    }
}
