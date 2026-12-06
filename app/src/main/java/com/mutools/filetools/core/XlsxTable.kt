package com.mutools.filetools.core

import android.content.Context
import android.net.Uri
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.IOException
import java.io.InputStream
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

/** 工作表名 + 它在 zip 里的 part。名字只用来展示和拼输出文件名。 */
internal class XlsxSheetRef(val name: String, val part: String)

/** 样式表里我们只关心两件事：每个 xf 用哪个数字格式，自定义格式串长什么样。 */
internal class XlsxStyles(val xfFmt: IntArray, val custom: Map<Int, String>) {
    fun fmtOf(xf: Int): String {
        if (xf < 0 || xf >= xfFmt.size) return "General"
        val id = xfFmt[xf]
        return custom[id] ?: NumFmt.builtin(id)
    }
}

/**
 * XLSX 读取层：zip 解包 → 解析工作簿 / 共享字符串 / 样式 → **逐行**吐出单元格文本。
 *
 * 为什么不用 `XlsxDoc`：那个类是给「渲染成图」用的，它把整张表读进
 * `HashMap<Long, SheetCell>` 再画。20 万行的表那样会吃掉几百 MB。转 CSV 只要值，
 * 所以这里跟 [CsvSource] 一样只吐 [Sequence]，调用方边读边写，内存是常数级。
 *
 * 三处必须按 OOXML 的规矩来，改之前先读：
 *
 *  1. **`t` 属性决定单元格是什么**：`s` 是共享字符串下标、`inlineStr` 是内联串、
 *     `b` 是布尔、`e` 是错误值（如 `#DIV/0!`）、`str` 是公式求出的字符串，
 *     没有 `t` 才是数字。把 `s` 当数字读，整列会变成 0。
 *  2. **单元格可以不连续**。`<c r="C5">` 前面可能跳过 B5，得按 `r` 里那串列号
 *     补空串，否则整行会左移一格 —— 这种错误肉眼很难在第一眼发现。
 *  3. **日期不是日期，是数字 + 样式**。`45000` 配 `m/d/yy` 才是 2023-03-15；
 *     不认样式直接导原始值，用户拿到一列 45000 会以为文件坏了。
 *
 * 另外 `sharedStrings` 里的 `<rPh>` 是日文注音，必须跳过 —— 不跳会把
 * 「漢字」导成「漢字かんじ」。
 */
internal class XlsxSource(
    private val opc: Opc,
    private val sheets: List<XlsxSheetRef>,
    private val shared: List<String>,
    private val styles: XlsxStyles,
    override val preview: List<List<String>>,
    override val previewTruncated: Boolean,
) : SheetSource {

    private val lock = Any()

    /** 当前正在读的 zip 条目流。Sequence 被中途放弃时 finally 不执行，只能靠 [close] 兜底。 */
    private var active: InputStream? = null

    override val sheetNames: List<String> get() = sheets.map { it.name }

    override val metaLabel: String
        get() = if (sheets.size == 1) {
            "工作表「${sheets[0].name}」"
        } else {
            "共 ${sheets.size} 张工作表"
        }

    override fun rows(sheet: Int): Sequence<List<String>> {
        val ref = sheets.getOrNull(sheet) ?: return emptySequence()
        return sequence {
            val input = opc.stream(ref.part) ?: return@sequence
            synchronized(lock) { active = input }
            try {
                val p = XlsxTable.newParser()
                p.setInput(input, null)          // 编码交给解析器嗅探 XML 声明
                yieldAll(XlsxTable.parseSheetRows(p, shared, styles))
            } finally {
                runCatching { input.close() }
                synchronized(lock) { if (active === input) active = null }
            }
        }
    }

    /** 只关掉当前那条流，不动 zip。预览取够 200 行提前 break 时用。 */
    fun closeActive() {
        val s = synchronized(lock) { active.also { active = null } }
        s?.let { runCatching { it.close() } }
    }

    override fun close() {
        closeActive()
        runCatching { opc.close() }
    }
}

/** 从 SAF 打开 XLSX：先把 zip 复制到 cache（[Opc.open] 的活），再解析出可反复流的源。 */
internal object XlsxTable {

    private const val WORKBOOK = "xl/workbook.xml"
    private const val SHARED = "xl/sharedStrings.xml"
    private const val STYLES = "xl/styles.xml"

    /** 共享字符串条数上限。超过这个量基本是异常文件，早点报错好过 OOM。 */
    private const val MAX_SHARED = 4_000_000

    fun open(ctx: Context, uri: Uri): XlsxSource = build(Opc.open(ctx, uri, ".xlsx"))

    /**
     * 直接从磁盘文件打开。给单元测试用 —— 绕开 SAF，其余解析路径和 [open] 一模一样，
     * 所以测出来的行为就是真机上的行为。
     */
    internal fun openFile(file: java.io.File): XlsxSource = build(Opc.fromFile(file))

    private fun build(opc: Opc): XlsxSource {
        try {
            val main = opc.firstByType("", "officeDocument") ?: WORKBOOK
            val sheets = parseSheets(opc, main)
            if (sheets.isEmpty()) throw IOException("这个工作簿里一张工作表都没有")

            val shared = readPart(opc, main, "sharedStrings", SHARED) { parseShared(it) } ?: emptyList()
            val styles = readPart(opc, main, "styles", STYLES) { parseStyles(it) }
                ?: XlsxStyles(IntArray(0), emptyMap())

            // 预览和正式转换必须走同一条解析路径，否则"看到的"和"导出的"可能不一样
            val preview = ArrayList<List<String>>()
            var truncated = false
            val input = opc.stream(sheets[0].part)
            if (input != null) {
                try {
                    val p = newParser()
                    p.setInput(input, null)
                    val it = parseSheetRows(p, shared, styles).iterator()
                    while (it.hasNext()) {
                        if (preview.size >= CSV_PREVIEW_ROWS) {
                            truncated = true
                            break
                        }
                        preview += it.next()
                    }
                } finally {
                    runCatching { input.close() }
                }
            }

            return XlsxSource(opc, sheets, shared, styles, preview, truncated)
        } catch (e: Exception) {
            runCatching { opc.close() }        // cache 里的副本别留着
            throw e
        }
    }

    // ------------------------------------------------------------------ 结构

    internal fun newParser(): XmlPullParser =
        XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()

    /**
     * 拿某个 part 的解析器跑一段解析。优先按关系找（规范做法），找不到再退回约定路径 ——
     * 有些导出工具不写 rels，但文件名是对的。
     */
    private fun <T> readPart(
        opc: Opc,
        main: String,
        typeSuffix: String,
        fallback: String,
        block: (XmlPullParser) -> T,
    ): T? {
        val viaRels = opc.firstByType(main, typeSuffix)
        val part = when {
            viaRels != null && opc.has(viaRels) -> viaRels
            opc.has(fallback) -> fallback
            else -> return null
        }
        val input = opc.stream(part) ?: return null
        return try {
            val p = newParser()
            p.setInput(input, null)
            block(p)
        } finally {
            runCatching { input.close() }
        }
    }

    internal fun parseSheets(opc: Opc, main: String): List<XlsxSheetRef> {
        val input = opc.stream(main) ?: throw IOException("工作簿结构读不出来")
        val out = ArrayList<XlsxSheetRef>()
        try {
            val p = newParser()
            p.setInput(input, null)
            var ev = p.next()
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG && p.name == "sheet") {
                    val name = p.attr("name") ?: "Sheet${out.size + 1}"
                    val target = opc.targetOf(main, p.relId("id"))
                    if (target != null && opc.has(target)) out += XlsxSheetRef(name, target)
                }
                ev = p.next()
            }
        } finally {
            runCatching { input.close() }
        }
        return out
    }

    internal fun parseShared(p: XmlPullParser): List<String> {
        val out = ArrayList<String>()
        var ev = p.next()
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && p.name == "si") {
                out += p.richText()               // 消费到 </si>
                if (out.size > MAX_SHARED) throw IOException("共享字符串太多，这个文件不像正常的表格")
            }
            ev = p.next()
        }
        return out
    }

    internal fun parseStyles(p: XmlPullParser): XlsxStyles {
        val custom = HashMap<Int, String>()
        val xfs = ArrayList<Int>()
        var inCellXfs = false
        var ev = p.next()
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                when (p.name) {
                    "numFmt" -> {
                        val id = p.attrInt("numFmtId", -1)
                        val code = p.attr("formatCode")
                        if (id >= 0 && !code.isNullOrEmpty()) custom[id] = code
                    }
                    // cellStyleXfs 里也有 <xf>，那是"命名样式"，不是单元格实际用的
                    "cellXfs" -> inCellXfs = true
                    "xf" -> if (inCellXfs) xfs += p.attrInt("numFmtId", 0)
                }
            } else if (ev == XmlPullParser.END_TAG && p.name == "cellXfs") {
                inCellXfs = false
            }
            ev = p.next()
        }
        return XlsxStyles(xfs.toIntArray(), custom)
    }

    // ------------------------------------------------------------------ 逐行

    internal fun parseSheetRows(
        p: XmlPullParser,
        shared: List<String>,
        styles: XlsxStyles,
    ): Sequence<List<String>> = sequence {
        var lastRow = 0
        var ev = p.next()
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && p.name == "row") {
                val declared = p.attr("r")?.toIntOrNull() ?: (lastRow + 1)
                val r = declared.coerceIn(lastRow + 1, CSV_MAX_ROWS)
                // 中途跳号说明中间是空行，补上 —— 中间的空行在数据里是有意义的
                while (lastRow + 1 < r) {
                    lastRow++
                    yield(emptyList())
                }
                lastRow = r
                val cells = ArrayList<String>()
                readRow(p, cells, shared, styles)
                yield(cells)
                if (lastRow >= CSV_MAX_ROWS) return@sequence
            }
            ev = p.next()
        }
    }

    /** 从 `<row>` 开始，一直消费到它的 `</row>`。 */
    private fun readRow(
        p: XmlPullParser,
        out: ArrayList<String>,
        shared: List<String>,
        styles: XlsxStyles,
    ) {
        var col = -1
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "c" -> {
                        val ref = p.attr("r")
                        val idx = (if (ref != null) colOf(ref) else col + 1)
                            .coerceIn(0, CSV_MAX_COLS - 1)
                        val type = p.attr("t") ?: "n"
                        val xf = p.attr("s")?.toIntOrNull() ?: -1
                        val text = readCell(p, type, xf, shared, styles)
                        while (out.size <= idx) out.add("")
                        out[idx] = text
                        col = idx
                    }
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }

    /**
     * 从 `<c>` 开始读到 `</c>`。
     *
     * `<v>` / `<f>` / `<is>` 都是叶子内容，用 [plainText] / [richText] 一次性吃掉，
     * 不给外层 `depth` 记账 —— 混着记会把深度数错，然后整张表读歪。
     */
    private fun readCell(
        p: XmlPullParser,
        type: String,
        xf: Int,
        shared: List<String>,
        styles: XlsxStyles,
    ): String {
        var v: String? = null
        var formula: String? = null
        var inline: String? = null
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "v" -> v = p.plainText()
                    "f" -> formula = p.plainText()
                    "is" -> inline = p.richText()
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return ""
            }
        }
        return cellText(type, xf, v, formula, inline, shared, styles)
    }

    internal fun cellText(
        type: String,
        xf: Int,
        v: String?,
        formula: String?,
        inline: String?,
        shared: List<String>,
        styles: XlsxStyles,
    ): String = when (type) {
        "s" -> {
            val i = v?.toIntOrNull() ?: -1
            if (i in shared.indices) shared[i] else ""
        }
        "inlineStr" -> inline ?: ""
        "str" -> v ?: ""                       // 公式算出来的字符串
        "b" -> when (v?.trim()) {
            "1", "true", "TRUE" -> "TRUE"
            "0", "false", "FALSE" -> "FALSE"
            else -> v ?: ""
        }
        "e" -> v ?: ""                          // #DIV/0! 这类错误值，原样带出去
        "d" -> v?.replace('T', ' ')?.removeSuffix("Z") ?: ""
        else -> numericText(v, formula, xf, styles)
    }

    private fun numericText(v: String?, formula: String?, xf: Int, styles: XlsxStyles): String {
        if (v.isNullOrBlank()) {
            // 没有缓存值 = 这个文件不是 Excel 存出来的。导出公式原文，比留空有用得多
            return if (!formula.isNullOrBlank()) "=$formula" else ""
        }
        val num = v.toDoubleOrNull() ?: return v
        val fmt = styles.fmtOf(xf)
        return if (isDateLike(num, fmt)) dateText(num, fmt) else plainNumber(num)
    }

    /**
     * 数字 + 日期样式才是日期。两头都卡一下：负数和小到不可能的值不是日期，
     * 免得把「-1 配了个日期样式」的脏数据导成 1899 年。
     */
    private fun isDateLike(v: Double, fmt: String): Boolean {
        if (fmt.isEmpty() || fmt == "General") return false
        if (v < 0 || v >= 2_958_466) return false          // 1899-12-30 ~ 9999-12-31
        return NumFmt.isDateFormat(fmt)
    }

    /** Excel 序列日 → 文本。带时间的格式给 `yyyy-MM-dd HH:mm:ss`，否则只给日期。 */
    private fun dateText(serial: Double, fmt: String): String {
        val whole = floor(serial).toLong()
        val date = serialToDate(whole)
        if (!hasTimePart(fmt)) return date.toString()
        val secs = ((serial - whole) * 86_400.0).roundToLong().coerceIn(0, 86_399)
        val t = LocalTime.ofSecondOfDay(secs)
        return String.format(
            Locale.ROOT, "%s %02d:%02d:%02d", date, t.hour, t.minute, t.second
        )
    }

    /**
     * 序列日 → 日期。Excel 把 1900 当成闰年（凭空多出 1900-02-29），
     * 所以 60 以前要补一天，60 以后不用 —— 这个 bug 一直得留着才能和 Excel 对上。
     */
    private fun serialToDate(serial: Long): LocalDate {
        val epoch = LocalDate.of(1899, 12, 30)
        return if (serial < 60) epoch.plusDays(serial + 1) else epoch.plusDays(serial)
    }

    private fun hasTimePart(fmt: String): Boolean {
        val s = fmt.replace(Regex("\"[^\"]*\""), "").replace(Regex("\\[[^\\]]*\\]"), "")
        return Regex("[hHsS]").containsMatchIn(s)
    }

    /**
     * 数字 → 文本。**不套数字格式**：CSV 是拿去算的，不是拿去截图的。
     * 千分位、货币符号、百分号套上去，导入别的系统就得多写一层清洗。
     *
     * 大数走 `%.15g`（和桌面版 `format(v, '.15g')` 同一口径），所以 `1e20` 导出的是
     * `1e+20` 而不是二十个 0 —— 两端转同一份文件得到的结果要一样，否则用户会以为哪边坏了。
     */
    private fun plainNumber(v: Double): String {
        if (!v.isFinite()) return if (v.isNaN()) "" else "#NUM!"
        if (v == floor(v) && abs(v) < 1e16) return v.toLong().toString()

        val s = String.format(Locale.ROOT, "%.15g", v)
        // %g 会补一串尾零（1.00000000000000e+20），按 .15g 的口径去掉
        val e = s.indexOfFirst { it == 'e' || it == 'E' }
        return if (e < 0) {
            if (s.contains('.')) s.trimEnd('0').trimEnd('.') else s
        } else {
            s.substring(0, e).trimEnd('0').trimEnd('.') + s.substring(e)
        }
    }

    /** `"C12"` → 2（0 基）。遇到不带字母的脏值返回 -1。 */
    private fun colOf(ref: String): Int {
        var n = 0
        var seen = false
        for (ch in ref) {
            val d = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a'
                else -> break
            }
            n = n * 26 + (d + 1)
            seen = true
        }
        return if (seen) n - 1 else -1
    }
}

/**
 * 读一个富文本容器（`<si>` / `<is>`）里的全部文字。
 *
 * `<rPh>` 是日文注音、`<phoneticPr>` 是注音设置，这两块里的 `<t>` 不是正文 ——
 * 不跳过的话「漢字」会变成「漢字かんじ」。
 */
internal fun XmlPullParser.richText(): String {
    val sb = StringBuilder()
    var depth = 1
    var muteDepth = 0
    while (depth > 0) {
        when (next()) {
            XmlPullParser.START_TAG -> when {
                name == "rPh" || name == "phoneticPr" -> {
                    depth++
                    muteDepth = depth
                }
                name == "t" -> {
                    val t = plainText()          // 叶子节点，一次性吃掉，不记账
                    if (muteDepth == 0) sb.append(t)
                }
                else -> depth++
            }
            XmlPullParser.END_TAG -> {
                if (muteDepth == depth) muteDepth = 0
                depth--
            }
            XmlPullParser.END_DOCUMENT -> return sb.toString()
        }
    }
    return sb.toString()
}
