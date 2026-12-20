package com.mutools.filetools

import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mutools.filetools.databinding.ActivityMainBinding
import com.mutools.filetools.core.Outputs
import com.mutools.filetools.ui.ExtractPage
import com.mutools.filetools.ui.IcoPage
import com.mutools.filetools.ui.ImageBatchPage
import com.mutools.filetools.ui.PdfToolPage
import com.mutools.filetools.ui.SheetConvPage
import com.mutools.filetools.ui.ToolDef
import com.mutools.filetools.ui.ToolGridAdapter
import com.mutools.filetools.ui.WordTocPage
import com.mutools.filetools.util.Prefs

/**
 * 主壳（工具箱风格，对应参考截图的「全部工具」页）：
 * 居中标题栏 + 分类标签 + 工具网格 → 点卡片进工具子页（带返回栏）。
 * 工具注册制：tools 列表里登记即可新增工具（后续 Word/Excel/PPT 引擎在此接入）。
 */
class MainActivity : AppCompatActivity(), Host {

    private lateinit var binding: ActivityMainBinding
    private var extractPage: ExtractPage? = null
    private var icoPage: IcoPage? = null
    private var pdfToolPage: PdfToolPage? = null
    private var wordTocPage: WordTocPage? = null
    private var imageBatchPage: ImageBatchPage? = null
    private var sheetConvPage: SheetConvPage? = null
    private lateinit var toolAdapter: ToolGridAdapter

    /** 工具 id → 子页根视图，切页时统一显示/隐藏（新增工具只要往这里登记）。 */
    private val toolViews = HashMap<String, View>()
    private var currentTool: String? = null

    private val tools: List<ToolDef> = listOf(
        ToolDef(
            "extract", "页面提取", "文档处理",
            R.drawable.ic_tool_extract, R.color.tile_blue, R.color.tile_blue_soft,
            "PDF / PPTX / XLSX 抽页，导出图片或 PDF",
        ) { showTool("extract", "页面提取") },
        ToolDef(
            "pdf", "PDF 工具箱", "文档处理",
            R.drawable.ic_tool_pdf, R.color.tile_red, R.color.tile_red_soft,
            "合并 · 拆分 · 旋转 · 加密 · 移除加密 · 页码",
        ) { showTool("pdf", "PDF 工具箱") },
        ToolDef(
            "word", "Word 加目录", "文档处理",
            R.drawable.ic_tool_toc, R.color.tile_purple, R.color.tile_purple_soft,
            "识别标题层级，生成目录并写回文档",
        ) { showTool("word", "Word 加目录") },
        ToolDef(
            "sheet", "表格转换", "文档处理",
            R.drawable.ic_tool_sheet, R.color.tile_green, R.color.tile_green_soft,
            "CSV / TSV 与 XLSX 互转",
        ) { showTool("sheet", "表格转换") },
        ToolDef(
            "ico", "图片转 ICO", "图片处理",
            R.drawable.ic_tool_ico, R.color.tile_orange, R.color.tile_orange_soft,
            "一张图生成多尺寸图标",
        ) { showTool("ico", "图片转 ICO") },
        ToolDef(
            "batch", "图片批量处理", "图片处理",
            R.drawable.ic_tool_batch, R.color.tile_teal, R.color.tile_teal_soft,
            "批量改格式、压体积",
        ) { showTool("batch", "图片批量处理") },
    )

    // ------------------------------------------------------------ 选择器路由

    private val pdfPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) extractPage?.onDocsAdded(uris)
    }
    private val pdfToolPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) pdfToolPage?.onPdfsAdded(uris)
    }
    private val docxPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { wordTocPage?.onDocPicked(it) }
        }
    private val imagesPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) imageBatchPage?.onImagesAdded(uris)
    }
    private val imagePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { icoPage?.onImagePicked(it) }
    }

    /**
     * CSV 选择器。
     *
     * 列了这么多种 MIME，是因为「.csv 到底是什么类型」各 ROM 答得不一样：
     * 有的报 text/csv，有的报 text/plain，少数报 application/octet-stream。
     * 只写 text/csv 的话，某些机器上文件会是灰的、根本点不中。
     */
    private val csvPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) sheetConvPage?.onFilesAdded(uris)
    }
    private val galleryPicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            result.data?.data?.let { uri -> icoPage?.onImagePicked(uri) }
        }
    private val treePicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            Prefs.setOutTree(this, uri.toString())
            extractPage?.onTreeChanged()
            pdfToolPage?.onTreeChanged()
            wordTocPage?.onTreeChanged()
            imageBatchPage?.onTreeChanged()
            sheetConvPage?.onTreeChanged()
        }
    }

    private var createCallback: ((Uri?) -> Unit)? = null
    private val createPdf = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { u ->
        createCallback?.invoke(u); createCallback = null
    }
    private val createPng = registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { u ->
        createCallback?.invoke(u); createCallback = null
    }
    private val createJpg = registerForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { u ->
        createCallback?.invoke(u); createCallback = null
    }
    private val createIco = registerForActivityResult(ActivityResultContracts.CreateDocument("image/x-icon")) { u ->
        createCallback?.invoke(u); createCallback = null
    }
    private val createXlsx =
        registerForActivityResult(ActivityResultContracts.CreateDocument(Outputs.MIME_XLSX)) { u ->
            createCallback?.invoke(u); createCallback = null
        }
    private val createCsv =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { u ->
            createCallback?.invoke(u); createCallback = null
        }

    /**
     * 未知类型的兜底。
     *
     * 这里以前是 `else -> createIco`：xlsx 会被建出来一个 `.ico` 后缀的文档，
     * 而且**不报错** —— 用户拿到一个名字对、扩展名错、双击打不开的文件。
     * 现在未知类型走通用 MIME，名字仍由调用方给的 suggestedName 决定。
     */
    private val createAny =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { u ->
            createCallback?.invoke(u); createCallback = null
        }

    override fun pickDocs() = pdfPicker.launch(com.mutools.filetools.core.PageSources.MIME_TYPES)

    override fun pickPdfs() = pdfToolPicker.launch(arrayOf("application/pdf"))

    override fun pickDocx() = docxPicker.launch(
        arrayOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document")
    )

    /** 相册优先：DocumentsUI 在很多国产 ROM 上看不到相册图片。 */
    override fun pickImage() {
        galleryPicker.launch(Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI))
    }

    /** 文件选择器兜底（相册之外/其他应用的图片）。 */
    override fun pickImageFile() = imagePicker.launch(arrayOf("image/*"))

    override fun pickImages() = imagesPicker.launch(arrayOf("image/*"))

    override fun pickCsv() = csvPicker.launch(
        arrayOf(
            "text/csv",
            "text/comma-separated-values",
            "text/tab-separated-values",
            "text/plain",
            "application/csv",
            // 反向转换要能选到 xlsx。有些 ROM（HyperOS 实测）会整体忽略多 MIME，
            // 图片照样能选进来 —— 所以真正的拦截靠 SheetConvPage 里的后缀校验
            Outputs.MIME_XLSX,
            "application/vnd.ms-excel",
            "application/octet-stream",
        )
    )

    override fun pickTree() = treePicker.launch(null)

    override fun launchCreate(mime: String, suggestedName: String, onCreated: (Uri?) -> Unit) {
        createCallback = onCreated
        when (mime) {
            "application/pdf" -> createPdf.launch(suggestedName)
            "image/png" -> createPng.launch(suggestedName)
            "image/jpeg" -> createJpg.launch(suggestedName)
            "image/x-icon" -> createIco.launch(suggestedName)
            Outputs.MIME_XLSX -> createXlsx.launch(suggestedName)
            "text/csv" -> createCsv.launch(suggestedName)
            else -> createAny.launch(suggestedName)
        }
    }

    // ------------------------------------------------------------ 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Android 15 对 targetSdk 35 强制 edge-to-edge：自己避让系统栏，
        // 否则标题栏会顶进状态栏、底部导航会被手势条压住
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.updatePadding(top = bars.top, bottom = maxOf(bars.bottom, ime.bottom))
            insets
        }

        extractPage = ExtractPage(this, this, binding.toolContainer)
        icoPage = IcoPage(this, this, binding.toolContainer)
        pdfToolPage = PdfToolPage(this, this, binding.toolContainer)
        wordTocPage = WordTocPage(this, this, binding.toolContainer)
        imageBatchPage = ImageBatchPage(this, this, binding.toolContainer)
        sheetConvPage = SheetConvPage(this, this, binding.toolContainer)

        extractPage?.let { toolViews["extract"] = it.binding.root }
        icoPage?.let { toolViews["ico"] = it.binding.root }
        pdfToolPage?.let { toolViews["pdf"] = it.binding.root }
        wordTocPage?.let { toolViews["word"] = it.binding.root }
        imageBatchPage?.let { toolViews["batch"] = it.binding.root }
        sheetConvPage?.let { toolViews["sheet"] = it.binding.root }
        toolViews.values.forEach { it.visibility = View.GONE }

        toolAdapter = ToolGridAdapter(tools) { def -> showTool(def.id, def.label) }
        binding.gridTools.layoutManager = GridLayoutManager(this, 2)
        val gap = (6 * resources.displayMetrics.density).toInt()
        binding.gridTools.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                outRect.set(gap, gap, gap, gap)
            }
        })
        binding.gridTools.adapter = toolAdapter

        binding.tabAll.isSelected = true
        binding.tabAll.setOnClickListener { pickCategory(null) }
        binding.tabImages.setOnClickListener { pickCategory("图片处理") }
        binding.tabDocs.setOnClickListener { pickCategory("文档处理") }

        binding.btnBack.setOnClickListener { showHome() }
        binding.btnToolAction.setOnClickListener {
            when (currentTool) {
                "pdf" -> pdfToolPage?.clearDocs()
                "extract" -> extractPage?.clearDocs()
                "word" -> wordTocPage?.clearDocs()
                "sheet" -> sheetConvPage?.clearDocs()
                "batch" -> imageBatchPage?.clearDocs()
            }
        }
        binding.btnTheme.setOnClickListener { cycleTheme() }
        applyTheme(Prefs.themeMode(this))

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.toolLayer.visibility == View.VISIBLE) {
                    if (dismissCurrentResult()) return
                    showHome()
                } else finish()
            }
        })

        if (savedInstanceState != null) {
            extractPage?.restore(savedInstanceState)
            icoPage?.restore(savedInstanceState)
            pdfToolPage?.restore(savedInstanceState)
            wordTocPage?.restore(savedInstanceState)
            imageBatchPage?.restore(savedInstanceState)
            sheetConvPage?.restore(savedInstanceState)
            if (savedInstanceState.getBoolean("tool_open")) {
                val id = savedInstanceState.getString("tool_id") ?: "extract"
                tools.firstOrNull { it.id == id }?.let { showTool(it.id, it.label) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        extractPage?.save(outState)
        icoPage?.save(outState)
        pdfToolPage?.save(outState)
        wordTocPage?.save(outState)
        imageBatchPage?.save(outState)
        sheetConvPage?.save(outState)
        val open = binding.toolLayer.visibility == View.VISIBLE
        outState.putBoolean("tool_open", open)
        if (open) {
            outState.putString("tool_id", currentTool ?: "extract")
            outState.putString("tool_title", binding.txtToolTitle.text.toString())
        }
    }

    override fun onDestroy() {
        extractPage?.close()
        icoPage?.close()
        pdfToolPage?.close()
        wordTocPage?.close()
        imageBatchPage?.close()
        sheetConvPage?.close()
        super.onDestroy()
    }

    // ------------------------------------------------------------ 首页 ↔ 工具页

    private fun pickCategory(cat: String?) {
        binding.tabAll.isSelected = cat == null
        binding.tabImages.isSelected = cat == "图片处理"
        binding.tabDocs.isSelected = cat == "文档处理"
        toolAdapter.filter(cat)
    }

    private fun showTool(id: String, label: String) {
        currentTool = id
        binding.homeLayer.visibility = View.GONE
        binding.toolLayer.visibility = View.VISIBLE
        binding.txtToolTitle.text = label
        val clearable = id == "pdf" || id == "extract" || id == "word" || id == "sheet" || id == "batch"
        binding.btnToolAction.visibility = if (clearable) View.VISIBLE else View.GONE
        toolViews.forEach { (k, v) -> v.visibility = if (k == id) View.VISIBLE else View.GONE }
        if (id == "pdf") pdfToolPage?.onTreeChanged()
        if (id == "word") wordTocPage?.onTreeChanged()
        if (id == "batch") imageBatchPage?.onTreeChanged()
        if (id == "sheet") sheetConvPage?.onTreeChanged()
        if (id == "extract") extractPage?.onTreeChanged()
    }

    private fun dismissCurrentResult(): Boolean = when (currentTool) {
        "pdf" -> pdfToolPage?.dismissResult() == true
        "extract" -> extractPage?.dismissResult() == true
        "word" -> wordTocPage?.dismissResult() == true
        "sheet" -> sheetConvPage?.dismissResult() == true
        "batch" -> imageBatchPage?.dismissResult() == true
        "ico" -> icoPage?.dismissResult() == true
        else -> false
    }

    private fun showHome() {
        dismissCurrentResult()
        binding.toolLayer.visibility = View.GONE
        binding.homeLayer.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------ 主题

    private fun applyTheme(mode: String) {
        AppCompatDelegate.setDefaultNightMode(
            when (mode) {
                "light" -> AppCompatDelegate.MODE_NIGHT_NO
                "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
        binding.btnTheme.text = getString(
            when (mode) {
                "light" -> R.string.theme_button_light
                "dark" -> R.string.theme_button_dark
                else -> R.string.theme_button_system
            }
        )
    }

    private fun cycleTheme() {
        val next = when (Prefs.themeMode(this)) {
            "system" -> "light"
            "light" -> "dark"
            else -> "system"
        }
        Prefs.setThemeMode(this, next)
        applyTheme(next)
        val label = when (next) {
            "light" -> "浅色"
            "dark" -> "深色"
            else -> "跟随系统"
        }
        Toast.makeText(this, "外观：$label", Toast.LENGTH_SHORT).show()
    }
}

/** 工具页需要的宿主能力（选择器/建文件），MainActivity 实现。 */
interface Host {
    fun pickDocs()
    fun pickPdfs()
    fun pickDocx()
    fun pickImage()
    fun pickImageFile()
    fun pickImages()
    fun pickCsv()
    fun pickTree()
    fun launchCreate(mime: String, suggestedName: String, onCreated: (Uri?) -> Unit)
}
