package com.mutools.filetools.core

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/**
 * CSV 单元格值判定：这段文本该写成 Excel 的**数字**、**日期**，还是老老实实当**文本**。
 *
 * 判定偏保守 —— 判成文本永远安全；判成数字错了，会丢前导零、把身份证号变成科学计数法，
 * 而且用户从结果里根本看不出来（`00123` 变成 `123` 就这么静悄悄地发生了）。
 *
 * 规则与桌面版 `core/sheetconv.py` 的 `coerce_cell` 逐条对齐，改一边记得改另一边。
 */
internal object CsvInfer {

    /** Excel 内建格式 14 是 m/d/yy，这里用自定义格式，避免受区域设置影响。 */
    const val FMT_DATE = "yyyy-mm-dd"
    const val FMT_DATETIME = "yyyy-mm-dd hh:mm:ss"

    /** 超过这个长度不再尝试识别：长文本里出现数字纯属巧合。 */
    private const val MAX_LEN = 32

    private val FLOAT = Regex("""\d+(?:\.\d*)?(?:[eE][+-]?\d+)?""")
    private val ISO_DATE = Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})$""")
    private val ISO_DT =
        Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})[ T](\d{1,2}):(\d{2})(?::(\d{2}))?$""")

    /** Excel 的序列日基准是 1899-12-30（不是 1900-01-01，那个历史包袱见 [serial]）。 */
    private val EPOCH = LocalDate.of(1899, 12, 30)

    /** Excel 把 1900 年当闰年（有 1900-02-29），1899-12-30 起算会多一天。 */
    private val FAKE_LEAP = LocalDate.of(1900, 3, 1)

    /** 判定结果，`text` 永远保留原始文本（写 XML 时要用）。 */
    sealed class Cell(open val text: String) {
        data class Text(override val text: String) : Cell(text)
        data class Num(val value: Double, override val text: String) : Cell(text)
        data class Stamp(val serial: Double, val fmt: String, override val text: String) : Cell(text)
    }

    /**
     * 把 CSV 里的一段文本转成合适的 Excel 值。
     *
     * 留文本的情况（都是有真实数据踩过的）：
     *  · 前后有空格 —— 空格可能是有意义的
     *  · 前导零 `00123` —— 工号、邮编、课程号
     *  · 16 位以上纯数字 —— 身份证、银行卡，Double 存不下
     *  · 带 `+` 号 —— `+86 138…` 这种电话
     *  · 百分比、千分位、货币 —— 各地区写法太杂
     *  · 只认 `YYYY-MM-DD` 与 `YYYY-MM-DD HH:MM[:SS]` 两种日期
     */
    fun coerce(raw: String): Cell {
        if (raw.isEmpty() || raw != raw.trim() || raw.length > MAX_LEN) return Cell.Text(raw)

        var body = raw
        var negative = false
        when (raw[0]) {
            '-' -> { negative = true; body = raw.substring(1) }
            '+' -> return Cell.Text(raw)          // +86…：别自作聪明
        }
        if (body.isEmpty()) return Cell.Text(raw)

        // ---- 纯整数
        if (body.all { it in '0'..'9' }) {
            if (body.length > 1 && body[0] == '0') return Cell.Text(raw)   // 前导零
            if (body.length >= 16) return Cell.Text(raw)                   // 身份证 / 卡号
            val v = body.toLong().toDouble()
            return Cell.Num(if (negative) -v else v, raw)
        }

        // ---- 小数 / 科学计数法
        if (FLOAT.matches(body) && (body.contains('.') || body.contains('e') || body.contains('E'))) {
            if (body.count { it in '0'..'9' } > 15) return Cell.Text(raw)
            val v = body.toDoubleOrNull() ?: return Cell.Text(raw)
            if (!v.isFinite()) return Cell.Text(raw)                        // 1e1000 溢出
            return Cell.Num(if (negative) -v else v, raw)
        }

        // 走到这里还带着负号，说明不是数字也不是日期（`-abc`）
        if (negative) return Cell.Text(raw)

        // ---- 日期 / 日期时间
        ISO_DATE.matchEntire(raw)?.let { m ->
            val d = runCatching {
                LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            }.getOrNull()
            if (d != null) return Cell.Stamp(serial(d), FMT_DATE, raw)
        }
        ISO_DT.matchEntire(raw)?.let { m ->
            val g = m.groupValues
            val dt = runCatching {
                LocalDateTime.of(
                    g[1].toInt(), g[2].toInt(), g[3].toInt(),
                    g[4].toInt(), g[5].toInt(), if (g[6].isEmpty()) 0 else g[6].toInt(),
                )
            }.getOrNull()
            if (dt != null) return Cell.Stamp(serial(dt), FMT_DATETIME, raw)
        }

        return Cell.Text(raw)
    }

    /** 日期 → Excel 序列日（用 LocalDate，避免时区把日期差一天）。 */
    fun serial(d: LocalDate): Double {
        var days = ChronoUnit.DAYS.between(EPOCH, d)
        if (d.isBefore(FAKE_LEAP)) days -= 1
        return days.toDouble()
    }

    /** 日期时间 → 序列日，小数部分是一天中的比例（Excel 里 0.5 = 中午 12 点）。 */
    fun serial(dt: LocalDateTime): Double =
        serial(dt.toLocalDate()) + dt.toLocalTime().toNanoOfDay() / 86_400_000_000_000.0
}
