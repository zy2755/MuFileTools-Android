package com.mutools.filetools.core

import android.content.Context
import android.net.Uri
import java.io.Closeable
import java.io.File
import java.io.OutputStream

/**
 * 「Word 加目录」的安卓实现 —— 桌面版 [core/outline.py] + [core/toc.py] 的移植。
 *
 * 桌面版最后一步是**借 Word 算页码**（COM 打开文档、调 Fields.Add）。安卓没有 Word，
 * 所以这里改成：把 TOC **域**写进去，页码留空，用 WPS / Word 打开后按 F9
 * （或右键「更新域」）就能填上。这是唯一不依赖排版引擎的做法 ——
 * 页码取决于字体度量，任何自己算的页码都是错的。
 *
 * 只做三件事，和桌面版一一对应：
 *   1. 扫描段落（读文本、样式、字号、加粗、居中、现有大纲级别）
 *   2. 自动预判级别（编号规律 + 字形特征，跳过封面）
 *   3. 把级别写进副本 + 插入 / 刷新 TOC 域
 *
 * **只写 <w:outlineLvl>，不碰样式、字体、字号、颜色、缩进** ——
 * 屏幕上看起来一模一样，只是 Word 的目录和导航窗格从此认得这些行。
 *
 * 为什么自己扫标签而不是用 XmlPullParser：这活儿是「读偏移 + 就地改字符串」，
 * 而 XmlPullParser 只能读；而且 android.jar 里的解析器是空壳，用了就没法在纯 JVM 里跑单测。
 */
class DocxToc private constructor(private val opc: Opc) : Closeable {

    class Style(val id: String, val name: String?, val basedOn: String?, val outline: Int?)

    /** 一个段落。start/end 是它在 document.xml 里的字符区间（含 <w:p ...> 与 </w:p>）。 */
    class Para(
        val index: Int,
        val start: Int,
        val end: Int,
        val xml: String,
        val text: String,
        val styleId: String?,
        val outline: Int?,
        val sizePt: Float?,
        val bold: Boolean,
        val centered: Boolean,
        val inTable: Boolean,
    ) {
        /** 当前生效的大纲级别 1..4（0 = 正文）。 */
        var level: Int = 0

        /** 只由「编号规律」得出的级别，0 表示没有编号（封面识别靠它）。 */
        var auto: Int = 0
        var candidate: Boolean = false
    }

    val documentPart: String
    private val xml: String
    private val styles: Map<String, Style>
    val paras: List<Para>
    val hasToc: Boolean

    /** 正文中位与统计（给「正文号」判断用）。 */
    val bodySize: Float

    init {
        documentPart = officeDocumentPart(opc)
        xml = opc.text(documentPart) ?: throw PageSourceException("读不到 document.xml，可能不是标准 docx")
        styles = parseStyles(opc.text(stylesPartOf(opc, documentPart)) ?: "")
        paras = scanParagraphs(xml)
        hasToc = xml.contains("TOC \\o") || xml.contains("TOC \\") ||
            Regex("""<w:fldSimple\b[^>]*w:instr\s*=\s*"[^"]*TOC""").containsMatchIn(xml)

        bodySize = if (paras.isEmpty()) 10.5f else {
            val sizes = paras.mapNotNull { it.sizePt }.sorted()
            if (sizes.isEmpty()) 10.5f else sizes[sizes.size / 2]
        }

        guessLevels()
    }

    // ---------------------------------------------------------------- 预判（对应 outline.py）

    private fun guessLevels() {
        // 先按样式 / 段落自身的 outlineLvl 定下既有级别
        for (p in paras) {
            val byStyle = styleLevel(p.styleId)
            val lv = p.outline?.let { if (it < 9) it + 1 else 0 } ?: byStyle ?: 0
            p.level = lv.coerceIn(0, MAX_LEVEL)
        }

        // 编号规律先算一遍：它同时决定「各编号体系排第几级」
        val levels = numberingLevels()
        for (p in paras) {
            p.auto = guessByText(p.text, levels)
            p.candidate = looksLikeHeading(p)
        }

        // 封面：第一个「编号标题」之前的都不猜 —— 封面标题是 28pt 居中，
        // 字形和章标题没区别，只有「后面开始出现编号」才是正文的可靠信号
        val firstNumbered = paras.indexOfFirst { it.auto > 0 }
        val coverEnd = if (firstNumbered >= 0) firstNumbered else coverByField()
        for (i in paras.indices) {
            val p = paras[i]
            if (i < coverEnd) continue
            if (p.auto > 0) {
                p.level = minOf(p.auto, MAX_LEVEL)
                continue
            }
            if (p.level > 0) continue          // 样式已给了级别，尊重它
            val text = p.text
            if (text.isEmpty() || text.length > MAX_GUESS_LEN) continue
            if (RE_DATE_ONLY.matches(text)) continue
            if (text.last() in "。，；,;：:") continue
            val big = (p.sizePt ?: bodySize) - bodySize
            val lv = when {
                p.centered && big >= 4 -> 1
                big >= 6 -> 1
                big >= 2 && (p.bold || p.centered) -> 2
                else -> 0
            }
            if (lv > 0) p.level = lv
        }
        // 目录条目自己不是标题
        for (p in paras) if (isTocStyle(p.styleId)) p.level = 0
    }

    /** 编号体系排序：只在文档里出现过的才算一号（缺一层的文档不会整体错位）。 */
    private fun numberingLevels(): Map<String, Int> {
        val texts = paras.map { it.text }.filter { it.isNotEmpty() && it.length <= MAX_GUESS_LEN }
        val kinds = ArrayList<String>()
        if (texts.any { RE_CHAPTER.containsMatchIn(it) }) kinds += "chapter"
        if (texts.any { RE_CN_NUM.containsMatchIn(it) }) kinds += "cn_num"
        if (texts.any { RE_CN_PAREN.containsMatchIn(it) }) kinds += "cn_paren"
        return mapOf(
            "chapter" to (if ("chapter" in kinds) kinds.indexOf("chapter") + 1 else 1),
            "cn_num" to (if ("cn_num" in kinds) kinds.indexOf("cn_num") + 1 else 2),
            "cn_paren" to (if ("cn_paren" in kinds) kinds.indexOf("cn_paren") + 1 else 3),
            "arabic" to kinds.size + 1,
        )
    }

    private fun guessByText(text: String, lv: Map<String, Int>): Int {
        if (text.isEmpty()) return 0
        if (RE_SPECIAL.containsMatchIn(text)) return 1
        if (RE_CHAPTER.containsMatchIn(text)) return lv["chapter"] ?: 1
        if (RE_CN_NUM.containsMatchIn(text)) return minOf(lv["cn_num"] ?: 2, MAX_LEVEL)
        if (RE_CN_PAREN.containsMatchIn(text)) return minOf(lv["cn_paren"] ?: 3, MAX_LEVEL)
        val m = RE_ARABIC.find(text) ?: return 0
        // 级别 ≈ 编号里的段数：「1.」=1 级、「1.1」=2 级、「1.1.1」=3 级。
        // 桌面版用的是「arabic 基数 + 点数」，在「第X章 / 1.1」这种最常见的组合下会多算一层
        // （1.1 被判成 3 级），所以这里取两者较大值：既保住「1.」在章下面是 2 级，
        // 也不会让「1.1」越级。
        val dots = m.groupValues[1].count { it == '.' || it == '．' }
        return minOf(maxOf(dots + 1, lv["arabic"] ?: 1), MAX_LEVEL)
    }

    private fun looksLikeHeading(p: Para): Boolean {
        val text = p.text
        if (text.isEmpty() || text.length > MAX_GUESS_LEN) return false
        if (RE_DATE_ONLY.matches(text)) return false
        if (p.level > 0) return true
        if (p.auto > 0) return true
        if ((p.sizePt ?: bodySize) - bodySize >= 2 && text.length <= 30) return true
        return p.bold && text.length <= 20
    }

    /**
     * 封面兜底识别（没有编号标题时）：开头 60 段里出现 2 条以上
     * 「课程名称：」「学 院：」这种报名表字段，就算封面，之后再吃掉紧跟的日期行。
     */
    private fun coverByField(): Int {
        val head = paras.take(COVER_SCAN)
        val hits = head.count { RE_COVER_FIELD.containsMatchIn(it.text) }
        if (hits < 2) return 0
        val lastHit = head.indexOfLast { RE_COVER_FIELD.containsMatchIn(it.text) }
        var end = lastHit + 1
        for (i in lastHit + 1 until paras.size) {
            val t = paras[i].text
            if (t.isEmpty() || RE_DATE_ONLY.matches(t)) {
                end = i + 1
                continue
            }
            break
        }
        return end
    }

    // ---------------------------------------------------------------- 写回

    /**
     * 生成新文档：把 [marks]（{段落 index: 级别}，0=显式设为正文）写进去，
     * 再插入（或刷新）TOC 域。原文件一个字节都不动。
     */
    fun write(
        marks: Map<Int, Int>,
        maxLevel: Int,
        withTitle: Boolean,
        pageBreak: Boolean,
        out: OutputStream,
    ) {
        var doc = xml
        val delta = IntArray(paras.size)

        // 从后往前改：后面的改动不影响前面段落的偏移
        for (i in paras.indices.reversed()) {
            val p = paras[i]
            val want = marks[i] ?: continue
            val replaced = setOutline(p.xml, want) ?: continue
            if (replaced == p.xml) continue
            doc = doc.substring(0, p.start) + replaced + doc.substring(p.end)
            delta[i] = replaced.length - p.xml.length
        }

        if (hasToc) {
            doc = refreshToc(doc, maxLevel)
        } else {
            // 锚点：第一个编号标题；没有编号就用封面之后第一个被标记的段落
            val firstNumbered = paras.indexOfFirst { it.auto > 0 }
            val coverEnd = if (firstNumbered >= 0) firstNumbered else coverByField()
            var anchor = firstNumbered
            if (anchor < 0) {
                anchor = paras.indexOfFirst { it.index >= coverEnd && (marks[it.index] ?: 0) > 0 }
            }
            if (anchor < 0) anchor = paras.indexOfFirst { (marks[it.index] ?: 0) > 0 }
            if (anchor >= 0) {
                var insertAt = paras[anchor].start
                for (k in 0 until anchor) insertAt += delta[k]
                val block = buildTocBlock(maxLevel, withTitle, pageBreak)
                doc = doc.substring(0, insertAt) + block + doc.substring(insertAt)
            }
        }

        val replace = HashMap<String, ByteArray>()
        replace[documentPart] = doc.toByteArray(Charsets.UTF_8)
        opc.repack(out, replace = replace)
    }

    /** 已有目录：只改收录层级 + 打上 dirty（让 Word 打开时提示更新域），位置一个字符不动。 */
    private fun refreshToc(src: String, maxLevel: Int): String {
        var out = Regex("""(<w:instrText[^>]*>)([^<]*)</w:instrText>""").replace(src) { m ->
            val body = m.groupValues[2]
            if (!body.trimStart().startsWith("TOC", ignoreCase = true)) m.value
            else "${m.groupValues[1]}$INSTR_PREFIX$maxLevel$INSTR_SUFFIX</w:instrText>"
        }
        // fldChar begin 上加 dirty="true"：不 dirty 的话 Word 会认为目录是最新的，不重算
        out = Regex("""<w:fldChar\b([^>]*w:fldCharType\s*=\s*"begin"[^>]*?)(\s*/)?>""").replace(out) { m ->
            val attrs = m.groupValues[1]
            if (attrs.contains("w:dirty")) m.value
            else "<w:fldChar$attrs w:dirty=\"true\"/>"
        }
        return out
    }

    private fun buildTocBlock(maxLevel: Int, withTitle: Boolean, pageBreak: Boolean): String {
        val sb = StringBuilder()
        if (withTitle) {
            sb.append("<w:p><w:pPr>")
            if (pageBreak) sb.append("<w:pageBreakBefore/>")
            sb.append("<w:jc w:val=\"center\"/></w:pPr>")
            sb.append("<w:r><w:rPr><w:b/><w:sz w:val=\"32\"/></w:rPr><w:t>目录</w:t></w:r></w:p>")
        }
        // 目录域：begin → instrText → separate → 占位提示 → end
        sb.append("<w:p><w:r><w:fldChar w:fldCharType=\"begin\" w:dirty=\"true\"/></w:r>")
        sb.append("<w:r><w:instrText xml:space=\"preserve\"> $INSTR_PREFIX")
        sb.append(maxLevel).append(INSTR_SUFFIX)
        sb.append("</w:instrText></w:r>")
        sb.append("<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r>")
        sb.append("<w:r><w:rPr><w:color w:val=\"808080\"/></w:rPr><w:t>目录已插入，在 WPS / Word 里右键「更新域」即可生成页码</w:t></w:r>")
        sb.append("<w:r><w:fldChar w:fldCharType=\"end\"/></w:r></w:p>")
        if (withTitle && pageBreak) {
            // 目录独占一页：正文另起一页
            sb.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
        }
        return sb.toString()
    }

    /** 写 <w:outlineLvl>。level<=0 表示删掉（跟随样式）。返回新段落 XML；无需改动返回 null。 */
    private fun setOutline(paraXml: String, level: Int): String? {
        val pPrRange = blockRange(paraXml, "w:pPr") ?: return if (level <= 0) null else insertPPr(paraXml, level)
        val (ps, pe) = pPrRange
        val pPr = paraXml.substring(ps, pe)
        val selfClosing = pPr.endsWith("/>")
        val existing = Regex("""<w:outlineLvl\b[^>]*/>""").find(pPr)

        if (level <= 0) {
            if (existing == null) return null
            return paraXml.substring(0, ps) + pPr.replace(existing.value, "") + paraXml.substring(pe)
        }

        val node = "<w:outlineLvl w:val=\"${level - 1}\"/>"
        if (existing != null) {
            if (existing.value == node) return null
            return paraXml.substring(0, ps) + pPr.replace(existing.value, node) + paraXml.substring(pe)
        }
        if (selfClosing) {
            val open = pPr.dropLast(2) + ">"
            return paraXml.substring(0, ps) +
                open + node + "</w:pPr>" +
                paraXml.substring(pe)
        }
        // CT_PPrBase 是固定 sequence：outlineLvl 要排在 rPr / sectPr / pPrChange 之前
        var at = pPr.length - "</w:pPr>".length
        for (tag in listOf("w:rPr", "w:sectPr", "w:pPrChange")) {
            val i = pPr.indexOf("<$tag")
            if (i in 0 until at) at = i
        }
        val updated = pPr.substring(0, at) + node + pPr.substring(at)
        return paraXml.substring(0, ps) + updated + paraXml.substring(pe)
    }

    private fun insertPPr(paraXml: String, level: Int): String {
        val node = "<w:outlineLvl w:val=\"${level - 1}\"/>"
        // pPr 必须是 p 的第一个子元素（在 <w:p ...> 之后）
        val openEnd = paraXml.indexOf('>') + 1
        return paraXml.substring(0, openEnd) + "<w:pPr>" + node + "</w:pPr>" + paraXml.substring(openEnd)
    }

    /** 找 `<tag ...>...</tag>` 的起止；自闭合 `<tag/>` 返回其整体区间。 */
    private fun blockRange(src: String, tag: String): Pair<Int, Int>? {
        val open = Regex("<$tag(\\s[^>]*)?(/?)>").find(src) ?: return null
        if (open.groupValues[2] == "/") return open.range.first to open.range.last + 1
        val close = src.indexOf("</$tag>", open.range.last)
        if (close < 0) return null
        return open.range.first to close + "</$tag>".length
    }

    override fun close() = opc.close()

    // ---------------------------------------------------------------- 解析

    private fun styleLevel(styleId: String?): Int? {
        var id = styleId
        var depth = 0
        while (id != null && depth < 6) {
            val s = styles[id] ?: return null
            s.outline?.let { return if (it < 9) it + 1 else null }
            Regex("^(?:heading|标题)\\s*([1-9])$", RegexOption.IGNORE_CASE).find(s.name ?: "")
                ?.let { return it.groupValues[1].toInt() }
            id = s.basedOn
            depth++
        }
        return null
    }

    private fun isTocStyle(styleId: String?): Boolean {
        val name = styleId?.let { styles[it]?.name } ?: styleId ?: return false
        val flat = name.trim()
        if (flat.isEmpty()) return false
        if (Regex("^(?:toc|目录)\\s*[1-9]$", RegexOption.IGNORE_CASE).matches(flat)) return true
        return flat.lowercase() in listOf("toc heading", "toc 标题", "目录标题")
    }

    private fun parseStyles(src: String): Map<String, Style> {
        if (src.isEmpty()) return emptyMap()
        val out = HashMap<String, Style>()
        for (m in Regex("""<w:style\b[^>]*>.*?</w:style>""", RegexOption.DOT_MATCHES_ALL).findAll(src)) {
            val block = m.value
            val id = attrOf(block, "w:styleId") ?: continue
            val name = Regex("""<w:name\b[^>]*w:val\s*=\s*"([^"]*)"""").find(block)?.groupValues?.get(1)
            val basedOn = Regex("""<w:basedOn\b[^>]*w:val\s*=\s*"([^"]*)"""").find(block)?.groupValues?.get(1)
            val outline = Regex("""<w:outlineLvl\b[^>]*w:val\s*=\s*"(\d+)"""").find(block)
                ?.groupValues?.get(1)?.toIntOrNull()
            out[id] = Style(id, name, basedOn, outline)
        }
        return out
    }

    private fun scanParagraphs(src: String): List<Para> {
        val out = ArrayList<Para>()
        var pDepth = 0
        var tblDepth = 0
        var pStart = -1
        var i = 0

        while (i < src.length) {
            val lt = src.indexOf('<', i)
            if (lt < 0) break
            when {
                src.startsWith("<!--", lt) -> i = idxOrEnd(src, "-->", lt + 4)
                src.startsWith("<![CDATA[", lt) -> i = idxOrEnd(src, "]]>", lt + 9)
                src.startsWith("<?", lt) -> i = idxOrEnd(src, "?>", lt + 2)
                src.startsWith("<!", lt) -> i = idxOrEnd(src, ">", lt + 2)
                else -> {
                    val gt = tagEnd(src, lt)
                    if (gt < 0) break
                    val raw = src.substring(lt + 1, gt)
                    val closing = raw.startsWith("/")
                    val selfClose = raw.endsWith("/")
                    val name = raw.trimStart('/').substringBefore(' ').substringBefore('/').trim()
                    val local = name.substringAfterLast(':')

                    val close = closing && !selfClose
                    when (local) {
                        "p" -> {
                            if (close) {
                                if (pDepth == 1 && pStart >= 0) {
                                    val end = gt + 1
                                    out += buildPara(out.size, src, pStart, end, tblDepth > 0)
                                    pStart = -1
                                }
                                if (pDepth > 0) pDepth--
                            } else {
                                pDepth++
                                if (pDepth == 1) {
                                    if (selfClose) pDepth-- else pStart = lt
                                }
                            }
                        }
                        "tbl" -> if (close) tblDepth-- else if (!selfClose) tblDepth++
                    }
                    i = gt + 1
                }
            }
        }
        return out
    }

    private fun buildPara(index: Int, src: String, start: Int, end: Int, inTable: Boolean): Para {
        val block = src.substring(start, end)
        val pPr = blockRange(block, "w:pPr")?.let { block.substring(it.first, it.second) } ?: ""
        val styleId = Regex("""<w:pStyle\b[^>]*w:val\s*=\s*"([^"]*)"""").find(pPr)?.groupValues?.get(1)
        val outline = Regex("""<w:outlineLvl\b[^>]*w:val\s*=\s*"(\d+)"""").find(pPr)
            ?.groupValues?.get(1)?.toIntOrNull()
        val jc = Regex("""<w:jc\b[^>]*w:val\s*=\s*"([^"]*)"""").find(pPr)?.groupValues?.get(1)
        val sz = Regex("""<w:sz\b[^>]*w:val\s*=\s*"(\d+)"""").find(block)?.groupValues?.get(1)?.toIntOrNull()
        val boldTag = Regex("""<w:b\b([^>]*)/>""").find(block)
        val bold = boldTag != null && !boldTag.groupValues[1].contains("w:val=\"0\"") &&
            !boldTag.groupValues[1].contains("w:val=\"false\"")

        val text = StringBuilder()
        for (m in Regex("""<w:t(?:\s[^>]*)?>(.*?)</w:t>""", RegexOption.DOT_MATCHES_ALL).findAll(block)) {
            text.append(unescapeXml(m.groupValues[1]))
        }

        return Para(
            index = index,
            start = start,
            end = end,
            xml = block,
            text = text.toString().trim(),
            styleId = styleId,
            outline = outline,
            sizePt = sz?.let { it / 2f },
            bold = bold,
            centered = jc == "center",
            inTable = inTable,
        )
    }

    companion object {
        private const val MAX_LEVEL = 4
        private const val MAX_GUESS_LEN = 60
        private const val COVER_SCAN = 60

        private const val INSTR_PREFIX = "TOC \\o \"1-"
        private const val INSTR_SUFFIX = "\" \\h \\z \\u "

        private val RE_CHAPTER = Regex("^第\\s*[一二三四五六七八九十百零〇\\d]+\\s*[章节篇部讲]")
        private val RE_SPECIAL = Regex("^(附\\s*录|参考文献|致谢|结语|结论|内容摘要|摘\\s*要|前\\s*言|引\\s*言)")
        private val RE_ARABIC = Regex("^(\\d+(?:[.．]\\d+)*)[\\s、．.]+(?=\\S)")
        private val RE_CN_PAREN = Regex("^[（(]\\s*[一二三四五六七八九十]+\\s*[)）]")
        private val RE_CN_NUM = Regex("^[一二三四五六七八九十]+\\s*[、．.]\\s*")
        private val RE_DATE_ONLY = Regex("^[\\d\\s年月日\\-—–~～./、,，.。:：]+$")
        private val RE_COVER_FIELD = Regex(
            "^\\s*(?:课\\s*程\\s*名\\s*称|课\\s*程|作\\s*业\\s*题\\s*目|题\\s*目|论\\s*文\\s*题\\s*目|" +
                "学\\s*院|院\\s*系|系\\s*别|专\\s*业|班\\s*级|年\\s*级|团\\s*队|小\\s*组|成\\s*员|队\\s*长|" +
                "姓\\s*名|学\\s*号|性\\s*别|实\\s*践\\s*地\\s*点|实\\s*践\\s*单\\s*位|调\\s*研\\s*地\\s*点|" +
                "指\\s*导\\s*教\\s*师|指\\s*导\\s*老\\s*师|任\\s*课\\s*教\\s*师|日\\s*期|时\\s*间|" +
                "学\\s*校\\s*名\\s*称|学\\s*院\\s*名\\s*称)\\s*[:：]"
        )

        fun open(context: Context, uri: Uri): DocxToc = DocxToc(Opc.open(context, uri, ".docx"))

        fun open(file: File): DocxToc = DocxToc(Opc.fromFile(file))

        /** 绕过 XML 解析器：`_rels/.rels` 里 Type 以 officeDocument 结尾的那条关系。 */
        private fun officeDocumentPart(opc: Opc): String {
            val rels = opc.text("_rels/.rels") ?: return "word/document.xml"
            for (m in Regex("""<Relationship\b[^>]*?/?>""").findAll(rels)) {
                if (!m.value.contains("/officeDocument\"")) continue
                val t = Regex("""\bTarget\s*=\s*"([^"]*)"""").find(m.value)?.groupValues?.get(1) ?: continue
                return t.removePrefix("/")
            }
            return "word/document.xml"
        }

        /** 样式表：从 document.xml 的 rels 里找 Type 以 /styles 结尾的那条。 */
        private fun stylesPartOf(opc: Opc, documentPart: String): String {
            val relsPath = if (documentPart.contains('/'))
                documentPart.substringBeforeLast('/') + "/_rels/" + documentPart.substringAfterLast('/') + ".rels"
            else "_rels/$documentPart.rels"
            val rels = opc.text(relsPath)
            if (rels != null) {
                for (m in Regex("""<Relationship\b[^>]*?/?>""").findAll(rels)) {
                    if (!m.value.contains("/styles\"")) continue
                    val t = Regex("""\bTarget\s*=\s*"([^"]*)"""").find(m.value)?.groupValues?.get(1) ?: continue
                    return if (t.startsWith("/")) t.substring(1)
                    else documentPart.substringBeforeLast('/', "").let { if (it.isEmpty()) t else "$it/$t" }
                }
            }
            return "word/styles.xml"
        }

        private fun unescapeXml(s: String): String = s
            .replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'")
            .replace("&amp;", "&")

        private fun idxOrEnd(src: String, needle: String, from: Int): Int {
            val i = src.indexOf(needle, from)
            return if (i < 0) src.length else i + needle.length
        }

        /** 找到 `<` 对应的 `>`，跳过属性值里的引号内容。 */
        private fun tagEnd(src: String, lt: Int): Int {
            var j = lt + 1
            var quote = ' '
            while (j < src.length) {
                val c = src[j]
                if (quote != ' ') {
                    if (c == quote) quote = ' '
                } else if (c == '"' || c == '\'') {
                    quote = c
                } else if (c == '>') {
                    return j
                }
                j++
            }
            return -1
        }

        private fun attrOf(block: String, name: String): String? =
            Regex("""\b${Regex.escape(name)}\s*=\s*"([^"]*)"""").find(block)?.groupValues?.get(1)
    }
}
