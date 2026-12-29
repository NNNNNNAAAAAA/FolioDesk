### FolioDesk 2.8.1 · 大表格检索和解析警告修复

- 新建或变更的 XLSX 按单元格读取。大表不再整体载入内存。共享字符串编号为空时跳过该格，保留相邻内容。只索引实际引用的文字和已保存的公式结果。
- 部分 DOCX 的文档属性不兼容时，尝试直接读取正文。扩展名为 XLSX 的 HTML 文件仅提取网页文字，无法还原缺失的表格。
- 忽略以 `~$` 开头的 Office 临时文件。扩展名为 JPG 的完整 PNG 按图片处理，可按文件名检索，图片中的文字仍需 OCR。
- 「更多工具 → 解析失败与重试」会提示部分残缺图片和 PDF 的具体原因。原件始终保留。[格式和读取限制](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.8.1/docs/formats.md)

### 从旧版升级

在设置中心检查应用更新，待下载完成后从托盘退出，再用原快捷方式启动。沿用现有设置和索引。启用目录监控或定时核对的用户可等待空闲更新，手动模式请点击一次「更新索引」。本次核对会重试相关历史警告，无需重建索引。大表格补录正文需要一些时间和额外索引空间。

### 新用户

- [一键安装包 · Windows x64](https://github.com/NNNNNNAAAAAA/FolioDesk/releases/download/v2.8.1/FolioDesk-2.8.1-Setup-x64.exe) 会为当前用户创建桌面和开始菜单快捷方式，无需管理员权限。
- [便携版 · Windows x64](https://github.com/NNNNNNAAAAAA/FolioDesk/releases/download/v2.8.1/FolioDesk-2.8.1-windows-x64.zip) 需完整解压到本地可写目录，再双击 `FolioDesk.exe`。
- 支持 Windows 10/11 x64 和 .NET Framework 4.8。首次准备会获取约 117 MiB 的 [DocFetcher 官方原包](https://docfetcher.sourceforge.io/download/)，请预留至少 512 MiB 空间。也可[离线安装](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.8.1/packaging/INSTALLER.md)。

**本版未签名**，Windows 可能提示未知发布者。请从本项目下载并核对同名 `.sha256` 文件。SHA-256 可检查下载完整性，无法证明发布者身份。

FolioDesk 按 EPL-1.0 发布，附带源码、构建脚本、许可证和第三方说明。DocFetcher、Java 与第三方 JAR 由启动器在用户端直接从上游取得。[查看使用说明](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v2.8.1/README.md)
