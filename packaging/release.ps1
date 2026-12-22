# SPDX-License-Identifier: EPL-1.0
# Run with PowerShell 7 from a clean checkout. Only application code is distributed.
[CmdletBinding()]
param([string]$JdkHome = $env:JAVA_HOME)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$version = (Get-Content -LiteralPath (Join-Path $PSScriptRoot 'VERSION') -Raw).Trim()
if ($version -notmatch '^[0-9]+\.[0-9]+\.[0-9]+$') { throw 'Invalid version' }
$dist = Join-Path $root 'dist'
$build = Join-Path $root 'build'
$work = Join-Path $build ("package-" + [Guid]::NewGuid().ToString('N'))
$bundle = Join-Path $work 'FolioDesk'
$classes = Join-Path $bundle 'app'
$src = Join-Path $root 'src'
$javac = Join-Path $JdkHome 'bin\javac.exe'
$csc = Join-Path $env:SystemRoot 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
foreach ($d in @($dist, $classes)) { [void][IO.Directory]::CreateDirectory($d) }

# JNA and PDFBox are used only as a compile-time dependency here.
$pdf = Join-Path $build 'pdfbox-2.0.35.jar'
if (!(Test-Path -LiteralPath $pdf)) {
    Invoke-WebRequest 'https://repo.maven.apache.org/maven2/org/apache/pdfbox/pdfbox/2.0.35/pdfbox-2.0.35.jar' -OutFile $pdf
}
if ((Get-FileHash $pdf).Hash -ne '76C38618DA608EF947538C60E0214F5ADBF8B047973D6E32DA23FCB82CBAB11B') { throw 'Unexpected PDFBox checksum' }
$jna = Join-Path $build 'jna-3.2.7.jar'
if (!(Test-Path -LiteralPath $jna)) {
    Invoke-WebRequest 'https://repo.maven.apache.org/maven2/net/java/dev/jna/jna/3.2.7/jna-3.2.7.jar' -OutFile $jna
}
if ((Get-FileHash $jna).Hash -ne '722B31D0C8B14A7E7E24F332C88E7DC658C1703F7E03813670B9CC89CE795606') { throw 'Unexpected JNA checksum' }
$javaFiles = @(Get-ChildItem -LiteralPath $src -Filter '*.java' -File | ForEach-Object { $_.FullName })
& $javac -encoding UTF-8 -proc:none -source 8 -target 8 -cp "$pdf;$jna" -d $classes @javaFiles
if ($LASTEXITCODE -ne 0) { throw 'Compilation failed' }
Copy-Item -LiteralPath (Join-Path $src 'DeskOCR.ps1') -Destination $classes
$info = Join-Path $work 'BuildInfo.cs'
[IO.File]::WriteAllText($info,('[assembly:System.Reflection.AssemblyVersion("' + $version + '.0")] internal static class BuildInfo { internal const string Version = "' + $version + '"; }'))
$opts = @('/nologo','/optimize+','/platform:x64','/codepage:65001','/utf8output',
    '/r:System.IO.Compression.dll','/r:System.IO.Compression.FileSystem.dll',
    '/r:System.Web.Extensions.dll','/r:System.Windows.Forms.dll','/r:System.Drawing.dll')
$launcher = Join-Path $PSScriptRoot 'Portable.cs'
$exe = Join-Path $bundle 'FolioDesk.exe'
& $csc @opts /target:winexe "/out:$exe" $launcher $info
if ($LASTEXITCODE -ne 0) { throw 'Windows launcher compilation failed' }
foreach ($doc in @('LICENSE','README.md','THIRD_PARTY.md')) { Copy-Item -LiteralPath (Join-Path $root $doc) -Destination $bundle }
foreach ($doc in @('VERSION','START.txt')) { Copy-Item -LiteralPath (Join-Path $PSScriptRoot $doc) -Destination $bundle }
# Include the corresponding FolioDesk source and its build recipe; never copy the workspace.
$source = Join-Path $bundle 'source'
foreach ($d in @('src','test','packaging')) { [void][IO.Directory]::CreateDirectory((Join-Path $source $d)) }
foreach ($path in @('build.ps1','README.md','THIRD_PARTY.md','LICENSE','src\DeskOCR.ps1','test\Smoke.java',
    'packaging\Portable.cs','packaging\VERSION','packaging\START.txt','packaging\release.ps1','packaging\RELEASE.md')) {
    Copy-Item -LiteralPath (Join-Path $root $path) -Destination (Join-Path $source $path)
}
foreach ($f in $javaFiles) { Copy-Item -LiteralPath $f -Destination (Join-Path $source 'src') }
$unexpected = Get-ChildItem $bundle -File -Recurse | Where-Object {
    $_.Extension -in @('.jar','.dll','.properties','.tsv','.gz','.log','.lnk') -or
    ($_.Extension -eq '.exe' -and $_.FullName -ne $exe)
}
if ($unexpected) { throw 'Unexpected runtime, personal data or binary' }
$zip = Join-Path $dist ("FolioDesk-" + $version + "-windows-x64.zip")
if (Test-Path -LiteralPath $zip) { throw 'An archive for this version already exists in dist' }
[IO.Compression.ZipFile]::CreateFromDirectory($bundle, $zip, [IO.Compression.CompressionLevel]::Optimal, $true)
$hash = (Get-FileHash -LiteralPath $zip).Hash.ToLowerInvariant()
[IO.File]::WriteAllText("$zip.sha256", ($hash + '  ' + [IO.Path]::GetFileName($zip) + [Environment]::NewLine))
$tester = Join-Path $work 'CheckUpdate.exe'
& $csc @opts /target:exe /define:TESTING "/out:$tester" $launcher $info
if ($LASTEXITCODE -ne 0) { throw 'Updater harness compilation failed' }
& $tester --test-update $zip
if ($LASTEXITCODE -ne 0) { throw 'Update checks failed' }
Write-Host "Verified Windows x64 release $version / SHA-256 $hash"
