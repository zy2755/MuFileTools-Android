package com.mutools.filetools.ui

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.mutools.filetools.Host
import com.mutools.filetools.R
import com.mutools.filetools.core.IcoCore
import com.mutools.filetools.core.IcoEncoder
import com.mutools.filetools.core.ImageOps
import com.mutools.filetools.core.Outputs
import com.mutools.filetools.core.Sharing
import com.mutools.filetools.databinding.IcoPageBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「图片转 ICO」工具页：圆角滑杆实时预览（棋盘格衬托透明区）、
 * 居中裁剪、导出 256~16 七档 .ico。对应桌面版 ui/ico_page.py。
 */
class IcoPage(
    private val activity: androidx.appcompat.app.AppCompatActivity,
    private val host: Host,
    container: ViewGroup,
) {
    val binding = IcoPageBinding.inflate(activity.layoutInflater)
    private var src: Bitmap? = null      // 已纠偏、≤1024
    private var square: Bitmap? = null   // 方形化后
    private var pct = 0
    private var sourceName: String? = null
    private var sourceUri: Uri? = null   // 主题切换重建后重新解码用
    private val resultSheet by lazy {
        ResultSheet(activity, binding.resultSheet) { items ->
            if (!Sharing.share(activity, items, Outputs.mimeOf(items.first().second))) {
                toast(activity.getString(R.string.share_failed))
            }
        }
    }

    private val exec = Executors.newSingleThreadExecutor()
    private val pending = AtomicBoolean(false)
    @Volatile private var dirty = false             // 拖动期间又有新值待算
    private val shownImages = ArrayList<Bitmap>()    // 已交给 UI 的位图（只在 UI 线程访问）

    init {
        container.addView(binding.root)
        binding.btnPickImage.setOnClickListener { host.pickImage() }
        binding.btnPickFile.setOnClickListener { host.pickImageFile() }
        // 还没选图时没有可预览的内容，先禁用圆角与裁剪，避免滑杆能拖动但画面/百分比无反馈
        binding.sliderRound.isEnabled = false
        binding.chkCrop.isEnabled = false
        binding.sliderRound.addOnChangeListener { _, value, _ ->
            pct = value.toInt()
            binding.txtPct.text = "$pct%"
            refresh()
        }
        binding.chkCrop.setOnCheckedChangeListener { _, crop ->
            val s = src ?: return@setOnCheckedChangeListener
            square = IcoCore.toSquare(s, crop)
            refresh()
        }
        binding.btnExportIco.setOnClickListener { export() }
    }

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()

    fun onImagePicked(uri: Uri) {
        try {
            activity.contentResolver.takePersistableUriPermission(
                uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        sourceUri = uri
        activity.lifecycleScope.launch(Dispatchers.IO) {
            var err: String? = null
            val b = try {
                ImageOps.decodeUpright(activity, uri, IcoCore.SOURCE_MAX)
            } catch (e: Exception) {
                android.util.Log.e("MuFileTools", "读取图片失败", e)
                err = "${e.javaClass.simpleName}: ${e.message ?: ""}"
                null
            }
            withContext(Dispatchers.Main) {
                if (b == null) {
                    toast("读取失败：${err ?: "格式不支持或图片为空"}，可换一张或用「从文件选择」重试")
                } else {
                    src?.recycle()
                    src = b
                    sourceName = nameOf(uri)
                    binding.txtImageName.text = sourceName
                    binding.txtImageName.setTextColor(
                        androidx.core.content.ContextCompat.getColor(activity, R.color.text)
                    )
                    binding.sliderRound.isEnabled = true
                    binding.chkCrop.isEnabled = true
                    square = IcoCore.toSquare(b, binding.chkCrop.isChecked)
                    refresh()
                }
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
        return n ?: uri.lastPathSegment?.substringAfterLast('/') ?: "图片"
    }

    /** 滑杆拖动时合并刷新：拖动期间只算最新值，松手后补最后一帧。 */
    private fun refresh() {
        val s = square ?: return
        dirty = true
        if (!pending.compareAndSet(false, true)) return
        exec.execute {
            try {
                while (dirty) {
                    dirty = false
                    renderFrame(s, pct)
                }
            } catch (t: Throwable) {
                // 预览失败不该把整个应用带走（v1.1.0 就是这么闪退的）
                android.util.Log.e("MuFileTools", "圆角预览失败", t)
            } finally {
                pending.set(false)
            }
        }
    }

    private fun renderFrame(s: Bitmap, cur: Int) {
        val r = cur.toFloat()
        val rounded = IcoCore.applyRound(s, r)
        // 大图也垫棋盘格（与桌面版一致）：白底图片的圆角切在浅色卡片上根本看不出来，
        // 棋盘格只会从被切掉的四角透出来，圆角大小一眼可辨
        val big = IcoCore.onCheckerboard(rounded, cell = maxOf(8, rounded.width / 64))
        if (rounded !== s) rounded.recycle()
        val previews = intArrayOf(256, 64, 32, 16).map { previewOf(s, it, r) }
        activity.runOnUiThread {
            val stale = shownImages.toList()
            shownImages.clear()
            binding.imgMain.setImageBitmap(big)
            binding.pv256.setImageBitmap(previews[0])
            binding.pv64.setImageBitmap(previews[1])
            binding.pv32.setImageBitmap(previews[2])
            binding.pv16.setImageBitmap(previews[3])
            binding.txtPct.text = "$cur%"
            shownImages.add(big)
            shownImages.addAll(previews)
            // 换下来的位图立即回收：Bitmap 走 native 堆，等 GC 会越拖越涨直至 OOM。
            // 源图 square 由页面持有，绝不能在这里回收。
            stale.forEach { if (it !== s && !it.isRecycled) it.recycle() }
        }
    }

    /** 生成某一档的棋盘格预览，并回收中间的缩放/圆角临时位图。 */
    private fun previewOf(s: Bitmap, side: Int, r: Float): Bitmap {
        val fit = IcoCore.fitSquare(s, side)
        val rounded = IcoCore.applyRound(fit, r)
        // 每档都保持约 16 格，缩略图按钮上大小一致；格子太少会只剩两三块灰斑
        val out = IcoCore.onCheckerboard(rounded, cell = maxOf(2, side / 16))
        if (rounded === fit) {
            // 圆角为 0 时 applyRound 原样返回，两者是同一个对象，只回收一次
            if (fit !== s) fit.recycle()
        } else {
            if (fit !== s) fit.recycle()
            if (rounded !== s) rounded.recycle()
        }
        return out
    }

    private fun export() {
        val s = square ?: run {
            toast("请先选择图片")
            return
        }
        binding.btnExportIco.isEnabled = false
        resultSheet.dismiss()
        exec.execute {
            try {
                val frames = IcoCore.buildFrames(s, pct.toFloat())
                val bytes = IcoEncoder.encode(frames)
                activity.runOnUiThread {
                    binding.btnExportIco.isEnabled = true
                    val stem = Outputs.clean(Outputs.stem(sourceName ?: "图标")).ifEmpty { "图标" }
                    host.launchCreate(Outputs.mimeOf("$stem.ico"), "$stem.ico") { uri ->
                        if (uri == null) return@launchCreate
                        activity.lifecycleScope.launch(Dispatchers.IO) {
                            Outputs.writeBytes(activity, uri, bytes)
                            val realName = nameOf(uri).takeIf { it.isNotBlank() } ?: "$stem.ico"
                            withContext(Dispatchers.Main) {
                                resultSheet.show(
                                    activity.getString(R.string.ico_done),
                                    listOf(uri to realName),
                                    null,
                                )
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.e("MuFileTools", "导出 ICO 失败", t)
                activity.runOnUiThread {
                    binding.btnExportIco.isEnabled = true
                    toast("导出失败：${t.javaClass.simpleName}")
                }
            }
        }
    }

    fun save(state: Bundle) {
        sourceUri?.let { state.putString("ico_uri", it.toString()) }
        state.putInt("ico_pct", pct)
    }

    fun restore(state: Bundle) {
        pct = state.getInt("ico_pct", 0)
        val uri = state.getString("ico_uri")
        if (uri != null) {
            onImagePicked(Uri.parse(uri))
        } else {
            binding.sliderRound.value = pct.coerceIn(0, 50).toFloat()
            binding.txtPct.text = "$pct%"
        }
    }

    fun dismissResult(): Boolean = resultSheet.dismiss()

    fun close() {
        resultSheet.dismiss()
        exec.shutdownNow()
    }
}
