package com.mutools.filetools.core

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/**
 * DocxToc 的纯 JVM 校验：不依赖 XmlPullParser，所以能直接跑。
 * 重点看三件事 —— 能不能认出标题、写进去的 XML 还良构吗、TOC 域对不对。
 */
class DocxTocTest {

    private val samples = File("../../samples")
    private val out = File("build/tmp/docx").apply { mkdirs() }

    @Test
    fun scansHeadings() {
        val f = File(samples, "样例方案.docx")
        assertTrue("样例 docx 不存在", f.exists())
        DocxToc.open(f).use { doc ->
            assertTrue("段落不该为空", doc.paras.isNotEmpty())
            println("段落数=${doc.paras.size} 正文号=${doc.bodySize} 已有目录=${doc.hasToc}")
            doc.paras.forEach { p ->
                if (p.level > 0) println("  L${p.level} (auto=${p.auto}) ${p.text}")
            }
            assertTrue("应识别出至少一个标题", doc.paras.any { it.level > 0 })
        }
    }

    @Test
    fun writesTocAndMarks() {
        val src = File(samples, "样例方案.docx")
        val dst = File(out, "with_toc.docx")
        DocxToc.open(src).use { doc ->
            val marks = doc.paras.filter { it.level > 0 }.associate { it.index to it.level }
            assertTrue("应该有可标记的标题", marks.isNotEmpty())
            dst.outputStream().use { doc.write(marks, 3, withTitle = true, pageBreak = true, out = it) }
        }
        ZipFile(dst).use { z ->
            val bytes = z.getInputStream(z.getEntry("word/document.xml")).readBytes()
            val xml = bytes.toString(Charsets.UTF_8)
            assertTrue("应插入 TOC 域", xml.contains("TOC \\o \"1-3\""))
            assertTrue("应写入大纲级别", xml.contains("<w:outlineLvl"))
            assertTrue("应有目录标题", xml.contains(">目录<"))
            // 良构性：字符串改写最容易在这里翻车（标签拼坏、属性引号丢了）
            javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(bytes.inputStream())
            // 其它 part 一个都不能少
            assertTrue(z.getEntry("word/styles.xml") != null)
            assertTrue(z.getEntry("[Content_Types].xml") != null)
        }
        // 再打开一次：应该认得出「已有目录」
        DocxToc.open(dst).use { again ->
            assertTrue("生成的文档应被识别为已有目录", again.hasToc)
        }
    }

    @Test
    fun rewritesExistingTocLevel() {
        val src = File(samples, "样例方案.docx")
        val once = File(out, "toc_once.docx")
        val twice = File(out, "toc_twice.docx")
        DocxToc.open(src).use { doc ->
            val marks = doc.paras.filter { it.level > 0 }.associate { it.index to it.level }
            once.outputStream().use { doc.write(marks, 3, true, true, it) }
        }
        DocxToc.open(once).use { doc ->
            val marks = doc.paras.filter { it.level > 0 }.associate { it.index to it.level }
            twice.outputStream().use { doc.write(marks, 7, true, true, it) }
        }
        ZipFile(twice).use { z ->
            val xml = z.getInputStream(z.getEntry("word/document.xml")).readBytes().toString(Charsets.UTF_8)
            assertTrue("层级应被改成 1-7", xml.contains("TOC \\o \"1-7\""))
            // 不能插出第二份目录
            val n = Regex("TOC \\\\o").findAll(xml).count()
            assertTrue("目录域不该重复，实际 $n 个", n == 1)
        }
    }
}
