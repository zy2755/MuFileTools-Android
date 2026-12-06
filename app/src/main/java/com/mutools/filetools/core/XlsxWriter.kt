package com.mutools.filetools.core

import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.min

/**
 * 最小 OOXML 写入器：把「一行行字符串」流式写成一个能被 Excel / WPS 直接打开的 .xlsx。
 *
 * 为什么不用 Apache POI：我们只需要"一张只有值的表"，POI 全套 10 MB+，
 * 还有 dex 方法数问题；手写最小 OOXML 三百行就够，APK 体积零增长。
 *
 * 几个会**静默出错**的硬性要求，改代码前先读一遍：
 *
 *  1. 元素的**顺序是强制的**：`sheetViews` → `sheetFormatPr` → `cols` → `sheetData` → `autoFilter`。
 *     顺序错了 Excel 会弹「需要修复」，而 WPS 常常不吭声 —— 所以两家都要验。
 *  2. `styles.xml` 的 `fills` 前两项**必须**是 `none` 和 `gray125`，少一个 Excel 必报修复。
 *  3. 文本一律 `t="inlineStr"`，不用 sharedStrings：后者要先把全文驻留内存去重，
 *     10 万行的表直接 OOM。
 *  4. 每个 `<t>` 都要 `xml:space="preserve"`，否则 Excel 会吃掉首尾空格。
 *
 * 全程只依赖 `java.io` / `java.time` / `java.util.zip`，不碰 `Context`、`Uri`，
 * 所以能在 `app/src/test` 里纯 JVM 单测（解压后直接断言 XML）。
 */
internal object XlsxWriter {

    /** 单个单元格的字符上限，超了 Excel 直接判定文件损坏。 */
    const val MAX_CELL_TEXT = 32_767

    /** 用前多少行估列宽。再读一遍全表不值当，200 行足够看出比例。 */
    private const val SAMPLE_ROWS = 200

    private const val XML_DECL = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
    private const val NS_MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val NS_PKG_REL = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val NS_CT = "http://schemas.openxmlformats.org/package/2006/content-types"
    private const val NS_DOC_REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    // 样式索引，必须与 stylesXml() 里 <cellXfs> 的顺序一一对应
    private const val ST_BOLD = 1
    private const val ST_DATE = 2
    private const val ST_DATETIME = 3
    private const val ST_BOLD_DATE = 4
    private const val ST_BOLD_DATETIME = 5

    data class Options(
        /** 首行当表头：加粗 + 浅蓝底 + 自动筛选 + 冻结首行。 */
        val header: Boolean = true,
        /** 智能识别数字与日期；关了就是全部按文本写。 */
        val infer: Boolean = true,
        /** 工作表名，默认由调用方按文件名给。 */
        val sheetName: String? = null,
    )

    /** 转换统计，界面拿它来提示"截了多少、丢了多少"。 */
    data class Stats(
        val rows: Int,
        val cols: Int,
        val header: Boolean,
        /** 含 Excel 不允许的控制字符、已被清掉的单元格数。 */
        val illegal: Int,
        /** 超过 32767 字符、已截断的单元格数。 */
        val clipped: Int,
        /** 有单元格超出 16384 列上限、被裁掉的行数。 */
        val rowsWithExtraCols: Int,
        /** 是否因为超过 1048576 行而提前结束。 */
        val rowsDropped: Boolean,
    )

    /**
     * 把 [rows] 写成 xlsx 到 [out]，**不关闭** [out]（调用方负责关流，SAF 上尤其重要）。
     *
     * 只看前 [SAMPLE_ROWS] 行来定列宽和"有没有表头"；后面的行边读边写，内存里只留样本。
     */
    fun write(out: OutputStream, rows: Sequence<List<String>>, opts: Options = Options()): Stats {
        val source = rows.iterator()

        // 先把样本行捞出来：<cols> 必须写在 <sheetData> 之前，可那时还不知道全表多宽
        val sample = ArrayList<List<String>>(SAMPLE_ROWS)
        while (sample.size < SAMPLE_ROWS && source.hasNext()) sample.add(source.next())

        // 只有一行时不算表头（和桌面版一致：光秃秃一行加粗没有意义）
        val hasHeader = opts.header && (sample.size > 1 || source.hasNext())
        val widths = estimateWidths(sample)

        val zip = ZipOutputStream(out)
        writePart(zip, "[Content_Types].xml") { w -> w.write(contentTypesXml()) }
        writePart(zip, "_rels/.rels") { w -> w.write(rootRelsXml()) }
        writePart(zip, "docProps/core.xml") { w -> w.write(coreXml()) }
        writePart(zip, "xl/workbook.xml") { w -> w.write(workbookXml(safeSheetName(opts.sheetName))) }
        writePart(zip, "xl/_rels/workbook.xml.rels") { w -> w.write(workbookRelsXml()) }
        writePart(zip, "xl/styles.xml") { w -> w.write(stylesXml()) }

        var stats = Stats(0, 0, hasHeader, 0, 0, 0, false)
        writePart(zip, "xl/worksheets/sheet1.xml") { w ->
            stats = writeSheet(w, source, sample, hasHeader, widths, opts.infer)
        }

        zip.finish()
        zip.flush()
        return stats
    }

    // ------------------------------------------------------------------ 工作表

    private fun writeSheet(
        w: Writer,
        source: Iterator<List<String>>,
        sample: List<List<String>>,
        hasHeader: Boolean,
        widths: IntArray,
        infer: Boolean,
    ): Stats {
        val b = SheetBuilder(w, hasHeader, infer)
        w.write(XML_DECL)
        w.write("<worksheet xmlns=\"$NS_MAIN\">")

        // sheetViews：冻结首行。第 1 条元素，顺序不能挪
        if (hasHeader) {
            w.write(
                "<sheetViews><sheetView tabSelected=\"1\" workbookViewId=\"0\">" +
                    "<pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/>" +
                    "<selection pane=\"bottomLeft\" activeCell=\"A2\" sqref=\"A2\"/>" +
                    "</sheetView></sheetViews>"
            )
        } else {
            w.write("<sheetViews><sheetView tabSelected=\"1\" workbookViewId=\"0\"/></sheetViews>")
        }
        w.write("<sheetFormatPr defaultRowHeight=\"15\"/>")

        if (widths.isNotEmpty()) {
            w.write("<cols>")
            for (i in widths.indices) {
                w.write("<col min=\"${i + 1}\" max=\"${i + 1}\" width=\"${widths[i]}\" customWidth=\"1\"/>")
            }
            w.write("</cols>")
        }

        w.write("<sheetData>")
        for (row in sample) {
            if (b.rows >= CSV_MAX_ROWS) {
                b.rowsDropped = true
                break
            }
            b.emit(row)
        }
        while (source.hasNext()) {
            if (b.rows >= CSV_MAX_ROWS) {
                b.rowsDropped = true
                break
            }
            b.emit(source.next())
        }
        w.write("</sheetData>")

        // autoFilter 在 sheetData 之后，所以可以等写完再补 ref —— 这是流式写法唯一的甜头
        if (hasHeader && b.rows > 1 && b.maxCols > 0) {
            w.write("<autoFilter ref=\"A1:${colName(b.maxCols)}${b.rows}\"/>")
        }
        w.write("</worksheet>")

        return Stats(b.rows, b.maxCols, hasHeader, b.illegal, b.clipped, b.droppedRows, b.rowsDropped)
    }

    /** 逐行写单元格，顺手攒统计。 */
    private class SheetBuilder(
        private val w: Writer,
        private val hasHeader: Boolean,
        private val infer: Boolean,
    ) {
        var rows = 0
        var maxCols = 0
        var illegal = 0
        var clipped = 0
        var droppedRows = 0
        var rowsDropped = false

        fun emit(cells: List<String>) {
            rows++
            val isHeaderRow = hasHeader && rows == 1
            val limit = min(cells.size, CSV_MAX_COLS)
            if (cells.size > CSV_MAX_COLS) droppedRows++
            if (limit > maxCols) maxCols = limit

            if (limit == 0) {
                w.write("<row r=\"$rows\"/>")
                return
            }
            w.write("<row r=\"$rows\" spans=\"1:$limit\">")
            for (i in 0 until limit) writeCell(i + 1, cells[i], isHeaderRow)
            w.write("</row>")
        }

        private fun writeCell(col: Int, raw: String, headerRow: Boolean) {
            var text = raw
            var dirty = false

            val clean = stripIllegal(text)
            if (clean !== text) {
                illegal++
                text = clean
                dirty = true
            }
            if (text.length > MAX_CELL_TEXT) {
                text = text.substring(0, MAX_CELL_TEXT)
                clipped++
                dirty = true
            }

            // 空单元格不落 XML（表头行除外：底色要连成一条）
            if (text.isEmpty() && !headerRow) return

            val ref = colName(col) + rows
            // 文本被改动过就不再推断类型：截断/清洗后的内容已经不是原来那个值了
            val cell = if (infer && !dirty && text.isNotEmpty()) CsvInfer.coerce(text) else null

            when (cell) {
                is CsvInfer.Cell.Num -> {
                    w.write("<c r=\"$ref\"")
                    if (headerRow) w.write(" s=\"$ST_BOLD\"")
                    w.write("><v>${numText(cell.value)}</v></c>")
                }

                is CsvInfer.Cell.Stamp -> {
                    val style = when {
                        headerRow && cell.fmt == CsvInfer.FMT_DATETIME -> ST_BOLD_DATETIME
                        headerRow -> ST_BOLD_DATE
                        cell.fmt == CsvInfer.FMT_DATETIME -> ST_DATETIME
                        else -> ST_DATE
                    }
                    w.write("<c r=\"$ref\" s=\"$style\"><v>${numText(cell.serial)}</v></c>")
                }

                else -> {
                    w.write("<c r=\"$ref\"")
                    if (headerRow) w.write(" s=\"$ST_BOLD\"")
                    w.write(" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                    writeEscaped(text)
                    w.write("</t></is></c>")
                }
            }
        }

        private fun writeEscaped(s: String) {
            var start = 0
            for (i in s.indices) {
                val rep = when (s[i]) {
                    '&' -> "&amp;"
                    '<' -> "&lt;"
                    '>' -> "&gt;"
                    else -> null
                } ?: continue
                if (i > start) w.write(s, start, i - start)
                w.write(rep)
                start = i + 1
            }
            if (start == 0) w.write(s) else if (start < s.length) w.write(s, start, s.length - start)
        }
    }

    // ------------------------------------------------------------------ 各部件

    private fun contentTypesXml(): String = XML_DECL +
        "<Types xmlns=\"$NS_CT\">" +
        "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
        "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
        "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>" +
        "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
        "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>" +
        "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>" +
        "</Types>"

    private fun rootRelsXml(): String = XML_DECL +
        "<Relationships xmlns=\"$NS_PKG_REL\">" +
        "<Relationship Id=\"rId1\" Type=\"$NS_DOC_REL/officeDocument\" Target=\"xl/workbook.xml\"/>" +
        "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties\" Target=\"docProps/core.xml\"/>" +
        "</Relationships>"

    private fun workbookXml(sheetName: String): String = XML_DECL +
        "<workbook xmlns=\"$NS_MAIN\" xmlns:r=\"$NS_DOC_REL\">" +
        "<bookViews><workbookView activeTab=\"0\"/></bookViews>" +
        "<sheets><sheet name=\"${attr(sheetName)}\" sheetId=\"1\" r:id=\"rId1\"/></sheets>" +
        "</workbook>"

    private fun workbookRelsXml(): String = XML_DECL +
        "<Relationships xmlns=\"$NS_PKG_REL\">" +
        "<Relationship Id=\"rId1\" Type=\"$NS_DOC_REL/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
        "<Relationship Id=\"rId2\" Type=\"$NS_DOC_REL/styles\" Target=\"styles.xml\"/>" +
        "</Relationships>"

    private fun coreXml(): String {
        val now = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(ZoneOffset.UTC)
            .format(Instant.now())
        return XML_DECL +
            "<cp:coreProperties" +
            " xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\"" +
            " xmlns:dc=\"http://purl.org/dc/elements/1.1/\"" +
            " xmlns:dcterms=\"http://purl.org/dc/terms/\"" +
            " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">" +
            "<dc:creator>小睦文件转换器</dc:creator>" +
            "<cp:lastModifiedBy>小睦文件转换器</cp:lastModifiedBy>" +
            "<dcterms:created xsi:type=\"dcterms:W3CDTF\">$now</dcterms:created>" +
            "<dcterms:modified xsi:type=\"dcterms:W3CDTF\">$now</dcterms:modified>" +
            "</cp:coreProperties>"
    }

    /**
     * 样式表。三处不能动：`fills` 前两项必须是 none + gray125；`cellXfs` 的索引
     * 和上面 `ST_*` 常量一一对应；日期用自定义 numFmt，不依赖区域设置。
     */
    private fun stylesXml(): String = XML_DECL +
        "<styleSheet xmlns=\"$NS_MAIN\">" +
        "<numFmts count=\"2\">" +
        "<numFmt numFmtId=\"164\" formatCode=\"yyyy-mm-dd\"/>" +
        "<numFmt numFmtId=\"165\" formatCode=\"yyyy-mm-dd hh:mm:ss\"/>" +
        "</numFmts>" +
        "<fonts count=\"2\">" +
        "<font><sz val=\"11\"/><name val=\"Calibri\"/><family val=\"2\"/></font>" +
        "<font><b/><sz val=\"11\"/><name val=\"Calibri\"/><family val=\"2\"/></font>" +
        "</fonts>" +
        "<fills count=\"3\">" +
        "<fill><patternFill patternType=\"none\"/></fill>" +
        "<fill><patternFill patternType=\"gray125\"/></fill>" +
        "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFE8EEF9\"/>" +
        "<bgColor indexed=\"64\"/></patternFill></fill>" +
        "</fills>" +
        "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>" +
        "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>" +
        "<cellXfs count=\"6\">" +
        "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>" +
        "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"0\" xfId=\"0\"" +
        " applyFont=\"1\" applyFill=\"1\" applyAlignment=\"1\"><alignment vertical=\"center\"/></xf>" +
        "<xf numFmtId=\"164\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>" +
        "<xf numFmtId=\"165\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyNumberFormat=\"1\"/>" +
        "<xf numFmtId=\"164\" fontId=\"1\" fillId=\"2\" borderId=\"0\" xfId=\"0\"" +
        " applyNumberFormat=\"1\" applyFont=\"1\" applyFill=\"1\" applyAlignment=\"1\">" +
        "<alignment vertical=\"center\"/></xf>" +
        "<xf numFmtId=\"165\" fontId=\"1\" fillId=\"2\" borderId=\"0\" xfId=\"0\"" +
        " applyNumberFormat=\"1\" applyFont=\"1\" applyFill=\"1\" applyAlignment=\"1\">" +
        "<alignment vertical=\"center\"/></xf>" +
        "</cellXfs>" +
        "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>" +
        "</styleSheet>"

    // ------------------------------------------------------------------ 小工具

    private inline fun writePart(zip: ZipOutputStream, name: String, body: (Writer) -> Unit) {
        zip.putNextEntry(ZipEntry(name))
        val w = BufferedWriter(OutputStreamWriter(zip, Charsets.UTF_8), 16 * 1024)
        body(w)
        w.flush()          // 只 flush 不 close：close 会把整条 zip 流关掉
        zip.closeEntry()
    }

    /** 1 → A，27 → AA。Excel 的列名是 26 进制但没有 0。 */
    internal fun colName(index: Int): String {
        var n = index
        val sb = StringBuilder(3)
        while (n > 0) {
            val m = (n - 1) % 26
            sb.append(('A' + m))
            n = (n - 1) / 26
        }
        return sb.reverse().toString()
    }

    /** 工作表名：≤31 字符，不能含 `[]:*?/\`，不能为空。 */
    internal fun safeSheetName(name: String?): String {
        val src = name.orEmpty()
        val sb = StringBuilder(src.length)
        for (ch in src) sb.append(if (ch in "[]:*?/\\") '_' else ch)
        val text = sb.toString().trim().trim('\'').take(31).trim()
        return text.ifEmpty { "Sheet1" }
    }

    /** 清掉 XML 1.0 不允许的控制字符，保留 \t \n \r；没脏就原样返回同一个实例。 */
    private fun stripIllegal(s: String): String {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.code < 0x20 && c != '\t' && c != '\n' && c != '\r') break
            i++
        }
        if (i == s.length) return s
        val sb = StringBuilder(s.length)
        sb.append(s, 0, i)
        for (j in i until s.length) {
            val c = s[j]
            if (!(c.code < 0x20 && c != '\t' && c != '\n' && c != '\r')) sb.append(c)
        }
        return sb.toString()
    }

    /** 数字文本：整数值不写成 1.0，长/极小数退回科学计数法（Excel 认）。 */
    private fun numText(v: Double): String {
        if (!v.isFinite() || v == 0.0) return "0"
        val a = abs(v)
        if (a >= 1e16 || a < 1e-9) return v.toString()
        if (v == Math.rint(v)) return v.toLong().toString()
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
    }

    /** 属性值转义（工作表名可能带 `&`）。 */
    private fun attr(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (ch in s) when (ch) {
            '&' -> sb.append("&amp;")
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            '"' -> sb.append("&quot;")
            '\'' -> sb.append("&apos;")
            else -> sb.append(ch)
        }
        return sb.toString()
    }

    /** 列宽：中文按 2 个字符宽算，夹在 8–60 之间（和桌面版同一口径）。 */
    private fun estimateWidths(sample: List<List<String>>): IntArray {
        val n = min(sample.maxOfOrNull { it.size } ?: 0, CSV_MAX_COLS)
        if (n == 0) return IntArray(0)
        val raw = IntArray(n)
        for (row in sample) {
            val limit = min(row.size, n)
            for (i in 0 until limit) {
                val width = displayWidth(row[i])
                if (width > raw[i]) raw[i] = width
            }
        }
        return IntArray(n) { min(60, maxOf(8, raw[it] + 2)) }
    }

    private fun displayWidth(s: String): Int {
        var sum = 0
        for (ch in s) {
            sum += if (ch.code > 0x2E7F) 2 else 1
            if (sum >= 60) return 60          // 宽列封顶，别为了一行长文本扫完 3 万字符
        }
        return sum
    }
}
