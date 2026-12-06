package com.mutools.filetools.core

import java.io.BufferedWriter
import java.io.Closeable
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.Charset

/**
 * CSV 输出编码。默认带 BOM：Windows 上双击用 Excel 打开，中文才不会变成乱码。
 *
 * 这三个值与界面下拉、`Prefs` 里存的值一一对应，别乱改字符串。
 */
internal object CsvOut {
    const val ENC_BOM = "utf-8-sig"
    const val ENC_UTF8 = "utf-8"
    const val ENC_GB = "gb18030"

    fun charsetOf(enc: String): Charset = when (enc) {
        ENC_GB -> CsvEncoding.GB
        else -> Charsets.UTF_8
    }

    fun usesBom(enc: String): Boolean = enc == ENC_BOM

    fun label(enc: String): String = when (enc) {
        ENC_BOM -> "UTF-8（带 BOM）"
        ENC_UTF8 -> "UTF-8"
        ENC_GB -> "GBK / GB18030"
        else -> enc
    }
}

/**
 * 按 RFC 4180 写 CSV。
 *
 * 三条规则看起来简单，写错了在 Excel 里就是「整张表挤成一列」：
 *  1. 字段里有分隔符、引号、换行 → **整段加引号**；
 *  2. 字段里的 `"` → 写成 `""`；
 *  3. 行尾用 **CRLF**（Excel 在 Windows 上的默认，也是 RFC 要求的）。
 *
 * 另外行尾的空单元格直接不写：xlsx 里 `A1:XFD1` 这种声明宽度很常见，
 * 原样导出会在每行后面挂一万多个逗号。
 */
internal class CsvSink(
    out: OutputStream,
    charset: Charset,
    private val delimiter: Char,
    bom: Boolean,
) : Closeable {

    private val w = BufferedWriter(OutputStreamWriter(out, charset), 64 * 1024)

    private var written = 0

    /** 连着遇到的空行。中间的要补，开头和末尾的不要。 */
    private var blanks = 0

    init {
        if (bom && charset == Charsets.UTF_8) w.write("\uFEFF")
    }

    /**
     * 写一行。空行会被攒起来：上一行有内容才补，所以开头的空行自动丢掉、
     * 末尾的空行自然留在 [blanks] 里不写 —— 正好是我们要的规则。
     */
    fun row(cells: List<String>) {
        val line = trimTail(cells)
        if (line.all { it.isBlank() }) {
            blanks++
            return
        }
        if (written > 0) {
            repeat(blanks) { writeLine(emptyList()) }
        }
        blanks = 0
        writeLine(line)
    }

    private fun writeLine(cells: List<String>) {
        for (i in cells.indices) {
            if (i > 0) w.write(delimiter.code)
            field(cells[i])
        }
        w.write("\r\n")
        written++
    }

    private fun field(s: String) {
        val needQuote = s.any { it == delimiter || it == '"' || it == '\n' || it == '\r' }
        if (!needQuote) {
            w.write(s)
            return
        }
        w.write("\"")
        for (c in s) {
            if (c == '"') w.write("\"")
            w.write(c.code)
        }
        w.write("\"")
    }

    private fun trimTail(cells: List<String>): List<String> {
        var n = cells.size
        while (n > 0 && cells[n - 1].isEmpty()) n--
        return if (n == cells.size) cells else cells.subList(0, n)
    }

    override fun close() {
        runCatching { w.flush() }
        runCatching { w.close() }      // close 会连带关掉底层流，SAF 上正是我们要的
    }
}
