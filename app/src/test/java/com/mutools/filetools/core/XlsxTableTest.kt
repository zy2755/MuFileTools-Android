package com.mutools.filetools.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * XLSX 读取层单测。
 *
 * 样本不是拿 Excel 存的，而是**手写 zip + XML** —— 只有这样才能把那些
 * 「Excel 会写、但我们平时见不到」的东西摆上来：共享字符串、日文注音、
 * 没有缓存值的公式、跳号的行、多张工作表。真文件反而很难造得这么全。
 *
 * 盯的是三类会静默出错的地方：
 *  · `t="s"` 被当数字读 → 整列变 0；
 *  · 单元格跳号不补空 → 整行左移一格；
 *  · 日期不认样式 → 用户拿到一列 45000。
 */
class XlsxTableTest {

    // ------------------------------------------------------------------ 夹具

    private val ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"

    private val styles = """<?xml version="1.0" encoding="UTF-8"?>
        <styleSheet xmlns="$ns">
          <numFmts count="1"><numFmt numFmtId="164" formatCode="yyyy-mm-dd"/></numFmts>
          <fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>
          <fills count="2">
            <fill><patternFill patternType="none"/></fill>
            <fill><patternFill patternType="gray125"/></fill>
          </fills>
          <borders count="1"><border/></borders>
          <cellStyleXfs count="1"><xf numFmtId="0"/></cellStyleXfs>
          <cellXfs count="4">
            <xf numFmtId="0"/>
            <xf numFmtId="14" applyNumberFormat="1"/>
            <xf numFmtId="164" applyNumberFormat="1"/>
            <xf numFmtId="22" applyNumberFormat="1"/>
          </cellXfs>
        </styleSheet>"""

    private fun xlsx(
        sheets: List<Pair<String, String>>,
        shared: String? = null,
        styleXml: String = styles,
    ): File {
        val f = File.createTempFile("xlsx-read-", ".xlsx")
        f.deleteOnExit()
        ZipOutputStream(f.outputStream()).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }

            val overrides = buildString {
                append("""<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""")
                sheets.indices.forEach {
                    append("""<Override PartName="/xl/worksheets/sheet${it + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
                }
                append("""<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""")
                if (shared != null) {
                    append("""<Override PartName="/xl/sharedStrings.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml"/>""")
                }
            }
            put(
                "[Content_Types].xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Default Extension="xml" ContentType="application/xml"/>
                $overrides</Types>"""
            )
            put(
                "_rels/.rels",
                """<?xml version="1.0" encoding="UTF-8"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                </Relationships>"""
            )

            val sheetTags = sheets.mapIndexed { i, (name, _) ->
                """<sheet name="${name}" sheetId="${i + 1}" r:id="rId${i + 1}"/>"""
            }.joinToString("")
            put(
                "xl/workbook.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <workbook xmlns="$ns" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                <sheets>$sheetTags</sheets></workbook>"""
            )

            val rels = buildString {
                append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
                sheets.indices.forEach {
                    append("""<Relationship Id="rId${it + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${it + 1}.xml"/>""")
                }
                append("""<Relationship Id="rIdS" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings" Target="sharedStrings.xml"/>""")
                append("""<Relationship Id="rIdY" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>""")
                append("</Relationships>")
            }
            put("xl/_rels/workbook.xml.rels", rels)
            put("xl/styles.xml", styleXml)
            if (shared != null) put("xl/sharedStrings.xml", shared)

            sheets.forEachIndexed { i, (_, data) ->
                put(
                    "xl/worksheets/sheet${i + 1}.xml",
                    """<?xml version="1.0" encoding="UTF-8"?>
                    <worksheet xmlns="$ns"><sheetData>$data</sheetData></worksheet>"""
                )
            }
        }
        return f
    }

    private fun read(file: File, sheet: Int = 0): List<List<String>> =
        XlsxTable.openFile(file).use { it.rows(sheet).toList() }

    private fun one(data: String, shared: String? = null): List<List<String>> =
        read(xlsx(listOf("Sheet1" to data), shared))

    // ------------------------------------------------------------------ 类型

    @Test
    fun `各类型单元格都按 t 属性解释`() {
        val shared = """<?xml version="1.0" encoding="UTF-8"?>
            <sst xmlns="$ns" count="1" uniqueCount="1"><si><t>姓名</t></si></sst>"""
        val rows = one(
            """
            <row r="1">
              <c r="A1" t="s"><v>0</v></c>
              <c r="B1" s="1"><v>45000</v></c>
              <c r="C1" s="2"><v>45000</v></c>
              <c r="D1" t="b"><v>1</v></c>
              <c r="E1" t="e"><v>#DIV/0!</v></c>
              <c r="F1" t="inlineStr"><is><t>行内</t></is></c>
              <c r="G1"><v>1234.56</v></c>
              <c r="H1"><v>1</v></c>
              <c r="I1" t="str"><v>公式串</v></c>
            </row>
            """.trimIndent(),
            shared
        )
        assertEquals(
            listOf("姓名", "2023-03-15", "2023-03-15", "TRUE", "#DIV/0!", "行内", "1234.56", "1", "公式串"),
            rows[0]
        )
    }

    @Test
    fun `布尔 false 写 FALSE`() {
        val rows = one("""<row r="1"><c r="A1" t="b"><v>0</v></c></row>""")
        assertEquals("FALSE", rows[0][0])
    }

    @Test
    fun `没有缓存值的公式导出原文`() {
        val rows = one("""<row r="1"><c r="A1"><f>SUM(B1:B3)</f></c></row>""")
        assertEquals("=SUM(B1:B3)", rows[0][0])
    }

    // ------------------------------------------------------------------ 数字

    @Test
    fun `数字不套千分位和货币符号`() {
        val rows = one(
            """
            <row r="1">
              <c r="A1"><v>1234567.891</v></c>
              <c r="B1"><v>-500.25</v></c>
              <c r="C1"><v>0.30000000000000004</v></c>
              <c r="D1"><v>1E+20</v></c>
              <c r="E1"><v>0</v></c>
              <c r="F1"><v>1.23456789012345678</v></c>
              <c r="G1"><v>0.0000001</v></c>
            </row>
            """.trimIndent()
        )
        // 大数用 .15g（和桌面版一致）：1e+20 而不是二十个 0
        assertEquals(
            listOf("1234567.891", "-500.25", "0.3", "1e+20", "0", "1.23456789012346", "1e-07"),
            rows[0]
        )
    }

    @Test
    fun `数字带日期样式但没有日期含义时不乱转`() {
        // 负数和超大值配日期样式，是脏数据；当数字导出去，别编成 1899 年
        val rows = one(
            """
            <row r="1">
              <c r="A1" s="1"><v>-1</v></c>
              <c r="B1" s="1"><v>99999999</v></c>
            </row>
            """.trimIndent()
        )
        assertEquals("-1", rows[0][0])
        assertEquals("99999999", rows[0][1])
    }

    // ------------------------------------------------------------------ 日期

    @Test
    fun `日期时间按格式带上时分秒`() {
        // s=3 是内建 22（m/d/yy h:mm）
        val rows = one("""<row r="1"><c r="A1" s="3"><v>45000.5</v></c></row>""")
        assertEquals("2023-03-15 12:00:00", rows[0][0])
    }

    @Test
    fun `1900 闰年 bug 之前的序列号也要对`() {
        // serial 1 = 1900-01-01，59 = 1900-02-28
        val rows = one(
            """
            <row r="1"><c r="A1" s="2"><v>1</v></c><c r="B1" s="2"><v>59</v></c><c r="C1" s="2"><v>61</v></c></row>
            """.trimIndent()
        )
        assertEquals(listOf("1900-01-01", "1900-02-28", "1900-03-01"), rows[0])
    }

    // ------------------------------------------------------------------ 空洞与行号

    @Test
    fun `跳过列和跳过的行都补上空位`() {
        val rows = one(
            """
            <row r="1"><c r="A1" t="inlineStr"><is><t>a</t></is></c><c r="C1" t="inlineStr"><is><t>c</t></is></c></row>
            <row r="3"><c r="A3" t="inlineStr"><is><t>e</t></is></c></row>
            """.trimIndent()
        )
        assertEquals(listOf(listOf("a", "", "c"), emptyList(), listOf("e")), rows)
    }

    @Test
    fun `没有 r 属性时按顺序排`() {
        val rows = one(
            """<row><c t="inlineStr"><is><t>x</t></is></c><c t="inlineStr"><is><t>y</t></is></c></row>"""
        )
        assertEquals(listOf("x", "y"), rows[0])
    }

    // ------------------------------------------------------------------ 富文本与注音

    @Test
    fun `共享字符串里的注音不能混进正文`() {
        val shared = """<?xml version="1.0" encoding="UTF-8"?>
            <sst xmlns="$ns" count="1" uniqueCount="1">
              <si>
                <r><t>漢</t></r><r><t>字</t></r>
                <rPh sb="0" eb="2"><t>かんじ</t></rPh>
              </si>
            </sst>"""
        val rows = one("""<row r="1"><c r="A1" t="s"><v>0</v></c></row>""", shared)
        assertEquals("漢字", rows[0][0])
    }

    @Test
    fun `首尾空格要保住`() {
        val rows = one(
            """<row r="1"><c r="A1" t="inlineStr"><is><t xml:space="preserve">  a  </t></is></c></row>"""
        )
        assertEquals("  a  ", rows[0][0])
    }

    // ------------------------------------------------------------------ 多表

    @Test
    fun `多张工作表各读各的`() {
        val file = xlsx(
            listOf(
                "一月" to """<row r="1"><c r="A1" t="inlineStr"><is><t>一</t></is></c></row>""",
                "二月" to """<row r="1"><c r="A1" t="inlineStr"><is><t>二</t></is></c></row>""",
            )
        )
        XlsxTable.openFile(file).use { src ->
            assertEquals(listOf("一月", "二月"), src.sheetNames)
            assertEquals("共 2 张工作表", src.metaLabel)
            assertEquals(listOf(listOf("一")), src.rows(0).toList())
            assertEquals(listOf(listOf("二")), src.rows(1).toList())
        }
    }

    @Test
    fun `空表读出空序列`() {
        assertEquals(emptyList<List<String>>(), one(""))
    }

    /**
     * Excel 新建文件随手留下的空 Sheet1 + 后面才是有数据的表，是最常见的一种工作簿。
     * 这里钉住两件事：**后面的表照读**，以及 **`preview` 是空的** ——
     * 后者正是「整个文件被判成空文件」那个 bug 的根源，谁要是又把判空写回 `prepare()`
     * 就会在这里挂掉。
     */
    @Test
    fun `第一张表为空时后面的表照读`() {
        val file = xlsx(
            listOf(
                "Sheet1" to "",
                "数据" to """<row r="1"><c r="A1" t="inlineStr"><is><t>名称</t></is></c><c r="B1"><v>7</v></c></row>""",
            )
        )
        XlsxTable.openFile(file).use { src ->
            assertEquals(listOf("Sheet1", "数据"), src.sheetNames)
            assertTrue("第一张空表不该影响其它表的读取", src.preview.isEmpty())
            assertEquals(emptyList<List<String>>(), src.rows(0).toList())
            assertEquals(listOf(listOf("名称", "7")), src.rows(1).toList())
        }
    }

    // ------------------------------------------------------------------ 命名与方向

    @Test
    fun `按后缀判方向并换扩展名`() {
        assertEquals(SheetConvert.Dir.CSV2XLSX, SheetConvert.dirOf("订单.csv"))
        assertEquals(SheetConvert.Dir.CSV2XLSX, SheetConvert.dirOf("a.TSV"))
        assertEquals(SheetConvert.Dir.XLSX2CSV, SheetConvert.dirOf("报表.XLSX"))
        assertEquals(SheetConvert.Dir.XLSX2CSV, SheetConvert.dirOf("带宏.xlsm"))
        assertNull(SheetConvert.dirOf("图.png"))
        assertNull(SheetConvert.dirOf("老表格.xls"))

        assertEquals("订单.xlsx", SheetConvert.suggestName("订单.csv"))
        assertEquals("报表.csv", SheetConvert.suggestName("报表.xlsx"))
    }
}

/**
 * CSV 写出层单测。都是纯字节层面的断言 —— 转义错了在 Excel 里就是整张表挤成一列，
 * 而文件本身"看起来"完全正常，所以必须落到字符串上验。
 */
class CsvSinkTest {

    private fun write(
        bom: Boolean = false,
        charset: Charset = Charsets.UTF_8,
        delim: Char = ',',
        rows: List<List<String>>,
    ): String {
        val out = ByteArrayOutputStream()
        CsvSink(out, charset, delim, bom).use { sink -> rows.forEach { sink.row(it) } }
        return String(out.toByteArray(), charset)
    }

    @Test
    fun `逗号 引号 换行都要转义`() {
        val s = write(rows = listOf(listOf("a,b", "say \"hi\"", "line1\nline2")))
        assertEquals("\"a,b\",\"say \"\"hi\"\"\",\"line1\nline2\"\r\n", s)
    }

    @Test
    fun `行尾空列不写`() {
        val s = write(rows = listOf(listOf("a", "", "", "")))
        assertEquals("a\r\n", s)
    }

    @Test
    fun `开头空行丢 中间留 末尾丢`() {
        val s = write(
            rows = listOf(
                emptyList(),
                listOf("a"),
                emptyList(),
                listOf("b"),
                emptyList(),
                emptyList(),
            )
        )
        assertEquals("a\r\n\r\nb\r\n", s)
    }

    @Test
    fun `全空的行也算空行`() {
        val s = write(rows = listOf(listOf("a"), listOf("", ""), listOf("b")))
        assertEquals("a\r\n\r\nb\r\n", s)
    }

    @Test
    fun `BOM 只在 UTF-8 下写`() {
        assertTrue(write(bom = true, rows = listOf(listOf("x"))).startsWith("\uFEFF"))
        assertFalse(write(bom = true, charset = CsvEncoding.GB, rows = listOf(listOf("x"))).startsWith("\uFEFF"))
        assertFalse(write(bom = false, rows = listOf(listOf("x"))).startsWith("\uFEFF"))
    }

    @Test
    fun `GBK 写出中文可解回来`() {
        val s = write(charset = CsvEncoding.GB, rows = listOf(listOf("济南", "泉城")))
        assertEquals("济南,泉城\r\n", s)
    }

    @Test
    fun `换分隔符后引号规则跟着变`() {
        val s = write(delim = '\t', rows = listOf(listOf("a,b", "c\td")))
        // 逗号不再需要引号，制表符需要
        assertEquals("a,b\t\"c\td\"\r\n", s)
    }
}
