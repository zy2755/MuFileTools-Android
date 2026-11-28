package com.mutools.filetools.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Build
import java.io.OutputStream
import kotlin.math.roundToInt

/**
 * 图片批量处理：格式转换 + 压体积 + 改尺寸。
 *
 * 「压体积」在手机上其实只有一条有效路径：**降采样 + 重编码**。
 * 所以这里先按目标最长边解码（BitmapFactory 的 inSampleSize 只做 2 的幂粗降，
 * 再补一次精确缩放），然后按格式重编码。PNG 是无损的，quality 对它无效。
 */
object ImageBatch {

    enum class Format { KEEP, JPG, PNG, WEBP }

    class Item(
        val uri: Uri,
        val name: String,
        val width: Int,
        val height: Int,
        val bytes: Long,
    )

    class Opt(val format: Format, val maxSide: Int, val quality: Int)

    /** 不限尺寸时的解码上限：手机原图 4000×3000 已经够用，再大容易 OOM。 */
    private const val DECODE_CAP = 4096

    /** 这些格式一定没有透明通道，输出 JPG 时不用铺白底（省一次全图拷贝）。 */
    private val OPAQUE_EXTS = setOf("jpg", "jpeg", "heic", "heif")

    fun bounds(ctx: Context, uri: Uri): IntArray? = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth > 0 && o.outHeight > 0) intArrayOf(o.outWidth, o.outHeight) else null
    } catch (_: Exception) {
        null
    }

    fun sizeOf(ctx: Context, uri: Uri): Long = try {
        ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
    } catch (_: Exception) {
        0L
    }

    /** 实际要用的输出格式：KEEP 时按原扩展名，遇到 GIF/BMP/HEIC 这类只能解码的，统一转 JPG。 */
    fun formatOf(item: Item, opt: Opt): Format {
        if (opt.format != Format.KEEP) return opt.format
        return when (item.name.substringAfterLast('.').lowercase()) {
            "png" -> Format.PNG
            "webp" -> Format.WEBP
            "jpg", "jpeg" -> Format.JPG
            else -> Format.JPG
        }
    }

    fun extOf(f: Format): String = when (f) {
        Format.PNG -> "png"
        Format.WEBP -> "webp"
        else -> "jpg"
    }

    /** 处理一张图并写进 [out]。返回 true 表示成功。 */
    fun encode(ctx: Context, item: Item, opt: Opt, out: OutputStream): Boolean {
        val target = if (opt.maxSide > 0) opt.maxSide else DECODE_CAP
        var bmp = ImageOps.decodeUpright(ctx, item.uri, target) ?: return false
        var flat: Bitmap? = null
        try {
            val longest = maxOf(bmp.width, bmp.height)
            if (opt.maxSide > 0 && longest > opt.maxSide) {
                val s = opt.maxSide.toFloat() / longest
                val w = maxOf(1, (bmp.width * s).roundToInt())
                val h = maxOf(1, (bmp.height * s).roundToInt())
                val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
                if (scaled !== bmp) {
                    bmp.recycle()
                    bmp = scaled
                }
            }

            return when (formatOf(item, opt)) {
                Format.PNG -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                Format.WEBP -> bmp.compress(webpFormat(), opt.quality.coerceIn(1, 100), out)
                else -> {
                    // JPEG 没有透明通道：带 alpha 的图不铺白底会变成黑底
                    val ext = item.name.substringAfterLast('.').lowercase()
                    val opaque = ext in OPAQUE_EXTS && !bmp.hasAlpha()
                    val src = if (opaque) bmp else {
                        flatten(bmp).also { flat = it }
                    }
                    src.compress(Bitmap.CompressFormat.JPEG, opt.quality.coerceIn(1, 100), out)
                }
            }
        } finally {
            flat?.recycle()
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun webpFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
        else Bitmap.CompressFormat.WEBP

    private fun flatten(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        c.drawBitmap(src, 0f, 0f, null)
        return out
    }

    fun humanSize(bytes: Long): String = when {
        bytes <= 0 -> "—"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    }
}
