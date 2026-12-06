package com.mutools.filetools.core

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CancellationException

/**
 * 表格转换的编排层：CSV / TSV → XLSX 的整条流水线。
 *
 * 干四件事，界面不用再操心：
 *  1. 嗅探（交给 [CsvTable]）→ 转换成 xlsx（交给 [XlsxWriter]）→ 落盘（交给 [Outputs]）
 *  2. 取名字：`订单.csv` → `订单.xlsx`，工作表名沿用文件名并净化
 *  3. 数进度：每 [PROGRESS_STEP] 行回调一次，界面拿去刷进度条
 *  4. 收尾：取消或失败时**把半成品删掉**，不给用户留一个打不开的文件
 *
 * 落盘有两条路，界面按「有没有选输出目录」挑：
 *  · [saveToTree] —— 写进已授权的目录（SAF tree），重名自动加 (1)(2)
 *  · [saveToUri]  —— 只转一个文件时的「另存为」，目标是用户刚建的文档
 *
 * 注意 [CsvSource] 的流不会自己关：中途取消或命中行数上限时，Kotlin 的 Sequence
 * 被放弃，生成器里的 finally 不执行。所以这里所有路径都在 finally 里调 [CsvSource.close]。
 */
internal object SheetConvert {

    /** 进度回调的粒度：每 5000 行报一次，别每行都往主线程 post。 */
    const val PROGRESS_STEP = 5_000L

    /** 认这些后缀。`.txt` 放进来是因为很多导出工具把 TSV 存成 txt。 */
    private val INPUT_EXTS = setOf("csv", "tsv", "txt")

    data class Options(
        val encoding: String = CsvEncoding.AUTO,
        val delimiter: String = "auto",
        val header: Boolean = true,
        val infer: Boolean = true,
    )

    /** 一个文件的转换结果。`error` 非空表示这个文件失败，其余文件照常继续。 */
    data class Outcome(
        val sourceName: String,
        val outName: String,
        val uri: Uri? = null,
        val stats: XlsxWriter.Stats? = null,
        /** 「128 行 × 8 列 · GBK · 逗号 ,」，界面直接显示。 */
        val detail: String = "",
        val warnings: List<String> = emptyList(),
        val error: String? = null,
    ) {
        val ok: Boolean get() = error == null && uri != null
    }

    /** 内部用：把"这个文件不能转"变成一次可控的返回，而不是异常穿透。 */
    private class ConvertError(message: String) : Exception(message)

    // ------------------------------------------------------------------ 命名

    /** `订单.csv` → `订单.xlsx`；名字里的非法字符先洗掉。 */
    fun suggestName(inputName: String): String {
        val stem = Outputs.stem(Outputs.clean(inputName)).ifBlank { "表格" }
        return "$stem.xlsx"
    }

    /** 工作表名：沿用文件 stem，按 Excel 规则净化（≤31 字符、去 `[]:*?/\`）。 */
    fun sheetNameFor(inputName: String): String =
        XlsxWriter.safeSheetName(Outputs.stem(Outputs.clean(inputName)).ifBlank { "表格" })

    // ------------------------------------------------------------------ 纯转换

    /**
     * 只做「读 → 写」，不碰 SAF。测试和以后别的入口（比如分享进来的文件）都能直接用。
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
     * 取消时抛 [CancellationException]（已把半成品删掉）；其它失败返回带 [Outcome.error] 的结果。
     */
    fun saveToTree(
        ctx: Context,
        tree: DocumentFile,
        input: Uri,
        inputName: String,
        opts: Options = Options(),
        onProgress: ((Long) -> Unit)? = null,
        isActive: () -> Boolean = { true },
    ): Outcome {
        val (name, source) = try {
            prepare(ctx, input, inputName, opts)
        } catch (e: ConvertError) {
            return Outcome(inputName, suggestName(inputName), error = e.message)
        }

        val outName = suggestName(name)
        val created = Outputs.uniqueIn(tree, outName)
            ?: return Outcome(name, outName, error = "输出目录里建不了文件（可能没有写权限）")
        val target = fixDoubledName(tree, created, outName)

        return try {
            val stats = writeTo(ctx, target.uri, source, name, opts, onProgress, isActive)
            Outcome(
                sourceName = name,
                outName = target.name ?: outName,
                uri = target.uri,
                stats = stats,
                detail = detailOf(source, stats),
                warnings = warningsOf(stats),
            )
        } catch (e: Exception) {
            runCatching { target.delete() }        // 不留半个文件
            if (e is CancellationException) throw e
            Outcome(name, outName, error = e.message ?: "转换失败")
        } finally {
            source.close()
        }
    }

    /**
     * 只转一个文件时的「另存为」：目标是用户刚在系统选择器里建好的文档。
     *
     * 失败或取消同样会把空文档删掉 —— 否则用户相册/文档里会多一个 0 字节的 xlsx。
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
        val (name, source) = try {
            prepare(ctx, input, inputName, opts)
        } catch (e: ConvertError) {
            return Outcome(inputName, suggestName(inputName), error = e.message)
        }
        val outName = suggestName(name)

        return try {
            val stats = writeTo(ctx, target, source, name, opts, onProgress, isActive)
            Outcome(
                sourceName = name,
                outName = outName,
                uri = target,
                stats = stats,
                detail = detailOf(source, stats),
                warnings = warningsOf(stats),
            )
        } catch (e: Exception) {
            deleteQuietly(ctx, target)
            if (e is CancellationException) throw e
            Outcome(name, outName, error = e.message ?: "转换失败")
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
            val outcome = try {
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
                Outcome(name, suggestName(name), error = e.message ?: "转换失败")
            }
            results += outcome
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
    ): Pair<String, CsvSource> {
        val name = inputName.ifBlank { "表格.csv" }
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in INPUT_EXTS) {
            throw ConvertError("只支持 CSV / TSV 文本表格，.$ext 这个格式不行")
        }

        val source = try {
            CsvTable.open(ctx, input, opts.encoding, opts.delimiter)
        } catch (e: Exception) {
            throw ConvertError(e.message ?: "打不开这个文件（可能已被移动或删除）")
        }

        // 全空还照转，只会得到一个空白表格，用户会以为工具坏了
        if (source.preview.isEmpty() || source.preview.all { it.isEmpty() }) {
            throw ConvertError("这个文件里没有任何内容（空文件或全是空行）")
        }
        return name to source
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

    private fun detailOf(source: CsvSource, stats: XlsxWriter.Stats): String =
        "${stats.rows} 行 × ${stats.cols} 列 · ${source.encodingLabel} · ${source.delimiterLabel}"
}
