package com.mutools.filetools.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/**
 * 「原文件导出」的结构校验：删页 / 删表之后，包内部还得是自洽的
 * （页列表、rels、part 三者对得上），否则 Office 打开就提示「发现不可读取的内容」。
 *
 * 用 samples/ 里真实的 pptx / xlsx 跑，输出落在模块的 build/tmp 里，方便出问题直接翻。
 */
class OfficeTrimTest {

    private val samples = File("../../samples")
    private val out = File("build/tmp/trim").apply { mkdirs() }

    @Test
    fun pptxKeepsOnlySelectedSlides() {
        val src = File(samples, "样例演示.pptx")
        assertTrue("样例 pptx 不存在", src.exists())

        val dst = File(out, "keep13.pptx")
        Opc.fromFile(src).use { opc -> dst.outputStream().use { OfficeTrim.savePptx(opc, intArrayOf(0, 2), it) } }

        ZipFile(dst).use { z ->
            val names = z.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
            assertTrue("第 1 页应保留", names.contains("ppt/slides/slide1.xml"))
            assertFalse("第 2 页应删除", names.contains("ppt/slides/slide2.xml"))
            assertTrue("第 3 页应保留", names.contains("ppt/slides/slide3.xml"))
            assertFalse("第 4 页应删除", names.contains("ppt/slides/slide4.xml"))
            assertFalse("第 2 页的 rels 也应在", names.any { it.endsWith("slide2.xml.rels") })

            val pres = z.getInputStream(z.getEntry("ppt/presentation.xml")).readBytes().toString(Charsets.UTF_8)
            assertEquals("sldIdLst 里应只剩 2 条", 2, Regex("<p:sldId\\b").findAll(pres).count())
            // 被删掉的 rId 不该再出现在 rels 里
            val rels = z.getInputStream(z.getEntry("ppt/_rels/presentation.xml.rels"))
                .readBytes().toString(Charsets.UTF_8)
            assertFalse("被删页的关系应一并移除", rels.contains("slides/slide2.xml"))
            assertTrue("保留页的关系还在", rels.contains("slides/slide1.xml"))
        }
    }

    @Test
    fun xlsxKeepsOnlySelectedSheets() {
        val src = File(samples, "样例数据.xlsx")
        assertTrue("样例 xlsx 不存在", src.exists())

        val dst = File(out, "keep13.xlsx")
        Opc.fromFile(src).use { opc -> dst.outputStream().use { OfficeTrim.saveXlsx(opc, intArrayOf(0, 2), it) } }

        ZipFile(dst).use { z ->
            val wb = z.getInputStream(z.getEntry("xl/workbook.xml")).readBytes().toString(Charsets.UTF_8)
            assertEquals("sheets 里应只剩 2 条", 2, Regex("<sheet\\b[^>]*?/>").findAll(wb).count())
            assertTrue("应保留表 1", wb.contains("销售明细") || wb.contains("sheetId=\"1\""))
            assertFalse("应删掉表 2", wb.contains("区域汇总"))

            val rels = z.getInputStream(z.getEntry("xl/_rels/workbook.xml.rels"))
                .readBytes().toString(Charsets.UTF_8)
            assertFalse("被删表的关系应一并移除", rels.contains("worksheets/sheet2.xml"))
            // calcChain 整份丢掉：它对不上被删的表，Excel 会因此报修复
            val names = z.entries().asSequence().map { it.name }.toList()
            assertFalse("calcChain 应移除", names.contains("xl/calcChain.xml"))
        }
    }

    /** 只留一页也必须合法（页列表不能删空）。 */
    @Test
    fun pptxSingleSlideStillValid() {
        val dst = File(out, "only2.pptx")
        Opc.fromFile(File(samples, "样例演示.pptx")).use { opc ->
            dst.outputStream().use { OfficeTrim.savePptx(opc, intArrayOf(1), it) }
        }
        ZipFile(dst).use { z ->
            val pres = z.getInputStream(z.getEntry("ppt/presentation.xml")).readBytes().toString(Charsets.UTF_8)
            assertEquals(1, Regex("<p:sldId\\b").findAll(pres).count())
            assertTrue(pres.contains("sldIdLst"))
        }
    }
}
