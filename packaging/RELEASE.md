### FolioDesk 2.8.0 · 索引补查、编号搜索与文档定位

- 修复每天重启后定时更新一再推迟的问题。错过多轮时只补一次，保留手动更新模式。上次意外中断或临时离线时可自动恢复。
- 快速浮窗支持编号中段补查，例如输入 `4820` 查找 `87482069`。重复检索可复用同一索引版本的候选编号，内存预算 2 MiB。
- 在原有 ZIP 选项中增加 RAR 和 7z 支持，依赖本机相应的 Windows 组件。默认关闭。[格式与读取上限](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.8.0/docs/formats.md)
- 自动 OCR 优先补充缺少正文的 PDF 页面，支持轻量纠偏和增强。仍可指定页码强制识别。[离线识别](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.8.0/docs/ocr.md)
- 改进 Word、Excel 和 PDF 命中定位，支持前后跳转。复杂样式或超出预览范围时请核对原件。[预览说明](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.8.0/docs/preview.md)

### 从旧版升级

在设置中心检查应用更新，待下载完成后从托盘退出，再用原快捷方式启动。沿用已有设置与索引。要搜索压缩包正文，请在「目录与规则」开启后点击一次「更新索引」。已开启 ZIP 搜索的用户请先检查目录和排除规则，更新后同一设置也会应用于兼容的 RAR 和 7z 文件。

### 新用户

- [一键安装包 · Windows x64](https://github.com/NNNNNNAAAAAA/FolioDesk/releases/download/v2.8.0/FolioDesk-2.8.0-Setup-x64.exe) 会为当前用户创建桌面和开始菜单快捷方式，无需管理员权限。
- [便携版 · Windows x64](https://github.com/NNNNNNAAAAAA/FolioDesk/releases/download/v2.8.0/FolioDesk-2.8.0-windows-x64.zip) 需完整解压到本地可写目录，再双击 `FolioDesk.exe`。
- 支持 Windows 10/11 x64 和 .NET Framework 4.8。首次准备会获取约 117 MiB 的 [DocFetcher 官方原包](https://docfetcher.sourceforge.io/download/)，请预留至少 512 MiB 空间。也可[离线安装](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.8.0/packaging/INSTALLER.md)。

**本版未签名**，Windows 可能提示未知发布者。请从本项目下载并核对同名 `.sha256` 文件。SHA-256 可检查下载完整性，无法证明发布者身份。

FolioDesk 按 EPL-1.0 发布，附带源码、构建脚本、许可证和第三方说明。DocFetcher、Java 与第三方 JAR 由启动器在用户端直接从上游取得。[查看使用说明](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.8.0/README.md)
