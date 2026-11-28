package com.mutools.filetools.ui

import android.graphics.Color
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
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.mutools.filetools.Host
import com.mutools.filetools.R
import com.mutools.filetools.core.Outputs
import com.mutools.filetools.core.PageSourceException
import com.mutools.filetools.core.PdfOps
import com.mutools.filetools.core.Sharing
import com.mutools.filetools.databinding.PdfPageBinding
import com.mutools.filetools.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「PDF 工具箱」：合并 / 按页数拆分 / 旋转 / 解除密码。
 *
 * 四件事都发生在文件结构层面（不解码、不重绘），所以又快又不掉画质；
 * 具体动作用的是 pdfbox —— 「页面提取」抽页那套早就跑通了。
 */
class PdfToolPage(
    private val activity: AppCompatActivity,
    private val host: Host,
    container: ViewGroup,
) {
    class Doc(val uri: Uri, val name: String, val pages: Int)

    val binding = PdfPageBinding.inflate(activity.layoutInflater)
    private val docs = ArrayList<Doc>()
    private var running = false

    private val lastOutputs = ArrayList<Pair<Uri, String>>()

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
                binding.rowPassword.visibility = if (pos == 3) View.VISIBLE else View.GONE
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        binding.spinRotate.adapter = ArrayAdapter(
            activity, android.R.layout.simple_spinner_item,
            activity.resources.getStringArray(R.array.pdf_rotate)
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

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
                val pages = PdfOps.pageCount(activity, u)
                if (pages <= 0) {
                    withContext(Dispatchers.Main) { toast("$name：读不出页数，可能不是有效的 PDF") }
                    continue
                }
                added += Doc(u, name, pages)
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
        binding.txtPdfCount.text = if (list.isEmpty()) "" else "共 ${list.size} 个 · ${list.sumOf { it.pages }} 页"
        list.forEachIndexed { i, d -> binding.listPdfFiles.addView(fileRow(i, d, list.size)) }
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
            text = activity.getString(R.string.pdf_pages_unit, d.pages)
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
            2 -> doRotate(list, tree, intArrayOf(90, 180, 270)[binding.spinRotate.selectedItemPosition.coerceIn(0, 2)])
            else -> doDecrypt(list, tree, binding.editPassword.text.toString())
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
                    if (failed == 0) "已输出 $files 个文件"
                    else getString(R.string.pdf_bad_password).let { "$it（成功 $files，失败 $failed）" }
                )
            } catch (e: Exception) {
                android.util.Log.w("PdfTool", "解密失败", e)
                finishJob("处理失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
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
        binding.spinOp.setSelection(state.getInt("pdf_op", 0).coerceIn(0, 3))
        onPdfsAdded(uris.map { Uri.parse(it) })
    }

    fun close() {
        synchronized(lastOutputs) { lastOutputs.clear() }
    }
}
