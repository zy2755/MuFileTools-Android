package com.mutools.filetools.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

/**
 * CSV 读取层单测：不连设备，`gradle testDebugUnitTest` 直接跑。
 *
 * 这里覆盖的都是真实 CSV 里会出现的脏数据 —— 引号里带逗号、字段里带换行、
 * `""` 当引号、CRLF、GBK 编码、末尾空行。
 */
class CsvTableTest {

    private fun read(
        text: String,
        delim: Char = ',',
        cs: Charset = Charsets.UTF_8,
    ): List<List<String>> =
        CsvReader(text.byteInputStream(cs), cs, delim).use { it.rows().toList() }

    private fun readBytes(
        bytes: ByteArray,
        delim: Char = ',',
        cs: Charset = Charsets.UTF_8,
    ): List<List<String>> =
        CsvReader(bytes.inputStream(), cs, delim).use { it.rows().toList() }

    @Test
    fun `引号里的逗号不算分隔符`() {
        val rows = read("id,备注\n00123,\"含,逗号\"\n")
        assertEquals(listOf("00123", "含,逗号"), rows[1])
        assertEquals(2, rows.size)
    }

    @Test
    fun `引号里可以换行`() {
        val rows = read("id,备注\n00124,\"多行\n备注\"\n")
        assertEquals(2, rows.size)
        assertEquals("多行\n备注", rows[1][1])
    }

    @Test
    fun `两个引号表示一个引号`() {
        val rows = read("a\n\"他说\"\"行\"\"\"\n")
        assertEquals("他说\"行\"", rows[1][0])
    }

    @Test
    fun `三种换行结果一致`() {
        val lf = read("a,b\n1,2\n")
        val crlf = read("a,b\r\n1,2\r\n")
        val cr = read("a,b\r1,2\r")
        assertEquals(lf, crlf)
        assertEquals(lf, cr)
        assertEquals(listOf("1", "2"), lf[1])
    }

    @Test
    fun `未加引号的引号按普通字符处理`() {
        assertEquals(listOf("""a"b""", "c"), read("""a"b,c""" + "\n")[0])
    }

    @Test
    fun `制表符分隔`() {
        val rows = read("a\tb\tc\n1\t2\t3\n", delim = '\t')
        assertEquals(listOf("1", "2", "3"), rows[1])
    }

    @Test
    fun `末尾空行丢掉 中间空行保留`() {
        val rows = read("a,b\n1,2\n\n\n3,4\n\n\n")
        // 中间两个空行原样保留（行号对得上，用户才不会觉得"少了几行"），末尾的空行丢掉
        assertEquals(5, rows.size)
        assertEquals(listOf("a", "b"), rows[0])
        assertTrue("中间的空行要保留成空列表", rows[2].isEmpty())
        assertTrue(rows[3].isEmpty())
        assertEquals(listOf("3", "4"), rows[4])
    }

    @Test
    fun `行尾多余的空列去掉`() {
        val rows = read("a,b,,,\n1,2,,,\n")
        assertEquals(listOf("a", "b"), rows[0])
    }

    @Test
    fun `BOM 不会留在第一个格子里`() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "名称,数量\n螺丝,3\n".toByteArray(Charsets.UTF_8)
        val rows = readBytes(bytes)
        assertEquals("名称", rows[0][0])
    }

    @Test
    fun `GBK 文件能认出来`() {
        val gbk = Charset.forName("GBK")
        val bytes = "订单号,客户\n00123,张三\n".toByteArray(gbk)
        val cs = CsvSniffer.pickCharset(bytes, CsvEncoding.AUTO)
        assertEquals(CsvEncoding.GB.name(), cs.name())
        assertEquals("张三", readBytes(bytes, cs = cs)[1][1])
    }

    @Test
    fun `UTF-8 文件不会被误判成 GBK`() {
        val bytes = "订单号,客户\n00123,张三\n".toByteArray(Charsets.UTF_8)
        assertEquals(Charsets.UTF_8.name(), CsvSniffer.pickCharset(bytes, CsvEncoding.AUTO).name())
    }

    @Test
    fun `指定的编码解不动时退回自动识别`() {
        val bytes = "名称\n张三\n".toByteArray(Charset.forName("GBK"))
        // 用户误选了 UTF-8：不该抛异常，应该自己认回 GBK
        val cs = CsvSniffer.pickCharset(bytes, CsvEncoding.UTF8)
        assertEquals(CsvEncoding.GB.name(), cs.name())
    }

    @Test
    fun `分隔符嗅探不会被引号里的逗号骗到`() {
        val text = "名称;备注;数量\n螺丝;\"含,逗号,还有逗号\";3\n垫片;\"也是,逗号\";8\n"
        assertEquals(';', CsvSniffer.pickDelimiter(text))
    }

    @Test
    fun `单列文件退回默认分隔符`() {
        val text = "名称\n螺丝\n垫片\n"
        assertEquals(',', CsvSniffer.pickDelimiter(text))
    }

    @Test
    fun `分隔符标签给界面用`() {
        assertEquals("逗号 ,", CsvTable.delimiterLabel(','))
        assertEquals("制表符 Tab", CsvTable.delimiterLabel('\t'))
    }

    @Test
    fun `空文件不炸`() {
        assertEquals(emptyList<List<String>>(), read(""))
    }
}
