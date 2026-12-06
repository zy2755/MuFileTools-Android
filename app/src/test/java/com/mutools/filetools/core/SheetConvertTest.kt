package com.mutools.filetools.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.zip.ZipInputStream

/**
 * 编排层单测：只测不碰 Context 的那一半（命名、纯转换、进度、取消、警告文案）。
 *
 * SAF 落盘那两条路要真机/仪器测试，这里不假装能测。
 */
class SheetConvertTest {

    private fun sourceOf(text: String): CsvSource = CsvSource(
        { ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)) },
        Charsets.UTF_8,
        ',',
        emptyList(),
        false,
    )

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

    // ------------------------------------------------------------------ 命名

    @Test
    fun `建议文件名与工作表名`() {
        assertEquals("订单.xlsx", SheetConvert.suggestName("订单.csv"))
        assertEquals("订单.xlsx", SheetConvert.suggestName("订单.tsv"))
        assertEquals("a_b_c.xlsx", SheetConvert.suggestName("a/b:c.csv"))
        assertEquals("表格.xlsx", SheetConvert.suggestName(""))
        assertEquals("无后缀.xlsx", SheetConvert.suggestName("无后缀"))

        assertEquals("订单", SheetConvert.sheetNameFor("订单.csv"))
        assertEquals("订单_数据", SheetConvert.sheetNameFor("订单/数据.csv"))
        assertEquals(31, SheetConvert.sheetNameFor("长".repeat(40) + ".csv").length)
    }

    // ------------------------------------------------------------------ 纯转换

    @Test
    fun `整条纯转换链路 表头 类型 工作表名都对`() {
        val csv = "订单号,客户,数量,日期\n00123,张三,3,2024-03-05\nA-2,李四,10,2024-12-31\n"
        val bos = ByteArrayOutputStream()

        val stats = SheetConvert.write(bos, sourceOf(csv), "订单.csv")

        assertEquals(3, stats.rows)
        assertEquals(4, stats.cols)
        assertTrue(stats.header)

        val parts = unzip(bos.toByteArray())
        val wb = parts.getValue("xl/workbook.xml")
        assertTrue("工作表名没取文件名", wb.contains("name=\"订单\""))

        val sheet = parts.getValue("xl/worksheets/sheet1.xml")
        assertTrue("表头没加粗", sheet.contains("<c r=\"A1\" s=\"1\" t=\"inlineStr\">"))
        assertTrue("前导零丢了", sheet.contains(">00123</t>"))
        assertTrue("数字没写成数字", sheet.contains("<c r=\"C2\"><v>3</v></c>"))
        assertTrue("日期没写成序列日", sheet.contains("<c r=\"D2\" s=\"2\"><v>45356</v></c>"))
        assertTrue("筛选范围不对", sheet.contains("<autoFilter ref=\"A1:D3\"/>"))
    }

    @Test
    fun `关掉表头与推断时按纯文本写`() {
        val bos = ByteArrayOutputStream()
        val stats = SheetConvert.write(
            bos,
            sourceOf("a,b\n00123,3\n"),
            "t.csv",
            SheetConvert.Options(header = false, infer = false),
        )
        assertTrue(!stats.header)
        val sheet = unzip(bos.toByteArray()).getValue("xl/worksheets/sheet1.xml")
        assertTrue(sheet.contains(">00123</t>"))
        assertTrue(sheet.contains(">3</t>"))
        assertTrue(!sheet.contains("<pane"))
    }

    @Test
    fun `每五千行回调一次进度 最后补一次总数`() {
        val n = 12_000
        val sb = StringBuilder("编号\n")
        for (i in 1..n) sb.append(i).append('\n')

        val seen = ArrayList<Long>()
        val stats = SheetConvert.write(
            ByteArrayOutputStream(),
            sourceOf(sb.toString()),
            "大表.csv",
            onProgress = { seen += it },
        )

        assertEquals(n + 1, stats.rows)
        assertEquals(listOf(5_000L, 10_000L, 12_001L), seen)
    }

    @Test
    fun `取消时抛 CancellationException 并且不留下开着的数据流`() {
        val tracking = TrackingStream("a,b\n1,2\n3,4\n5,6\n")
        val src = CsvSource({ tracking }, Charsets.UTF_8, ',', emptyList(), false)

        var seen = 0
        assertThrows(CancellationException::class.java) {
            SheetConvert.write(
                ByteArrayOutputStream(),
                src,
                "a.csv",
                isActive = { ++seen < 3 },
            )
        }
        assertTrue("取消后底层流必须关掉", tracking.closed)
    }

    @Test
    fun `正常写完也会关流`() {
        val tracking = TrackingStream("a\n1\n2\n")
        val src = CsvSource({ tracking }, Charsets.UTF_8, ',', emptyList(), false)
        SheetConvert.write(ByteArrayOutputStream(), src, "a.csv")
        assertTrue(tracking.closed)
    }

    // ------------------------------------------------------------------ 警告

    @Test
    fun `截断与超限会变成人话`() {
        val stats = XlsxWriter.Stats(
            rows = 10,
            cols = 3,
            header = true,
            illegal = 2,
            clipped = 1,
            rowsWithExtraCols = 4,
            rowsDropped = true,
        )
        val msgs = SheetConvert.warningsOf(stats)
        assertEquals(4, msgs.size)
        assertTrue(msgs[0].contains("2 个单元格"))
        assertTrue(msgs[1].contains("32767"))
        assertTrue(msgs[2].contains("行上限"))
        assertTrue(msgs[3].contains("16384 列"))
    }

    @Test
    fun `干净的转换没有警告`() {
        val stats = XlsxWriter.Stats(10, 3, true, 0, 0, 0, false)
        assertTrue(SheetConvert.warningsOf(stats).isEmpty())
    }

    /** 只为了验证"流到底关没关"的探针。 */
    private class TrackingStream(private val text: String) : InputStream() {
        private val inner = ByteArrayInputStream(text.toByteArray(Charsets.UTF_8))
        var closed = false

        override fun read(): Int = inner.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)

        override fun close() {
            closed = true
            inner.close()
        }
    }
}
