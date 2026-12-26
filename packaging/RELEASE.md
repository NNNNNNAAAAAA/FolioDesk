### 搜索编号中段，直接打开 PDF 命中页

- **精确片段** 可以在 `A-4820.305-XY` 中查找 `4820.305`，也能核对带标点和跨行的中文。日常搜索仍默认使用快速的连续词组。
- 可按目录、文件类型、修改时间筛选。用 **F3** 和 **Shift + F3** 在预览中切换命中位置，**Ctrl + Shift + C** 复制路径，**Ctrl + Enter** 打开所在位置。
- 「设置中心 → 搜索与打开」可指定已安装的 PDF-XChange Editor，按匹配页打开 PDF，保留 Windows 默认关联。
- 「目录与规则」增加文件类型统计。「自动更新」可在本地目录变化后空闲更新，默认仍为手动。「存储与资源」可查看索引、OCR 和临时文件大小及最近 24 次更新摘要。
- 改善多目录加载、增量更新、异常中断提示和离线 OCR。升级沿用现有索引、搜索设置和全局快捷键。

精确片段复用现有索引取候选，每次最多核验 192 份正文、单件 16 MiB、合计 128 MiB，正文阶段约 20 秒。遇到截断或跳过提示，可选较小目录或加长关键词。更多限制见[使用说明](https://github.com/NNNNNNAAAAAA/FolioDesk/blob/v1.1.0/README.md)。

### 从旧版升级

在「设置中心 → 自动更新」检查新版。准备好后从托盘右键退出 FolioDesk，再双击原始 `FolioDesk.exe`。无需重新下载运行环境或重建已有索引。新安装可在「快捷键与后台」启用 **Win + Shift + F**。

### Windows 便携版

请下载下方 **FolioDesk-版本号-windows-x64.zip**，完整解压后双击 **FolioDesk.exe**。无需编译或单独安装 Java。GitHub 自动提供的 Source code 压缩包只包含源码。

- 支持 Windows 10/11 x64，需 .NET Framework 4.8。建议使用简短、可写的本地目录。
- **首次运行需要联网**获取约 117 MiB 的 [DocFetcher 1.1.27 官方 Windows 便携包](https://docfetcher.sourceforge.io/download/)。如需离线准备，把原始 ZIP 放在启动器旁，保留原文件名。启动器会验证固定的 SHA-256。
- 首次启动选择资料目录，保存并重开后点击“更新索引”。默认不扫描整盘。
- “设置中心 → 自动更新”可手动检查或关闭应用更新。默认每日检查 GitHub 正式版，验证后下次打开生效。文档索引仍默认手动更新。
- 程序未做 Authenticode 签名。请核对同名 `.sha256` 文件。从 PowerShell 运行 `Get-FileHash .\FolioDesk-*-windows-x64.zip` 即可查看校验值。

### 开源说明

FolioDesk 按 EPL-1.0 发布。便携包提供完整的应用源码、构建脚本、许可证和第三方说明。DocFetcher、Java 及第三方 JAR 由启动器在用户端从上游取得，未并入发布 ZIP。保留上游的 `misc/licenses.zip`、`jre/legal` 及各组件声明。
