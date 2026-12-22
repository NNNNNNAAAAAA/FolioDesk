### 新增全局搜索快捷键和系统托盘

在「设置中心 → 快捷键与后台」启用全局快捷键。预选 **Win + Shift + F**，支持自定义 Win 组合键，保存时检查占用。唤醒窗口后可直接输入新的搜索词。

启用「关闭窗口时收起到托盘」后，按 Esc 或点 × 可让搜索窗口在后台待命。右击托盘图标可完全退出。两项默认关闭，升级保留原有设置和索引。

### Windows 便携版

请下载下方 **FolioDesk-版本号-windows-x64.zip**，完整解压后双击 **FolioDesk.exe**。无需编译或单独安装 Java。GitHub 自动提供的 Source code 压缩包只包含源码。

- 支持 Windows 10/11 x64，需 .NET Framework 4.8。建议使用简短、可写的本地目录。
- **首次运行需要联网**获取约 117 MiB 的 [DocFetcher 1.1.27 官方 Windows 便携包](https://docfetcher.sourceforge.io/download/)。如需离线准备，把原始 ZIP 放在启动器旁，保留原文件名。启动器会验证固定的 SHA-256。
- 首次启动选择资料目录，保存并重开后点击“更新索引”。默认不扫描整盘。
- “设置中心 → 自动更新”可手动检查或关闭应用更新。默认每日检查 GitHub 正式版，验证后下次打开生效。文档索引仍默认手动更新。
- 程序未做 Authenticode 签名。请核对同名 `.sha256` 文件。从 PowerShell 运行 `Get-FileHash .\FolioDesk-*-windows-x64.zip` 即可查看校验值。

### 开源说明

FolioDesk 按 EPL-1.0 发布。便携包提供完整的应用源码、构建脚本、许可证和第三方说明。DocFetcher、Java 及第三方 JAR 由启动器在用户端从上游取得，未并入发布 ZIP。保留上游的 `misc/licenses.zip`、`jre/legal` 及各组件声明。
