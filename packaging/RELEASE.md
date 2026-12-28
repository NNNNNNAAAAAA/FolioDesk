### FolioDesk 1.8.0 · 登录自启和托盘启动

按 **Ctrl + 逗号**，打开「设置中心 → 快捷键与后台」。更改后请点击「保存设置」。

- **开机自启**仅作用于当前 Windows 用户。可选延迟 30 秒，手动打开仍立即响应。延迟结束时，已有窗口会保持原状。
- **启动后隐藏到托盘**可独立开启。点击托盘图标、按已启用的全局快捷键或再次双击启动器即可唤醒。首次设置和从目录右键打开时会显示窗口。
- **空闲时释放内存**沿用已有设置。隐藏或最小化并空闲 5 分钟后，会释放预览和大型结果，保留索引和续查进度。

自启、延迟和隐藏启动默认关闭。升级保留原有索引、OCR 语言和快捷键。移动、删除或回退前请先关闭自启。详见[使用说明](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v1.8.0/README.md)。

**本次 Windows 正式版暂未签名。** 请从本项目的 GitHub Releases 下载，并核对同名 `.sha256` 文件。SHA-256 可检查下载完整性，无法证明发布者身份。

### 从旧版升级

在「设置中心 → 自动更新」检查新版。准备好后从托盘右键退出 FolioDesk，再双击原始 `FolioDesk.exe`。保留现有索引、设置、快捷键和共用运行环境，无需重新建库。默认全局快捷键仍唤醒主窗口。「快捷键与后台」可切换至快速浮窗，或手动启用当前用户的目录右键菜单。

自动整理默认保留当前版和一份可核对的上一版。原始启动器、数据目录、修改过或无法确认的旧包保留。可在「自动更新」关闭。

### Windows 一键安装

下载 **FolioDesk-版本号-Setup-x64.exe** 并双击，安装后自动打开。仅为当前用户安装，创建桌面和开始菜单快捷方式。安装包未签名，Windows 可能提示未知发布者。首次需联网获取约 117 MiB 的运行环境，也支持[离线安装](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/main/packaging/INSTALLER.md)。已有便携版请直接在原程序中更新，避免重复安装。通过 Windows 设置卸载会保留索引和个人设置。

### Windows 便携版

请下载下方 **FolioDesk-版本号-windows-x64.zip**，完整解压后双击 **FolioDesk.exe**。无需编译或单独安装 Java。GitHub 自动提供的 Source code 压缩包只包含源码。

- 支持 Windows 10/11 x64，需 .NET Framework 4.8。建议使用简短、可写的本地目录。
- **首次运行需要联网**获取约 117 MiB 的 [DocFetcher 1.1.27 官方 Windows 便携包](https://docfetcher.sourceforge.io/download/)。如需离线准备，把原始 ZIP 放在启动器旁，保留原文件名。启动器会验证固定的 SHA-256。
- 首次启动选择资料目录，保存并重开后点击“更新索引”。默认不扫描整盘。
- “设置中心 → 自动更新”可手动检查或关闭应用更新。默认每日检查 GitHub 正式版，验证后下次打开生效。文档索引仍默认手动更新。
- 可在 PowerShell 运行 `Get-FileHash .\FolioDesk-*-windows-x64.zip`，与同名 `.sha256` 文件核对。

### 开源说明

FolioDesk 按 EPL-1.0 发布。便携包提供完整的应用源码、构建脚本、许可证和第三方说明。DocFetcher、Java 及第三方 JAR 由启动器在用户端从上游取得，未并入发布 ZIP。保留上游的 `misc/licenses.zip`、`jre/legal` 及各组件声明。
