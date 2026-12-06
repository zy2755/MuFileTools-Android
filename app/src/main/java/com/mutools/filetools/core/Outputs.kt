package com.mutools.filetools.core

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.documentfile.provider.DocumentFile

/** SAF 输出辅助：文件名清洗、去重命名、写文件。 */
object Outputs {

    /** xlsx 的 MIME。这串写错一个字符，系统就会按 octet-stream 建文件，WPS 打开时一脸问号。 */
    const val MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

    private val BAD = Regex("[\\\\/:*?\"<>|\\r\\n\\t]+")

    /** 文件名里的非法字符替换为下划线（对应桌面版 exporter._clean）。 */
    fun clean(s: String): String = s.replace(BAD, "_").trim()

    fun stem(name: String): String = name.substringBeforeLast('.')

    fun mimeOf(name: String): String = when (name.substringAfterLast('.').lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "pdf" -> "application/pdf"
        "ico" -> "image/x-icon"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "xlsx" -> MIME_XLSX
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        else -> "application/octet-stream"
    }

    /**
     * 目录内重名时自动追加 (1)、(2)…（桌面版默认 rename 策略）。
     *
     * 比对时忽略空格：系统「另存为」遇到同名会自己生成「表 (1).xlsx」（带空格），
     * 我们的规则是「表(1).xlsx」。只按精确名比的话两者会并存成两个看着一样的文件。
     * 目录里有多少文件就 list 一次，够快；生成候选取第一个空位。
     */
    fun uniqueIn(dir: DocumentFile, name: String): DocumentFile? {
        val existing = HashSet<String>()
        dir.listFiles().forEach { existing += squash(it.name ?: "") }
        if (squash(name) !in existing) return dir.createFile(mimeOf(name), name)
        val stem = stem(name)
        val ext = name.substringAfterLast('.')
        for (i in 1..999) {
            val n = "$stem($i).$ext"
            if (squash(n) !in existing) return dir.createFile(mimeOf(name), n)
        }
        return null
    }

    private fun squash(s: String): String = s.replace(" ", "")

    fun writeBytes(ctx: Context, uri: Uri, bytes: ByteArray) {
        ctx.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
    }

    /** png=false 时按 JPEG quality 压缩；位图须为无透明（白底）内容。 */
    fun writeBitmap(ctx: Context, uri: Uri, bmp: Bitmap, png: Boolean, quality: Int = 92): Boolean {
        val out = ctx.contentResolver.openOutputStream(uri, "wt") ?: return false
        out.use {
            return bmp.compress(
                if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
                quality,
                it
            )
        }
    }
}
