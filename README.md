# FolioDesk

A Chinese-language desktop search interface for Windows, built on the DocFetcher 1.1.27 portable engine. FolioDesk is an independent project. Prebuilt portable packages are available from GitHub Releases.

FolioDesk 是面向 Windows 的中文本地文档搜索工具。选择一个或多个文件夹，建立索引后，可以检索 PDF、Word、Excel 等文档正文，在结果旁预览命中内容。原文件由系统默认应用打开。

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

## 使用

- 按 **Ctrl + K** 聚焦搜索，按 **Ctrl + 逗号** 打开设置中心。
- 「连续词组」适合中文短语。高级模式支持 `发票 AND 采购`、`4820*` 等 DocFetcher 查询。高级模式仅查询引擎索引。
- 单击结果预览，双击常见文件按系统默认关联打开。可按类型筛选、切换排序、调整预览宽度、字体和主题。
- 在设置中用 `pdf,docx,xlsx` 限制扩展名，用 `*.tmp,~$*,cache` 等规则排除文件或目录。移出目录会停止显示其结果，磁盘上的历史索引会保留。
- 默认手动更新。可选择窗口运行期间的更新间隔，关闭程序不会创建常驻服务。切换存储位置或改用 Ansj 中文分词时需单独建库，原库会保留。
- 离线 OCR 需启用 Windows PowerShell 5.1 和相应 Windows OCR 语言包，提供简体中文、英语和德语选项。可在预览区手动识别，也可在更新时限量识别。PDF 按设定的前几页逐页渲染，最长 10 页。识别质量取决于原稿。

## 存储与隐私

便携版的默认数据目录位于程序旁的 `data`，使用源码启动的默认数据目录为 `%LOCALAPPDATA%\FolioDesk`。本项目没有上传文档的功能。索引、路径、预览及 OCR 缓存可能包含敏感信息，请妥善保管，不要将数据目录提交到 Git 或公开同步。关闭 OCR 会停止检索缓存，原有文字仍保留在本地。

默认 Java 堆上限 1,400 MB，进程和 OCR 的总内存还包括堆外开销。索引目录达到 2 GB 或所在磁盘剩余空间低于 12 GB 时会请求停止更新。检查按间隔执行，解析或合并文件可能暂时超出阈值。超大、加密、损坏或不支持的文档可能只有文件名可查。默认不展开压缩包。查询最多显示前 5,000 条引擎结果。

## 验证

```powershell
.\build.ps1 -DocFetcherHome $engine -Test
.\build.ps1 -DocFetcherHome $engine -TestOcr
```

第一条测试会在系统临时目录生成独立配置和自建文本，检查中文检索、过滤、增量更新和空间保护。第二条还会生成测试图片并验证英文 OCR，需安装英语（美国）识别包。测试进程会打印样本目录，便于检查。代码依赖 DocFetcher 内部接口，其他版本尚未验证。

## 构建便携包

在 Windows x64 上使用 PowerShell 7、JDK 17 和系统自带的 .NET Framework 4.8 编译器运行 `./packaging/release.ps1 -JdkHome $env:JAVA_HOME`。脚本从 Maven Central 获取校验值固定的 PDFBox 和 JNA 编译依赖，生成 `dist` 下的 ZIP 和 SHA-256 文件，并测试错误摘要、正常升级和拒绝降级。为避免覆盖，重复构建前请移走已有同名 ZIP。主分支的 `packaging/VERSION` 变化会触发发布工作流。

## 许可证与项目关系

FolioDesk 源码和程序按 [Eclipse Public License 1.0](LICENSE) 发布，SPDX 标识为 `EPL-1.0`。FolioDesk 由独立开发者维护，与 DocFetcher 官方项目无隶属关系。仓库不包含 DocFetcher、JRE、第三方 JAR、字体、图标或工作资料。请查阅[第三方组件说明](THIRD_PARTY.md)了解依赖来源及再分发注意事项。
