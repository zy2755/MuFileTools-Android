package com.mutools.filetools.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.mutools.filetools.Host
import com.mutools.filetools.R
import com.mutools.filetools.core.Outputs
import com.mutools.filetools.core.PageSourceException
import com.mutools.filetools.core.PdfDoc
import com.mutools.filetools.core.PdfOps
import com.mutools.filetools.core.Sharing
import com.mutools.filetools.databinding.PdfPageBinding
import com.mutools.filetools.util.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * 「PDF 工具箱」：合并 / 按页数拆分 / 旋转 / 加密 / 移除加密。
 *
 * 五件事都发生在文件结构层面（不解码、不重绘），所以又快又不掉画质；
 * 具体动作用的是 pdfbox —— 「页面提取」抽页那套早就跑通了。
 */
class PdfToolPage(
    private val activity: AppCompatActivity,
    private val host: Host,
    container: ViewGroup,
) {
    /** [locked] = 需要打开密码才能读，页数未知（记 0）。 */
    class Doc(val uri: Uri, val name: String, val pages: Int, val locked: Boolean = false)

    val binding = PdfPageBinding.inflate(activity.layoutInflater)
    private val docs = ArrayList<Doc>()
    private var running = false

    private val lastOutputs = ArrayList<Pair<Uri, String>>()
    private var previewJob: Job? = null
    private var previewBitmap: Bitmap? = null
    private var numberPreviewJob: Job? = null
    private var numberPreviewBitmap: Bitmap? = null
    private var numberZoomBitmap: Bitmap? = null

    init {
        container.addView(binding.root)
        setup()
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()

    private fun setup() {
        binding.btnAddPdfTool.setOnClickListener { host.pickPdfs() }
        binding.btnPickDirPdf.setOnClickListener { host.pickTree() }
        binding.btnClearPdf.setOnClickListener {
            if (docs.isEmpty()) return@setOnClickListener
            docs.clear()
            rebuild()
        }
        binding.btnRunPdf.setOnClickListener { run() }
        binding.btnSharePdf.setOnClickListener {
            val items = synchronized(lastOutputs) { lastOutputs.toList() }
            if (!Sharing.share(activity, items, "application/pdf")) toast(getString(R.string.share_failed))
        }

        binding.spinOp.adapter = ArrayAdapter(
            activity, android.R.layout.simple_spinner_item,
            activity.resources.getStringArray(R.array.pdf_ops)
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        binding.spinOp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) {
                binding.rowSplit.visibility = if (pos == 1) View.VISIBLE else View.GONE
                binding.rowRotate.visibility = if (pos == 2) View.VISIBLE else View.GONE
                binding.rowRotatePreview.visibility = if (pos == 2) View.VISIBLE else View.GONE
                binding.rowPassword.visibility = if (pos == 3 || pos == 4) View.VISIBLE else View.GONE
                binding.rowPageNumber.visibility = if (pos == 5) View.VISIBLE else View.GONE
                binding.editPassword.hint = getString(
                    if (pos == 3) R.string.pdf_password_hint_encrypt else R.string.pdf_password_hint_decrypt
                )
                refreshPreview()
                refreshNumberPreview()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        binding.btnTogglePwd.setOnClickListener {
            val et = binding.editPassword
            val showing = et.transformationMethod == null
            et.transformationMethod =
                if (showing) android.text.method.PasswordTransformationMethod.getInstance() else null
            binding.btnTogglePwd.setText(if (showing) R.string.pdf_show_password else R.string.pdf_hide_password)
            et.setSelection(et.text.length)
        }

        binding.spinRotate.adapter = ArrayAdapter(
            activity, android.R.layout.simple_spinner_item,
            activity.resources.getStringArray(R.array.pdf_rotate)
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        binding.spinRotate.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) {
                refreshPreview()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        binding.spinNumberPos.adapter = ArrayAdapter(
            activity, android.R.layout.simple_spinner_item,
            activity.resources.getStringArray(R.array.pdf_number_pos)
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        binding.spinNumberPos.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) {
                refreshNumberPreview()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        binding.spinNumberFmt.adapter = ArrayAdapter(
            activity, android.R.layout.simple_spinner_item,
            activity.resources.getStringArray(R.array.pdf_number_fmt)
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        binding.spinNumberFmt.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) {
                refreshNumberPreview()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        binding.editNumberStart.doAfterTextChanged { refreshNumberPreview() }

        onTreeChanged()
        rebuild()
    }

    // ------------------------------------------------------------ 文件列表

    fun onPdfsAdded(uris: List<Uri>) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val added = ArrayList<Doc>()
            for (u in uris) {
                try {
                    activity.contentResolver.takePersistableUriPermission(
                        u, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {
                }
                if (synchronized(docs) { docs.any { it.uri == u } }) continue
                val name = nameOf(u)
                val info = PdfOps.inspect(activity, u)
                if (info == null) {
                    withContext(Dispatchers.Main) { toast("$name：读不出页数，可能不是有效的 PDF") }
                    continue
                }
                added += Doc(u, name, info.pages, info.locked)
            }
            withContext(Dispatchers.Main) {
                synchronized(docs) { docs += added }
                rebuild()
            }
        }
    }

    private fun nameOf(uri: Uri): String {
        var n: String? = null
        try {
            activity.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) n = c.getString(0) }
        } catch (_: Exception) {
        }
        return (n ?: uri.lastPathSegment?.substringAfterLast('/') ?: "文档.pdf")
    }

    private fun rebuild() {
        val list = synchronized(docs) { docs.toList() }
        binding.listPdfFiles.removeAllViews()
        binding.txtPdfHint.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        val locked = list.count { it.locked }
        val pages = list.filter { !it.locked }.sumOf { it.pages }
        binding.txtPdfCount.text = if (list.isEmpty()) "" else buildString {
            append("共 ${list.size} 个")
            if (pages > 0) append(" · $pages 页")
            if (locked > 0) append(" · $locked 个已加密")
        }
        list.forEachIndexed { i, d -> binding.listPdfFiles.addView(fileRow(i, d, list.size)) }
        refreshPreview()
        refreshNumberPreview()
    }

    /** 一行：序号 + 文件名 + 页数 + 上移 / 下移 / 删除。 */
    private fun fileRow(index: Int, d: Doc, total: Int): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val label = TextView(activity).apply {
            text = "${index + 1}. ${d.name}"
            setTextColor(ContextCompat.getColor(activity, R.color.text))
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val pages = TextView(activity).apply {
            text = if (d.locked) "已加密" else activity.getString(R.string.pdf_pages_unit, d.pages)
            setTextColor(ContextCompat.getColor(activity, R.color.muted))
            textSize = 12f
            setPadding(dp(6), 0, dp(6), 0)
        }
        row.addView(label)
        row.addView(pages)
        row.addView(miniButton("↑") { move(index, -1) }.apply { isEnabled = index > 0; alpha = if (index > 0) 1f else 0.3f })
        row.addView(miniButton("↓") { move(index, 1) }.apply { isEnabled = index < total - 1; alpha = if (index < total - 1) 1f else 0.3f })
        row.addView(miniButton("✕") {
            synchronized(docs) { if (index in docs.indices) docs.removeAt(index) }
            rebuild()
        })
        return row
    }

    private fun miniButton(text: String, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = 15f
            setTextColor(ContextCompat.getColor(activity, R.color.accent))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun move(index: Int, delta: Int) {
        synchronized(docs) {
            val to = index + delta
            if (index !in docs.indices || to !in docs.indices) return
            val d = docs.removeAt(index)
            docs.add(to, d)
        }
        rebuild()
    }

    // ------------------------------------------------------------ 执行

    fun onTreeChanged() {
        val t = Prefs.outTree(activity)
        val name = t?.let {
            try {
                DocumentFile.fromTreeUri(activity, Uri.parse(it))?.name
            } catch (_: Exception) {
                null
            }
        }
        binding.txtPdfOutDir.text = name ?: getString(R.string.not_chosen)
    }

    private fun getString(res: Int) = activity.getString(res)

    private fun treeDir(): DocumentFile? = Prefs.outTree(activity)?.let {
        try {
            DocumentFile.fromTreeUri(activity, Uri.parse(it))
        } catch (_: Exception) {
            null
        }
    }

    private fun beginJob(total: Int, msg: String) {
        running = true
        synchronized(lastOutputs) { lastOutputs.clear() }
        binding.btnRunPdf.isEnabled = false
        binding.btnSharePdf.visibility = View.GONE
        binding.progressPdf.visibility = View.VISIBLE
        binding.progressPdf.max = maxOf(total, 1)
        binding.progressPdf.setProgressCompat(0, false)
        binding.txtPdfStatus.text = msg
    }

    private fun finishJob(msg: String) {
        running = false
        activity.runOnUiThread {
            binding.btnRunPdf.isEnabled = true
            binding.progressPdf.visibility = View.GONE
            binding.txtPdfStatus.text = msg
            val produced = synchronized(lastOutputs) { lastOutputs.size }
            binding.btnSharePdf.visibility = if (produced > 0) View.VISIBLE else View.GONE
            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun run() {
        if (running) return
        val list = synchronized(docs) { docs.toList() }
        if (list.isEmpty()) {
            toast(getString(R.string.pdf_need_files))
            return
        }
        val tree = treeDir()
        if (tree == null) {
            toast(getString(R.string.pdf_need_dir))
            host.pickTree()
            return
        }
        val op = binding.spinOp.selectedItemPosition
        if (op == 0 && list.size < 2) {
            toast(getString(R.string.pdf_need_two))
            return
        }
        if ((op <= 2 || op == 5) && list.any { it.locked }) {
            toast(getString(R.string.pdf_need_unlock_first))
            return
        }
        when (op) {
            0 -> doMerge(list, tree)
            1 -> {
                val per = binding.editSplit.text.toString().trim().toIntOrNull()
                if (per == null || per <= 0) {
                    toast("每份页数要填一个大于 0 的整数")
                    return
                }
                doSplit(list, tree, per)
            }
            2 -> doRotate(list, tree, ROTATE_DEGREES[binding.spinRotate.selectedItemPosition.coerceIn(0, ROTATE_DEGREES.lastIndex)])
            3 -> {
                val pwd = binding.editPassword.text.toString()
                if (pwd.isEmpty()) {
                    toast(getString(R.string.pdf_encrypt_need_password))
                    return
                }
                doEncrypt(list, tree, pwd)
            }
            4 -> doDecrypt(list, tree, binding.editPassword.text.toString())
            else -> {
                val start = binding.editNumberStart.text.toString().trim().toIntOrNull()
                if (start == null || start <= 0) {
                    toast(getString(R.string.pdf_number_start_invalid))
                    return
                }
                doAddNumbers(list, tree, start)
            }
        }
    }

    private fun stamp(): String = SimpleDateFormat("MMdd_HHmm", Locale.US).format(Date())

    private fun doMerge(list: List<Doc>, tree: DocumentFile) {
        beginJob(1, "合并 ${list.size} 个 PDF…")
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val fname = "合并_${stamp()}.pdf"
                val target = Outputs.uniqueIn(tree, fname)
                    ?: throw PageSourceException("无法在输出目录创建文件")
                val out = activity.contentResolver.openOutputStream(target.uri, "wt")
                    ?: throw PageSourceException("无法写入输出文件")
                out.use { PdfOps.merge(activity, list.map { it.uri }, it) }
                synchronized(lastOutputs) { lastOutputs += target.uri to (target.name ?: fname) }
                finishJob("已合并 ${list.size} 个 PDF（${list.sumOf { it.pages }} 页）")
            } catch (e: Exception) {
                android.util.Log.w("PdfTool", "合并失败", e)
                finishJob("合并失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun doSplit(list: List<Doc>, tree: DocumentFile, per: Int) {
        beginJob(list.size, "拆分中…")
        activity.lifecycleScope.launch(Dispatchers.IO) {
            var files = 0
            try {
                list.forEachIndexed { i, d ->
                    activity.runOnUiThread {
                        binding.progressPdf.setProgressCompat(i, true)
                        binding.txtPdfStatus.text = "${i + 1}/${list.size} · ${d.name}"
                    }
                    val stem = Outputs.stem(Outputs.clean(d.name))
                    PdfOps.split(activity, d.uri, per) { _, from, to, part ->
                        val fname = "${stem}_${from}-${to}.pdf"
                        val target = Outputs.uniqueIn(tree, fname)
                        if (target != null) {
                            val out = activity.contentResolver.openOutputStream(target.uri, "wt")
                            if (out != null) {
                                out.use { part.save(it) }
                                files++
                                synchronized(lastOutputs) { lastOutputs += target.uri to (target.name ?: fname) }
                            }
                        }
                    }
                }
                finishJob("已拆出 $files 份")
            } catch (e: Exception) {
                android.util.Log.w("PdfTool", "拆分失败", e)
                finishJob("拆分失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun doRotate(list: List<Doc>, tree: DocumentFile, degrees: Int) {
        beginJob(list.size, "旋转中…")
        activity.lifecycleScope.launch(Dispatchers.IO) {
            var files = 0
            try {
                list.forEachIndexed { i, d ->
                    activity.runOnUiThread {
                        binding.progressPdf.setProgressCompat(i, true)
                        binding.txtPdfStatus.text = "${i + 1}/${list.size} · ${d.name}"
                    }
                    val stem = Outputs.stem(Outputs.clean(d.name))
                    val fname = "${stem}_旋转$degrees.pdf"
                    val target = Outputs.uniqueIn(tree, fname)
                    if (target != null) {
                        val out = activity.contentResolver.openOutputStream(target.uri, "wt")
                        if (out != null) {
                            out.use { PdfOps.rotate(activity, d.uri, degrees, it) }
                            files++
                            synchronized(lastOutputs) { lastOutputs += target.uri to (target.name ?: fname) }
                        }
                    }
                }
                finishJob("已输出 $files 个文件")
            } catch (e: Exception) {
                android.util.Log.w("PdfTool", "旋转失败", e)
                finishJob("旋转失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun doEncrypt(list: List<Doc>, tree: DocumentFile, password: String) {
        beginJob(list.size, "加密中…")
        activity.lifecycleScope.launch(Dispatchers.IO) {
            var files = 0
            var failed = 0
            var lastError: String? = null
            try {
                list.forEachIndexed { i, d ->
                    activity.runOnUiThread {
                        binding.progressPdf.setProgressCompat(i, true)
                        binding.txtPdfStatus.text = "${i + 1}/${list.size} · ${d.name}"
                    }
                    val stem = Outputs.stem(Outputs.clean(d.name))
                    val fname = "${stem}_加密.pdf"
                    val target = Outputs.uniqueIn(tree, fname)
                    if (target != null) {
                        try {
                            val out = activity.contentResolver.openOutputStream(target.uri, "wt")
                                ?: throw PageSourceException("无法写入输出文件")
                            out.use { PdfOps.encrypt(activity, d.uri, password, it) }
                            files++
                            synchronized(lastOutputs) { lastOutputs += target.uri to (target.name ?: fname) }
                        } catch (e: Exception) {
                            failed++
                            lastError = e.message ?: e.javaClass.simpleName
                            runCatching { target.delete() }
                            android.util.Log.w("PdfTool", "加密失败：${d.name}", e)
                        }
                    }
                }
                finishJob(
                    if (failed == 0) "已加密 $files 个文件"
                    else "加密完成：成功 $files，失败 $failed（$lastError）"
                )
            } catch (e: Exception) {
                android.util.Log.w("PdfTool", "加密失败", e)
                finishJob("处理失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun doDecrypt(list: List<Doc>, tree: DocumentFile, password: String) {
        beginJob(list.size, "处理中…")
        activity.lifecycleScope.launch(Dispatchers.IO) {
            var files = 0
            var failed = 0
            try {
                list.forEachIndexed { i, d ->
                    activity.runOnUiThread {
                        binding.progressPdf.setProgressCompat(i, true)
                        binding.txtPdfStatus.text = "${i + 1}/${list.size} · ${d.name}"
                    }
                    val stem = Outputs.stem(Outputs.clean(d.name))
                    val fname = "${stem}_无密码.pdf"
                    val target = Outputs.uniqueIn(tree, fname)
                    if (target != null) {
                        try {
                            val out = activity.contentResolver.openOutputStream(target.uri, "wt")
                                ?: throw PageSourceException("无法写入输出文件")
                            out.use { PdfOps.decrypt(activity, d.uri, password, it) }
                            files++
                            synchronized(lastOutputs) { lastOutputs += target.uri to (target.name ?: fname) }
                        } catch (e: Exception) {
                            failed++
                            runCatching { target.delete() }
                            android.util.Log.w("PdfTool", "解密失败：${d.name}", e)
                        }
                    }
                }
                finishJob(
                    if (failed == 0) "已移除 $files 个文件的密码"
                    else getString(R.string.pdf_bad_password).let { "$it（成功 $files，失败 $failed）" }
                )
            } catch (e: Exception) {
                android.util.Log.w("PdfTool", "解密失败", e)
                finishJob("处理失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun doAddNumbers(list: List<Doc>, tree: DocumentFile, startPage: Int) {
        val pos = PdfOps.NumberPos.values()[
            binding.spinNumberPos.selectedItemPosition.coerceIn(0, PdfOps.NumberPos.values().lastIndex)
        ]
        val style = PdfOps.NumberStyle.values()[
            binding.spinNumberFmt.selectedItemPosition.coerceIn(0, PdfOps.NumberStyle.values().lastIndex)
        ]
        beginJob(list.size, "添加页码中…")
        activity.lifecycleScope.launch(Dispatchers.IO) {
            var files = 0
            var failed = 0
            var lastError: String? = null
            try {
                list.forEachIndexed { i, d ->
                    activity.runOnUiThread {
                        binding.progressPdf.setProgressCompat(i, true)
                        binding.txtPdfStatus.text = "${i + 1}/${list.size} · ${d.name}"
                    }
                    val stem = Outputs.stem(Outputs.clean(d.name))
                    val fname = "${stem}_页码.pdf"
                    val target = Outputs.uniqueIn(tree, fname)
                    if (target != null) {
                        try {
                            val out = activity.contentResolver.openOutputStream(target.uri, "wt")
                                ?: throw PageSourceException("无法写入输出文件")
                            out.use { PdfOps.addPageNumbers(activity, d.uri, pos, style, startPage, it) }
                            files++
                            synchronized(lastOutputs) { lastOutputs += target.uri to (target.name ?: fname) }
                        } catch (e: Exception) {
                            failed++
                            lastError = e.message ?: e.javaClass.simpleName
                            runCatching { target.delete() }
                            android.util.Log.w("PdfTool", "添加页码失败：${d.name}", e)
                        }
                    }
                }
                finishJob(
                    if (failed == 0) "已添加页码 $files 个文件"
                    else "添加页码完成：成功 $files，失败 $failed（$lastError）"
                )
            } catch (e: Exception) {
                android.util.Log.w("PdfTool", "添加页码失败", e)
                finishJob("处理失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    // ------------------------------------------------------------ 添加页码预览

    /** 渲染列表第 1 个文件的「起始页」，按当前位置/格式在图上画出页码。 */
    private fun refreshNumberPreview() {
        numberPreviewJob?.cancel()
        numberPreviewJob = null
        clearNumberPreview()
        val op = binding.spinOp.selectedItemPosition
        binding.rowPageNumberPreview.visibility = if (op == 5) View.VISIBLE else View.GONE
        if (op != 5) return
        val first = synchronized(docs) { docs.firstOrNull() }
        val start = binding.editNumberStart.text.toString().trim().toIntOrNull() ?: 0
        val posIndex = binding.spinNumberPos.selectedItemPosition.coerceIn(0, PdfOps.NumberPos.values().lastIndex)
        val styleIndex = binding.spinNumberFmt.selectedItemPosition.coerceIn(0, PdfOps.NumberStyle.values().lastIndex)
        val pos = PdfOps.NumberPos.values()[posIndex]
        val style = PdfOps.NumberStyle.values()[styleIndex]
        when {
            first == null -> {
                binding.txtNumberPreviewCaption.text = ""
                showNumberPreviewHint(getString(R.string.pdf_number_preview_empty))
                return
            }
            first.locked -> {
                binding.txtNumberPreviewCaption.text = ""
                showNumberPreviewHint(getString(R.string.pdf_number_preview_locked))
                return
            }
            start <= 0 -> {
                binding.txtNumberPreviewCaption.text = ""
                showNumberPreviewHint(getString(R.string.pdf_number_start_invalid))
                return
            }
            start > first.pages -> {
                binding.txtNumberPreviewCaption.text = ""
                showNumberPreviewHint(activity.getString(R.string.pdf_number_start_exceed, first.pages))
                return
            }
        }
        val pageNo = start
        val label = PdfOps.pageNumberText(pageNo, first.pages, style)
        binding.txtNumberPreviewCaption.text =
            activity.getString(R.string.pdf_number_preview_caption, pageNo, first.pages, label)
        showNumberPreviewHint(getString(R.string.pdf_number_preview_loading))
        numberPreviewJob = activity.lifecycleScope.launch {
            val rendered = withContext(Dispatchers.IO) {
                var pageBmp: Bitmap? = null
                var zoomBmp: Bitmap? = null
                try {
                    val pair = runCatching {
                        PdfDoc(activity, first.uri).use { doc ->
                            if (doc.pageCount <= 0 || pageNo > doc.pageCount) {
                                null
                            } else {
                                val (pw, ph) = doc.pageSize(pageNo - 1)
                                // 比旋转预览多给点分辨率（高度封顶 1400px），局部放大才不糊
                                val targetW = minOf(1100, (1400f * pw / ph.coerceAtLeast(1f)).toInt())
                                    .coerceAtLeast(360)
                                val page = doc.renderPage(pageNo - 1, targetW)
                                drawNumberOnBitmap(page, pw, label, pos)
                                page to makeNumberZoom(page, pw, label, pos)
                            }
                        }
                    }.onFailure { android.util.Log.w("PdfTool", "页码预览失败", it) }.getOrNull()
                    if (pair != null) {
                        pageBmp = pair.first
                        zoomBmp = pair.second
                    }
                    coroutineContext.ensureActive()
                    pair
                } catch (e: CancellationException) {
                    pageBmp?.let { if (!it.isRecycled) it.recycle() }
                    zoomBmp?.let { if (!it.isRecycled) it.recycle() }
                    throw e
                }
            }
            if (rendered == null) {
                showNumberPreviewHint(getString(R.string.pdf_number_preview_failed))
                return@launch
            }
            val (page, zoom) = rendered
            numberPreviewBitmap?.let { if (!it.isRecycled) it.recycle() }
            numberPreviewBitmap = page
            numberZoomBitmap?.let { if (!it.isRecycled) it.recycle() }
            numberZoomBitmap = zoom
            binding.imgNumberPreview.setImageBitmap(page)
            binding.imgNumberPreview.visibility = View.VISIBLE
            binding.imgNumberZoom.setImageBitmap(zoom)
            binding.rowNumberZoom.visibility = View.VISIBLE
            binding.txtNumberPreviewHint.visibility = View.GONE
        }
    }

    /** 按实际写入 PDF 时的比例（页边距 24pt、字号 12pt）把页码画到预览位图上。 */
    private fun drawNumberOnBitmap(bmp: Bitmap, pageW: Float, text: String, pos: PdfOps.NumberPos) {
        val scale = bmp.width / pageW.coerceAtLeast(1f)
        val fontPx = PdfOps.PAGE_NUMBER_FONT_SIZE * scale
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(51, 51, 51)
            textSize = fontPx
            typeface = Typeface.SANS_SERIF
        }
        val margin = PdfOps.PAGE_NUMBER_MARGIN * scale
        val topBaseline = margin + fontPx * 0.72f
        val x: Float
        val y: Float
        when (pos) {
            PdfOps.NumberPos.BOTTOM_CENTER -> {
                paint.textAlign = Paint.Align.CENTER
                x = bmp.width / 2f
                y = bmp.height - margin
            }
            PdfOps.NumberPos.BOTTOM_RIGHT -> {
                paint.textAlign = Paint.Align.RIGHT
                x = bmp.width - margin
                y = bmp.height - margin
            }
            PdfOps.NumberPos.TOP_CENTER -> {
                paint.textAlign = Paint.Align.CENTER
                x = bmp.width / 2f
                y = topBaseline
            }
            PdfOps.NumberPos.TOP_RIGHT -> {
                paint.textAlign = Paint.Align.RIGHT
                x = bmp.width - margin
                y = topBaseline
            }
        }
        Canvas(bmp).drawText(text, x, y, paint)
    }

    /** 从预览位图里截出页码所在的那一条区域，放大后单独显示（看清字号与贴边效果）。 */
    private fun makeNumberZoom(src: Bitmap, pageW: Float, text: String, pos: PdfOps.NumberPos): Bitmap {
        val scale = src.width / pageW.coerceAtLeast(1f)
        val fontPx = PdfOps.PAGE_NUMBER_FONT_SIZE * scale
        val marginPx = PdfOps.PAGE_NUMBER_MARGIN * scale
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = fontPx
            typeface = Typeface.SANS_SERIF
        }
        val textPx = paint.measureText(text)
        val pad = fontPx * 0.9f
        val bandH = (marginPx + fontPx * 1.7f)
            .coerceAtMost(src.height.toFloat()).toInt().coerceAtLeast(1)
        val center = pos == PdfOps.NumberPos.BOTTOM_CENTER || pos == PdfOps.NumberPos.TOP_CENTER
        val cropW = if (center) {
            maxOf(textPx + pad * 2f, src.width * 0.5f)
        } else {
            maxOf(textPx + marginPx + pad, src.width * 0.36f)
        }.coerceAtMost(src.width.toFloat()).toInt().coerceAtLeast(1)
        val x = (if (center) (src.width - cropW) / 2 else src.width - cropW)
            .coerceIn(0, (src.width - cropW).coerceAtLeast(0))
        val top = pos == PdfOps.NumberPos.TOP_CENTER || pos == PdfOps.NumberPos.TOP_RIGHT
        val y = if (top) 0 else (src.height - bandH).coerceAtLeast(0)
        return Bitmap.createBitmap(src, x, y, cropW, bandH)
    }

    private fun clearNumberPreview() {
        binding.imgNumberPreview.setImageDrawable(null)
        binding.imgNumberPreview.visibility = View.GONE
        binding.imgNumberZoom.setImageDrawable(null)
        binding.rowNumberZoom.visibility = View.GONE
        numberPreviewBitmap?.let { if (!it.isRecycled) it.recycle() }
        numberPreviewBitmap = null
        numberZoomBitmap?.let { if (!it.isRecycled) it.recycle() }
        numberZoomBitmap = null
    }

    private fun showNumberPreviewHint(text: String) {
        binding.imgNumberPreview.visibility = View.GONE
        binding.rowNumberZoom.visibility = View.GONE
        binding.txtNumberPreviewHint.text = text
        binding.txtNumberPreviewHint.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------ 旋转预览

    /** 只在「旋转页面」时渲染列表第 1 个文件的第 1 页，按当前角度转好再显示。 */
    private fun refreshPreview() {
        previewJob?.cancel()
        previewJob = null
        clearPreview()
        val op = binding.spinOp.selectedItemPosition
        binding.rowRotatePreview.visibility = if (op == 2) View.VISIBLE else View.GONE
        if (op != 2) return
        val first = synchronized(docs) { docs.firstOrNull() }
        val pos = binding.spinRotate.selectedItemPosition.coerceIn(0, ROTATE_DEGREES.lastIndex)
        val deg = ROTATE_DEGREES[pos]
        val angle = activity.resources.getStringArray(R.array.pdf_rotate).getOrElse(pos) { "$deg°" }
        binding.txtRotatePreviewCaption.text =
            if (first == null) "" else activity.getString(R.string.pdf_rotate_preview_caption, first.name, angle)
        when {
            first == null -> {
                showPreviewHint(getString(R.string.pdf_rotate_preview_empty))
                return
            }
            first.locked -> {
                showPreviewHint(getString(R.string.pdf_rotate_preview_locked))
                return
            }
        }
        showPreviewHint(getString(R.string.pdf_rotate_preview_loading))
        previewJob = activity.lifecycleScope.launch {
            val rendered = withContext(Dispatchers.IO) {
                var bmp: Bitmap? = null
                try {
                    bmp = runCatching {
                        PdfDoc(activity, first.uri).use { doc ->
                            if (doc.pageCount <= 0) null
                            else rotateBitmap(doc.renderPage(0, PREVIEW_WIDTH), deg)
                        }
                    }.onFailure { android.util.Log.w("PdfTool", "预览失败", it) }.getOrNull()
                    coroutineContext.ensureActive()
                    bmp
                } catch (e: CancellationException) {
                    bmp?.let { if (!it.isRecycled) it.recycle() }
                    throw e
                }
            }
            if (rendered == null) {
                showPreviewHint(getString(R.string.pdf_rotate_preview_failed))
                return@launch
            }
            previewBitmap?.let { if (!it.isRecycled) it.recycle() }
            previewBitmap = rendered
            binding.imgRotatePreview.setImageBitmap(rendered)
            binding.imgRotatePreview.visibility = View.VISIBLE
            binding.txtRotatePreviewHint.visibility = View.GONE
        }
    }

    /** 把渲染好的页面再顺时针转 [degrees] 度；原图在生成新图后回收。 */
    private fun rotateBitmap(src: Bitmap, degrees: Int): Bitmap {
        val delta = ((degrees % 360) + 360) % 360
        if (delta == 0) return src
        val out = Bitmap.createBitmap(
            src, 0, 0, src.width, src.height,
            Matrix().apply { postRotate(delta.toFloat()) }, true
        )
        if (out !== src) src.recycle()
        return out
    }

    private fun clearPreview() {
        binding.imgRotatePreview.setImageDrawable(null)
        binding.imgRotatePreview.visibility = View.GONE
        previewBitmap?.let { if (!it.isRecycled) it.recycle() }
        previewBitmap = null
    }

    private fun showPreviewHint(text: String) {
        binding.imgRotatePreview.visibility = View.GONE
        binding.txtRotatePreviewHint.text = text
        binding.txtRotatePreviewHint.visibility = View.VISIBLE
    }

    companion object {
        private val ROTATE_DEGREES = intArrayOf(90, 180, 270)
        private const val PREVIEW_WIDTH = 600
    }

    // ------------------------------------------------------------ 状态

    fun save(state: Bundle) {
        val list = synchronized(docs) { docs.toList() }
        if (list.isEmpty()) return
        state.putStringArrayList("pdf_uris", ArrayList(list.map { it.uri.toString() }))
        state.putInt("pdf_op", binding.spinOp.selectedItemPosition)
    }

    fun restore(state: Bundle) {
        val uris = state.getStringArrayList("pdf_uris") ?: return
        binding.spinOp.setSelection(state.getInt("pdf_op", 0).coerceIn(0, 5))
        onPdfsAdded(uris.map { Uri.parse(it) })
    }

    fun close() {
        previewJob?.cancel()
        previewJob = null
        clearPreview()
        numberPreviewJob?.cancel()
        numberPreviewJob = null
        clearNumberPreview()
        synchronized(lastOutputs) { lastOutputs.clear() }
    }
}
