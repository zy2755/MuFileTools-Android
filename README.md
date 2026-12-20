# 小睦文件转换器 · Android 版（MuFileTools for Android）

桌面版 [MuFileTools](https://github.com/zy2755/MuFileTools) 的 Android 适配版：工具箱风格首页
（分类标签 + 工具图标网格，点卡片进入工具子页），界面沿用同一套浅/深色配色与中文文案。

现有 **六个工具**：页面提取 / PDF 工具箱 / Word 加目录 / 表格转换 / 图片转 ICO / 图片批量处理。

最新安装包：[Releases · v1.6.0](https://github.com/zy2755/MuFileTools-Android/releases/latest)

> 本仓库**只放安卓端**（Kotlin + Gradle，仓库根就是 Gradle 根）。
> 桌面版（Python + PyQt，带 exe 打包脚本）在 [zy2755/MuFileTools](https://github.com/zy2755/MuFileTools)。
> 两边功能对照着看，同名工具的算法思路是互相对齐的。

- **应用名**：小睦文件转换器
- **包名**：`com.mutools.filetools`
- **版本**：1.6.0（versionCode 11）
- **系统要求**：Android 8.0（API 26）及以上
- **离线应用**：不申请任何权限、不联网，文件进出全部走系统选择器（SAF / 相册）
- **界面适配**：已处理 Android 15 强制 edge-to-edge（标题栏不顶状态栏、键盘不遮输入框）

---

## 安装

1. 到 [Releases](https://github.com/zy2755/MuFileTools-Android/releases/latest) 下载
   `MuFileTools-v1.6.0-android.apk`，传到手机（微信/QQ/数据线均可）；
   —— 包本身不进仓库（`.gitignore` 排除了 `dist_android/`），想自己打一份见下面「构建」一节；
2. 点开安装。系统可能提示「未知来源应用」，允许一次即可；
3. 打开后：首页用分类标签筛选工具，点卡片进入工具子页，左上角「←」或系统返回键回首页；
   右上角按钮循环切换 **跟随系统 → 浅色 → 深色** 外观。

> **v1.6.0 全新界面改版，并把「页面提取」升级成可以合并导出。**
>
> - **全新 UI**：首页改为主题头图 + 分类胶囊 + 六个带说明的工具卡片 + 本地离线说明；
>   PDF 工具箱改为 3×2 操作按钮 + 按操作切换的选项卡片 + 固定底栏；
>   所有工具页统一卡片、分段选项与底部「处理完成」结果面板，新增「睦」字标识。
> - **合并导出**：页面提取在 PNG 长图 / JPG 长图 / PDF 文档下多了「导出方式」——
>   选「合并为一份」会按文件列表顺序把多个文件选中的内容拼成一张长图或一份 PDF。
> - **页面提取**：缩略图网格按行数自适应高度（单个工作表不再留一大块空白）；
>   文件列表每一行可单独删除某个文件，同时保留顶栏「清空」。
> - **交互细节**：全应用复选框统一为带对勾的样式；ICO 圆角 / 批量质量滑块换新样式；
>   图片转 ICO 未选图前禁用圆角与裁剪，选图后拖动百分比即时更新；修好图片来源按钮偏上。
> - **排版优化**：所有工具页底部说明统一为圆角「说明」卡片 + 分行要点，正文加大到 13sp。

> **v1.5.1 把「PDF 工具箱」补齐到六件操作，全部离线完成。**
>
> - **加密 PDF / 移除加密**：AES-256 加密后另存一份，一个密码同时作打开密码和权限密码；
>   「移除加密」现在能正常添加需要打开密码的 PDF（不再卡在读不出页数），输入密码另存无保护副本。
> - **旋转预览**：选「旋转页面」时实时预览列表第 1 个文件的第 1 页按当前角度转好的效果。
> - **添加页码**：位置（底部 / 顶部 × 居中 / 右侧）、格式（`1 / N`、仅当前页、`- 1 -`）、
>   起始页可选；预览显示整页效果并带一条页码局部放大，正式写入 12pt 矢量页码（不嵌字体）。
> - **修复**：选完输出目录后，PDF 工具箱 / Word 加目录 / 图片批量处理页面仍显示「未选择」的问题。
> - 旋转 / 拆分 / 加密等整份重写会带来一些结构体积开销（如 700K → 900K），画质与矢量内容不受影响。

> **v1.5.0 把「表格转换」做成双向：XLSX 也能转回 CSV。**
>
> - **XLSX → CSV**：抽 `sheet1.xml` 逐行解析，不引 POI、不用 DOM 整棵树 ——
>   50 万行 / 13.9MB 的工作簿实测 2.1 万行/秒，内存峰值只到 26MB。
> - **一个工作簿多张表**：默认每张表各出一个 `文件名_表名.csv`（表名超过 40 字会截断）；
>   也可以关掉开关只导第一张，此时会明确告诉你还有几张没导。
> - **空表不产生空文件**：Excel 新建文件随手留下的空 Sheet1 会被跳过，并在结果里说一声；
>   整份工作簿都是空的才报错。
> - **格式还原**：日期按单元格样式认（`2020-03-15` 而不是 `43905`）、数字不套千分位和货币符、
>   公式没有缓存值时导出 `=C2*2` 原文、布尔出 `TRUE/FALSE`、合并单元格取左上角。
> - **输出可控**：UTF-8（带/不带 BOM）/ GBK 三种编码，逗号 / Tab / 分号 / 竖线四种分隔符；
>   转义按 RFC 4180，行尾统一 CRLF（Windows Excel 双击不乱行）。
> - 修掉两处 v1.4.0 遗留问题：「输出分隔符」标签在窄屏折成两行（列宽 64→80dp）；
>   转屏后编码 / 分隔符 / 开关恢复默认值（现在连产物列表一起存进 bundle）。
>
> **v1.4.0 新增三件工具，并把「页面提取」补齐到能出原文件。**
>
> - **PDF 工具箱**：合并（多份按列表顺序拼一份）、按页数拆分（`sample_1-2.pdf` 这种带页码
>   范围的名字）、旋转（顺时针 90 / 180 / 270，叠在当前角度上）、解除密码。
>   全部是 pdfbox 的结构级操作 —— 不解码、不重绘，所以又快又不掉画质。
> - **Word 加目录**：桌面版工具三的移植。解 `.docx` 读 `document.xml`，按编号规律
>   （`第X章` / `一、` / `1.1`）+ 字形特征（比正文大、加粗、居中）预判标题，跳过封面，
>   点任意一行可以改级别，然后**只写一个 `<w:outlineLvl>`**（字体字号颜色全不碰）并插入
>   TOC 域。页码交给 WPS / Word 打开后「更新域」—— 页码取决于排版，只有排版引擎算得准。
> - **图片批量处理**：一批照片统一转格式（JPG / PNG / WEBP）、压体积（最长边 + 质量）、
>   改尺寸。带透明通道的图转 JPG 会自动铺白底。
> - **页面提取**的导出格式多了 **PPTX 原文件 / XLSX 原文件**：整份复制后只摘掉没选中的
>   页 / 表，母版、动画、公式、样式全都还在，拿到手能继续编辑。
> - 导出完成后多一个 **「分享」** 按钮，直接发微信 / QQ，不用再去文件夹里翻。
>
> **v1.3.0 新增：旧版 `.xls`（Excel 97-2003）直接提取。** 此前遇到 `.xls` 只弹一句
> 「请先另存为 .xlsx」—— 现在不用了。`.xls` 是 OLE2 复合文档里的一条 BIFF8 记录流，
> 应用自己解：复合文档（FAT 链 / 迷你流 / 目录）、BIFF8 记录（共享字符串含 CONTINUE 分片、
> XF 样式、调色板、合并单元格、公式 RPN 字节码），渲染复用 `.xlsx` 那一套表格绘制层。
> 于是「页面提取」支持 **PDF / PPTX / XLSX / XLS** 四种输入。`.ppt` 仍未支持（ESCHER
> 二进制形状树，还原度会明显不如 .pptx），仍提示另存为 `.pptx`。

> **v1.2.0 新增：PPTX 幻灯片 / XLSX 工作表提取。** 不需要装 Office，也不用联网——
> 应用自己拆 `zip` 读 OOXML：PPTX 按「幻灯片 → 版式 → 母版」三级继承拿到形状坐标与字号，
> 当固定版式画到画布上；XLSX 按「共享字符串 + 单元格样式 + 列宽行高」自己画表。
> 于是「页面提取」现在支持 **PDF（按页）/ PPTX（按幻灯片）/ XLSX（按工作表）** 三种输入，
> 导出仍是 PNG / JPG / 长图 / PDF 一套。Word 依然不做，原因见「暂不支持」。

> **v1.1.3 修复**：圆角**从来没真正生效过**（预览里一直显示直角）。
> 根因是 `Bitmap.copy()` 会把源位图的 `hasAlpha` 标志一起复制过去，而相册/相机来的
> JPEG 位图 `hasAlpha=false` —— 往里写 alpha 也没用，绘制时整张按不透明处理。
> 改为新建 ARGB 位图 + `BitmapShader` 填进圆角矩形，圆角外根本不绘制。
> 顺带给大图预览也垫上棋盘格（与桌面版一致）：白底图片的圆角切在浅色卡片上
> 本来也看不出来，棋盘格只在被切掉的四角透出，圆角大小一眼可辨。

> **v1.1.2 修复**：换用新的应用图标（白底手绘女巫），并补上 Android 8.0+ 的
> 自适应图标（`mipmap-anydpi-v26`）—— 此前只给了方形 PNG，各家启动器会自己套白底形状，
> 图标容易被切歪或加一圈白边。现在交给系统按启动器自身形状裁剪，前景与背景色均由
> `tools/make_android_icons.py` 从 `app_icon.ico` 生成。

> **v1.1.1 修复**：图片转 ICO 里**一拖圆角滑杆就闪退**。原因是 `Bitmap.copy(config, false)`
> 得到的是不可变位图，紧接着 `setPixels()` 写入抛 `IllegalStateException`；圆角为 0 时
> 函数会提前返回原图，所以只有"一拖就崩"。同时把圆角蒙版的超采样改为按尺寸自适应
> （原来 1024 图会临时分配 4096×4096 ≈ 64MB 的蒙版），并在换图时回收旧位图，
> 拖动不再累积内存。

> **从 v1.0.0 升级**：v1.0.0 是底部导航切换「页面提取 / 图片转 ICO」，v1.1.0 改成
> 「首页工具网格 + 子页返回栏」——工具数量增加后网格更好扩展（底部导航塞到 5 个就挤了），
> 功能本身没有删减。同时修掉了 v1.0.0 里标题顶进系统状态栏的问题。
> 各版本都用同一个密钥库签名，可直接覆盖安装，不用卸载。

> APK 使用 `keystore/mufiletools.keystore` 签名（开发签名）。
> 该密钥库不进仓库，详见「签名」一节；后续版本必须继续用同一个密钥库签名，
> 否则手机上无法覆盖安装。

## 功能

### 首页（工具箱风格）

居中标题 + 分类标签（全部 / 图片处理 / 文档处理）+ 4 列工具图标网格；
点工具卡进入子页（左上角「←」返回，系统返回键同效）。右上角循环切换
**跟随系统 → 浅色 → 深色** 外观。新增工具时在 `MainActivity.tools` 列表登记即可。

### 页面提取（PDF / PPTX / XLSX / XLS）

四种输入共用一套界面，区别只在「一个单位是什么」：PDF 是**页**、PPTX 是**幻灯片**、
XLSX / XLS 是**工作表**。缩略图角标直接写单位名（`第 3 页` / `销售明细`），计数显示
「已选 3 / 3 个表」，不用记当前是什么格式。

| 环节 | 说明 |
| --- | --- |
| 添加 | 「添加文件」可多选；系统选择器列出 pdf / pptx / xlsx / xls，选到 .ppt 会提示先另存为 .pptx |
| 勾选 | 网格缩略图懒加载渲染；点卡片勾选/取消，长按看大图；≤9 个单位自动全选，否则手动「全选」 |
| 导出格式 | PNG 图片 / JPG 图片 / PNG 长图 / JPG 长图 / PDF 文档 |
| 清晰度 | 100 / 150 / 200 / 300 / 600 DPI（单页超 4000 万像素会自动缩档防崩溃） |
| 文件名 | 支持前缀/后缀；输出目录重名时自动追加 `(1)`、`(2)`（与桌面版 rename 策略一致） |
| 输出位置 | 「选择目录」后记住，之后所有导出直接写入；未选目录时长图/PDF 也可以单文件「另存为」 |

- PNG/JPG：按 DPI 光栅化（白底），一个单位一张图；
- 长图：所选单位按最宽者统一宽度竖向拼接，总高超 65000px 时整体缩小（JPEG 单边上限）；
- PDF：PDF 输入用 pdfbox 重新打包选中页，**保留矢量、文字、链接**；PPTX / XLSX / XLS 输入
  没有矢量可复用，是按 DPI 渲染成位图后逐页写入 `PdfDocument`（一页一张整图）。

#### 四种输入怎么解析

| 格式 | 做法 | 已知局限 |
| --- | --- | --- |
| PDF | 系统 `PdfRenderer` 渲染 + pdfbox 取页 | —— |
| PPTX | 读 `presentation.xml` 拿页序与画布尺寸（EMU），逐页把 `p:spTree` 里的形状按 `<a:xfrm>` 画到 Canvas | 只画文本框/占位符、图片、表格、线条、组合与常见预设几何；SmartArt、图表、动画、艺术字不渲染 |
| XLSX | 读 `sheet` + `sharedStrings` + `cellXfs` 样式与 `numFmts`，按列宽行高、合并单元格、边框底纹自己画表 | 不画图表、图片、条件格式图标；公式优先用缓存值，没有缓存值时用内置极简求值器算四则与 SUM/AVERAGE/MIN/MAX/COUNT/ABS/ROUND |
| XLS | 先解 OLE2 复合文档（头 → FAT 链 → 目录 → 迷你流）取出 `Workbook` 流，再顺序扫 BIFF8 记录：`BOUNDSHEET` 定表、`SST`+`CONTINUE` 取共享字符串、`XF`/`FONT`/`FORMAT` 取样式、`LABELSST`/`NUMBER`/`RK`/`MULRK`/`FORMULA` 取单元格；渲染与 XLSX 共用同一份表格绘制层 | 同 XLSX；公式读 `FORMULA` 里的 RPN 字节码现场求值（不认识的 token 留空，不瞎猜） |

两条硬骨头都记在代码注释里，便于以后维护：

1. **PPT 的坐标和字号常常不在 slide 上**。占位符（`p:ph type/idx`）只写「我是标题」，
   真正的 `off/ext` 和字号在**版式**，甚至版式里也是空 `spPr`，还得再退到**母版**
   （`txStyles` / `titleStyle` / `bodyStyle`）。所以渲染要按「形状 → 版式 → 母版」建继承链，
   母版与版式里的占位符本身**不能画**（它们只是模板）。
2. **EMU 坐标和像素字号不能混在一个坐标系里**。画布保持 EMU（`sldSz` 动辄上亿），
   但文字排版必须先换算成像素——直接在 EMU 量级建 `StaticLayout`，字号会是几十万，
   Skia 在这个量级**一个字节都不出**（画面全白且不报错）。做法是照旧在 EMU 里算位置，
   进文字前 `c.scale(1/s, 1/s)` 抵消外层缩放，之后全按像素画。

BIFF8（`.xls`）踩到的坑同样记在注释里，都是"看起来能跑、结果全错"的那种：

1. **BOF 的记录类型永远是 `0x0809`**，"这是工作簿还是工作表"写在负载的 `dt` 里
   （+2 偏移；+0 是 `vers`）。别拿 `dt` 的值（`0x0010`）去和记录类型比 ——
   记录 `0x0040` 本身就是一条真实记录，一比就提前收工，全局区一个样式都读不到。
2. **`EXTERNSHEET` 记录开头有 2 字节 `cXTI`（条数）**，不是第一个表项。漏掉它整表错位
   2 字节，所有跨表引用（`Sheet2!A1`）全部解析失败、格子显示空白。
3. **字体索引 4 是保留槽位**，文件里没有对应的 `FONT` 记录。不在第 5 条字体前补个占位，
   从它开始所有字体都错一位 —— 表现是标题变白字（看不见）、表头变黑字。
4. **`FORMULA` 的"非数字结果"标记在 8 字节末尾**（`FF FF`），开头第 1 字节是类型
   （0 字符串 / 1 布尔 / 2 错误 / 3 空）。判在开头的话，`03 00 … FF FF` 会被当成一个
   double 读出来，得到一个无意义的小数（常常是 NaN）。
5. **公式只存 RPN 字节码，没有文本**，且未必有缓存值。`44 0200 02C0` 就是"引用 C3"。
   内置求值器按 token 走栈：四则、括号、引用/区域、3D 引用，加上
   SUM / AVERAGE / MIN / MAX / COUNT / COUNTA / ABS / INT / ROUND / MOD；
   遇到不认识的 token 直接放弃（留空），不猜。
6. **Kotlin 属性初始化顺序**：`init {}` 里用到的字段必须声明在它**之前**，
   否则执行 init 时字段还是 `null`（而且 init 里赋的值随后会被字段自己的初始值覆盖）。
   这个坑让 `sst` 与 `pendingMeta` 白读了一遍。

PDF 与 PPTX / XLSX / XLS 走同一个 `PageSource` 接口（`pageCount` / `label()` / `renderPage()` /
`exportPdf()`），界面层不感知格式；新增一种输入只要实现这个接口并在
`PageSources.open()` 里登记一行。

### PDF 工具箱

六件日常操作，全部落在 pdfbox 的结构层，不解码、不重绘：

| 操作 | 做法 |
| --- | --- |
| 合并 | `PDFMergerUtility`。每份先落到 cacheDir 临时文件再 `addSource(File)` —— `addSource(InputStream)` 会把整份读进内存，几份几十 MB 叠起来容易 OOM |
| 按页数拆分 | `Splitter().setSplitAtPage(n)`，输出名带页码范围（`sample_1-2.pdf`），写完立刻关掉那一份 |
| 旋转 | 逐页 `rotation += 角度`（叠在当前角度上，转错可以反向转回来）；界面用 `PdfRenderer` 预览列表第 1 个文件的第 1 页，改角度实时重绘 |
| 加密 | `StandardProtectionPolicy` + `AccessPermission`，AES-256；密码同时作为打开密码和权限密码，原文件不动 |
| 移除加密 | `PDDocument.load(ins, password)` + `isAllSecurityToBeRemoved = true`，原文件不动 |
| 添加页码 | `PDPageContentStream` 追加内容流，用标准 14 字体 Helvetica 画 12pt 的 `1 / N` 等页码（不嵌字体、矢量可选中）；可选起始页（前面的页不加）、位置与格式；界面用 `PdfRenderer` 预览起始页并画出页码，下方另有一条页码区域局部放大；按页面显示方向反算 `/Rotate` 与 CropBox，横倒的页面页码也是正的 |

需要打开密码的 PDF 也能先加进列表（标成「已加密」），再选「移除加密」输入密码处理。

### Word 加目录

桌面版工具三的移植，规则一一对应（见 `core/outline.py`）。桌面版最后一步借 Word 算页码，
安卓没有 Word，所以**只写 TOC 域，页码交给用户在 WPS / Word 里「更新域」**。

- **读**：不用 `XmlPullParser`，自己扫标签拿到每个 `<w:p>` 的字符区间 —— 因为这活儿是
  「读偏移 + 就地改字符串」，解析器只能读；顺带让这套逻辑能在纯 JVM 单测里跑
  （android.jar 里的解析器是空壳，用了就跑不起来）。
- **猜**：编号规律（`第X章` / `一、` / `（四）` / `1.1.1`）+ 字形特征（比正文大、加粗、居中）。
  编号体系的层级**按文档里实际出现的排**，不是硬编码 —— 有「第一章」的文档里 `一、` 是二级，
  没有章的就是一级。
- **封面**：第一个编号标题之前的一律不猜。封面大标题是 28pt 居中，字形和章标题没区别，
  只有「后面开始出现编号」才是正文的可靠信号；文档一个编号都没有时，退回
  「开头出现 ≥2 条『课程名称：』『学 院：』字段行」的判据。
- **写**：只写 `<w:outlineLvl>`（`val` 0..3 对应 1..4 级），位置按 CT_PPrBase 的固定顺序
  排在 `rPr` / `sectPr` 之前。字体、字号、颜色、缩进、行距一个都不碰。
- **已插过目录**：只改 `instrText` 里的收录层级，并给 `fldChar begin` 打 `w:dirty="true"`，
  位置一个字符不动，不会插出第二份。

### 表格转换（CSV ↔ XLSX）

桌面版工具四的完整移植，两个方向都做，**按文件后缀自动判断方向**（`.csv/.tsv/.txt` → xlsx，
`.xlsx` → csv），界面上不用选。

#### 正向：用户发来的 CSV → 真 .xlsx

Windows 上别人发来的 CSV 基本都是 GBK，手机上一打开就是乱码，所以先解决「读对」，再解决「做成真表格」。

- **读对**：编码按 BOM → UTF-8 严格 → GB18030 判；分隔符拿 `,` `;` Tab `|` 各真切一遍，
  挑「每行列数最整齐」的那个 —— 备注里带逗号骗不过它。解析是手写 RFC 4180 状态机，
  `split(",")` 在「字段里带逗号 / 带换行 / `""` 当引号」这三种情况上必翻车。
- **看见**：预览是真的按行列铺出来的迷你表格。编码或分隔符认错时，一眼就能看出来 ——
  把原文 echo 一遍是看不出来的。
- **写对**：手写最小 OOXML，`ZipOutputStream` 直出，不引 POI（APK 会涨 10MB+）。
  文本走 `inlineStr`（sharedStrings 要把全文驻留内存去重，10 万行必 OOM），
  数字写 `<v>`、日期写序列号 + `numFmt` —— 转出来的表能排序、能求和。
- **保守识别**：前导零、16 位以上长数字、`+86…`、百分比、千分位一律留文本。
  猜错一个，那列就再也排不了序，而且你从结果里看不出来。
- **落盘**：选了输出目录就批量写（重名自动 `(1)(2)`，且比对时忽略空格 ——
  系统「另存为」造出来的 `表 (1).xlsx` 和我们的 `表(1).xlsx` 不会并存两份）；
  没选目录、最终只出一个文件时走系统「另存为」。

#### 反向：.xlsx → CSV

复用同一套 `Opc`（zip + rels）和 `NumFmt`（格式判定），但**逐行 yield**，不把整棵树读进内存 ——
读取层要是用 DOM，50 万行的工作簿直接 OOM。

- **读什么**：共享字符串、内联串、布尔、错误值、数字、日期，按 `cellXfs` 的 `numFmtId` 决定
  是不是日期。`1900` 闰年那两天的偏移也照 Excel 的规矩扣掉。
- **空与跳号**：单元格 `r="C1"` 而 B1 不存在时补空列，不然整行左移一格；
  行尾空列裁掉、开头末尾的空行丢掉、中间的空行保留（和桌面版一致）。
- **多表**：默认每张表各出一个 `文件名_表名.csv`；关掉开关只导第一张并给出警告。
  空表跳过不产空文件；整份都空才报错。
- **另存为**：只能落一个文件，所以会自动找**第一张有内容的**表写进去
  （第一张空、第二张有数据是 Excel 的日常），并在结果里说明存的是哪张。
- **输出编码**：UTF-8（带 BOM，推荐给 Excel）/ UTF-8（不带）/ GBK。分隔符可选 `,` `;` Tab `|`。

### 图片批量处理

- **格式**：保持原格式 / JPG / PNG / WEBP。GIF、BMP、HEIC 这类只能解码的，统一转 JPG。
- **压体积**：降采样 + 重编码。先按目标最长边解码（`inSampleSize` 只做 2 的幂粗降），
  再补一次精确缩放 —— 这是手机上唯一有效的压缩方式。
- **透明**：转 JPG 时铺白底（否则透明区变黑）；转 PNG / WEBP 保留透明。
  已知无透明通道的源（jpg / heic）跳过铺底，省一次全图拷贝。
- **统计**：跑完报「已处理 N 张（失败 M）· 省了 XX MB」，输出目录里就是成品。

### 图片转 ICO

与桌面版 core/iconizer.py 逐条对应：

- **选图双入口**：「选择图片…」走系统相册（国产 ROM 的文件选择器常看不到相册），
  「从文件选择」走文件选择器（相册之外/其他应用的图片）；
- 读取失败时提示具体原因（异常类名），解码带 ImageDecoder 后备（AVIF/HEIC 更稳）；
- 读取时纠正 EXIF 方向（手机竖拍不横躺），处理前降采样到 ≤1024px；
- 「居中裁剪」勾选后正方形化，取消则透明像素补边；
- 圆角滑杆 0%（直角）→ 50%（正圆），实时预览，4 倍超采样抗锯齿；
- 预览区 256 / 64 / 32 / 16 棋盘格表示透明区域，是真实像素；
- 导出 `.ico` 含 **256 / 128 / 64 / 48 / 32 / 24 / 16 七档尺寸**：
  256 档按 Windows 规范用 PNG 压缩，其余六档 32 位 BMP，资源管理器直接可用。

### 暂不支持（与桌面版的差异）

**Word 提取（按页拆）**：桌面版靠 Windows 的 Microsoft Office COM 引擎分页，Android 没有这个引擎；
PPT / Excel 之所以能补上，是因为它们**天生就是固定版式或方格**（幻灯片有画布尺寸、
工作表有行列坐标），照坐标画就行，不需要排版引擎。Word 是**流式排版**——一页能装多少字
取决于字体、行高、段距、避头尾、表格跨页规则，等于要在手机上重写一个排版引擎，
所以本版明确不做。要做的话可行路线是引入 LibreOffice 内核，代价是安装包从 3MB 涨到 100MB+。

不过 Word 的另一半现在有了：**「Word 加目录」只改 XML 不排版**，所以能在手机上跑通
（见上）。分页做不了 ≠ Word 什么都做不了。

**旧版 `.ppt`**（PowerPoint 97-2003）：`.xls` 已经支持了（见上），`.ppt` 还是不行。
`.ppt` 的形状是 ESCHER / OfficeArt 记录树（`OfficeArtSpContainer` 套 `OfficeArtClientTextbox`，
文字的样式还得回 `PP9Doc` 里的 `TxMasterStyleAtom` 查），代码量比 `.xls` 大一倍以上，
而且还原度天然不如 `.pptx`（复杂版式容易走样）。选到 `.ppt` 会提示「请先另存为 .pptx」。

其它差异：无拖放（移动端用文件选择器）、导出只走图片 / PDF / PPTX / XLSX / DOCX 这几种
（DOCX 只有「Word 加目录」产出，不做任意文档的 DOCX 导出）、
深浅色记忆在应用内（跟随系统时随系统自动切换）。

## 构建

本机已验证（Windows + JDK 17 + `D:/Program/Android/SDK`）：

```bash
# 在仓库根目录（就是 Gradle 根目录）执行
gradle assembleRelease          # 产物 app/build/outputs/apk/release/app-release.apk
gradle testDebugUnitTest        # 纯 JVM 单测，11 个用例，无需设备
```

`local.properties` 里 `sdk.dir` 指向 Android SDK，按需修改（模板见下节「签名」，同一个文件）。

本项目未带 gradle wrapper jar，直接用本机 Gradle，或在 Android Studio 里
打开**仓库根目录**让它自动配好。

> **版本搭配别踩坑**：AGP 8.7.3 需要 **JDK 17**（更高版本跑不起来，报错还只显示一个版本号，
> 看不出原因）+ **Gradle 8.9 ~ 8.13**。本机实测 `Gradle 8.13 + JDK 17` 正常，
> `Gradle 8.9 + JDK 25` 会直接失败。Android Studio 自带的 jbr 如果已经升到 JDK 25，
> 记得单独指一个 JDK 17：
>
> ```bash
> JAVA_HOME="E:/Microsoft Build of openJDK" gradle testDebugUnitTest
> ```

### 单测用的样例文档

`app/src/test` 下的两个测试类会读 `samples/` 里的真实文档（`样例方案.docx`、
`样例演示.pptx`、`样例数据.xlsx`）。这些样例**不进仓库**（体积偏大且可再生成），
新克隆下来时先跑一次：

```bash
python tools/make_samples.py     # 需要 reportlab / openpyxl；pptx 那步要 pywin32+Office
```

生成后 `gradle testDebugUnitTest` 才有东西可读；缺文件时用例会直接报「样例不存在」。

### 签名

仓库里**不含任何密钥库和口令**——公开仓库一旦泄露签名私钥，别人就能伪造你的更新包。
`app/build.gradle.kts` 按下面的顺序读取签名信息，读不到只影响 `assembleRelease`，
`gradle assembleDebug` 始终可用（自动使用 debug 签名）：

1. `local.properties`（仓库根，已在 `.gitignore` 中，和 `sdk.dir` 同一个文件）：
   ```properties
   sdk.dir=D:/Program/Android/SDK
   keystore.pass=你的密钥库口令
   keystore.alias=mufiletools
   # 可选，默认 ../keystore/mufiletools.keystore（路径相对 app 模块）
   keystore.path=../keystore/mufiletools.keystore
   ```
2. 环境变量 `MUKEYSTORE_PASS`（CI 或无 local.properties 时）

自己发布请换成自己的密钥库。**同一 App 的后续版本必须用同一密钥库签名**，
否则手机上无法覆盖安装，只能卸载重装（本地偏好会丢）。

## 工程结构

```
MuFileTools-Android/             ← 仓库根，同时也是 Gradle 根（没有嵌套的 android/ 了）
  keystore/mufiletools.keystore   签名密钥库（开发用，不进仓库）
  app_icon.ico                    源图标（tools/make_android_icons.py 用它生成各密度 mipmap）
  settings.gradle.kts / build.gradle.kts / gradle.properties / .gitattributes
  tools/                          一次性脚本：图标生成、样例文档生成（Python）
  app/
    build.gradle.kts              AGP 8.7.3 · Kotlin 2.0.21 · compileSdk 35 · minSdk 26
    src/main/AndroidManifest.xml  无权限声明
    src/main/java/com/mutools/filetools/
      App.kt                      pdfbox-android 初始化
      MainActivity.kt             壳：工具箱首页（标签+网格）+ 主题 + Host（选择器/建文件路由）
      ui/ToolGridAdapter.kt       工具定义（ToolDef）与首页网格适配器
      core/
        PageSource.kt             统一的「单位来源」接口（页/幻灯片/工作表）+ 按扩展名分发
        Opc.kt                    OOXML 容器层：zip 随机读、.rels 关系解析、XML 小工具
        PdfDoc.kt                 PDF 打开/缩略图/按 DPI 渲染/页面提取（pdfbox）
        PptxDoc.kt                PPTX 解析与渲染（版式/母版继承、形状、图片、表格）
        XlsxDoc.kt                XLSX 解析（样式、数字/日期格式、合并单元格、公式兜底）
        XlsDoc.kt                 XLS（BIFF8）解析：记录扫描、SST/CONTINUE、XF/FONT、公式字节码求值
        Cfb.kt                    OLE2 复合文档读取器（FAT 链 / 迷你流 / 目录）
        SheetTable.kt             表格模型与绘制层（XLSX 与 XLS 共用）、数字与日期格式
        CsvTable.kt               表格转换的读取层：编码嗅探、分隔符嗅探、RFC 4180 流式解析
        CsvInfer.kt               表格转换的类型判定：文本 / 数字 / 日期（与桌面版 coerce_cell 对齐）
        XlsxWriter.kt             表格转换的写入层：流式拼最小 OOXML，直出 xlsx（不引 POI）
        SheetConvert.kt           表格转换的编排层：命名、进度、取消清理、写 SAF 目录 / 另存为
        OfficeTrim.kt             原文件导出：整包重写，摘掉未选中的幻灯片 / 工作表
        DocxToc.kt                Word 加目录：扫段落、预判级别、写 outlineLvl 与 TOC 域
        PdfOps.kt                 PDF 合并 / 拆分 / 旋转 / 加密 / 移除加密 / 添加页码
        ImageBatch.kt             图片批量：格式转换、降采样压体积、改尺寸
        Sharing.kt                导出结果的分享通道（FileProvider + cache 副本）
        IcoCore.kt                ICO 位图算法（对应桌面版 core/iconizer.py）
        IcoEncoder.kt             ICO 字节流打包（纯 JVM，可单测）
        ImageOps.kt               EXIF 纠偏解码 + 长图拼接
        Outputs.kt                SAF 写文件、文件名清洗与去重
      ui/
        ExtractPage.kt            页面提取工具页（四种输入共用，支持导出原文件与分享）
        PdfToolPage.kt            PDF 工具箱工具页
        WordTocPage.kt            Word 加目录工具页（标题列表可点改级别）
        SheetConvPage.kt          表格转换工具页（多选、识别结果、迷你表格预览、进度与取消）
        ImageBatchPage.kt         图片批量处理工具页
        IcoPage.kt                图片转 ICO 工具页
        PageAdapter.kt            缩略图网格（懒渲染 + LRU 缓存）
      util/Prefs.kt               主题偏好、输出目录记忆
    src/test/                     ICO 结构、原文件导出结构、docx 目录插入（纯 JVM，11 个用例）
  app/src/main/res/               同桌面版 token 的浅/深色配色、布局、自适应图标
```

## 依赖

| 库 | 用途 |
| --- | --- |
| AndroidX / Material Components | 界面 |
| `android.graphics.pdf.PdfRenderer` | PDF 渲染（系统自带） |
| `com.tom-roush:pdfbox-android` 2.0.27 | PDF 页面提取（Apache-2.0） |
| `androidx.exifinterface` | 照片方向纠正 |
| `androidx.documentfile` | 输出目录写入 |

PPTX / XLSX 的解析**没有引入任何第三方库**：解压用系统 `java.util.zip.ZipFile`、XML 用
`XmlPullParser`、绘制用 `Canvas` / `StaticLayout` / `Typeface`——安装包体积基本没变。

图标资源由 `tools/make_android_icons.py` 从 `app_icon.ico` 生成（mipmap 各密度 +
自适应图标前景，背景色取图标边缘平均色）。

## 仓库由来

这个仓库是从 [zy2755/MuFileTools](https://github.com/zy2755/MuFileTools) 里原来的 `android/`
子目录拆出来的独立仓库（2026-11-28 拆分），**提交历史一路保留**：`android/` 时期的 7 个提交
都还在，只是路径从 `android/xxx` 变成了根下的 `xxx`。桌面端继续留在原仓库。
