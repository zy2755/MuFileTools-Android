package com.mutools.filetools.core

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * 把导出结果直接分享出去（微信 / QQ / 邮箱…）。
 *
 * 为什么先复制到 cacheDir 再分享：导出的文件在 SAF 目录里，
 * 那是「文件管理器」这个 provider 的授权，不是本应用的。分享时能不能读，
 * 取决于各家 DocumentsProvider 是否支持临时授权 —— 实测微信偶尔读不到。
 * 走自己的 FileProvider，授权就是本应用发的，稳。
 */
object Sharing {

    /** 缓存副本保留 6 小时，下次分享时顺手清掉更老的（否则 cache 会一直涨）。 */
    private const val KEEP_MS = 6 * 3600_000L

    fun share(activity: Activity, items: List<Pair<Uri, String>>, mime: String): Boolean {
        if (items.isEmpty()) return false
        val dir = File(activity.cacheDir, "share").apply { mkdirs() }
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { if (now - it.lastModified() > KEEP_MS) it.delete() }

        val files = ArrayList<File>()
        items.forEachIndexed { i, (src, name) ->
            try {
                // 每个文件独占一个子目录，文件名保持原样。
                // 早先是 "%03d_%s" 直接拼在文件名前面防撞名，结果微信、QQ 收到的文件
                // 叫「000_表.xlsx」—— 这个前缀会跟着文件一路传出去，看着像我们改了他的名字。
                val slot = File(dir, "%03d".format(i)).apply { mkdirs() }
                val f = File(slot, Outputs.clean(name))
                val input = activity.contentResolver.openInputStream(src) ?: return@forEachIndexed
                input.use { src2 -> f.outputStream().use { src2.copyTo(it, 64 * 1024) } }
                if (f.length() > 0) files += f
            } catch (_: Exception) {
                // 单个失败不影响其它文件
            }
        }
        if (files.isEmpty()) return false

        val uris = ArrayList<Uri>()
        for (f in files) {
            val uri = try {
                FileProvider.getUriForFile(activity, "${activity.packageName}.share", f)
            } catch (_: Exception) {
                return false
            }
            uris += uri
        }

        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uris[0])
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return try {
            activity.startActivity(Intent.createChooser(intent, "分享到"))
            true
        } catch (_: Exception) {
            false
        }
    }
}
