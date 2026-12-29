### FolioDesk 2.4.0 · 搜索、索引、识别与共享

- 完整搜索默认自动续查，逐批显示结果。可以随时停止，也能切回手动。新增常见简繁体互搜、全角编号与连字符兼容，调整相关度排序。
- 目录监控对少量文件变动更快响应。重复通知可复用已核对的索引记录，内容发生变化时重新解析。
- 支持空闲时逐页识别、暂停和断点继续。在「文字识别」中启用 OCR、选择每批数量并开启空闲模式，更新索引后开始排队。默认保留手动设置。
- 新增 OFD、兼容的 WPS、UOF、思维导图和可选 ZIP 内文档搜索。[查看格式及上限](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.4.0/docs/formats.md)
- 增加 PPTX 幻灯片预览和跨字形命中定位。复杂版式和母版可能与原件不同。
- 「更多工具 → 网页与局域网搜索」可临时共享单个目录。默认关闭，仅返回相对路径、大小和日期。局域网需访问码并核对 HTTPS 证书指纹。[网页与 API 使用方法](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.4.0/docs/sharing.md)

### 从旧版升级

从设置中心检查应用更新，待下载完成后从托盘退出，再用原快捷方式启动。沿用已有设置与索引。点击一次「更新索引」即可为支持的新格式补充正文。ZIP 内搜索需主动开启。搜索、预览与 OCR 均有资源上限，重要信息请核对原件。

### 新用户

- [一键安装包 · Windows x64](https://github.com/NNNNNNAAAAAA/FolioDesk/releases/download/v2.4.0/FolioDesk-2.4.0-Setup-x64.exe) 会为当前用户创建桌面和开始菜单快捷方式，无需管理员权限。
- [便携版 · Windows x64](https://github.com/NNNNNNAAAAAA/FolioDesk/releases/download/v2.4.0/FolioDesk-2.4.0-windows-x64.zip) 需完整解压到本地可写目录，再双击 `FolioDesk.exe`。
- 支持 Windows 10/11 x64 和 .NET Framework 4.8。首次准备会获取约 117 MiB 的 [DocFetcher 官方原包](https://docfetcher.sourceforge.io/download/)，请预留至少 512 MiB 空间。也可[离线安装](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.4.0/packaging/INSTALLER.md)。

**本版未签名**，Windows 可能提示未知发布者。请从本项目下载并核对同名 `.sha256` 文件。SHA-256 可检查下载完整性，无法证明发布者身份。

FolioDesk 按 EPL-1.0 发布，附带源码、构建脚本、许可证和第三方说明。DocFetcher、Java 与第三方 JAR 由启动器在用户端直接从上游取得。[查看使用说明](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.4.0/README.md)
