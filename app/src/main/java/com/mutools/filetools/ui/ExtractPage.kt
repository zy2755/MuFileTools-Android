package com.mutools.filetools.ui

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AlertDialog
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.mutools.filetools.Host
import com.mutools.filetools.core.ImageOps
import com.mutools.filetools.core.Outputs
import com.mutools.filetools.core.PageSource
import com.mutools.filetools.core.PageSourceException
import com.mutools.filetools.core.PageSources
import com.mutools.filetools.core.Sharing
import com.mutools.filetools.databinding.PageExtractBinding
import com.mutools.filetools.util.Prefs
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * 「页面提取」工具页。
 *
 * 三种格式统一成「单位」：
 *   PDF → 页      PPTX → 幻灯片      XLSX → 工作表
 * 添加文件 → 缩略图勾选 → 导出 PNG / JPG / 长图 / PDF。
 * 单位名（页 / 个表）和角标（第 3 页 / 销售明细）都由 PageSource 提供，
 * 界面不判断格式。
 */
class ExtractPage(
    private val activity: androidx.appcompat.app.AppCompatActivity,
    private val host: Host,
    container: ViewGroup,
) {
    class Entry(val doc: PageSource, val uri: Uri, val name: String, val selected: BooleanArray)

    val binding = PageExtractBinding.inflate(activity.layoutInflater)
    private val entries = ArrayList<Entry>()
    private var cur = 0
    private var suppressAll = false
    private var exporting = false

    /** 最近一次导出的产物，供「分享」按钮使用（导出线程写、UI 线程读，加锁）。 */
    private val lastOutputs = ArrayList<Pair<Uri, String>>()
    private var lastMime = "application/octet-stream"

    private val thumbExecutor = Executors.newSingleThreadExecutor()
    private val DPI_VALUES = intArrayOf(100, 150, 200, 300, 600)
    private var fmtIndex = 0
    private var dpiIndex = 1
    private var mergeIndex = 0

    private val resultSheet by lazy {
        ResultSheet(activity, binding.resultSheet) { items ->
            val mime = synchronized(lastOutputs) { lastMime }
            if (!Sharing.share(activity, items, mime)) {
                toast(getString(com.mutools.filetools.R.string.share_failed))
            }
        }
    }

    private val gridAdapter = PageAdapter(
        render = { entryId, page, cb ->
            thumbExecutor.execute {
                val e = synchronized(entries) { entries.getOrNull(entryId) }
                val bmp = try { e?.doc?.renderPage(page, 320) } catch (t: Throwable) {
                    android.util.Log.w("ExtractPage", "缩略图渲染失败 page=$page", t); null
                }
                activity.runOnUiThread { cb(bmp) }
            }
        },
        toggle = { p ->
            val e = entries.getOrNull(cur)
            if (e != null && p in e.selected.indices) {
                e.selected[p] = !e.selected[p]
                refreshCounts()
                e.selected[p]
            } else false
        },
        preview = { p -> showPreview(p) },
        labelOf = { p ->
            val e = entries.getOrNull(cur)
            e?.doc?.label(p) ?: "第 ${p + 1} 页"
        },
    )

    init {
        container.addView(binding.root)
        setup()
    }

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()

    private fun setup() {
        binding.btnAddPdf.setOnClickListener { host.pickDocs() }
        binding.btnPickDir.setOnClickListener { host.pickTree() }

        binding.chkAll.setOnCheckedChangeListener { _, c ->
            if (suppressAll) return@setOnCheckedChangeListener
            entries.getOrNull(cur)?.let { e ->
                e.selected.fill(c)
                gridAdapter.updateChecked { p -> e.selected.getOrNull(p) ?: false }
                refreshCounts()
            }
        }

        binding.gridPages.layoutManager = GridLayoutManager(activity, 3)
        binding.gridPages.adapter = gridAdapter

        binding.btnExport.setOnClickListener { startExport() }
        buildChips()
        onTreeChanged()
        refreshFileSpinner()
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun buildChips() {
        buildChipRow(
            binding.listFormat,
            activity.resources.getStringArray(com.mutools.filetools.R.array.formats),
            fmtIndex,
        ) { i ->
            fmtIndex = i
            // PDF（4）与原文件（5/6）都不经过光栅化，清晰度这一行没意义
            binding.rowDpi.visibility = if (i >= 4) View.GONE else View.VISIBLE
            // 「合并为一份」只对长图（2/3）和 PDF（4）有意义
            binding.rowMerge.visibility = if (i in 2..4) View.VISIBLE else View.GONE
        }
        buildChipRow(
            binding.listDpi,
            activity.resources.getStringArray(com.mutools.filetools.R.array.dpis),
            dpiIndex,
        ) { dpiIndex = it }
        buildChipRow(
            binding.listMerge,
            activity.resources.getStringArray(com.mutools.filetools.R.array.extract_merge_modes),
            mergeIndex,
        ) { mergeIndex = it }
        binding.rowDpi.visibility = if (fmtIndex >= 4) View.GONE else View.VISIBLE
        binding.rowMerge.visibility = if (fmtIndex in 2..4) View.VISIBLE else View.GONE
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
                setTextColor(ContextCompat.getColorStateList(activity, com.mutools.filetools.R.color.seg_text))
                background = ContextCompat.getDrawable(activity, com.mutools.filetools.R.drawable.bg_seg_button)
                setPadding(dp(12), 0, dp(12), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)
                ).apply { marginEnd = dp(6) }
                isSelected = i == selected
                isClickable = true
                setOnClickListener {
                    onPick(i)
                    for (k in 0 until container.childCount) {
                        container.getChildAt(k).isSelected = k == i
                    }
                }
            })
        }
    }

    fun clearDocs() {
        if (synchronized(entries) { entries.isEmpty() }) return
        synchronized(entries) {
            entries.forEach { runCatching { it.doc.close() } }
            entries.clear()
        }
        cur = 0
        synchronized(lastOutputs) { lastOutputs.clear() }
        resultSheet.dismiss()
        refreshFileSpinner()
    }

    // ------------------------------------------------------------ 文件管理

    fun onDocsAdded(uris: List<Uri>) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val opened = ArrayList<Entry>()
            for (u in uris) {
                try {
                    activity.contentResolver.takePersistableUriPermission(
                        u,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {
                }
                val name = nameOf(u)
                try {
                    val doc = PageSources.open(activity, u, name)
                    if (doc.pageCount == 0) {
                        runCatching { doc.close() }
                        withContext(Dispatchers.Main) { toast("$name：没有可提取的内容") }
                        continue
                    }
                    val n = doc.pageCount
                    opened += Entry(doc, u, name, BooleanArray(n) { n <= 9 })
                } catch (e: PageSourceException) {
                    withContext(Dispatchers.Main) { toast("$name：${e.message}") }
                } catch (e: Throwable) {
                    android.util.Log.w("ExtractPage", "打开失败：$name", e)
                    withContext(Dispatchers.Main) {
                        toast("无法打开：$name（${e.javaClass.simpleName}）")
                    }
                }
            }
            withContext(Dispatchers.Main) {
                synchronized(entries) { entries += opened }
                if (opened.isNotEmpty()) cur = entries.size - opened.size
                refreshFileSpinner()
            }
        }
    }

    private fun nameOf(uri: Uri): String {
        var n: String? = null
        try {
            activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) n = c.getString(0) }
        } catch (_: Exception) {
        }
        return n ?: uri.lastPathSegment?.substringAfterLast('/') ?: "文档"
    }

    private fun refreshFileSpinner() {
        val list = synchronized(entries) { entries.toList() }
        if (cur !in list.indices) cur = 0
        binding.listDocs.removeAllViews()
        list.forEachIndexed { i, e ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (i > 0) topMargin = dp(6) }
            }
            row.addView(TextView(activity).apply {
                text = "${e.name} · ${e.selected.size} ${e.doc.unitName}"
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(ContextCompat.getColorStateList(activity, com.mutools.filetools.R.color.seg_text))
                background = ContextCompat.getDrawable(activity, com.mutools.filetools.R.drawable.bg_seg_button)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                isSelected = i == cur
                isClickable = true
                setOnClickListener {
                    cur = i
                    for (k in 0 until binding.listDocs.childCount) {
                        val r = binding.listDocs.getChildAt(k) as? LinearLayout
                        r?.getChildAt(0)?.isSelected = k == i
                    }
                    bindGrid()
                }
            })
            row.addView(TextView(activity).apply {
                text = "✕"
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(activity, com.mutools.filetools.R.color.muted))
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(36))
                contentDescription = activity.getString(
                    com.mutools.filetools.R.string.sc_remove_one, e.name
                )
                isClickable = true
                setOnClickListener { removeDoc(i) }
            })
            binding.listDocs.addView(row)
        }
        val has = list.isNotEmpty()
        binding.txtDocCount.text = if (has) "${list.size} 个文件" else ""
        binding.txtEmpty.visibility = if (has) View.GONE else View.VISIBLE
        binding.gridPages.visibility = if (has) View.VISIBLE else View.GONE
        refreshCounts()
        bindGrid()
    }

    /** 只移除列表里的某一个文件，其余文件保持原顺序不动。 */
    private fun removeDoc(index: Int) {
        val removed = synchronized(entries) {
            if (index in entries.indices) entries.removeAt(index) else null
        } ?: return
        runCatching { removed.doc.close() }
        val size = synchronized(entries) { entries.size }
        cur = when {
            size == 0 -> 0
            index < cur -> cur - 1
            cur >= size -> size - 1
            else -> cur
        }
        if (size == 0) {
            synchronized(lastOutputs) { lastOutputs.clear() }
            resultSheet.dismiss()
        }
        refreshFileSpinner()
    }

    private fun bindGrid() {
        val e = entries.getOrNull(cur)
        if (e == null) {
            gridAdapter.setEntry(-1, 0, { false })
        } else {
            gridAdapter.setEntry(cur, e.doc.pageCount) { p -> e.selected.getOrNull(p) ?: false }
        }
        refreshCounts()
        // 页面网格按行数自适应：1 行就只占 1 行高，避免单页/单表时下面空一大块；
        // 超过 2 行封顶 2 行高，更多内容在网格里滚动。
        val count = e?.doc?.pageCount ?: 0
        val rows = if (count <= 0) 1 else (count + 2) / 3
        val target = dp(158 * rows.coerceIn(1, 2))
        val lp = binding.gridPages.layoutParams
        if (lp.height != target) {
            lp.height = target
            binding.gridPages.layoutParams = lp
        }
    }

    private fun refreshCounts() {
        val e = entries.getOrNull(cur)
        suppressAll = true
        if (e == null) {
            binding.txtSelCount.text = ""
            binding.chkAll.isChecked = false
            binding.chkAll.isEnabled = false
        } else {
            val sel = e.selected.count { it }
            binding.txtSelCount.text = "已选 $sel / ${e.selected.size} ${e.doc.unitName}"
            binding.chkAll.isEnabled = true
            binding.chkAll.isChecked = sel == e.selected.size && sel > 0
        }
        suppressAll = false
        val list = synchronized(entries) { entries.toList() }
        val chips = minOf(binding.listDocs.childCount, list.size)
        for (i in 0 until chips) {
            val row = binding.listDocs.getChildAt(i) as? LinearLayout
            (row?.getChildAt(0) as? TextView)?.text =
                "${list[i].name} · ${list[i].selected.count { it }} ${list[i].doc.unitName}"
        }
    }

    private fun showPreview(page: Int) {
        val e = entries.getOrNull(cur) ?: return
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val bmp = try { e.doc.renderPage(page, 1080) } catch (_: Throwable) { null }
            withContext(Dispatchers.Main) {
                if (bmp != null && !activity.isFinishing) {
                    val frame = FrameLayout(activity)
                    val iv = ImageView(activity)
                    iv.setImageBitmap(bmp)
                    iv.adjustViewBounds = true
                    val pad = (10 * resources_density()).toInt()
                    frame.setPadding(pad, pad, pad, pad)
                    frame.addView(
                        iv,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT
                        )
                    )
                    AlertDialog.Builder(activity)
                        .setTitle("${e.doc.label(page)} · ${e.name}")
                        .setView(frame)
                        .setPositiveButton("关闭", null)
                        .show()
                }
            }
        }
    }

    private fun resources_density() = activity.resources.displayMetrics.density

    // ------------------------------------------------------------ 导出

    private fun outDirName(): String? {
        val t = Prefs.outTree(activity) ?: return null
        return try {
            DocumentFile.fromTreeUri(activity, Uri.parse(t))?.name
        } catch (_: Exception) {
            null
        }
    }

    fun onTreeChanged() {
        binding.txtOutDir.text = outDirName() ?: getString(com.mutools.filetools.R.string.not_chosen)
    }

    private fun getString(res: Int) = activity.getString(res)

    private fun beginJob() {
        exporting = true
        synchronized(lastOutputs) {
            lastOutputs.clear()
            lastMime = "application/octet-stream"
        }
        activity.runOnUiThread {
            resultSheet.dismiss()
            binding.btnExport.isEnabled = false
            binding.progressExport.visibility = View.VISIBLE
            binding.txtStatus.visibility = View.VISIBLE
            binding.txtStatus.text = "准备导出…"
        }
    }

    /** 记下一份产物，导出结束后「分享」按钮才有的可发。 */
    private fun remember(uri: Uri, name: String, mime: String) {
        synchronized(lastOutputs) {
            lastOutputs += uri to name
            lastMime = mime
        }
    }

    private fun progress(done: Int, total: Int, msg: String) {
        activity.runOnUiThread {
            binding.progressExport.max = maxOf(total, 1)
            binding.progressExport.setProgressCompat(done, true)
            binding.txtStatus.text = "$done/$total · $msg"
        }
    }

    private fun finishJob(msg: String) {
        exporting = false
        activity.runOnUiThread {
            binding.progressExport.visibility = View.GONE
            binding.txtStatus.text = msg
            binding.btnExport.isEnabled = true
            val outs = synchronized(lastOutputs) { lastOutputs.toList() }
            if (outs.isNotEmpty()) {
                binding.txtStatus.visibility = View.GONE
                resultSheet.show(msg, outs, outDirName())
            } else {
                binding.txtStatus.visibility = View.VISIBLE
                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun startExport() {
        if (exporting) return
        val selEntries = synchronized(entries) { entries.filter { it.selected.any { b -> b } } }
        if (selEntries.isEmpty()) {
            toast("请先勾选要导出的内容")
            return
        }
        val fmt = fmtIndex
        val merge = mergeIndex == 1
        val dpi = DPI_VALUES[dpiIndex.coerceIn(0, DPI_VALUES.size - 1)]
        val prefix = Outputs.clean(binding.editPrefix.text.toString())
        val suffix = Outputs.clean(binding.editSuffix.text.toString())
        val tree = Prefs.outTree(activity)?.let {
            try {
                DocumentFile.fromTreeUri(activity, Uri.parse(it))
            } catch (_: Exception) {
                null
            }
        }

        when (fmt) {
            0, 1 -> {
                if (tree == null) {
                    toast("请先选择输出目录")
                    return
                }
                val png = fmt == 0
                val ext = if (png) "png" else "jpg"
                val total = selEntries.sumOf { it.selected.count { b -> b } }
                beginJob()
                activity.lifecycleScope.launch(Dispatchers.IO) {
                    var files = 0
                    var done = 0
                    try {
                        for (en in selEntries) {
                            val stem = Outputs.stem(Outputs.clean(en.name))
                            for (p in 0 until en.doc.pageCount) {
                                if (!en.selected[p]) continue
                                progress(done, total, "导出 ${en.name} · ${en.doc.label(p)}")
                                val bmp = try { en.doc.renderPageDpi(p, dpi) } catch (_: Throwable) { null }
                                if (bmp != null) {
                                    val fname = "${prefix}${stem}_${en.doc.fileLabel(p)}${suffix}.$ext"
                                    val target = Outputs.uniqueIn(tree, fname)
                                    if (target != null && Outputs.writeBitmap(activity, target.uri, bmp, png)) {
                                        files++
                                        remember(target.uri, target.name ?: fname, Outputs.mimeOf(fname))
                                    }
                                    bmp.recycle()
                                }
                                done++
                            }
                        }
                        finishJob("已导出 $files 个文件")
                    } catch (e: Exception) {
                        finishJob("导出失败：${e.message}")
                    }
                }
            }

            2, 3 -> {
                val png = fmt == 2
                val ext = if (png) "png" else "jpg"
                if (merge) {
                    val stem = if (selEntries.size == 1) {
                        "${Outputs.stem(Outputs.clean(selEntries[0].name))}_长图"
                    } else {
                        "合并长图"
                    }
                    val suggested = "${prefix}${stem}${suffix}.$ext"
                    val mime = Outputs.mimeOf("a.$ext")
                    if (tree == null) {
                        host.launchCreate(mime, suggested) { uri ->
                            if (uri == null) return@launchCreate
                            exportMergedLongImage(selEntries, uri, suggested, png, dpi)
                        }
                    } else {
                        val target = Outputs.uniqueIn(tree, suggested)
                        if (target == null) {
                            toast("无法创建输出文件")
                        } else {
                            exportMergedLongImage(selEntries, target.uri, target.name ?: suggested, png, dpi)
                        }
                    }
                } else if (tree == null && selEntries.size == 1) {
                    val en = selEntries[0]
                    val suggested = "${prefix}${Outputs.stem(Outputs.clean(en.name))}_长图${suffix}.$ext"
                    host.launchCreate(Outputs.mimeOf(suggested), suggested) { uri ->
                        if (uri == null) return@launchCreate
                        exportLongImage(listOf(Triple(en, uri, suggested)), png, dpi)
                    }
                } else if (tree == null) {
                    toast("多个文件需要先选择输出目录")
                } else {
                    val pairs = selEntries.mapNotNull { en ->
                        val stem = Outputs.stem(Outputs.clean(en.name))
                        val fname = "${prefix}${stem}_长图${suffix}.$ext"
                        val target = Outputs.uniqueIn(tree, fname) ?: return@mapNotNull null
                        Triple(en, target.uri, target.name ?: fname)
                    }
                    exportLongImage(pairs, png, dpi)
                }
            }

            4 -> {
                if (merge) {
                    val stem = if (selEntries.size == 1) {
                        "${Outputs.stem(Outputs.clean(selEntries[0].name))}_提取"
                    } else {
                        "合并_提取"
                    }
                    val suggested = "${prefix}${stem}${suffix}.pdf"
                    if (tree == null) {
                        host.launchCreate("application/pdf", suggested) { uri ->
                            if (uri == null) return@launchCreate
                            exportMergedPdf(selEntries, uri, suggested, dpi)
                        }
                    } else {
                        val target = Outputs.uniqueIn(tree, suggested)
                        if (target == null) {
                            toast("无法创建输出文件")
                        } else {
                            exportMergedPdf(selEntries, target.uri, target.name ?: suggested, dpi)
                        }
                    }
                } else if (tree == null && selEntries.size == 1) {
                    val en = selEntries[0]
                    val suggested = "${prefix}${Outputs.stem(Outputs.clean(en.name))}_提取${suffix}.pdf"
                    host.launchCreate("application/pdf", suggested) { uri ->
                        if (uri == null) return@launchCreate
                        exportPdf(listOf(Triple(en, uri, suggested)), dpi)
                    }
                } else if (tree == null) {
                    toast("多个文件需要先选择输出目录")
                } else {
                    val pairs = selEntries.mapNotNull { en ->
                        val stem = Outputs.stem(Outputs.clean(en.name))
                        val fname = "${prefix}${stem}_提取${suffix}.pdf"
                        val target = Outputs.uniqueIn(tree, fname) ?: return@mapNotNull null
                        Triple(en, target.uri, target.name ?: fname)
                    }
                    exportPdf(pairs, dpi)
                }
            }

            // 5 / 6：不渲染，整份复制后把没选中的页（表）摘掉，得到能继续编辑的原文件
            5, 6 -> {
                val want = if (fmt == 5) "pptx" else "xlsx"
                val usable = selEntries.filter { PageSources.extOf(it.name) == want }
                if (usable.isEmpty()) {
                    toast("当前文件里没有 .$want —— 原文件导出只对 .$want 有效，图片/PDF 请换回上面的格式")
                    return
                }
                if (usable.size < selEntries.size) {
                    toast("已跳过 ${selEntries.size - usable.size} 个非 .$want 文件")
                }
                val mime = Outputs.mimeOf("a.$want")
                val total = usable.sumOf { it.selected.count { b -> b } }
                if (tree == null) {
                    if (usable.size == 1) {
                        val en = usable[0]
                        val suggested = "${prefix}${Outputs.stem(Outputs.clean(en.name))}_提取${suffix}.$want"
                        host.launchCreate(mime, suggested) { uri ->
                            if (uri == null) return@launchCreate
                            exportOriginal(listOf(Triple(en, uri, suggested)), total, mime)
                        }
                    } else {
                        toast("多个文件需要先选择输出目录")
                    }
                    return
                }
                val pairs = usable.mapNotNull { en ->
                    val stem = Outputs.stem(Outputs.clean(en.name))
                    val fname = "${prefix}${stem}_提取${suffix}.$want"
                    val target = Outputs.uniqueIn(tree, fname) ?: return@mapNotNull null
                    Triple(en, target.uri, target.name ?: fname)
                }
                exportOriginal(pairs, total, mime)
            }

            else -> {}
        }
    }

    private fun exportLongImage(pairs: List<Triple<Entry, Uri, String>>, png: Boolean, dpi: Int) {
        if (pairs.isEmpty()) {
            toast("没有可导出的内容")
            return
        }
        val ext = if (png) "png" else "jpg"
        val mime = Outputs.mimeOf("a.$ext")
        val total = pairs.sumOf { (en, _, _) -> en.selected.count { b -> b } }
        beginJob()
        activity.lifecycleScope.launch(Dispatchers.IO) {
            var files = 0
            var done = 0
            try {
                for ((en, uri, fname) in pairs) {
                    val pages = ArrayList<Bitmap>()
                    for (p in 0 until en.doc.pageCount) {
                        if (!en.selected[p]) continue
                        progress(done, total, "渲染 ${en.name} · ${en.doc.label(p)}")
                        try {
                            en.doc.renderPageDpi(p, dpi)?.let { pages += it }
                        } catch (_: Throwable) {
                        }
                        done++
                    }
                    if (pages.isNotEmpty()) {
                        progress(done, total, "拼接 ${en.name} 长图")
                        val long = ImageOps.stitch(pages)
                        if (Outputs.writeBitmap(activity, uri, long, png)) {
                            files++
                            remember(uri, fname, mime)
                        }
                        long.recycle()
                        pages.forEach { it.recycle() }
                    }
                }
                finishJob("已导出 $files 个文件")
            } catch (e: Exception) {
                finishJob("导出失败：${e.message}")
            }
        }
    }

    /** 所有文件选中的页面按列表顺序拼成一张长图，输出一个文件。 */
    private fun exportMergedLongImage(
        entries: List<Entry>,
        uri: Uri,
        fname: String,
        png: Boolean,
        dpi: Int,
    ) {
        val ext = if (png) "png" else "jpg"
        val mime = Outputs.mimeOf("a.$ext")
        val total = entries.sumOf { it.selected.count { b -> b } }
        beginJob()
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val pages = ArrayList<Bitmap>()
            var done = 0
            try {
                for (en in entries) {
                    for (p in 0 until en.doc.pageCount) {
                        if (!en.selected[p]) continue
                        progress(done, total, "渲染 ${en.name} · ${en.doc.label(p)}")
                        try {
                            en.doc.renderPageDpi(p, dpi)?.let { pages += it }
                        } catch (_: Throwable) {
                        }
                        done++
                    }
                }
                if (pages.isEmpty()) {
                    finishJob("没有可导出的内容")
                    return@launch
                }
                progress(done, total, "拼接长图")
                val long = ImageOps.stitch(pages)
                val ok = Outputs.writeBitmap(activity, uri, long, png)
                long.recycle()
                if (ok) remember(uri, fname, mime)
                finishJob(if (ok) "已导出 1 个文件" else "导出失败")
            } catch (e: Exception) {
                finishJob("导出失败：${e.message}")
            } finally {
                pages.forEach { if (!it.isRecycled) it.recycle() }
            }
        }
    }

    /** 所有文件选中的页面合并成一个 PDF，保留 PDF 源里的矢量/文字，Office 源按 DPI 渲染后并入。 */
    private fun exportMergedPdf(entries: List<Entry>, uri: Uri, fname: String, dpi: Int) {
        val total = entries.sumOf { it.selected.count { b -> b } }
        beginJob()
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val temps = ArrayList<File>()
            var done = 0
            try {
                val merger = PDFMergerUtility()
                for (en in entries) {
                    val sel = en.selected.indices.filter { en.selected[it] }.toIntArray()
                    if (sel.isNotEmpty()) {
                        progress(done, total, "提取 ${en.name}")
                        val tmp = File.createTempFile("extract-merge-", ".pdf", activity.cacheDir)
                        try {
                            FileOutputStream(tmp).use { en.doc.exportPdf(sel, dpi, it) }
                            merger.addSource(tmp)
                            temps += tmp
                        } catch (e: Exception) {
                            runCatching { tmp.delete() }
                            android.util.Log.w("ExtractPage", "合并提取失败：${en.name}", e)
                        }
                    }
                    done += sel.size
                }
                if (temps.isEmpty()) {
                    finishJob("没有可导出的内容")
                    return@launch
                }
                progress(done, total, "合并 PDF")
                val out = activity.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IllegalStateException("无法写入目标文件")
                out.use {
                    merger.destinationStream = it
                    merger.mergeDocuments(null)
                }
                remember(uri, fname, "application/pdf")
                finishJob("已导出 1 个文件")
            } catch (e: Exception) {
                finishJob("导出失败：${e.message}")
            } finally {
                temps.forEach { runCatching { it.delete() } }
            }
        }
    }

    private fun exportPdf(pairs: List<Triple<Entry, Uri, String>>, dpi: Int) {
        if (pairs.isEmpty()) {
            toast("没有可导出的内容")
            return
        }
        val total = pairs.sumOf { (en, _, _) -> en.selected.count { b -> b } }
        beginJob()
        activity.lifecycleScope.launch(Dispatchers.IO) {
            var files = 0
            var done = 0
            try {
                for ((en, uri, fname) in pairs) {
                    progress(done, total, "提取 ${en.name}")
                    val bytes = ByteArrayOutputStream()
                    try {
                        val sel = IntArray(en.selected.size) { it }.filter { en.selected[it] }.toIntArray()
                        en.doc.exportPdf(sel, dpi, bytes)
                        Outputs.writeBytes(activity, uri, bytes.toByteArray())
                        files++
                        remember(uri, fname, "application/pdf")
                    } catch (_: Exception) {
                    }
                    done += en.selected.count { b -> b }
                    progress(done, total, "写出 ${en.name}")
                }
                finishJob("已导出 $files 个文件")
            } catch (e: Exception) {
                finishJob("导出失败：${e.message}")
            }
        }
    }

    /**
     * 原文件导出（pptx / xlsx）：整份复制后摘掉没选中的页 / 表。
     * 直接用流写，不经过 ByteArrayOutputStream —— 一份几十页的 pptx 动辄几十 MB，
     * 先攒成 byte[] 在手机上很容易 OOM。
     */
    private fun exportOriginal(pairs: List<Triple<Entry, Uri, String>>, total: Int, mime: String) {
        if (pairs.isEmpty()) {
            toast("没有可导出的内容")
            return
        }
        beginJob()
        activity.lifecycleScope.launch(Dispatchers.IO) {
            var files = 0
            var done = 0
            try {
                for ((en, uri, fname) in pairs) {
                    progress(done, total, "整理 ${en.name}")
                    try {
                        val sel = IntArray(en.selected.size) { it }.filter { en.selected[it] }.toIntArray()
                        val out = activity.contentResolver.openOutputStream(uri, "wt")
                            ?: throw IllegalStateException("无法写入目标文件")
                        out.use { en.doc.exportOriginal(sel, it) }
                        files++
                        remember(uri, fname, mime)
                    } catch (e: Exception) {
                        android.util.Log.w("ExtractPage", "原文件导出失败：${en.name}", e)
                        activity.runOnUiThread { toast("${en.name}：${e.message ?: "导出失败"}") }
                    }
                    done += en.selected.count { b -> b }
                }
                finishJob(if (files > 0) "已导出 $files 个原文件" else "没有导出成功任何文件")
            } catch (e: Exception) {
                finishJob("导出失败：${e.message}")
            }
        }
    }

    // ------------------------------------------------------------ 状态保存

    fun dismissResult(): Boolean = resultSheet.dismiss()

    fun save(state: Bundle) {
        state.putInt("ex_fmt", fmtIndex)
        state.putInt("ex_dpi", dpiIndex)
        state.putInt("ex_merge", mergeIndex)
        val list = synchronized(entries) { entries.toList() }
        if (list.isEmpty()) return
        state.putStringArrayList("doc_uris", ArrayList(list.map { it.uri.toString() }))
        state.putStringArrayList("doc_sel", ArrayList(list.map { it.selected.joinToString("") { b -> if (b) "1" else "0" } }))
        state.putInt("doc_cur", cur)
    }

    fun restore(state: Bundle) {
        fmtIndex = state.getInt("ex_fmt", 0).coerceIn(0, 6)
        dpiIndex = state.getInt("ex_dpi", 1).coerceIn(0, DPI_VALUES.size - 1)
        mergeIndex = state.getInt("ex_merge", 0).coerceIn(0, 1)
        buildChips()
        val uris = state.getStringArrayList("doc_uris") ?: return
        val sels = state.getStringArrayList("doc_sel")
        val curIdx = state.getInt("doc_cur", 0)
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val reopened = ArrayList<Entry>()
            uris.forEachIndexed { i, s ->
                try {
                    val u = Uri.parse(s)
                    val name = nameOf(u)
                    val doc = PageSources.open(activity, u, name)
                    val mask = sels?.getOrNull(i) ?: ""
                    reopened += Entry(doc, u, name, BooleanArray(doc.pageCount) { mask.getOrNull(it) == '1' })
                } catch (_: Throwable) {
                }
            }
            withContext(Dispatchers.Main) {
                synchronized(entries) { entries += reopened }
                if (curIdx in entries.indices) cur = curIdx
                refreshFileSpinner()
            }
        }
    }

    fun close() {
        resultSheet.dismiss()
        thumbExecutor.shutdownNow()
        synchronized(entries) { entries.forEach { runCatching { it.doc.close() } } }
    }
}
