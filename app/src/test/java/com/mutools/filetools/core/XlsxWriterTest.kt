package com.mutools.filetools.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * XLSX 写入层单测：不连设备，也不用真打开 Excel —— 直接把产物解压，断言 XML。
 *
 * 这里盯的都是"写错了不报错、只是打不开"的地方：部件齐不齐、元素顺序、
 * `fills` 前两项、表头样式索引、数字有没有被当成文本写。
 * 真机验收还得靠 WPS + Excel 各开一次（见 docs/表格转换-方案.md）。
 */
class XlsxWriterTest {

    // ------------------------------------------------------------------ 工具

    private fun build(
        rows: List<List<String>>,
        opts: XlsxWriter.Options = XlsxWriter.Options(),
    ): Pair<Map<String, String>, XlsxWriter.Stats> {
        val bos = ByteArrayOutputStream()
        val stats = XlsxWriter.write(bos, rows.asSequence(), opts)
        return unzip(bos.toByteArray()) to stats
    }

    private fun unzip(bytes: ByteArray): Map<String, String> {
        val parts = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(8 * 1024)
                while (true) {
                    val n = zin.read(chunk)
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                }
                parts[entry.name] = buf.toString(Charsets.UTF_8.name())
            }
        }
        return parts
    }

    private val table = listOf(
        listOf("订单号", "客户", "数量", "金额", "日期"),
        listOf("00123", "张三", "3", "1200.50", "2024-03-05"),
        listOf("A-2", "李四", "10", "99", "2024-12-31"),
    )

    // ------------------------------------------------------------------ 结构

    @Test
    fun `七个部件齐全 且都能按 UTF-8 读出 XML`() {
        val (parts, stats) = build(table)
        val expected = setOf(
            "[Content_Types].xml",
            "_rels/.rels",
            "docProps/core.xml",
            "xl/workbook.xml",
            "xl/_rels/workbook.xml.rels",
            "xl/styles.xml",
            "xl/worksheets/sheet1.xml",
        )
        assertEquals(expected, parts.keys)
        for ((name, xml) in parts) {
            assertTrue("$name 缺 XML 声明", xml.startsWith("<?xml"))
            assertTrue("$name 没有正常闭合", xml.trimEnd().endsWith(">"))
        }
        assertEquals(3, stats.rows)
        assertEquals(5, stats.cols)
        assertTrue(stats.header)
    }

    @Test
    fun `styles 的 fills 前三项是 none gray125 表头底色`() {
        val (parts, _) = build(table)
        val styles = parts.getValue("xl/styles.xml")
        assertTrue(styles.contains("<fills count=\"3\">"))
        assertTrue(styles.contains("<patternFill patternType=\"none\"/>"))
        assertTrue(styles.contains("<patternFill patternType=\"gray125\"/>"))
        assertTrue(styles.contains("FFE8EEF9"))
        // cellXfs 的数量必须等于写单元格时用的最大索引 + 1
        assertTrue(styles.contains("<cellXfs count=\"6\">"))
        assertTrue(styles.contains("numFmtId=\"164\""))
        assertTrue(styles.contains("numFmtId=\"165\""))
        // 格式串要和桌面版一模一样：加了反斜杠转义虽然也能开，但 openpyxl 读出来就对不上
        assertTrue(styles.contains("formatCode=\"yyyy-mm-dd\""))
        assertTrue(styles.contains("formatCode=\"yyyy-mm-dd hh:mm:ss\""))
    }

    @Test
    fun `表头加粗 冻结首行 自动筛选`() {
        val (parts, _) = build(table)
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")

        assertTrue("缺冻结窗格", sheet.contains("<pane ySplit=\"1\" topLeftCell=\"A2\""))
        assertTrue("缺筛选", sheet.contains("<autoFilter ref=\"A1:E3\"/>"))

        // 元素顺序：sheetViews → sheetFormatPr → cols → sheetData → autoFilter
        val order = listOf("<sheetViews>", "<sheetFormatPr", "<cols>", "<sheetData>", "<autoFilter")
        val positions = order.map { sheet.indexOf(it) }
        assertTrue("有元素没写出来：$positions", positions.all { it >= 0 })
        assertEquals("元素顺序错了，Excel 会要求修复", positions.sorted(), positions)

        // 首行每个格子都要带 s="1"（加粗 + 底色）
        assertTrue(sheet.contains("<c r=\"A1\" s=\"1\" t=\"inlineStr\">"))
        assertTrue(sheet.contains("<c r=\"E1\" s=\"1\" t=\"inlineStr\">"))
        // 第二行是数据，不该带表头样式
        assertFalse(sheet.contains("<c r=\"A2\" s=\"1\""))
    }

    // ------------------------------------------------------------------ 值类型

    @Test
    fun `数字写 v 文本写 inlineStr 前导零保住`() {
        val (parts, _) = build(table)
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")

        // 00123：前导零 → 文本
        assertTrue(sheet.contains("<c r=\"A2\" t=\"inlineStr\"><is><t xml:space=\"preserve\">00123</t></is></c>"))
        // 3 → 数字，不是 "3"
        assertTrue(sheet.contains("<c r=\"C2\"><v>3</v></c>"))
        // 1200.50 → 1200.5，不出现 1200.5000000001
        assertTrue(sheet.contains("<c r=\"D2\"><v>1200.5</v></c>"))
        // 2024-03-05 → 序列日 45356 + 日期样式
        assertTrue(sheet.contains("<c r=\"E2\" s=\"2\"><v>45356</v></c>"))
        // 纯文本
        assertTrue(sheet.contains(">张三</t>"))
    }

    @Test
    fun `日期时间写小数序列日`() {
        val (parts, _) = build(
            listOf(
                listOf("时间"),
                listOf("2024-03-05 12:00:00"),
            )
        )
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        // 45356 + 0.5，日期时间样式 s=3
        assertTrue(sheet.contains("<c r=\"A2\" s=\"3\"><v>45356.5</v></c>"))
    }

    @Test
    fun `等号开头按文本写 绝不当公式`() {
        val (parts, _) = build(listOf(listOf("x"), listOf("=1+1")))
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        assertTrue(sheet.contains(">=1+1</t>"))
        assertFalse("不能出现 <f> 公式节点", sheet.contains("<f>"))
    }

    @Test
    fun `关掉推断时全部按文本写`() {
        val (parts, _) = build(table, XlsxWriter.Options(infer = false))
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        assertTrue(sheet.contains(">3</t>"))
        assertTrue(sheet.contains(">1200.50</t>"))
        assertFalse(sheet.contains("<v>3</v>"))
    }

    // ------------------------------------------------------------------ 脏数据

    @Test
    fun `控制字符被清掉并计数`() {
        val (parts, stats) = build(listOf(listOf("备注"), listOf("a\u0001b\u0000c\u000Bd")))
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        assertTrue(sheet.contains(">abcd</t>"))
        assertEquals(1, stats.illegal)
        // 制表符 / 换行要保留
        val (parts2, stats2) = build(listOf(listOf("a\tb\nc")))
        assertTrue(parts2.getValue("xl/worksheets/sheet1.xml").contains("a\tb\nc"))
        assertEquals(0, stats2.illegal)
    }

    @Test
    fun `超过 32767 字符截断并计数`() {
        val long = "x".repeat(40_000)
        val (parts, stats) = build(listOf(listOf(long)))
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        assertTrue(sheet.contains("x".repeat(XlsxWriter.MAX_CELL_TEXT)))
        assertFalse(sheet.contains("x".repeat(XlsxWriter.MAX_CELL_TEXT + 1)))
        assertEquals(1, stats.clipped)
    }

    @Test
    fun `XML 特殊字符转义`() {
        val (parts, _) = build(listOf(listOf("<a&b>", "引号\"'不用转")))
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        assertTrue(sheet.contains("&lt;a&amp;b&gt;"))
        assertTrue(sheet.contains("引号\"'不用转"))
    }

    @Test
    fun `字段内换行原样保留`() {
        val (parts, _) = build(listOf(listOf("多行\n备注")))
        assertTrue(parts.getValue("xl/worksheets/sheet1.xml").contains(">多行\n备注</t>"))
    }

    @Test
    fun `空行写成空 row 不报错`() {
        val (parts, stats) = build(listOf(listOf("a"), emptyList(), listOf("b")))
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        assertTrue(sheet.contains("<row r=\"2\"/>"))
        assertEquals(3, stats.rows)
    }

    @Test
    fun `只有表头一行时不算表头`() {
        val (parts, stats) = build(listOf(listOf("标题")))
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        assertFalse(stats.header)
        assertFalse(sheet.contains("<pane"))
        assertFalse(sheet.contains("<autoFilter"))
    }

    @Test
    fun `空表也能产出可打开的文件`() {
        val (parts, stats) = build(emptyList())
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        assertEquals(0, stats.rows)
        assertTrue(sheet.contains("<sheetData></sheetData>"))
        assertFalse(sheet.contains("<cols>"))
    }

    @Test
    fun `两万行流式写完 行号不断不错`() {
        val n = 20_000
        val rows = ArrayList<List<String>>(n + 1)
        rows.add(listOf("编号", "名称", "金额"))
        for (i in 1..n) rows.add(listOf(i.toString(), "名称$i", (i * 0.5).toString()))

        val (parts, stats) = build(rows)
        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        assertEquals(n + 1, stats.rows)
        assertEquals(3, stats.cols)
        assertTrue("最后一行没写出来", sheet.contains("<row r=\"20001\""))
        assertFalse("多写了一行", sheet.contains("<row r=\"20002\""))
        // 自动筛选的范围要覆盖到最后一行
        assertTrue(sheet.contains("<autoFilter ref=\"A1:C20001\"/>"))
    }

    // ------------------------------------------------------------------ 命名

    @Test
    fun `工作表名按 Excel 规则净化`() {
        assertEquals("订单_数据", XlsxWriter.safeSheetName("订单/数据"))
        assertEquals("Sheet1", XlsxWriter.safeSheetName("   "))
        assertEquals("Sheet1", XlsxWriter.safeSheetName(null))
        assertEquals(31, XlsxWriter.safeSheetName("长".repeat(40)).length)
        assertEquals("a_b_c_d_e_f", XlsxWriter.safeSheetName("a[b]c:d*e?f"))
    }

    @Test
    fun `列名换算`() {
        assertEquals("A", XlsxWriter.colName(1))
        assertEquals("Z", XlsxWriter.colName(26))
        assertEquals("AA", XlsxWriter.colName(27))
        assertEquals("AZ", XlsxWriter.colName(52))
        assertEquals("BA", XlsxWriter.colName(53))
        assertEquals("XFD", XlsxWriter.colName(16_384))
    }

    @Test
    fun `工作表名里的波浪号尖括号不会破坏 XML`() {
        val (parts, _) = build(table, XlsxWriter.Options(sheetName = "A&B<C>"))
        val wb = parts.getValue("xl/workbook.xml")
        assertTrue(wb.contains("name=\"A&amp;B&lt;C&gt;\""))
    }

    /**
     * 落一份真文件到 build/tmp 下，给桌面版的 openpyxl 交叉读。
     * 单测里只负责写；能不能读懂、格式对不对，由外部脚本来判。
     */
    @Test
    fun `落盘一份交叉验证样本`() {
        val rows = listOf(
            listOf("订单号", "客户", "数量", "金额", "下单日期", "工号", "电话", "备注"),
            listOf("00123", "张三", "3", "1200.50", "2024-03-05", "0007", "13800138000", "含,逗号的备注"),
            listOf("=1+1", "李四", "10", "99", "2024-12-31 13:45:00", "0042", "+8613900139000", "多行\n备注"),
            listOf("A-2", "王五", "-2", "0.5", "2024-01-01", "0100", "138-0013-8000", "<标签&符号>"),
        )
        val target = File("build/tmp/xlsx-cross/sample.xlsx")
        target.parentFile?.mkdirs()
        target.outputStream().use { out ->
            XlsxWriter.write(
                out,
                rows.asSequence(),
                XlsxWriter.Options(sheetName = "订单/数据"),
            )
        }
        assertTrue("样本文件没写出来", target.isFile && target.length() > 0)
        println("XLSX_CROSS_FILE=" + target.absoluteFile)
    }
}
