package com.mutools.filetools.core

import android.content.Context
import android.net.Uri
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.multipdf.Splitter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import java.io.OutputStream

/**
 * PDF 的日常操作：合并、按页数拆分、旋转、加密、移除加密、添加页码。
 *
 * pdfbox 早就在依赖里了（「页面提取」抽页用的就是它），这里只是把它的
 * PDFMergerUtility / Splitter / PDPage.rotation / StandardProtectionPolicy / PDPageContentStream 摆到台面上。
 */
object PdfOps {

    /** 页码位置（按页面显示方向算，不受页面 /Rotate 影响）。顺序与 pdf_number_pos 数组一一对应。 */
    enum class NumberPos { BOTTOM_CENTER, BOTTOM_RIGHT, TOP_CENTER, TOP_RIGHT }

    /** 页码格式。顺序与 pdf_number_fmt 数组一一对应。 */
    enum class NumberStyle { CURRENT_TOTAL, CURRENT_ONLY, DASHED }

    /** 页码字号与页边距（pt）。界面预览按同一套数值换算。 */
    const val PAGE_NUMBER_FONT_SIZE = 12f
    const val PAGE_NUMBER_MARGIN = 24f

    /** 探测结果：页数 + 是否需要打开密码；整份读不出来时返回 null。 */
    data class PdfInfo(val pages: Int, val locked: Boolean)

    /**
     * 读页数。需要打开密码的文件不让 `PDDocument.load` 过，单独标成 [PdfInfo.locked]
     * （页数记 0）—— 否则加密 PDF 连加进列表都做不到，「移除加密」也就无从谈起。
     */
    fun inspect(ctx: Context, uri: Uri): PdfInfo? = try {
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            try {
                PDDocument.load(ins).use { PdfInfo(it.numberOfPages, false) }
            } catch (_: InvalidPasswordException) {
                PdfInfo(0, true)
            }
        }
    } catch (_: Exception) {
        null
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
     * 添加密码保护：用 [password] 作为打开密码和权限密码（同一个，省得记两个），
     * AES-256 加密后另存。已经加密的文件不二次加密 —— 先移除旧密码再来。
     */
    fun encrypt(ctx: Context, uri: Uri, password: String, out: OutputStream) {
        if (password.isEmpty()) throw PageSourceException("密码不能为空")
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            val doc = try {
                PDDocument.load(ins)
            } catch (_: InvalidPasswordException) {
                throw PageSourceException("这份 PDF 已经加密了，请先移除原来的密码")
            }
            doc.use {
                if (it.isEncrypted) throw PageSourceException("这份 PDF 已经加密了，请先移除原来的密码")
                val policy = StandardProtectionPolicy(password, password, AccessPermission())
                policy.encryptionKeyLength = 256
                it.protect(policy)
                it.save(out)
            }
        } ?: throw PageSourceException("无法读取 PDF")
    }

    /**
     * 给每一页加上页码后另存。页码用标准 14 字体里的 Helvetica 画成矢量文字，
     * 不嵌入字体文件，所以体积几乎不涨，放大也清晰、还能被选中复制。
     *
     * 位置按「用户看到的方向」算：页面带 /Rotate 时，先把显示坐标换算回页面坐标，
     * 再把文字反向转回正，保证页码在屏幕上永远是正的、贴着你选的那条边。
     */
    /** 第 [page] 页（从 1 起）在总页数 [total] 下的页码文字。界面预览与正式写入共用。 */
    fun pageNumberText(page: Int, total: Int, style: NumberStyle): String = when (style) {
        NumberStyle.CURRENT_TOTAL -> "$page / $total"
        NumberStyle.CURRENT_ONLY -> "$page"
        NumberStyle.DASHED -> "- $page -"
    }

    fun addPageNumbers(
        ctx: Context,
        uri: Uri,
        pos: NumberPos,
        style: NumberStyle,
        startPage: Int,
        out: OutputStream,
    ) {
        val first = startPage.coerceAtLeast(1)
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            val doc = try {
                PDDocument.load(ins)
            } catch (_: InvalidPasswordException) {
                throw PageSourceException("这份 PDF 已经加密了，请先移除原来的密码")
            }
            doc.use { d ->
                val total = d.numberOfPages
                if (total <= 0) throw PageSourceException("这份 PDF 没有页面")
                if (first > total) throw PageSourceException("起始页超出了总页数（共 $total 页）")
                val font = PDType1Font.HELVETICA
                for (i in first - 1 until total) {
                    val text = pageNumberText(i + 1, total, style)
                    drawPageNumber(d, d.getPage(i), font, pos, text)
                }
                d.save(out)
            }
        } ?: throw PageSourceException("无法读取 PDF")
    }

    private fun drawPageNumber(
        doc: PDDocument,
        page: PDPage,
        font: PDType1Font,
        pos: NumberPos,
        text: String,
    ) {
        val fontSize = PAGE_NUMBER_FONT_SIZE
        val margin = PAGE_NUMBER_MARGIN
        val box = page.cropBox ?: page.mediaBox
        val w = box.width
        val h = box.height
        val rot = ((page.rotation % 360) + 360) % 360
        val sideways = rot == 90 || rot == 270
        val visualW = if (sideways) h else w
        val visualH = if (sideways) w else h
        val textWidth = font.getStringWidth(text) / 1000f * fontSize
        // 基线位置：顶部要往下让出字高（Helvetica 上升部约 0.72em）
        val baselineTop = visualH - margin - fontSize * 0.72f
        val vx: Float
        val vy: Float
        when (pos) {
            NumberPos.BOTTOM_CENTER -> {
                vx = (visualW - textWidth) / 2f
                vy = margin
            }
            NumberPos.BOTTOM_RIGHT -> {
                vx = visualW - textWidth - margin
                vy = margin
            }
            NumberPos.TOP_CENTER -> {
                vx = (visualW - textWidth) / 2f
                vy = baselineTop
            }
            NumberPos.TOP_RIGHT -> {
                vx = visualW - textWidth - margin
                vy = baselineTop
            }
        }
        // 显示坐标 → 页面自身坐标（相对 CropBox 左下角，再补上 CropBox 偏移）
        val u: Float
        val v: Float
        when (rot) {
            90 -> {
                u = w - vy
                v = vx
            }
            180 -> {
                u = w - vx
                v = h - vy
            }
            270 -> {
                u = vy
                v = h - vx
            }
            else -> {
                u = vx
                v = vy
            }
        }
        val px = box.lowerLeftX + u
        val py = box.lowerLeftY + v
        val rad = Math.toRadians(rot.toDouble())
        val cos = kotlin.math.cos(rad).toFloat()
        val sin = kotlin.math.sin(rad).toFloat()
        PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.saveGraphicsState()
            cs.beginText()
            cs.setNonStrokingColor(0.2f, 0.2f, 0.2f)
            cs.setFont(font, fontSize)
            cs.setTextMatrix(Matrix(cos, sin, -sin, cos, px, py))
            cs.showText(text)
            cs.endText()
            cs.restoreGraphicsState()
        }
    }

    /**
     * 移除密码保护：用 [password] 打开，去掉全部安全设置后另存。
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
