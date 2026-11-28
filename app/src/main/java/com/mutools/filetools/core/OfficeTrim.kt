package com.mutools.filetools.core

import java.io.OutputStream

/**
 * 「原文件」导出：不是渲染成图片，而是把 pptx / xlsx 整份复制一份，
 * 再把没选中的幻灯片 / 工作表摘掉 —— 母版、版式、动画、公式、样式全都原样保留。
 *
 * 做法刻意保守：只动「页列表」那一处 XML，剩下的 part 原样流式搬运（见 [Opc.repack]）。
 * 理由是一旦去优化「把孤儿图片也删掉」，就得做引用计数，稍有漏算就是打不开的文件。
 * 孤儿 part 在 OOXML 里是合法的，Office / WPS 打开时忽略、下次保存自动清掉。
 */
object OfficeTrim {

    /** `r:id="rId2"`：属性前缀不一定是 r，按「前缀 + id」认，避免误伤纯数字的 id 属性。 */
    private val REL_ID = Regex("""[A-Za-z0-9_]+:id\s*=\s*"([^"]*)"""")

    /** `Id="rId2"`（.rels 里的关系 Id，首字母大写）。 */
    private val RELS_ID = Regex("""\bId\s*=\s*"([^"]*)"""")

    /** 纯数字 id（sectionLst 的 sldId 引用）。 */
    private val NUM_ID = Regex("""\bid\s*=\s*"(\d+)"""")

    private val NAME_ATTR = Regex("""\bname\s*=\s*"([^"]*)"""")

    private val TARGET_ATTR = Regex("""\bTarget\s*=\s*"([^"]*)"""")

    private val REL_TAG = Regex("""<Relationship\b[^>]*?/?>""")

    /**
     * 解析 .rels，返回「关系 Id → part 名」，Target 已按 base 的目录解析成绝对 part 名。
     *
     * 这里刻意不用 Opc 里那套 XmlPullParser：整个 OfficeTrim 都是字符串改写，
     * 一旦掺进 XML 解析器，纯 JVM 单测就跑不了（android.jar 里的解析器是空壳）。
     */
    private fun parseRels(relsXml: String?, basePart: String): Map<String, String> {
        if (relsXml == null) return emptyMap()
        val out = HashMap<String, String>()
        val dir = basePart.substringBeforeLast('/', "")
        for (m in REL_TAG.findAll(relsXml)) {
            val tag = m.value
            if (tag.contains("TargetMode=\"External\"", ignoreCase = true)) continue
            val id = RELS_ID.find(tag)?.groupValues?.get(1) ?: continue
            val target = TARGET_ATTR.find(tag)?.groupValues?.get(1) ?: continue
            out[id] = resolvePath(dir, target)
        }
        return out
    }

    /** 主部件路径：从根 `_rels/.rels` 里 Type 以 officeDocument 结尾的那条关系取。 */
    private fun officeDocumentPart(opc: Opc, fallback: String): String {
        val xml = opc.text("_rels/.rels") ?: return fallback
        for (m in REL_TAG.findAll(xml)) {
            if (!m.value.contains("/officeDocument\"")) continue
            val target = TARGET_ATTR.find(m.value)?.groupValues?.get(1) ?: continue
            return resolvePath("", target)
        }
        return fallback
    }

    private fun resolvePath(dir: String, target: String): String {
        if (target.startsWith("/")) return target.substring(1)
        val stack = ArrayList<String>()
        dir.split('/').forEach { if (it.isNotEmpty()) stack += it }
        target.split('/').forEach { seg ->
            when (seg) {
                "", "." -> {}
                ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                else -> stack += seg
            }
        }
        return stack.joinToString("/")
    }

    // ------------------------------------------------------------------ PPTX

    /**
     * 只保留 keep 里的幻灯片（0 基，按原顺序输出）。
     * 同时清掉 `p14:sectionLst` 里指向被删页的条目 —— 那个引用悬空的话 PowerPoint 会报修复。
     */
    fun savePptx(opc: Opc, keep: IntArray, out: OutputStream) {
        val main = officeDocumentPart(opc, "ppt/presentation.xml")
        var xml = opc.text(main) ?: throw PageSourceException("读不到演示文稿结构，可能不是标准 pptx")
        val relsPath = opc.relsPathOf(main)
        val relsXml = opc.text(relsPath)
        val slideParts = parseRels(relsXml, main)
        val keepSet = keep.toHashSet()

        val dropRelIds = HashSet<String>()
        val dropNumIds = HashSet<String>()

        // 页列表：带 r:id 的 sldId 才是「第几页」，不带的是 sectionLst 里的引用
        var pageIndex = 0
        for (m in Regex("""<([A-Za-z0-9_]*:)?sldId\b[^>]*?/>""").findAll(xml).toList()) {
            val frag = m.value
            val rid = REL_ID.find(frag)?.groupValues?.get(1)
            if (rid != null) {
                val idx = pageIndex++
                if (idx !in keepSet) dropRelIds += rid
            } else {
                NUM_ID.find(frag)?.groupValues?.get(1)?.let { dropNumIds += it }
            }
        }
        if (pageIndex == 0) throw PageSourceException("这份 pptx 里找不到幻灯片列表")

        // 从 sldIdLst 里摘掉未选中的条目（片段带唯一 id，逐个替换安全）
        for (m in Regex("""<([A-Za-z0-9_]*:)?sldId\b[^>]*?/>""").findAll(xml).toList()) {
            val frag = m.value
            val rid = REL_ID.find(frag)?.groupValues?.get(1)
            val num = NUM_ID.find(frag)?.groupValues?.get(1)
            val drop = if (rid != null) rid in dropRelIds else num != null && num in dropNumIds
            if (drop) xml = xml.replace(frag, "")
        }

        // 被删页对应的 slide part + 它自己的 .rels
        val dropParts = HashSet<String>()
        for (rid in dropRelIds) {
            val target = slideParts[rid] ?: continue
            dropParts += target
            dropParts += opc.relsPathOf(target)
        }

        val replace = HashMap<String, ByteArray>()
        replace[main] = xml.toByteArray(Charsets.UTF_8)
        relsXml?.let { original ->
            if (dropRelIds.isNotEmpty()) {
                var newRels = original
                for (m in Regex("""<Relationship\b[^>]*?/?>""").findAll(original).toList()) {
                    val id = RELS_ID.find(m.value)?.groupValues?.get(1)
                    if (id != null && dropRelIds.contains(id)) {
                        newRels = newRels.replace(m.value, "")
                    }
                }
                replace[relsPath] = newRels.toByteArray(Charsets.UTF_8)
            }
        }

        opc.repack(out, drop = { it in dropParts }, replace = replace)
    }

    // ------------------------------------------------------------------ XLSX

    /**
     * 只保留 keep 里的工作表（0 基，按原顺序输出）。
     *
     * 除了 sheets 列表，还要擦掉两处「指向被删表」的残留，否则 Excel 一打开就提示
     * 「发现不可读取的内容」：
     *  - `calcChain.xml`（计算链，按表索引记着每个公式格）；
     *  - `definedNames` 里的打印区域 / 筛选范围（形如 `'成绩'!$A$1:$D$9`）。
     */
    fun saveXlsx(opc: Opc, keep: IntArray, out: OutputStream) {
        val main = officeDocumentPart(opc, "xl/workbook.xml")
        var xml = opc.text(main) ?: throw PageSourceException("读不到工作簿结构，可能不是标准 xlsx")
        val relsPath = opc.relsPathOf(main)
        val relsXml = opc.text(relsPath)
        val sheetParts = parseRels(relsXml, main)
        val keepSet = keep.toHashSet()
        val contentTypesPart = "[Content_Types].xml"
        val contentTypes = opc.text(contentTypesPart)

        // <sheets><sheet name=".." sheetId="1" r:id="rId1"/></sheets>
        val block = Regex("""<((?:[A-Za-z0-9_]+:)?)sheets\b[^>]*>(.*?)</\1sheets>""", RegexOption.DOT_MATCHES_ALL)
            .find(xml) ?: throw PageSourceException("这份 xlsx 里找不到工作表列表")
        val prefix = block.groupValues[1]
        val body = block.groupValues[2]
        val tags = Regex("<" + Regex.escape(prefix) + """sheet\b[^>]*?/>""").findAll(body).toList()
        if (tags.isEmpty()) throw PageSourceException("这份 xlsx 里找不到工作表")

        val dropRelIds = HashSet<String>()
        val dropNames = ArrayList<String>()
        val kept = StringBuilder()
        tags.forEachIndexed { i, m ->
            val rid = REL_ID.find(m.value)?.groupValues?.get(1)
            if (i in keepSet) {
                kept.append(m.value)
            } else {
                rid?.let { dropRelIds += it }
                NAME_ATTR.find(m.value)?.groupValues?.get(1)?.let { dropNames += unescape(it) }
            }
        }
        xml = xml.replace(block.value, "<${prefix}sheets>${kept}</${prefix}sheets>")

        // 定义名称里引用被删表的条目
        if (dropNames.isNotEmpty()) {
            val defName = Regex("""<((?:[A-Za-z0-9_]+:)?)definedName\b[^>]*>(.*?)</\1definedName>""", RegexOption.DOT_MATCHES_ALL)
            for (m in defName.findAll(xml).toList()) {
                val ref = unescape(m.groupValues[2])
                if (dropNames.any { ref.contains("'$it'!") || ref.contains("$it!") }) {
                    xml = xml.replace(m.value, "")
                }
            }
        }

        val dropParts = HashSet<String>()
        for (rid in dropRelIds) {
            val target = sheetParts[rid] ?: continue
            dropParts += target
            dropParts += opc.relsPathOf(target)
        }

        val replace = HashMap<String, ByteArray>()
        replace[main] = xml.toByteArray(Charsets.UTF_8)

        relsXml?.let { original ->
            var newRels = original
            for (m in Regex("""<Relationship\b[^>]*?/?>""").findAll(original).toList()) {
                val id = RELS_ID.find(m.value)?.groupValues?.get(1)
                val isCalcChain = m.value.contains("/calcChain\"")
                if ((id != null && dropRelIds.contains(id)) || isCalcChain) {
                    newRels = newRels.replace(m.value, "")
                }
            }
            if (newRels != original) replace[relsPath] = newRels.toByteArray(Charsets.UTF_8)
        }

        // 计算链整份丢掉（Excel 会自动重建），连同 Content_Types 里的声明一起擦
        if (opc.has("xl/calcChain.xml")) {
            dropParts += "xl/calcChain.xml"
            val ct = contentTypes
            if (ct != null) {
                val cleaned = Regex("""<Override\b[^>]*PartName\s*=\s*"/xl/calcChain\.xml"[^>]*/>""")
                    .replace(ct, "")
                if (cleaned != ct) replace[contentTypesPart] = cleaned.toByteArray(Charsets.UTF_8)
            }
        }

        opc.repack(out, drop = { it in dropParts }, replace = replace)
    }

    private fun unescape(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&amp;", "&")
}
