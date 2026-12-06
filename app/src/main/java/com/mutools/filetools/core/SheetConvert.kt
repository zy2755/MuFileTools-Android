package com.mutools.filetools.core

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CancellationException

/**
 * 表格转换的编排层：**双向**（CSV/TSV → XLSX，XLSX/XLSM → CSV）的整条流水线。
 *
 * 干五件事，界面不用再操心：
 *  1. 按后缀判方向，开对应的读取层（[CsvTable] / [XlsxTable]）
 *  2. 转出去：正向交 [XlsxWriter]，反向交 [CsvSink]
 *  3. 起名字：`订单.csv` → `订单.xlsx`，`报表.xlsx` → `报表.csv`（多张表时 `报表_Sheet1.csv`）
 *  4. 数进度：每 [PROGRESS_STEP] 行回调一次
 *  5. 收尾：取消或失败时**把半成品删掉**，不给用户留一个打不开的文件
 *
 * 落盘两条路，界面按「有没有选输出目录」挑：
 *  · [saveToTree] —— 写进已授权的目录（SAF tree），重名自动加 (1)(2)
 *  · [saveToUri]  —— 只转一个文件时的「另存为」，目标是用户刚建的文档
 *
 * **一个 xlsx 可能产出多个 csv**（每张工作表一个），所以 [saveToTree] 返回的是
 * 列表而不是单个结果。界面的 `lastOutputs` 本来就是列表，天然支持。
 */
internal object SheetConvert {

    /** 进度回调的粒度：每 5000 行报一次，别每行都往主线程 post。 */
    const val PROGRESS_STEP = 5_000L

    /** 认这些后缀。`.txt` 放进来是因为很多导出工具把 TSV 存成 txt。 */
    private val TEXT_EXTS = setOf("csv", "tsv", "txt")

    /** 读得动的 Excel 后缀。`.xls`（BIFF8）是另一套格式，这里不做。 */
    private val EXCEL_EXTS = setOf("xlsx", "xlsm")

    /** 转换方向。 */
    enum class Dir { CSV2XLSX, XLSX2CSV }

    /** 按后缀判方向；认不出来返回 null。 */
    fun dirOf(name: String): Dir? = when (name.substringAfterLast('.', "").lowercase()) {
        in TEXT_EXTS -> Dir.CSV2XLSX
        in EXCEL_EXTS -> Dir.XLSX2CSV
        else -> null
    }

    data class Options(
        // 正向（CSV → XLSX）用的输入参数
        val encoding: String = CsvEncoding.AUTO,
        val delimiter: String = "auto",
        val header: Boolean = true,
        val infer: Boolean = true,
        // 反向（XLSX → CSV）用的输出参数
        val outEncoding: String = CsvOut.ENC_BOM,
        val outDelimiter: Char = ',',
        /** 每张工作表各出一个 CSV。关掉就只导第一张（桌面版默认开）。 */
        val allSheets: Boolean = true,
    )

    /** 反向转换的统计。正向的统计在 [XlsxWriter.Stats] 里，字段多得多。 */
    data class CsvStats(val rows: Int, val cols: Int)

    /** 一个产物。`error` 非空表示这个文件/这张表失败，其余照常继续。 */
    data class Outcome(
        val sourceName: String,
        val outName: String,
        val uri: Uri? = null,
        val stats: XlsxWriter.Stats? = null,
        /** 「128 行 × 8 列 · GBK · 逗号 ,」，界面直接显示。 */
        val detail: String = "",
        val warnings: List<String> = emptyList(),
        val error: String? = null,
        /** 反向往回导时是哪一张工作表（正向为 null）。 */
        val sheetName: String? = null,
    ) {
        val ok: Boolean get() = error == null && uri != null
    }

    /** 内部用：把"这个文件不能转"变成一次可控的返回，而不是异常穿透。 */
    private class ConvertError(message: String) : Exception(message)

    // ------------------------------------------------------------------ 命名

    /** `订单.csv` → `订单.xlsx`；`报表.xlsx` → `报表.csv`。名字里的非法字符先洗掉。 */
    fun suggestName(inputName: String): String = suggestName(inputName, dirOf(inputName))

    fun suggestName(inputName: String, dir: Dir?): String {
        val stem = Outputs.stem(Outputs.clean(inputName)).ifBlank { "表格" }
        return when (dir) {
            Dir.XLSX2CSV -> "$stem.csv"
            else -> "$stem.xlsx"
        }
    }

    /** 工作表名：沿用文件 stem，按 Excel 规则净化（≤31 字符、去 `[]:*?/\`）。 */
    fun sheetNameFor(inputName: String): String =
        XlsxWriter.safeSheetName(Outputs.stem(Outputs.clean(inputName)).ifBlank { "表格" })

    /**
     * 反向转换的输出名。多张表时带上表名，否则几张表会挤在同一个名字上打转
     * （`报表(1).csv`、`报表(2).csv` —— 谁也分不清哪张是哪张）。
     */
    private fun csvNameFor(inputName: String, sheet: String?, multi: Boolean): String {
        val stem = Outputs.stem(Outputs.clean(inputName)).ifBlank { "表格" }
        if (!multi || sheet.isNullOrBlank()) return "$stem.csv"
        val tag = Outputs.clean(sheet).take(40).ifBlank { "Sheet" }
        return "${stem}_$tag.csv"
    }

    // ------------------------------------------------------------------ 纯转换（正向）

    /**
     * CSV → XLSX，只做「读 → 写」，不碰 SAF。测试和别的入口都能直接用。
     *
     * [isActive] 返回 false 时立刻抛 [CancellationException] —— 逐个单元格检查太贵，
     * 一行一次足够灵敏。
     */
    fun write(
        out: OutputStream,
        source: CsvSource,
        inputName: String,
        opts: Options = Options(),
        onProgress: ((Long) -> Unit)? = null,
        isActive: () -> Boolean = { true },
    ): XlsxWriter.Stats {
        var rows = 0L
        try {
            val counted = source.rows().map { row ->
                if (!isActive()) throw CancellationException("已取消")
                rows++
                if (onProgress != null && rows % PROGRESS_STEP == 0L) onProgress(rows)
                row
            }
            val stats = XlsxWriter.write(
                out,
                counted,
                XlsxWriter.Options(opts.header, opts.infer, sheetNameFor(inputName)),
            )
            onProgress?.invoke(rows)
            return stats
        } finally {
            source.close()          // 序列被提前放弃时，底层流只能靠这里收
        }
    }

    // ------------------------------------------------------------------ 纯转换（反向）

    /**
     * XLSX 的第 [sheet] 张表 → CSV。
     *
     * 不关 [out] 的调用方流：[CsvSink] 关的是它自己包出来的 writer，底层流会跟着关，
     * 所以外面再包一层 `use` 也是安全的。
     */
    fun writeCsv(
        out: OutputStream,
        source: XlsxSource,
        sheet: Int,
        opts: Options = Options(),
        onProgress: ((Long) -> Unit)? = null,
        isActive: () -> Boolean = { true },
    ): CsvStats {
        val sink = CsvSink(
            out,
            CsvOut.charsetOf(opts.outEncoding),
            opts.outDelimiter,
            CsvOut.usesBom(opts.outEncoding),
        )
        var rows = 0
        var cols = 0
        try {
            for (row in source.rows(sheet)) {
                if (!isActive()) throw CancellationException("已取消")
                rows++
                if (row.size > cols) cols = row.size
                sink.row(row)
                if (onProgress != null && rows % PROGRESS_STEP == 0L) onProgress(rows.toLong())
            }
            onProgress?.invoke(rows.toLong())
        } finally {
            runCatching { sink.close() }
        }
        return CsvStats(rows, cols)
    }

    /** 转换过程中值得告诉用户的事，按重要性排好。 */
    fun warningsOf(stats: XlsxWriter.Stats): List<String> = buildList {
        if (stats.illegal > 0) {
            add("有 ${stats.illegal} 个单元格含 Excel 不允许的控制字符，已清掉")
        }
        if (stats.clipped > 0) {
            add("有 ${stats.clipped} 个单元格超过 ${XlsxWriter.MAX_CELL_TEXT} 字符，已截断")
        }
        if (stats.rowsDropped) {
            add("超过 Excel 的 $CSV_MAX_ROWS 行上限，后面的行没有转")
        }
        if (stats.rowsWithExtraCols > 0) {
            add("有 ${stats.rowsWithExtraCols} 行超过 $CSV_MAX_COLS 列，多出的列已丢弃")
        }
    }

    // ------------------------------------------------------------------ 落盘

    /**
     * 写进已授权的输出目录。重名自动加 `(1)`、`(2)`，绝不覆盖原件。
     *
     * 一个 xlsx 有多张工作表时会返回多个产物（[Options.allSheets] 控制）。
     * 取消时抛 [CancellationException]（已把半成品删掉）；其它失败返回带
     * [Outcome.error] 的结果，不影响同批的其它文件。
     */
    fun saveToTree(
        ctx: Context,
        tree: DocumentFile,
        input: Uri,
        inputName: String,
        opts: Options = Options(),
        onProgress: ((Long) -> Unit)? = null,
        isActive: () -> Boolean = { true },
    ): List<Outcome> {
        val opened = try {
            prepare(ctx, input, inputName, opts)
        } catch (e: ConvertError) {
            return listOf(Outcome(inputName, suggestName(inputName), error = e.message))
        }
        val (name, source) = opened
        return try {
            when (source) {
                is CsvSource -> listOf(toXlsx(ctx, tree, source, name, opts, onProgress, isActive))
                is XlsxSource -> toCsvs(ctx, tree, source, name, opts, onProgress, isActive)
                else -> listOf(Outcome(name, name, error = "不认识的输入"))
            }
        } finally {
            source.close()
        }
    }

    /**
     * 只转一个文件时的「另存为」：目标是用户刚在系统选择器里建好的文档。
     *
     * xlsx 有多张表时只能存第一张（一个文件对应一个目标），并明确告诉用户还有几张没导 ——
     * 静默只导一张是最糟的做法。
     */
    fun saveToUri(
        ctx: Context,
        target: Uri,
        input: Uri,
        inputName: String,
        opts: Options = Options(),
        onProgress: ((Long) -> Unit)? = null,
        isActive: () -> Boolean = { true },
    ): Outcome {
        val opened = try {
            prepare(ctx, input, inputName, opts)
        } catch (e: ConvertError) {
            return Outcome(inputName, suggestName(inputName), error = e.message)
        }
        val (name, source) = opened

        return try {
            when (source) {
                is CsvSource -> xlsxToUri(ctx, target, source, name, opts, onProgress, isActive)
                is XlsxSource -> {
                    val names = source.sheetNames
                    // 另存为只能落一个文件。第一张空、第二张有数据是常见情况
                    // （Excel 新建文件留着没删的 Sheet1），存一张空表回去纯属耍人 ——
                    // 所以往下找第一张有内容的。
                    var stats: CsvStats? = null
                    var picked = -1
                    for (i in names.indices) {
                        if (!isActive()) throw CancellationException("已取消")
                        val s = writeCsvTo(ctx, target, source, i, opts, onProgress, isActive)
                        if (s.rows > 0) {
                            stats = s
                            picked = i
                            break
                        }
                    }
                    val got = stats
                    if (got == null || picked < 0) {
                        deleteQuietly(ctx, target)
                        Outcome(
                            sourceName = name,
                            outName = suggestName(name, Dir.XLSX2CSV),
                            error = "这个文件里没有任何内容（所有工作表都是空的）",
                        )
                    } else {
                        val warnings = ArrayList<String>()
                        if (picked > 0) {
                            warnings += "前面的工作表「${names.take(picked).joinToString("」「")}」是空的，" +
                                "存的是「${names[picked]}」"
                        }
                        if (names.size > 1) {
                            warnings += "这份工作簿有 ${names.size} 张工作表，另存为只存了第一张有内容的「${names[picked]}」；" +
                                "要一张不落，请先选一个输出目录"
                        }
                        Outcome(
                            sourceName = name,
                            outName = csvNameFor(name, null, false),
                            uri = target,
                            detail = "${got.rows} 行 × ${got.cols} 列 · 工作表「${names[picked]}」",
                            sheetName = names[picked],
                            warnings = warnings,
                        )
                    }
                }
                else -> Outcome(name, name, error = "不认识的输入")
            }
        } catch (e: Exception) {
            deleteQuietly(ctx, target)
            if (e is CancellationException) throw e
            Outcome(name, suggestName(name), error = e.message ?: "转换失败")
        } finally {
            source.close()
        }
    }

    /**
     * 批量转：逐个文件走 [saveToTree]，单个失败不影响后面的。
     *
     * 取消时直接停下并返回已完成的结果（半成品已由 [saveToTree] 删掉），
     * 不抛异常 —— 界面拿到的永远是一份"转了几个、成了几个"的清单。
     */
    fun saveAll(
        ctx: Context,
        tree: DocumentFile,
        inputs: List<Pair<Uri, String>>,
        opts: Options = Options(),
        onProgress: ((index: Int, total: Int, name: String, rows: Long) -> Unit)? = null,
        isActive: () -> Boolean = { true },
    ): List<Outcome> {
        val results = ArrayList<Outcome>(inputs.size)
        inputs.forEachIndexed { index, (uri, name) ->
            if (!isActive()) return@forEachIndexed
            val outcomes = try {
                saveToTree(
                    ctx = ctx,
                    tree = tree,
                    input = uri,
                    inputName = name,
                    opts = opts,
                    onProgress = { rows -> onProgress?.invoke(index, inputs.size, name, rows) },
                    isActive = isActive,
                )
            } catch (_: CancellationException) {
                return results          // 取消：已转的保留，剩下的不碰
            } catch (e: Exception) {
                listOf(Outcome(name, suggestName(name), error = e.message ?: "转换失败"))
            }
            results += outcomes
        }
        return results
    }

    // ------------------------------------------------------------------ 内部

    /** 打开并做基本校验；不能转的情况统一抛 [ConvertError]，调用方转成 Outcome。 */
    private fun prepare(
        ctx: Context,
        input: Uri,
        inputName: String,
        opts: Options,
    ): Pair<String, SheetSource> {
        val name = inputName.ifBlank { "表格.csv" }
        val dir = dirOf(name) ?: run {
            val ext = name.substringAfterLast('.', "").lowercase()
            throw ConvertError(
                if (ext == "xls") "旧版 .xls 不支持，请先用 WPS / Excel 另存为 .xlsx"
                else "只支持 .csv / .tsv / .txt / .xlsx 这几种表格，.$ext 不行"
            )
        }

        val source = try {
            when (dir) {
                Dir.CSV2XLSX -> CsvTable.open(ctx, input, opts.encoding, opts.delimiter)
                Dir.XLSX2CSV -> XlsxTable.open(ctx, input)
            }
        } catch (e: Exception) {
            throw ConvertError(e.message ?: "打不开这个文件（可能已被移动或删除）")
        }

        // 全空还照转，只会得到一个空白文件，用户会以为工具坏了。
        // xlsx 不能在这里判：`preview` 只是**第一张**表的预览，而「第一张空、第二张有数据」
        // 是 Excel 里极常见的情况（新建文件留着没删的 Sheet1）。这种要按表判断，
        // 交给导出阶段处理 —— 空表跳过，有数据的照导。
        if (source is CsvSource && (source.preview.isEmpty() || source.preview.all { it.isEmpty() })) {
            source.close()
            throw ConvertError("这个文件里没有任何内容（空文件或全是空行）")
        }
        return name to source
    }

    // ---- 正向：一个 csv → 一个 xlsx

    private fun toXlsx(
        ctx: Context,
        tree: DocumentFile,
        source: CsvSource,
        inputName: String,
        opts: Options,
        onProgress: ((Long) -> Unit)?,
        isActive: () -> Boolean,
    ): Outcome {
        val outName = suggestName(inputName, Dir.CSV2XLSX)
        val created = Outputs.uniqueIn(tree, outName)
            ?: return Outcome(inputName, outName, error = "输出目录里建不了文件（可能没有写权限）")
        val target = fixDoubledName(tree, created, outName)

        return try {
            val stats = writeTo(ctx, target.uri, source, inputName, opts, onProgress, isActive)
            Outcome(
                sourceName = inputName,
                outName = target.name ?: outName,
                uri = target.uri,
                stats = stats,
                detail = "${stats.rows} 行 × ${stats.cols} 列 · ${source.encodingLabel} · ${source.delimiterLabel}",
                warnings = warningsOf(stats),
            )
        } catch (e: Exception) {
            runCatching { target.delete() }        // 不留半个文件
            if (e is CancellationException) throw e
            Outcome(inputName, outName, error = e.message ?: "转换失败")
        }
    }

    private fun xlsxToUri(
        ctx: Context,
        target: Uri,
        source: CsvSource,
        inputName: String,
        opts: Options,
        onProgress: ((Long) -> Unit)?,
        isActive: () -> Boolean,
    ): Outcome {
        val outName = suggestName(inputName, Dir.CSV2XLSX)
        return try {
            val stats = writeTo(ctx, target, source, inputName, opts, onProgress, isActive)
            Outcome(
                sourceName = inputName,
                outName = outName,
                uri = target,
                stats = stats,
                detail = "${stats.rows} 行 × ${stats.cols} 列 · ${source.encodingLabel} · ${source.delimiterLabel}",
                warnings = warningsOf(stats),
            )
        } catch (e: Exception) {
            deleteQuietly(ctx, target)
            if (e is CancellationException) throw e
            Outcome(inputName, outName, error = e.message ?: "转换失败")
        }
    }

    private fun writeTo(
        ctx: Context,
        target: Uri,
        source: CsvSource,
        inputName: String,
        opts: Options,
        onProgress: ((Long) -> Unit)?,
        isActive: () -> Boolean,
    ): XlsxWriter.Stats {
        val out = ctx.contentResolver.openOutputStream(target, "wt")
            ?: throw IOException("写不进输出目录")
        out.use { return write(it, source, inputName, opts, onProgress, isActive) }
    }

    // ---- 反向：一个 xlsx → 一个或多个 csv

    private fun toCsvs(
        ctx: Context,
        tree: DocumentFile,
        source: XlsxSource,
        inputName: String,
        opts: Options,
        onProgress: ((Long) -> Unit)?,
        isActive: () -> Boolean,
    ): List<Outcome> {
        val names = source.sheetNames
        val indexes = if (opts.allSheets) names.indices.toList() else listOf(0)
        val multi = indexes.size > 1
        val out = ArrayList<Outcome>(indexes.size)
        // 空表跳过，但要说一声 —— 悄悄少导一张，用户只会以为工具漏了东西
        val skipped = ArrayList<String>()

        for (index in indexes) {
            if (!isActive()) throw CancellationException("已取消")
            val sheet = names[index]
            val outName = csvNameFor(inputName, sheet, multi)

            val created = Outputs.uniqueIn(tree, outName)
            if (created == null) {
                out += Outcome(inputName, outName, error = "输出目录里建不了文件（可能没有写权限）")
                continue
            }
            val target = fixDoubledName(tree, created, outName)

            try {
                val stats = writeCsvTo(ctx, target.uri, source, index, opts, onProgress, isActive)
                if (stats.rows == 0) {
                    // 空表不值得在用户的目录里留一个只有 BOM 的文件
                    runCatching { target.delete() }
                    skipped += sheet
                    continue
                }
                val warnings = ArrayList<String>()
                if (skipped.isNotEmpty()) {
                    warnings += "工作表「${skipped.joinToString("」「")}」是空的，已跳过"
                    skipped.clear()
                }
                if (!multi && names.size > 1) {
                    warnings += "只导出了第一张表，还有 ${names.size - 1} 张没导" +
                        "（勾上「每张工作表各出一个」可以全导）"
                }
                out += Outcome(
                    sourceName = inputName,
                    outName = target.name ?: outName,
                    uri = target.uri,
                    detail = "${stats.rows} 行 × ${stats.cols} 列 · 工作表「$sheet」",
                    sheetName = sheet,
                    warnings = warnings,
                )
            } catch (e: Exception) {
                runCatching { target.delete() }
                if (e is CancellationException) throw e
                out += Outcome(inputName, outName, error = e.message ?: "转换失败")
            }
        }

        // 一张都没成，说明整份工作簿确实是空的（常见于误选的空模板）
        if (out.isEmpty()) {
            out += Outcome(
                inputName,
                suggestName(inputName, Dir.XLSX2CSV),
                error = "这个文件里没有任何内容（所有工作表都是空的）",
            )
        }
        return out
    }

    private fun writeCsvTo(
        ctx: Context,
        target: Uri,
        source: XlsxSource,
        sheet: Int,
        opts: Options,
        onProgress: ((Long) -> Unit)?,
        isActive: () -> Boolean,
    ): CsvStats {
        val out = ctx.contentResolver.openOutputStream(target, "wt")
            ?: throw IOException("写不进输出目录")
        return out.use { writeCsv(it, source, sheet, opts, onProgress, isActive) }
    }

    /**
     * 有的 provider 会自己再补一次扩展名，建出来是 `订单.xlsx.xlsx`。
     * 名字难看但文件能用，所以改名失败就算了，别把整个转换判成失败。
     */
    private fun fixDoubledName(tree: DocumentFile, target: DocumentFile, want: String): DocumentFile {
        val got = target.name ?: return target
        if (got == want || !got.startsWith(want, ignoreCase = true)) return target
        return if (target.renameTo(want)) (tree.findFile(want) ?: target) else target
    }

    private fun deleteQuietly(ctx: Context, uri: Uri) {
        runCatching {
            if (DocumentsContract.isDocumentUri(ctx, uri)) {
                DocumentsContract.deleteDocument(ctx.contentResolver, uri)
            }
        }
    }
}
