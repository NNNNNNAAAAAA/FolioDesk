# FolioDesk · Windows 一键安装

下载 [GitHub Releases](https://github.com/NNNNNNAAAAAA/FolioDesk/releases) 对应版本的 `FolioDesk-版本号-Setup-x64.exe`，双击后会自动安装、创建快捷方式并打开 FolioDesk。首次请选择需要检索的文件夹，再按“更新索引”。不会自动扫描整盘。

- 适用于 Windows 10/11 x64 和 .NET Framework 4.8，仅安装给当前用户。无需管理员权限，无需另装 Java。安装不会自动启用登录启动或修改文件关联。
- 默认目录为 `%LOCALAPPDATA%\Programs\FolioDesk`。首次准备请预留至少 512 MiB，文档索引另计。开始菜单和桌面已存在其他同名快捷方式时会保留原快捷方式。
- 安装包未做 Authenticode 签名。Windows 可能提示未知发布者。请核对发布页与同名 `.sha256` 文件。SHA-256 用于核对文件完整性，无法证明发布者身份。
- 首次安装从 SourceForge 获取 [DocFetcher 1.1.27 原版便携包](https://sourceforge.net/projects/docfetcher/files/docfetcher/1.1.27/DocFetcher-1.1.27-Windows-64bit-Portable.zip/download)，约 117 MiB。无需手动解压。也可将完整的 `DocFetcher-1.1.27-Windows-64bit-Portable.zip` 放在安装包旁离线安装。原包 SHA-256 为 `ae76d2070f15f34838ca4dcd60b48506e503cc58e7310dcd4cbed07f27f2dc96`。校验不通过时会停止，不会执行该文件。
- **已有便携版请直接在设置中心更新。** 安装版不会自动迁移其他目录中的索引。发现其他位置已注册登录启动或目录菜单时，安装会停止，避免重复占用。未注册的便携版无法自动发现。
- 安装版与便携版共用更新机制。重复运行同一安装包会核对程序并补建缺失的快捷方式，复用现有运行环境和数据。升级请使用“设置中心 → 自动更新”。
- 卸载前请从托盘退出，再到“设置 → 应用 → 已安装的应用”卸载 FolioDesk。保留 `data` 中的个人设置、索引和外部存储目录。修改过的文件、无法核对的更新或其他文件也会保留。仅余 `data` 的目录可直接重装。若有其他文件，请先核对并另行保管。卸载时会在当前用户的临时目录运行一份小型卸载程序，Windows 清理临时文件时可清掉它。

## 构建和核对

安装器、卸载器和 FolioDesk 源码遵循 EPL-1.0。应用原包附带其源代码、LICENSE 和 THIRD_PARTY.md。安装器的对应源代码、许可和构建脚本放在安装目录下的 `installer-source`。不分发 DocFetcher、JRE、第三方 JAR 或 OCR 语言包。运行库由最终用户的安装程序从上游直接获取，随附许可保留在运行环境中。

在 Windows x64 上使用 PowerShell 7 和系统自带的 .NET Framework 编译器。在项目的 `packaging` 或安装后的 `installer-source` 目录执行下列命令。使用 GitHub 发布资产记录的 SHA-256 或通过可信渠道取得的预期值核对下载文件。

```powershell
$version = (Get-Content -LiteralPath .\VERSION -Raw).Trim()
$zip = ".\FolioDesk-$version-windows-x64.zip"
$sha = (Get-Content -LiteralPath "$zip.sha256" -Raw).Substring(0,64)
.\installer.ps1 -Archive $zip -Sha256 $sha -OutputDirectory .\out
$exe = ".\out\FolioDesk-$version-Setup-x64.exe"
(Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash
(Start-Process -FilePath $exe -ArgumentList '--verify-payload' -Wait -PassThru).ExitCode
```

`--verify-payload` 校验内嵌的便携 ZIP、清单、应用文件与卸载器，不联网、不执行安装，返回 0 表示成功。仓库源码构建时可加 `-Integration` 在隔离的临时目录和独立的 HKCU 测试项执行安装、重复安装、启动检查、卸载及数据保留测试。可传入 `-OfflineDirectory` 指向官方原包所在目录。测试入口只编译到独立测试程序中。
