package com.mutools.filetools.ui

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import com.mutools.filetools.core.DocxToc
import com.mutools.filetools.core.Outputs
import com.mutools.filetools.core.Sharing
import com.mutools.filetools.databinding.WordTocPageBinding
import com.mutools.filetools.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「Word 加目录」：桌面版工具三的安卓移植。
 *
 * 和桌面版的差别只有一处 —— 桌面版最后借 Word 算页码，安卓没有 Word，
 * 所以只把 TOC 域写进去，页码交给用户在 WPS/Word 里「更新域」。
 * 除此之外的规则（编号规律、字形特征、封面跳过、只写大纲级别）都是同一套。
 */
class WordTocPage(
    private val activity: AppCompatActivity,
    private val host: Host,
    container: ViewGroup,
) {
    val binding = WordTocPageBinding.inflate(activity.layoutInflater)

    private var doc: DocxToc? = null
    private var docUri: Uri? = null
    private var docName: String? = null
    private var running = false

    /** 用户显式改过的级别（含「改成正文」= 0），生成时覆盖自动预判。 */
    private val userMarks = HashMap<Int, Int>()

    private var lastUri: Uri? = null
    private var lastName: String? = null
    private var wtDepthIndex = 2

    private val resultSheet by lazy {
        ResultSheet(activity, binding.resultSheet) { items -> shareItems(items) }
    }

    init {
        container.addView(binding.root)
        setup()
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()

    private fun setup() {
        binding.btnPickDocx.setOnClickListener { host.pickDocx() }
        binding.btnPickDirWt.setOnClickListener { host.pickTree() }
        binding.btnWtRun.setOnClickListener { generate() }
        binding.chkWtAll.setOnCheckedChangeListener { _, _ -> renderList() }

        buildDepthChips()
        onTreeChanged()
        updateStatus()
    }

    private fun buildDepthChips() {
        val labels = activity.resources.getStringArray(R.array.wt_depths)
        binding.listWtDepth.removeAllViews()
        labels.forEachIndexed { i, label ->
            binding.listWtDepth.addView(TextView(activity).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColorStateList(activity, R.color.seg_text))
                background = ContextCompat.getDrawable(activity, R.drawable.bg_seg_button)
                isSelected = i == wtDepthIndex
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                    if (i > 0) marginStart = dp(6)
                }
                setOnClickListener {
                    wtDepthIndex = i
                    for (k in 0 until binding.listWtDepth.childCount) {
                        binding.listWtDepth.getChildAt(k).isSelected = k == i
                    }
                }
            })
        }
    }

    private fun outDirName(): String? {
        val t = Prefs.outTree(activity) ?: return null
        return try {
            DocumentFile.fromTreeUri(activity, Uri.parse(t))?.name
        } catch (_: Exception) {
            null
        }
    }

    fun onTreeChanged() {
        binding.txtWtOutDir.text = outDirName() ?: getString(R.string.not_chosen)
    }

    fun clearDocs() {
        clearDoc()
        resultSheet.dismiss()
    }

    private fun shareItems(items: List<Pair<Uri, String>>) {
        val first = items.firstOrNull() ?: return
        if (!Sharing.share(activity, listOf(first), Outputs.mimeOf(first.second))) {
            toast(getString(R.string.share_failed))
        }
    }

    private fun getString(res: Int) = activity.getString(res)

    private fun fmt(res: Int, vararg args: Any) = activity.getString(res, *args)

    // ------------------------------------------------------------ 打开 / 关闭

    fun onDocPicked(uri: Uri) {
        val name = nameOf(uri)
        if (!name.endsWith(".docx", ignoreCase = true)) {
            toast(getString(R.string.wt_not_docx))
            return
        }
        try {
            activity.contentResolver.takePersistableUriPermission(
                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val opened = DocxToc.open(activity, uri)
                withContext(Dispatchers.Main) {
                    closeDoc()
                    doc = opened
                    docUri = uri
                    docName = name
                    userMarks.clear()
                    binding.txtWtName.text = name
                    binding.txtWtName.setTextColor(ContextCompat.getColor(activity, R.color.text))
                    resultSheet.dismiss()
                    renderList()
                    updateStatus()
                }
            } catch (e: Throwable) {
                android.util.Log.w("WordToc", "打开失败：$name", e)
                withContext(Dispatchers.Main) {
                    toast("打不开：$name（${e.message ?: e.javaClass.simpleName}）")
                }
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
        return n ?: uri.lastPathSegment?.substringAfterLast('/') ?: "文档.docx"
    }

    private fun clearDoc() {
        if (doc == null) return
        closeDoc()
        binding.txtWtName.text = getString(R.string.wt_no_file)
        binding.txtWtName.setTextColor(ContextCompat.getColor(activity, R.color.muted))
        binding.listWtHeadings.removeAllViews()
        binding.txtWtHint.text = getString(R.string.wt_hint)
        binding.txtWtHint.visibility = View.VISIBLE
        updateStatus()
    }

    private fun closeDoc() {
        runCatching { doc?.close() }
        doc = null
        docUri = null
        docName = null
    }

    // ------------------------------------------------------------ 标题列表

    private fun updateStatus() {
        val d = doc
        if (d == null) {
            binding.txtWtStatus.text = ""
            binding.txtWtHint.visibility = View.VISIBLE
            return
        }
        binding.txtWtHint.visibility = View.GONE
        val n = d.paras.count { it.level > 0 }
        binding.txtWtStatus.text = if (d.hasToc) {
            fmt(R.string.wt_summary_toc, d.paras.size, n)
        } else {
            fmt(R.string.wt_summary, d.paras.size, n)
        }
    }

    private fun renderList() {
        val d = doc ?: return
        binding.listWtHeadings.removeAllViews()
        val showAll = binding.chkWtAll.isChecked
        val rows = d.paras.filter { p ->
            if (showAll) p.text.isNotEmpty() else p.text.isNotEmpty() && (p.level > 0 || p.candidate)
        }
        if (rows.isEmpty()) {
            binding.txtWtHint.visibility = View.VISIBLE
            binding.txtWtHint.text = getString(R.string.wt_no_heading)
            return
        }
        binding.txtWtHint.visibility = View.GONE
        for (p in rows) binding.listWtHeadings.addView(headingRow(p))
        updateStatus()
    }

    private fun headingRow(p: DocxToc.Para): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setBackgroundColor(Color.TRANSPARENT)
        }
        // 按级别缩进，一眼看出层级
        val indent = ((p.level.coerceAtLeast(1) - 1) * 14 * activity.resources.displayMetrics.density).toInt()
        row.setPadding(indent, dp(9), 0, dp(9))

        val text = TextView(activity).apply {
            this.text = p.text
            setTextColor(ContextCompat.getColor(activity, if (p.level > 0) R.color.text else R.color.muted))
            textSize = 13f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val badge = TextView(activity).apply {
            this.text = if (p.level > 0) fmt(R.string.wt_level_n, p.level) else getString(R.string.wt_level_body)
            setTextColor(ContextCompat.getColor(activity, if (p.level > 0) R.color.accent else R.color.disabled_text))
            textSize = 11f
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = ContextCompat.getDrawable(activity, R.drawable.edit_bg)
        }
        row.addView(text)
        row.addView(badge)
        row.setOnClickListener { askLevel(p) }
        return row
    }

    private fun askLevel(p: DocxToc.Para) {
        val choices = activity.resources.getStringArray(R.array.wt_level_choices)
        AlertDialog.Builder(activity)
            .setTitle(getString(R.string.wt_set_as))
            .setItems(choices) { _, which ->
                p.level = which          // 0 = 正文
                userMarks[p.index] = which
                renderList()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------ 生成

    private fun generate() {
        if (running) return
        val d = doc ?: run {
            toast(getString(R.string.wt_need_file))
            return
        }
        val marks = HashMap<Int, Int>()
        d.paras.forEach { if (it.level > 0) marks[it.index] = it.level }
        // 显式改成正文的，要真的把大纲级别删掉（0 会覆盖掉自动预判）
        userMarks.forEach { (k, v) -> if (v <= 0) marks[k] = 0 }
        if (marks.isEmpty()) {
            toast(getString(R.string.wt_no_heading))
            return
        }
        val tree = Prefs.outTree(activity)?.let {
            try {
                DocumentFile.fromTreeUri(activity, Uri.parse(it))
            } catch (_: Exception) {
                null
            }
        }
        if (tree == null) {
            toast(getString(R.string.wt_need_dir))
            host.pickTree()
            return
        }

        val depth = wtDepthIndex + 1
        val withTitle = binding.chkWtTitle.isChecked
        val pageBreak = binding.chkWtBreak.isChecked
        val stem = Outputs.stem(Outputs.clean(docName ?: "文档"))
        val fname = "${stem}_带目录.docx"

        running = true
        resultSheet.dismiss()
        binding.btnWtRun.isEnabled = false
        binding.progressWt.visibility = View.VISIBLE

        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val target = Outputs.uniqueIn(tree, fname)
                    ?: throw IllegalStateException("无法在输出目录创建文件")
                val out = activity.contentResolver.openOutputStream(target.uri, "wt")
                    ?: throw IllegalStateException("无法写入输出文件")
                out.use { d.write(marks, depth, withTitle, pageBreak, it) }
                val realName = target.name ?: fname
                lastUri = target.uri
                lastName = realName
                withContext(Dispatchers.Main) {
                    running = false
                    binding.btnWtRun.isEnabled = true
                    binding.progressWt.visibility = View.GONE
                    resultSheet.show(
                        fmt(R.string.wt_done, realName) + "\n" + getString(R.string.wt_open_after),
                        listOf(target.uri to realName),
                        outDirName(),
                    )
                }
            } catch (e: Throwable) {
                android.util.Log.w("WordToc", "生成失败", e)
                withContext(Dispatchers.Main) {
                    running = false
                    binding.btnWtRun.isEnabled = true
                    binding.progressWt.visibility = View.GONE
                    toast(fmt(R.string.wt_failed, e.message ?: e.javaClass.simpleName))
                }
            }
        }
    }

    // ------------------------------------------------------------ 状态

    fun dismissResult(): Boolean = resultSheet.dismiss()

    fun save(state: Bundle) {
        docUri?.let { state.putString("wt_uri", it.toString()) }
        state.putInt("wt_depth", wtDepthIndex)
    }

    fun restore(state: Bundle) {
        wtDepthIndex = state.getInt("wt_depth", 2).coerceIn(0, 3)
        buildDepthChips()
        val s = state.getString("wt_uri") ?: return
        onDocPicked(Uri.parse(s))
    }

    fun close() {
        resultSheet.dismiss()
        closeDoc()
    }
}
