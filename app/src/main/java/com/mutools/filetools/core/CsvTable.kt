package com.mutools.filetools.core

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * CSV / TSV 读取层：编码识别 → 分隔符嗅探 → RFC 4180 解析。
 *
 * 为什么不用 `split(",")`：真实 CSV 里长这样 ——
 * ```
 * 00123,"含,逗号"
 * 00124,"多行
 * 备注"
 * 00125,"他说""行"""
 * ```
 * 引号里的逗号、换行、两个引号表示一个引号，`split` 一个都处理不了。
 *
 * 为什么全程流式：手机上一份 10 万行的表并不稀奇，`readLines()` 会直接把堆吃穿。
 * 所以这里只吐 [Sequence]，调用方边读边写。
 *
 * 这个文件整体不碰 `Bitmap` / `Uri` 之外的安卓设施，配合 `CsvReader` 可以在纯 JVM 单测里跑。
 */
internal const val CSV_MAX_ROWS = 1_048_576
internal const val CSV_MAX_COLS = 16_384
internal const val CSV_HEAD_BYTES = 64 * 1024
internal const val CSV_PREVIEW_ROWS = 200

/** 编码枚举值：和界面下拉、`Prefs` 里存的值保持一致。 */
internal object CsvEncoding {
    const val AUTO = "auto"
    const val UTF8 = "utf-8"
    const val GB18030 = "gb18030"

    /** GB18030 是 GBK 的超集，Android 的 ICU 里有；万一没有就退到 GBK。 */
    val GB: Charset = runCatching { Charset.forName("GB18030") }
        .recoverCatching { Charset.forName("GBK") }
        .getOrDefault(Charsets.UTF_8)

    fun label(cs: Charset): String = when (cs.name().uppercase()) {
        "UTF-8" -> "UTF-8"
        "GB18030", "GBK" -> "GBK"
        "UTF-16LE" -> "UTF-16LE"
        "UTF-16BE" -> "UTF-16BE"
        else -> cs.name()
    }
}

/** 编码与分隔符的嗅探。纯函数，好测。 */
internal object CsvSniffer {

    val DELIMITERS = charArrayOf(',', ';', '\t', '|')

    /**
     * 判定编码，顺序与桌面版一致：用户指定 → BOM → UTF-16 猜测 → 严格 UTF-8 → GB18030。
     *
     * UTF-8 一定用**严格模式**试：宽松模式会把任何字节都"解"成一片乱码，等于没判断。
     */
    fun pickCharset(head: ByteArray, prefer: String = CsvEncoding.AUTO): Charset {
        if (prefer != CsvEncoding.AUTO) {
            val cs = runCatching { Charset.forName(prefer) }.getOrNull()
            if (cs != null && decodesCleanly(head, cs)) return cs
            // 指定的编码解不动就退回自动，别直接失败 —— 用户可能选错了
        }
        bomCharset(head)?.let { return it }
        guessUtf16(head)?.let { return it }
        if (decodesCleanly(head, Charsets.UTF_8)) return Charsets.UTF_8
        return CsvEncoding.GB
    }

    /** BOM 占几个字节，解码时要跳过，否则第一个格子会带一个 \uFEFF。 */
    fun bomLength(head: ByteArray): Int = when {
        head.size >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() &&
            head[2] == 0xBF.toByte() -> 3
        head.size >= 2 && ((head[0] == 0xFF.toByte() && head[1] == 0xFE.toByte()) ||
            (head[0] == 0xFE.toByte() && head[1] == 0xFF.toByte())) -> 2
        else -> 0
    }

    private fun bomCharset(h: ByteArray): Charset? = when {
        h.size >= 3 && h[0] == 0xEF.toByte() && h[1] == 0xBB.toByte() &&
            h[2] == 0xBF.toByte() -> Charsets.UTF_8
        h.size >= 2 && h[0] == 0xFF.toByte() && h[1] == 0xFE.toByte() -> Charsets.UTF_16LE
        h.size >= 2 && h[0] == 0xFE.toByte() && h[1] == 0xFF.toByte() -> Charsets.UTF_16BE
        else -> null
    }

    /** 没有 BOM 的 UTF-16：ASCII 字符会有一半字节是 0，按 0 的位置猜字节序。 */
    private fun guessUtf16(h: ByteArray): Charset? {
        if (h.size < 8) return null
        val n = minOf(h.size, 4096).let { it - (it % 2) }
        var evenZero = 0
        var oddZero = 0
        for (i in 0 until n) {
            if (h[i] == 0.toByte()) {
                if (i % 2 == 0) evenZero++ else oddZero++
            }
        }
        val half = n / 2
        return when {
            // LE：字符低字节在前，"a" = 61 00 → 0 落在奇数位
            oddZero > half * 0.4 && evenZero < half * 0.1 -> Charsets.UTF_16LE
            evenZero > half * 0.4 && oddZero < half * 0.1 -> Charsets.UTF_16BE
            else -> null
        }
    }

    /** 拿每个候选真切一遍，看哪种"每行列数最整齐"；光数逗号会被正文里的逗号骗。 */
    fun pickDelimiter(sample: String, fallback: Char = ','): Char {
        var best = -1.0
        var bestWidth = 0
        var bestDelim = fallback
        for (d in DELIMITERS) {
            val (score, width) = score(sample, d)
            if (score > best + 1e-9 || (kotlin.math.abs(score - best) < 1e-9 && width > bestWidth)) {
                best = score
                bestWidth = width
                bestDelim = d
            }
        }
        return if (bestWidth >= 2) bestDelim else fallback
    }

    private fun score(sample: String, delim: Char): Pair<Double, Int> {
        val rows = runCatching {
            CsvReader(sample.byteInputStream(Charsets.UTF_8), Charsets.UTF_8, delim)
                .use { it.rows().take(2000).toList() }
        }.getOrElse { return 0.0 to 0 }

        val counts = rows.filter { r -> r.any { it.isNotBlank() } }.map { it.size }
        if (counts.isEmpty()) return 0.0 to 0
        val freq = counts.groupingBy { it }.eachCount()
        val top = freq.maxByOrNull { it.value } ?: return 0.0 to 0
        if (top.key < 2) return 0.0 to 0
        return (top.value.toDouble() / counts.size) to top.key
    }

    private fun decodesCleanly(bytes: ByteArray, cs: Charset): Boolean {
        if (bytes.isEmpty()) return true
        // 头部是硬切出来的，结尾可能落在多字节字符中间。这里用 endOfInput=false 解码：
        // 尾部残缺按"还没读完"处理不算错，中间真出错才会报 —— 直接砍几个字节再判是错的，
        // 砍的那几刀可能正好把一个汉字劈开，UTF-8 就被误判成 GBK。
        val dec = cs.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            val out = CharBuffer.allocate(bytes.size * 2 + 16)
            val res = dec.decode(ByteBuffer.wrap(bytes), out, false)
            !res.isError
        } catch (_: CharacterCodingException) {
            false
        }
    }
}

/**
 * 一次读取会话：把字符流按 RFC 4180 切成一行行字段。
 *
 * 只提供单向 [Sequence]，同一个实例不要复用；要再读一遍就重新 new 一个。
 */
internal class CsvReader(
    private val input: InputStream,
    private val charset: Charset = Charsets.UTF_8,
    val delimiter: Char = ',',
    private val skipBom: Boolean = true,
) : Closeable {

    private val reader: Reader = InputStreamReader(input, charset)
    private val buf = CharArray(64 * 1024)
    private var pos = 0
    private var len = 0
    private var pushed = -1
    private var eof = false
    private var bomDone = false

    private fun next(): Int {
        if (pushed >= 0) {
            val c = pushed
            pushed = -1
            return c
        }
        if (pos >= len) {
            if (eof) return -1
            len = reader.read(buf)
            pos = 0
            if (len <= 0) {
                eof = true
                len = 0
                return -1
            }
        }
        return buf[pos++].code
    }

    private fun push(c: Int) {
        pushed = c
    }

    /** 流式行序列；取完（或调用方 use 结束）自动关流。 */
    fun rows(): Sequence<List<String>> = sequence {
        try {
            yieldAll(parse())
        } finally {
            close()
        }
    }

    private fun parse(): Sequence<List<String>> = sequence {
        if (skipBom && !bomDone) {
            bomDone = true
            val c = next()
            if (c >= 0 && c != 0xFEFF) push(c)
        }

        val field = StringBuilder()
        val row = ArrayList<String>()
        var quoted = false
        var closedQuote = false
        var pendingBlank = 0          // 末尾空行要丢掉，中间的得留着

        while (true) {
            val ci = next()
            if (ci < 0) break
            val ch = ci.toChar()

            if (quoted) {
                when {
                    ch == '"' -> {
                        val n = next()
                        if (n == '"'.code) {
                            field.append('"')               // "" = 一个引号
                        } else {
                            quoted = false
                            closedQuote = true
                            if (n >= 0) push(n)
                        }
                    }
                    else -> field.append(ch)                    // 引号里的分隔符/换行都算内容
                }
                continue
            }

            when (ch) {
                '"' -> if (field.isEmpty() && !closedQuote) quoted = true else field.append(ch)

                delimiter -> {
                    row.add(field.toString())
                    field.setLength(0)
                    closedQuote = false
                }

                '\r', '\n' -> {
                    if (ch == '\r') {
                        val n = next()
                        if (n >= 0 && n != '\n'.code) push(n)
                    }
                    row.add(field.toString())
                    field.setLength(0)
                    closedQuote = false
                    val line = trimTrailing(row)
                    row.clear()
                    if (line.all { it.isBlank() }) {
                        pendingBlank++
                    } else {
                        repeat(pendingBlank) { yield(emptyList()) }
                        pendingBlank = 0
                        yield(line)
                    }
                }

                else -> field.append(ch)
            }
        }

        // 最后一行没有换行符结尾
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString())
            val line = trimTrailing(row)
            if (line.any { it.isNotBlank() }) {
                repeat(pendingBlank) { yield(emptyList()) }
                yield(line)
            }
        }
    }

    private fun trimTrailing(row: MutableList<String>): List<String> {
        var n = row.size
        while (n > 0 && row[n - 1].isEmpty()) n--
        return ArrayList(row.subList(0, n))
    }

    override fun close() {
        runCatching { reader.close() }
        runCatching { input.close() }
    }
}

/**
 * 打开好的 CSV 源：编码、分隔符、预览行都定了，[rows] 随时可以再流一遍。
 *
 * 用 `opener` 而不是持有 `InputStream`，是因为预览和正式转换要各读一次，
 * 而 SAF 的流不能 seek，只能重新开。
 */
internal class CsvSource(
    private val opener: () -> InputStream,
    val charset: Charset,
    val delimiter: Char,
    override val preview: List<List<String>>,
    override val previewTruncated: Boolean,
) : SheetSource {
    val encodingLabel: String get() = CsvEncoding.label(charset)
    val delimiterLabel: String get() = CsvTable.delimiterLabel(delimiter)

    override val metaLabel: String get() = "$encodingLabel · $delimiterLabel"

    /** 文本表格只有一张表。名字给出去是为了和 [XlsxSource] 用同一套多表逻辑。 */
    override val sheetNames: List<String> get() = listOf("表格")

    override fun rows(sheet: Int): Sequence<List<String>> = rows()

    /** 最近一次 [rows] 开出来的读取器，供 [close] 兜底。 */
    private var active: CsvReader? = null

    /**
     * 再流一遍全表。每次调用都会先关掉上一次的流。
     *
     * 注意：Kotlin 的 `Sequence` 被中途放弃时（取消、命中行数上限），
     * 生成器里的 `finally` **不会**执行，底层流会一直开着。
     * 所以调用方必须在 try/finally 里调 [close]，别指望序列自己收尾。
     */
    @Synchronized
    fun rows(): Sequence<List<String>> {
        active?.let { runCatching { it.close() } }
        val reader = CsvReader(opener(), charset, delimiter)
        active = reader
        return reader.rows()
    }

    /** 关掉当前正在读的流；重复调用无害。 */
    @Synchronized
    override fun close() {
        active?.let { runCatching { it.close() } }
        active = null
    }
}

/** 从 SAF 打开 CSV：先嗅编码/分隔符，再给一个可以反复流的源。 */
internal object CsvTable {

    fun open(
        ctx: Context,
        uri: Uri,
        encoding: String = CsvEncoding.AUTO,
        delimiter: String = "auto",
    ): CsvSource {
        val opener: () -> InputStream = {
            ctx.contentResolver.openInputStream(uri)
                ?: throw IOException("打不开这个文件（可能已被移动或删除）")
        }

        // 1. 先啃 64KB 样本，判定编码
        val head = ByteArray(CSV_HEAD_BYTES)
        var n = 0
        opener().use { raw ->
            val input = BufferedInputStream(raw, CSV_HEAD_BYTES)
            while (n < head.size) {
                val r = input.read(head, n, head.size - n)
                if (r < 0) break
                n += r
            }
        }
        val sample = head.copyOf(n)
        val cs = CsvSniffer.pickCharset(sample, encoding)

        // 2. 解出样本文本，嗅分隔符（这一步绕不开真正的解析）
        val bom = CsvSniffer.bomLength(sample)
        val text = String(sample, bom, (n - bom).coerceAtLeast(0), cs)
        val delim = when {
            delimiter == "auto" || delimiter.isEmpty() -> CsvSniffer.pickDelimiter(text)
            else -> delimiter[0]
        }

        // 3. 预览前 200 行：界面要显示"我认得这个文件"，列宽估算也用它
        val preview = ArrayList<List<String>>()
        opener().use { raw ->
            val input = BufferedInputStream(raw, 64 * 1024)
            CsvReader(input, cs, delim).use { reader ->
                preview.addAll(reader.rows().take(CSV_PREVIEW_ROWS).toList())
            }
        }

        return CsvSource(opener, cs, delim, preview, preview.size >= CSV_PREVIEW_ROWS)
    }

    fun delimiterLabel(d: Char): String = when (d) {
        ',' -> "逗号 ,"
        ';' -> "分号 ;"
        '\t' -> "制表符 Tab"
        '|' -> "竖线 |"
        else -> d.toString()
    }
}
