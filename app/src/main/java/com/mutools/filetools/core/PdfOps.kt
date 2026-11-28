package com.mutools.filetools.core

import android.content.Context
import android.net.Uri
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.multipdf.Splitter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.File
import java.io.OutputStream

/**
 * PDF 的四件日常操作：合并、按页数拆分、旋转、解除密码。
 *
 * pdfbox 早就在依赖里了（「页面提取」抽页用的就是它），这里只是把它的
 * PDFMergerUtility / Splitter / PDPage.rotation 摆到台面上。
 */
object PdfOps {

    fun pageCount(ctx: Context, uri: Uri): Int = try {
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            PDDocument.load(ins).use { it.numberOfPages }
        } ?: 0
    } catch (_: Exception) {
        0
    }

    /** 是否加密（只判有无权限密码，不判打开密码）。 */
    fun isEncrypted(ctx: Context, uri: Uri): Boolean = try {
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            PDDocument.load(ins).use { it.isEncrypted }
        } ?: false
    } catch (_: Exception) {
        false
    }

    /**
     * 合并。**先各自落到 cacheDir 临时文件再加进去**：
     * `addSource(InputStream)` 会把整份读进内存（RandomAccessReadBuffer），
     * 几份几十 MB 的 PDF 叠起来在手机上很容易 OOM。
     */
    fun merge(ctx: Context, uris: List<Uri>, out: OutputStream) {
        if (uris.isEmpty()) throw PageSourceException("没有要合并的 PDF")
        val merger = PDFMergerUtility()
        val temps = ArrayList<File>()
        try {
            for (u in uris) {
                val tmp = File.createTempFile("pdfmerge-", ".pdf", ctx.cacheDir)
                val input = ctx.contentResolver.openInputStream(u)
                    ?: throw PageSourceException("无法读取其中一个 PDF")
                input.use { src -> tmp.outputStream().use { src.copyTo(it, 64 * 1024) } }
                temps += tmp
                merger.addSource(tmp)
            }
            merger.destinationStream = out
            merger.mergeDocuments(null)
        } finally {
            temps.forEach { runCatching { it.delete() } }
        }
    }

    /**
     * 按每 [pagesPer] 页一份拆分。回调里拿到的 [PDDocument] 用完请由调用方 close，
     * 这里统一在最后回收，避免 N 份同时驻留内存。
     */
    fun split(
        ctx: Context,
        uri: Uri,
        pagesPer: Int,
        onPart: (index: Int, fromPage: Int, toPage: Int, doc: PDDocument) -> Unit,
    ): Int {
        val step = pagesPer.coerceAtLeast(1)
        var count = 0
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            PDDocument.load(ins).use { doc ->
                val parts = Splitter().apply { setSplitAtPage(step) }.split(doc)
                try {
                    parts.forEachIndexed { i, part ->
                        val from = i * step + 1
                        val to = from + part.numberOfPages - 1
                        onPart(i, from, to, part)
                        count++
                    }
                } finally {
                    parts.forEach { runCatching { it.close() } }
                }
            }
        } ?: throw PageSourceException("无法读取 PDF")
        return count
    }

    /** 所有页顺时针再转 [degrees] 度（90 / 180 / 270）。 */
    fun rotate(ctx: Context, uri: Uri, degrees: Int, out: OutputStream) {
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            PDDocument.load(ins).use { doc ->
                val delta = ((degrees % 360) + 360) % 360
                for (page in doc.pages) {
                    page.rotation = ((page.rotation + delta) % 360 + 360) % 360
                }
                doc.save(out)
            }
        } ?: throw PageSourceException("无法读取 PDF")
    }

    /**
     * 解除密码保护：用 [password] 打开，去掉全部安全设置后另存。
     * 没密码的文件走这条路等于「重新保存一份」，无副作用。
     */
    fun decrypt(ctx: Context, uri: Uri, password: String, out: OutputStream) {
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            PDDocument.load(ins, password).use { doc ->
                if (doc.isEncrypted) doc.isAllSecurityToBeRemoved = true
                doc.save(out)
            }
        } ?: throw PageSourceException("无法读取 PDF")
    }
}
