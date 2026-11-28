package com.mutools.filetools.ui

import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.mutools.filetools.Host
import com.mutools.filetools.R
import com.mutools.filetools.core.ImageBatch
import com.mutools.filetools.core.Outputs
import com.mutools.filetools.core.Sharing
import com.mutools.filetools.databinding.ImageBatchPageBinding
import com.mutools.filetools.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「图片批量处理」：一批照片统一转格式、压体积、改尺寸。
 *
 * 和「页面提取」的区别是：那边是文档拆页，这边是相册批处理 ——
 * 手机上的刚需其实是「原图 4MB 太重，压到 500KB 再发」。
 */
class ImageBatchPage(
    private val activity: AppCompatActivity,
    private val host: Host,
    container: ViewGroup,
) {
    val binding = ImageBatchPageBinding.inflate(activity.layoutInflater)
    private val items = ArrayList<ImageBatch.Item>()
    private var running = false
    private val lastOutputs = ArrayList<Pair<Uri, String>>()

    private val sideValues = intArrayOf(0, 2560, 1920, 1280, 800, 480)

    init {
        container.addView(binding.root)
        setup()
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()

    private fun setup() {
        binding.btnAddImages.setOnClickListener { host.pickImages() }
        binding.btnPickDirIb.setOnClickListener { host.pickTree() }
        binding.btnIbClear.setOnClickListener {
            if (items.isEmpty()) return@setOnClickListener
            items.clear()
            rebuild()
        }
        binding.btnIbRun.setOnClickListener { run() }
        binding.btnShareIb.setOnClickListener {
            val out = synchronized(lastOutputs) { lastOutputs.toList() }
            if (out.isEmpty()) return@setOnClickListener
            val mime = Outputs.mimeOf(out[0].second)
            if (!Sharing.share(activity, out, mime)) toast(getString(R.string.share_failed))
        }

        binding.spinIbFormat.adapter = ArrayAdapter(
            activity, android.R.layout.simple_spinner_item,
            activity.resources.getStringArray(R.array.ib_formats)
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

        binding.spinIbSide.adapter = ArrayAdapter(
            activity, android.R.layout.simple_spinner_item,
            activity.resources.getStringArray(R.array.ib_sides)
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        binding.spinIbSide.setSelection(1)

        binding.sliderIbQuality.addOnChangeListener { _, value, _ ->
            binding.txtIbQuality.text = value.toInt().toString()
        }

        onTreeChanged()
        rebuild()
    }

    fun onTreeChanged() {
        val t = Prefs.outTree(activity)
        val name = t?.let {
            try {
                DocumentFile.fromTreeUri(activity, Uri.parse(it))?.name
            } catch (_: Exception) {
                null
            }
        }
        binding.txtIbOutDir.text = name ?: getString(R.string.not_chosen)
    }

    private fun getString(res: Int) = activity.getString(res)

    private fun fmt(res: Int, vararg args: Any) = activity.getString(res, *args)

    // ------------------------------------------------------------ 列表

    fun onImagesAdded(uris: List<Uri>) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val added = ArrayList<ImageBatch.Item>()
            for (u in uris) {
                try {
                    activity.contentResolver.takePersistableUriPermission(
                        u, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {
                }
                if (synchronized(items) { items.any { it.uri == u } }) continue
                val name = nameOf(u)
                val b = ImageBatch.bounds(activity, u)
                if (b == null) {
                    withContext(Dispatchers.Main) { toast("$name：读不出图片（格式不支持或文件损坏）") }
                    continue
                }
                added += ImageBatch.Item(u, name, b[0], b[1], ImageBatch.sizeOf(activity, u))
            }
            withContext(Dispatchers.Main) {
                synchronized(items) { items += added }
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
        return n ?: uri.lastPathSegment?.substringAfterLast('/') ?: "图片"
    }

    private fun rebuild() {
        val list = synchronized(items) { items.toList() }
        binding.listIbFiles.removeAllViews()
        binding.txtIbHint.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        binding.txtIbCount.text = if (list.isEmpty()) "" else {
            fmt(R.string.ib_summary, list.size, ImageBatch.humanSize(list.sumOf { it.bytes }))
        }
        list.forEachIndexed { i, it -> binding.listIbFiles.addView(fileRow(i, it)) }
    }

    private fun fileRow(index: Int, item: ImageBatch.Item): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(7))
        }
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(activity).apply {
            text = "${index + 1}. ${item.name}"
            setTextColor(ContextCompat.getColor(activity, R.color.text))
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        })
        col.addView(TextView(activity).apply {
            text = fmt(R.string.ib_dim, item.width, item.height, ImageBatch.humanSize(item.bytes))
            setTextColor(ContextCompat.getColor(activity, R.color.muted))
            textSize = 11f
        })
        row.addView(col)
        row.addView(TextView(activity).apply {
            text = "✕"
            textSize = 15f
            setTextColor(ContextCompat.getColor(activity, R.color.accent))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            isClickable = true
            setOnClickListener {
                synchronized(items) { if (index in items.indices) items.removeAt(index) }
                rebuild()
            }
        })
        return row
    }

    // ------------------------------------------------------------ 处理

    private fun run() {
        if (running) return
        val list = synchronized(items) { items.toList() }
        if (list.isEmpty()) {
            toast(getString(R.string.ib_need_files))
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

        val format = when (binding.spinIbFormat.selectedItemPosition) {
            1 -> ImageBatch.Format.JPG
            2 -> ImageBatch.Format.PNG
            3 -> ImageBatch.Format.WEBP
            else -> ImageBatch.Format.KEEP
        }
        val side = sideValues[binding.spinIbSide.selectedItemPosition.coerceIn(0, sideValues.size - 1)]
        val quality = binding.sliderIbQuality.value.toInt()
        val opt = ImageBatch.Opt(format, side, quality)

        running = true
        synchronized(lastOutputs) { lastOutputs.clear() }
        binding.btnIbRun.isEnabled = false
        binding.btnShareIb.visibility = View.GONE
        binding.progressIb.visibility = View.VISIBLE
        binding.progressIb.max = list.size
        binding.progressIb.setProgressCompat(0, false)

        activity.lifecycleScope.launch(Dispatchers.IO) {
            var ok = 0
            var failed = 0
            var inBytes = 0L
            var outBytes = 0L
            try {
                list.forEachIndexed { i, item ->
                    activity.runOnUiThread {
                        binding.progressIb.setProgressCompat(i, true)
                        binding.txtIbStatus.text = "${i + 1}/${list.size} · ${item.name}"
                    }
                    val f = ImageBatch.formatOf(item, opt)
                    val ext = ImageBatch.extOf(f)
                    val stem = Outputs.stem(Outputs.clean(item.name)).ifEmpty { "图片" }
                    val fname = "${stem}.$ext"
                    try {
                        val target = Outputs.uniqueIn(tree, fname)
                            ?: throw IllegalStateException("无法创建输出文件")
                        val out = activity.contentResolver.openOutputStream(target.uri, "wt")
                            ?: throw IllegalStateException("无法写入输出文件")
                        val good = out.use { ImageBatch.encode(activity, item, opt, it) }
                        if (!good) {
                            runCatching { target.delete() }
                            throw IllegalStateException("编码失败")
                        }
                        ok++
                        inBytes += item.bytes
                        outBytes += target.length()
                        synchronized(lastOutputs) { lastOutputs += target.uri to (target.name ?: fname) }
                    } catch (e: Throwable) {
                        failed++
                        android.util.Log.w("ImageBatch", "处理失败：${item.name}", e)
                    }
                }

                val saved = inBytes - outBytes
                val msg = if (ok == 0) {
                    getString(R.string.ib_empty_hint)
                } else {
                    val tail = if (saved > 0) fmt(R.string.ib_saved, ImageBatch.humanSize(saved))
                    else ImageBatch.humanSize(outBytes)
                    fmt(R.string.ib_result, ok, failed, tail)
                }
                withContext(Dispatchers.Main) {
                    running = false
                    binding.btnIbRun.isEnabled = true
                    binding.progressIb.visibility = View.GONE
                    binding.txtIbStatus.text = msg
                    binding.btnShareIb.visibility = if (ok > 0) View.VISIBLE else View.GONE
                    Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                }
            } catch (e: Throwable) {
                android.util.Log.w("ImageBatch", "批量处理失败", e)
                withContext(Dispatchers.Main) {
                    running = false
                    binding.btnIbRun.isEnabled = true
                    binding.progressIb.visibility = View.GONE
                    toast("处理失败：${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    // ------------------------------------------------------------ 状态

    fun save(state: Bundle) {
        val list = synchronized(items) { items.map { it.uri.toString() } }
        if (list.isEmpty()) return
        state.putStringArrayList("ib_uris", ArrayList(list))
    }

    fun restore(state: Bundle) {
        val uris = state.getStringArrayList("ib_uris") ?: return
        onImagesAdded(uris.map { Uri.parse(it) })
    }

    fun close() {
        synchronized(lastOutputs) { lastOutputs.clear() }
    }
}
