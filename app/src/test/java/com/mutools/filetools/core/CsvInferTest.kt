package com.mutools.filetools.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 类型判定单测。
 *
 * 重点不是"能不能认出数字"，而是**该留文本的时候有没有留文本** ——
 * 认错成数字的代价（丢前导零、身份证变成科学计数法）比认不出来大得多，
 * 而且用户从结果里看不出来。
 */
class CsvInferTest {

    private fun num(raw: String): Double {
        val c = CsvInfer.coerce(raw)
        assertTrue("$raw 应该判成数字，实际是 ${c::class.simpleName}", c is CsvInfer.Cell.Num)
        return (c as CsvInfer.Cell.Num).value
    }

    private fun stamp(raw: String): CsvInfer.Cell.Stamp {
        val c = CsvInfer.coerce(raw)
        assertTrue("$raw 应该判成日期，实际是 ${c::class.simpleName}", c is CsvInfer.Cell.Stamp)
        return c as CsvInfer.Cell.Stamp
    }

    private fun text(raw: String) {
        val c = CsvInfer.coerce(raw)
        assertTrue("$raw 应该保留为文本，实际是 ${c::class.simpleName}", c is CsvInfer.Cell.Text)
    }

    @Test
    fun plainNumbers() {
        assertEquals(3.0, num("3"), 0.0)
        assertEquals(1200.5, num("1200.50"), 0.0)
        assertEquals(-7.0, num("-7"), 0.0)
        assertEquals(0.5, num("0.5"), 0.0)
        assertEquals(100000.0, num("1e5"), 0.0)
    }

    @Test
    fun leadingZeroStaysText() {
        text("00123")          // 工号 / 邮编 / 课程号
        text("0007")
        assertEquals(0.0, num("0"), 0.0)      // 单个 0 还是数字
    }

    @Test
    fun longDigitsStayText() {
        // 11 位手机号两端都判成数字（Excel 能原样显示，默认列宽也放得下）
        assertEquals(13800138000.0, num("13800138000"), 0.0)
        // 真正会丢精度的是 16 位以上
        text("110101199003071234")           // 18 位身份证
        text("6222021234567890123")          // 19 位银行卡
        text("1234567890123456")             // 刚好 16 位
    }

    @Test
    fun phoneAndPlusStayText() {
        text("+8613800138000")
        text("+1.5")
        text("138-0013-8000")
        text("010-88888888")
    }

    @Test
    fun percentAndMoneyStayText() {
        text("12%")
        text("¥1,200.00")
        text("1,234")
        text("\$99")
    }

    @Test
    fun whitespaceStaysText() {
        text(" 3")
        text("3 ")
        text("  ")
    }

    @Test
    fun equalsSignIsNotFormula() {
        text("=1+1")                         // 绝不能写成 <f>，那是 CSV 注入
        text("=SUM(A1:A9)")
        text("-")
        text("-abc")
    }

    @Test
    fun isoDates() {
        assertEquals(45356.0, stamp("2024-03-05").serial, 0.000001)
        assertEquals(CsvInfer.FMT_DATE, stamp("2024-03-05").fmt)
        assertEquals(45292.0, stamp("2024-1-1").serial, 0.000001)   // 月份不补零也认
    }

    @Test
    fun isoDateTimes() {
        val noon = stamp("2024-03-05 12:00")
        assertEquals(45356.5, noon.serial, 0.000001)
        assertEquals(CsvInfer.FMT_DATETIME, noon.fmt)

        assertEquals(45356.0, stamp("2024-03-05T00:00:00").serial, 0.000001)
        assertEquals(1.0 / 86400.0 * 3600, stamp("2024-03-05 01:00").serial - 45356.0, 0.000001)
    }

    @Test
    fun excelEpochQuirks() {
        // Excel 里 1900-01-01 是 1，1900-02-28 是 59（它把 1900 当闰年，凭空多出 2/29）
        assertEquals(1.0, CsvInfer.serial(java.time.LocalDate.of(1900, 1, 1)), 0.0)
        assertEquals(59.0, CsvInfer.serial(java.time.LocalDate.of(1900, 2, 28)), 0.0)
        assertEquals(61.0, CsvInfer.serial(java.time.LocalDate.of(1900, 3, 1)), 0.0)
    }

    @Test
    fun invalidDatesStayText() {
        text("2024-02-31")
        text("2024-13-01")
        text("2024/03/05")                   // 只认短横线，斜杠口径太杂
        text("2024-03-05 25:00")
    }

    @Test
    fun longTextStaysText() {
        text("x".repeat(40))
        text("备注：这一行是纯文字，里面有个 3")
    }

    @Test
    fun emptyStaysText() {
        text("")
    }
}
