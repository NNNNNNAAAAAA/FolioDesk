### FolioDesk 1.8.1 · 修复托盘菜单中文显示

右击 FolioDesk 托盘图标，菜单从上到下依次为 **打开搜索**、**设置中心**、**退出 FolioDesk**。修复了部分 Windows 电脑上中文显示为方框的问题。程序只为托盘菜单选择能显示全部文字的字体。找不到合适的中文字体时，这三项会显示为英文。

### 已有用户

在「设置中心 → 自动更新」检查新版。准备好后，右击旧版托盘图标，选择分隔线下方带 **FolioDesk** 的最后一项退出。再从原来的快捷方式或启动器打开即可。升级沿用索引、设置、登录启动和快捷键，无需重新建库或安装另一份。

### 新用户

- [一键安装包 · Windows x64](https://github.com/NNNNNNAAAAAA/FolioDesk/releases/download/v1.8.1/FolioDesk-1.8.1-Setup-x64.exe) 会为当前用户创建桌面和开始菜单快捷方式，无需管理员权限。
- [便携版 · Windows x64](https://github.com/NNNNNNAAAAAA/FolioDesk/releases/download/v1.8.1/FolioDesk-1.8.1-windows-x64.zip) 需完整解压到本地可写目录，再双击 `FolioDesk.exe`。
- 支持 Windows 10/11 x64 和 .NET Framework 4.8。首次准备会获取约 117 MiB 的 [DocFetcher 官方原包](https://docfetcher.sourceforge.io/download/)，请预留至少 512 MiB 空间。也可[离线安装](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v1.8.1/packaging/INSTALLER.md)。

**本版未签名**，Windows 可能提示未知发布者。请从本项目下载并核对同名 `.sha256` 文件。SHA-256 可检查下载完整性，无法证明发布者身份。

FolioDesk 按 EPL-1.0 发布，附带源码、构建脚本、许可证和第三方说明。DocFetcher、Java 与第三方 JAR 由启动器在用户端直接从上游取得。[查看使用说明](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v1.8.1/README.md)
