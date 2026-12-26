# FolioDesk

A Chinese-language desktop search interface for Windows, built on the DocFetcher 1.1.27 portable engine. FolioDesk is an independent project. Prebuilt portable packages are available from GitHub Releases.

FolioDesk 是面向 Windows 的中文本地文档搜索工具。选择一个或多个文件夹，建立索引后，可以检索 PDF、Word、Excel 等文档正文，在结果旁预览命中内容。默认使用系统关联打开文件，也可单独指定 PDF-XChange Editor。

![使用精确片段在自建文本和 PDF 中查找编号](docs/search.png)

## Windows 便携版

从 [GitHub Releases](https://github.com/NNNNNNAAAAAA/FolioDesk/releases/latest) 下载 **FolioDesk-版本号-windows-x64.zip**，完整解压到本地可写目录，双击 **FolioDesk.exe**。请勿在压缩包中直接运行。无需编译或另装 Java。要求 Windows 10/11 x64 和 .NET Framework 4.8。

**第一次运行需要联网。** 启动器从 SourceForge 获取原始 DocFetcher 1.1.27 Windows x64 便携包（约 117 MiB），核对固定的 SHA-256 后解压，之后可离线搜索。首次准备需至少 512 MiB 可用空间，索引另计。离线部署可把 [官方 ZIP](https://sourceforge.net/projects/docfetcher/files/docfetcher/1.1.27/DocFetcher-1.1.27-Windows-64bit-Portable.zip/download) 原样放在启动器旁，文件名须为 `DocFetcher-1.1.27-Windows-64bit-Portable.zip`。

打开设置中心添加资料目录，保存并重开窗口后点击“更新索引”。程序未做 Authenticode 签名。发布页提供同名 SHA-256 文件。

### 应用更新

- 便携版默认每天通过 HTTPS 查询该仓库的最新正式版。设置中心的“自动更新”页面可关闭或手动检查。查询只涉及程序版本和公开发布信息，无需 GitHub 账号，不上传文档、路径或索引。
- 启动器检查仓库标识、版本号、下载地址、文件长度和 GitHub 提供的资产摘要。校验通过后解压到 `versions`，下次双击原始启动器切换，保留原始代码、配置和索引。更新检查不影响正在运行的查询。校验值由发布平台提供，不是独立的发布者签名。
- 如需回退，退出程序，将 `data/active-version` 改名为 `active-version.bak`，再打开原始启动器并关闭自动更新。历史版本保留在 `versions`，不使用时可手动清理旧版本目录。
- 便携目录的 `runtime-1.1.27` 仅准备一次。应用更新不会静默替换上游依赖。不要分享已经运行过的便携目录，其中可能含有个人资料。

## 从源码运行

需要 Windows 64 位、[DocFetcher 1.1.27 Windows 64 位便携版](https://docfetcher.sourceforge.io/download/) 和包含 `javac.exe` 的 JDK。请从官方站点下载并解压便携版，保留其目录结构。建议使用独立、可写的解压目录，路径中避免分号。已验证的组合为 Windows 11、JDK 8 编译器和便携版自带的 Java 21 运行时。

在项目根目录打开 PowerShell。将下方路径改为自己的 DocFetcher 解压目录。如果没有设置 `JAVA_HOME` 且 `javac` 不在 PATH 中，请加上 `-JdkHome '你的 JDK 目录'`。

```powershell
$engine = 'C:\Apps\DocFetcher-1.1.27-Windows-64bit-Portable'
.\build.ps1 -DocFetcherHome $engine -Start
```

首次启动打开设置中心，默认没有选中任何资料目录。在「目录与规则」里添加一个小文件夹，保存并重开窗口，然后点「更新索引」。请先用少量可信文件测试。尚未建库时，搜索不会返回内容。

## 全局搜索快捷键

在「设置中心 → 快捷键与后台」启用全局快捷键，选好组合后保存。预选 **Win + Shift + F**，支持 Win、Ctrl、Alt、Shift 搭配字母、数字、空格或 F1–F11，至少需要 Win、Ctrl、Alt 中的一项。系统保留或已被占用的组合会提示冲突，原快捷键继续生效。通过 Windows 注册快捷键，无需键盘钩子。

- 在其他应用中按快捷键可恢复搜索窗口并选中原搜索词。设置对话框打开时优先返回该对话框。
- 启用「关闭窗口时收起到托盘」后，按 Esc 或点 × 可隐藏窗口。左击托盘图标打开搜索，右击可进入设置或退出。未启用时 Esc 最小化，× 退出。
- 两项功能默认关闭。完全退出后快捷键失效，不添加开机启动项。应用更新后请从托盘退出，再双击原始启动器切换到新版。

## 查找文档

| 模式 | 适用场景 | 用法 |
| --- | --- | --- |
| 连续词组 | 快速查找中文短语或常用关键词 | 输入 `采购合同`，由索引按分词结果检索。默认使用此模式。 |
| 精确片段 | 型号、编号中段、标点或跨行中文 | 输入 `4820.305` 可查找 `A-4820.305-XY`。先取候选，再在原文中核验。 |
| 高级语法 | 组合条件和通配符 | 输入 `发票 AND 采购` 或 `4820*`。仅查询 DocFetcher 索引。 |

- **Ctrl + K** 回到搜索框，**Ctrl + 逗号** 打开设置中心。正在更新索引时提交的查询会在任务结束后执行。搜索过程中可点「停止」。
- 按目录、文件类型和修改时间缩小范围，也可按名称、大小和修改时间排序。在精确片段模式下，切换目录会在选定目录重新核验。类型和时间筛选只作用于已取回的结果。
- 单击查看命中片段，按 **F3** 或 **Shift + F3** 在当前预览的高亮位置间切换。预览最多显示约 16,000 个字符、标出 250 处。按 **Ctrl + Shift + C** 复制完整路径，**Ctrl + Enter** 打开所在位置。双击常见文件会调用本机应用。
- 已安装 PDF-XChange Editor 的用户可在「设置中心 → 搜索与打开」选择本机的 `PDFXEdit.exe`，按需要开启「打开首个命中页」。这只改变 FolioDesk 内的打开方式。程序按 OCR 分页或 PDF 文字层定位，并通过[阅读器的命令行参数](https://help.pdf-xchange.com/pdfxe10/command-line-options_ed.html)打开对应页。文字层查找限 50 MiB、前 300 页，约 10 秒超时。高级语法、无匹配页或超出限制时正常打开。

### 精确片段的范围

精确片段在文件名和候选正文里查找连续字符，忽略英文大小写，保留标点和行内空格，允许汉字之间换行。启用 OCR 后，连续词组和精确片段也会搜索已识别的缓存。纯符号查询跳过正文核验。

精确片段复用现有索引，没有第二份全文库。查询最长 256 个字符，每次最多核验 192 份候选正文，单件上限 16 MiB、累计 128 MiB，正文阶段约 20 秒。正在解析的单个文件可能需要更长时间才能返回。Office 压缩文档还有解包保护。分词、解析质量、文件变化或这些限制都可能造成漏查。遇到跳过或截断提示时，请更新索引、选择更小的目录或使用更具体的搜索词。每次最多保留 5,000 条结果。

## 管理索引与 OCR

- 在「目录与规则」用 `pdf,docx,xlsx` 限制扩展名，用 `*.tmp,~$*,cache` 排除文件或目录。新配置默认排除部分开发依赖和临时文件，旧配置保留原有规则。移出目录会停止显示其结果，磁盘上的历史索引会保留。
- 「查看文件类型统计」按需读取当前索引，显示各类型的记录数、仅文件名记录和原文件大小。统计不含文件名补查和 OCR，原文件大小也不能用于估算删除索引可释放的空间。点选排除只修改待保存的规则，不会删除原文件。保存后请更新索引。
- 默认手动更新。可在「自动更新」设置定时更新，或启用「目录变化后更新」。开启监控后启动时会补查离线期间的变动。目录平静 1 分钟后在空闲时更新，两轮监控更新至少间隔 10 分钟。更新仍需遍历所选目录，超大资料库建议手动或低频定时更新。若更新失败，请按提示手动重试。完全退出后不再监控。
- 切换存储位置或改用 Ansj 中文分词时需单独建库，原库会保留。「存储与资源」显示索引、OCR 缓存、临时文件和剩余空间，以及最近 24 条更新摘要。摘要不记录搜索词和文件名。
- 可在「文字识别」启用 Windows 离线 OCR。需要 Windows PowerShell 5.1 和相应语言包，支持简体中文、英语和德语。可手动识别或在每轮更新中限量处理 2 至 20 份图片和 PDF。单文件上限 50 MiB，每份 PDF 处理前 1、3、5 或 10 页。识别质量取决于原稿。缓存最多 1,000 项、200 万字符，每项最多 18,000 字符。清除 OCR 缓存后需重新识别。

## 存储与隐私

便携版的默认数据目录位于程序旁的 `data`，使用源码启动的默认数据目录为 `%LOCALAPPDATA%\FolioDesk`。本项目没有上传文档的功能。索引、路径、预览及 OCR 缓存可能包含敏感信息，请妥善保管，不要将数据目录提交到 Git 或公开同步。关闭 OCR 会停止检索缓存，原有文字仍保留在本地。

默认 Java 堆上限 1,400 MiB，进程和 OCR 的总内存还包括堆外开销。本地资料库达到 2 GiB 或相关磁盘剩余空间低于 12 GiB 时会请求停止更新。检查按间隔执行，解析或合并文件可能暂时超出阈值。超大、加密、损坏或不支持的文档可能只有文件名可查。默认不展开压缩包。

## 验证

```powershell
.\build.ps1 -DocFetcherHome $engine -Test
.\build.ps1 -DocFetcherHome $engine -TestAll -TestOcr
.\test\acceptance.ps1 -DocFetcherHome $engine -Trials 5
```

第一条为基础检索测试。第二条增加精确片段、多目录、增量更新、空间保护、OCR、窗口交互和 PDF 页码测试，需要英语（美国）OCR 语言包。测试使用独立配置和自建文档，测试目录会打印到控制台。

第三条在 PowerShell 7 中生成 240 份合成的 PDF、Word、Excel、PowerPoint 和文本文件，按 30 组查询比较标准分词和 Ansj。报告列出漏查、多查、耗时、增量变更及资源采样，保存在 `build/acceptance-dev`。短样本的结果不能代表大型真实资料库。代码依赖 DocFetcher 内部接口，其他引擎版本尚未验证。

## 构建便携包

在 Windows x64 上使用 PowerShell 7、JDK 17 和系统自带的 .NET Framework 4.8 编译器运行 `./packaging/release.ps1 -JdkHome $env:JAVA_HOME`。脚本从 Maven Central 获取校验值固定的 PDFBox、JNA 和 Lucene Core 编译依赖，生成 `dist` 下的 ZIP 和 SHA-256 文件，并测试错误摘要、正常升级和拒绝降级。为避免覆盖，重复构建前请移走已有同名 ZIP。主分支的 `packaging/VERSION` 变化会触发发布工作流。

## 许可证与项目关系

FolioDesk 源码和程序按 [Eclipse Public License 1.0](LICENSE) 发布，SPDX 标识为 `EPL-1.0`。FolioDesk 由独立开发者维护，与 DocFetcher 官方项目无隶属关系。仓库不包含 DocFetcher、JRE、第三方 JAR、字体、图标或工作资料。请查阅[第三方组件说明](THIRD_PARTY.md)了解依赖来源及再分发注意事项。
