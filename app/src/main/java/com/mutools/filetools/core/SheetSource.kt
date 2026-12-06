package com.mutools.filetools.core

import java.io.Closeable

/**
 * 「一份可以转的表格」的统一视图。
 *
 * 两个方向读出来的东西形状完全不同：
 *  · [CsvSource] —— 文本 + 编码 + 分隔符，永远只有一张表；
 *  · [XlsxSource] —— 已经是结构化的值，可能有好几张工作表。
 *
 * 但界面和编排层只关心四件事：**预览长什么样、有几张表、怎么一行行流出来、怎么关掉**。
 * 抽出这一层之后，UI 里那些 `items` / 预览 / 进度条一行都不用为第二方向重写。
 */
internal interface SheetSource : Closeable {

    /** 前 [CSV_PREVIEW_ROWS] 行，界面拿去铺预览表格。 */
    val preview: List<List<String>>

    /** 预览是不是被截断了（真文件更大）。 */
    val previewTruncated: Boolean

    /** 列表里那行小字：CSV 是「UTF-8 · 逗号 ,」，XLSX 是「工作表「Sheet1」· 2 张表」。 */
    val metaLabel: String

    /** 要导出的工作表名。CSV 只有一张，名字固定是「表格」。 */
    val sheetNames: List<String>

    /**
     * 流式读第 [sheet] 张表。
     *
     * 和 [CsvSource.rows] 一样：**调用方必须在 finally 里 [close]**。Kotlin 的 Sequence
     * 被中途放弃（取消、take(n) 取够）时，生成器里的 finally 不会执行。
     */
    fun rows(sheet: Int): Sequence<List<String>>
}
