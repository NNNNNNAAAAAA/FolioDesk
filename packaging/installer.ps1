# SPDX-License-Identifier: EPL-1.0
# Windows x64, PowerShell 7. Uses only Windows/.NET tools. Always unsigned.
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string]$Archive,
    [Parameter(Mandatory)] [ValidatePattern('^[0-9a-fA-F]{64}$')] [string]$Sha256,
    [string]$OutputDirectory,
    [switch]$Integration,
    [string]$OfflineDirectory
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$version = (Get-Content -LiteralPath (Join-Path $PSScriptRoot 'VERSION') -Raw).Trim()
if ($version -notmatch '^[0-9]+\.[0-9]+\.[0-9]+$') { throw 'Invalid version' }
$inputFile = Get-Item -LiteralPath $Archive
$sha = $Sha256.ToLowerInvariant()
if ($inputFile.Name -cne "FolioDesk-$version-windows-x64.zip" -or $inputFile.Length -gt 48MB -or
    (Get-FileHash -LiteralPath $inputFile.FullName -Algorithm SHA256).Hash -ne $sha) {
    throw 'Wrong portable archive, version, or SHA-256'
}
if (!$OutputDirectory) { $OutputDirectory = Join-Path $root 'dist' }
$dest = [IO.Directory]::CreateDirectory($OutputDirectory).FullName
$name = "FolioDesk-$version-Setup-x64.exe"
$target = Join-Path $dest $name
if ((Test-Path -LiteralPath $target) -or (Test-Path -LiteralPath "$target.sha256")) { throw 'Output exists, refusing to overwrite' }
$csc = Join-Path $env:SystemRoot 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
$work = Join-Path $dest ('.fd-build-' + [guid]::NewGuid().ToString('N'))
[void][IO.Directory]::CreateDirectory($work)
$utf8 = [Text.UTF8Encoding]::new($false)
$license = Join-Path $root 'LICENSE'
if (!(Test-Path -LiteralPath $license -PathType Leaf)) { $license = Join-Path $PSScriptRoot 'LICENSE' }

# A small original vector mark, encoded as a multi-resolution Windows icon.
function New-FolioSetupIcon([string]$Path) {
    Add-Type -AssemblyName System.Drawing
    $sizes = @(16, 24, 32, 48, 64, 128, 256)
    $pieces = [Collections.Generic.List[byte[]]]::new()
    foreach ($n in $sizes) {
        $bitmap = [Drawing.Bitmap]::new($n, $n)
        $g = [Drawing.Graphics]::FromImage($bitmap)
        $g.SmoothingMode = [Drawing.Drawing2D.SmoothingMode]::AntiAlias
        $g.ScaleTransform(($n/64.0), ($n/64.0))
        $bg = [Drawing.Drawing2D.GraphicsPath]::new()
        $fill = [Drawing.Drawing2D.LinearGradientBrush]::new([Drawing.Rectangle]::new(0,0,64,64),
            [Drawing.Color]::FromArgb(41,111,225),[Drawing.Color]::FromArgb(21,54,143),55.0)
        $pen = [Drawing.Pen]::new([Drawing.Color]::White,4.6)
        $pen.StartCap = $pen.EndCap = [Drawing.Drawing2D.LineCap]::Round
        $ms = [IO.MemoryStream]::new()
        try {
            $bg.AddArc(2,2,26,26,180,90)
            $bg.AddArc(36,2,26,26,270,90)
            $bg.AddArc(36,36,26,26,0,90)
            $bg.AddArc(2,36,26,26,90,90)
            $bg.CloseFigure()
            $g.FillPath($fill,$bg)
            $g.DrawEllipse($pen,14,14,28,28)
            $g.DrawLine($pen,38,38,50,50)
            $pen.Width = 2.8
            $pen.Color = [Drawing.Color]::FromArgb(156,241,247)
            $g.DrawLine($pen,22,25,34,25)
            $g.DrawLine($pen,22,31,29,31)
            $bitmap.Save($ms,[Drawing.Imaging.ImageFormat]::Png)
            $pieces.Add($ms.ToArray())
        } finally { $ms.Dispose(); $pen.Dispose(); $fill.Dispose(); $bg.Dispose(); $g.Dispose(); $bitmap.Dispose() }
    }
    $w = [IO.BinaryWriter]::new([IO.File]::Create($Path))
    try {
        $w.Write([uint16]0); $w.Write([uint16]1); $w.Write([uint16]$sizes.Count)
        $offset = 6 + 16 * $sizes.Count
        for ($i=0; $i -lt $sizes.Count; $i++) {
            $size = [byte]($sizes[$i] % 256)
            $w.Write($size); $w.Write($size); $w.Write([uint16]0)
            $w.Write([uint16]1); $w.Write([uint16]32)
            $w.Write([int]$pieces[$i].Length); $w.Write([int]$offset)
            $offset += $pieces[$i].Length
        }
        foreach ($p in $pieces) { $w.Write($p) }
    } finally { $w.Dispose() }
}

# Get the canonical app-only fingerprint from the checked release manifest.
function Read-FolioAppHash([string]$Path) {
    $z = [IO.Compression.ZipFile]::OpenRead($Path)
    try {
        $manifests = @($z.Entries | Where-Object { $_.FullName.Replace('\','/') -ceq 'FolioDesk/MANIFEST.sha256' })
        if ($manifests.Count -ne 1 -or $manifests[0].Length -gt 1MB) { throw 'Missing release manifest' }
        $r = [IO.StreamReader]::new($manifests[0].Open())
        try { $lines = $r.ReadToEnd().Split([char]10) } finally { $r.Dispose() }
        $app = @($lines | Where-Object { $_ -cmatch '^[0-9a-f]{64}  app/' })
        if (!$app.Count) { throw 'Missing app files' }
        $bytes = $utf8.GetBytes(($app -join [char]10) + [char]10)
        return [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes)).ToLowerInvariant()
    } finally { $z.Dispose() }
}

function Invoke-FolioCompiler([string[]]$Arguments) {
    & $csc @Arguments
    if ($LASTEXITCODE -ne 0) { throw 'Windows installer compilation failed' }
}

function Remove-FolioBuildDirectory([IO.DirectoryInfo]$Dir) {
    if (!$Dir.FullName.StartsWith($work + '\',[StringComparison]::OrdinalIgnoreCase) -and $Dir.FullName -ne $work) {
        throw 'Scratch path out of bounds'
    }
    if ($Dir.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Scratch directory became a link' }
    foreach ($file in $Dir.GetFileSystemInfos()) {
        if ($file.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Scratch file became a link' }
        if ($file -is [IO.DirectoryInfo]) { Remove-FolioBuildDirectory $file }
        else { Remove-Item -LiteralPath $file.FullName }
    }
    [IO.Directory]::Delete($Dir.FullName,$false)
}

try {
    $inputZip = Join-Path $work 'FolioDesk.zip'
    [IO.File]::Copy($inputFile.FullName,$inputZip)
    if ((Get-FileHash -LiteralPath $inputZip).Hash -ne $sha) { throw 'Archive changed during copy' }
    $appHash = Read-FolioAppHash $inputZip
    $icon = Join-Path $work 'FolioDesk.ico'
    New-FolioSetupIcon $icon
    $info = Join-Path $work 'Info.cs'
    $meta = Join-Path $work 'SetupInfo.cs'
    $manifest = Join-Path $work 'app.manifest'
    [IO.File]::WriteAllText($manifest, @'
<?xml version="1.0" encoding="utf-8"?>
<assembly xmlns="urn:schemas-microsoft-com:asm.v1" manifestVersion="1.0">
  <trustInfo xmlns="urn:schemas-microsoft-com:asm.v3">
    <security><requestedPrivileges><requestedExecutionLevel level="asInvoker" uiAccess="false"/></requestedPrivileges></security>
  </trustInfo>
  <application xmlns="urn:schemas-microsoft-com:asm.v3">
    <windowsSettings><dpiAware xmlns="http://schemas.microsoft.com/SMI/2005/WindowsSettings">true</dpiAware></windowsSettings>
  </application>
</assembly>
'@, $utf8)
    [IO.File]::WriteAllText($info, @"
using System.Reflection;
[assembly:AssemblyTitle("FolioDesk Setup")]
[assembly:AssemblyProduct("FolioDesk")]
[assembly:AssemblyCompany("FolioDesk contributors")]
[assembly:AssemblyVersion("$version.0")]
internal static class BuildInfo {
    internal const string Version = "$version";
    internal const string AppHash = "$appHash";
}
"@, $utf8)
    $portable = Join-Path $PSScriptRoot 'Portable.cs'
    $source = Join-Path $PSScriptRoot 'Setup.cs'
    $common = @('/nologo','/optimize+','/platform:x64','/codepage:65001','/utf8output',
        "/win32icon:$icon","/win32manifest:$manifest",'/r:Microsoft.CSharp.dll',
        '/r:System.IO.Compression.dll','/r:System.IO.Compression.FileSystem.dll',
        '/r:System.Web.Extensions.dll','/r:System.Windows.Forms.dll','/r:System.Drawing.dll')
    $remover = Join-Path $work 'Uninstall.exe'
    Invoke-FolioCompiler ($common + @('/target:winexe','/main:SetupEntry','/define:REMOVER',"/out:$remover",$portable,$source,$info))
    $unHash = (Get-FileHash -LiteralPath $remover).Hash.ToLowerInvariant()
    [IO.File]::WriteAllText($meta, ('internal static class SetupInfo { internal const string ZipHash = "' +
        $sha + '"; internal const string UninstallerHash = "' + $unHash + '"; }'), $utf8)
    $output = Join-Path $work $name
    $resources = @("/resource:$inputZip,FolioDesk.zip","/resource:$icon,FolioDesk.ico",
        "/resource:$remover,Uninstall.exe","/resource:$license,source.LICENSE")
    foreach ($file in @('Portable.cs','Setup.cs','installer.ps1','INSTALLER.md','VERSION')) {
        $resources += "/resource:$(Join-Path $PSScriptRoot $file),source.$file"
    }
    $payload = $common + $resources + @($portable,$source,$info,$meta)
    Invoke-FolioCompiler (@('/target:winexe','/main:SetupEntry',"/out:$output") + $payload)
    $check = Start-Process -FilePath $output -ArgumentList '--verify-payload' -Wait -WindowStyle Hidden -PassThru
    if ($check.ExitCode -ne 0) { throw 'Embedded payload failed integrity checks' }
    if ($Integration) {
        $test = Join-Path $work 'SetupSmoke.exe'
        Invoke-FolioCompiler (@('/target:exe','/main:SetupSmoke','/define:INSTALL_TEST',"/out:$test",
            (Join-Path $root 'test\SetupSmoke.cs')) + $payload)
        if ($OfflineDirectory) { & $test ([IO.Path]::GetFullPath($OfflineDirectory)) } else { & $test }
        if ($LASTEXITCODE -ne 0) { throw 'Isolated installer checks failed' }
    }
    $hash = (Get-FileHash -LiteralPath $output -Algorithm SHA256).Hash.ToLowerInvariant()
    [IO.File]::WriteAllText("$output.sha256", ($hash + '  ' + $name + [Environment]::NewLine), $utf8)
    [IO.File]::Move($output,$target)
    [IO.File]::Move("$output.sha256","$target.sha256")
    Write-Host "Verified unsigned Windows x64 setup $name / SHA-256 $hash"
} finally {
    $directory = Get-Item -LiteralPath $work
    if ($directory.Parent.FullName -eq $dest.TrimEnd('\') -and $directory.Name -cmatch '^\.fd-build-[0-9a-f]{32}$') {
        Remove-FolioBuildDirectory $directory
    }
}
