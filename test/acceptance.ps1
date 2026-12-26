# SPDX-License-Identifier: EPL-1.0
# Windows x64, PowerShell 7. A new workspace is used per run. No existing profile is opened.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$DocFetcherHome,
    [string]$JdkHome = $env:JAVA_HOME,
    [ValidateRange(1,20)][int]$Trials = 5,
    [switch]$KeepFixtures
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$engine = (Resolve-Path -LiteralPath $DocFetcherHome).Path
$java = Join-Path $engine 'jre\bin\java.exe'
$lib = Join-Path $engine 'lib'
$javac = if ($JdkHome) { Join-Path $JdkHome 'bin\javac.exe' } else { (Get-Command javac.exe -ErrorAction Stop).Source }
if (!(Test-Path -LiteralPath $java -PathType Leaf) -or !(Test-Path -LiteralPath $javac -PathType Leaf) -or
    !(Get-ChildItem -LiteralPath $lib -Filter 'net.sourceforge.docfetcher-1.1.27-portable*.jar')) {
    throw 'Expected a JDK and DocFetcher 1.1.27 portable Windows x64.'
}
if ($engine.Contains(';') -or $root.Contains(';')) { throw 'Java classpath directories cannot contain semicolons.' }
if ([IO.DriveInfo]::new([IO.Path]::GetPathRoot($root)).AvailableFreeSpace -lt 3GB) {
    throw 'Allow at least 3 GiB free before running the acceptance tests.'
}
$base = Join-Path $root 'build\acceptance-dev'
[void][IO.Directory]::CreateDirectory($base)
$run = (New-Item -ItemType Directory -Path (Join-Path $base ('run-' + [guid]::NewGuid().ToString('N').Substring(0, 10)))).FullName
$scratch = (New-Item -ItemType Directory -Path (Join-Path $run 'work')).FullName
$classes = (New-Item -ItemType Directory -Path (Join-Path $scratch 'classes')).FullName
$summary = Join-Path $run 'summary.txt'

function Invoke-FolioAcceptanceJvm([string]$Name, [string]$Directory, [string]$Entry) {
    $out = Join-Path $Directory 'stdout.log'
    $err = Join-Path $Directory 'stderr.log'
    $tmp = (New-Item -ItemType Directory -Path (Join-Path $Directory 'java-temp')).FullName
    $argsText = '-Xmx768m -Xss2m -Dfile.encoding=UTF-8 "-Djava.library.path={0}" "-Duser.home={1}" "-Djava.io.tmpdir={2}" -cp "{3};{0}\*;{4}\lang" {5}' -f $lib,$Directory,$tmp,$classes,$engine,$Entry
    $process = Start-Process -FilePath $java -ArgumentList $argsText -WorkingDirectory $Directory -WindowStyle Hidden -PassThru -RedirectStandardOutput $out -RedirectStandardError $err
    $peak = [long]0
    try {
        while (!$process.WaitForExit(200)) {
            $process.Refresh()
            if (!$process.HasExited) { $peak = [Math]::Max($peak, $process.PeakWorkingSet64) }
        }
        $process.WaitForExit()
        $code = $process.ExitCode
    } finally { $process.Dispose() }
    $lines = @(Get-Content -LiteralPath $out -Encoding UTF8 | Where-Object { $_ -match '^(Generated |INDEX |UPDATE |RESULT )' })
    $lines += "PROCESS $Name peakWorkingSetBytes=$peak"
    $lines | Add-Content -LiteralPath $summary -Encoding UTF8
    $lines | ForEach-Object { Write-Host $_ }
    $queries = Join-Path $Directory 'queries.tsv'
    if (Test-Path -LiteralPath $queries) { Copy-Item -LiteralPath $queries -Destination (Join-Path $run "$Name.tsv") }
    if ($code -ne 0) {
        Get-Content -LiteralPath $err,$out -Tail 16 -Encoding UTF8 | ForEach-Object { Write-Host $_ }
        throw "$Name failed with exit code $code. Results in $run"
    }
}

try {
    $files = @(Get-ChildItem -LiteralPath (Join-Path $root 'src') -Filter '*.java' -File | ForEach-Object { $_.FullName })
    $files += Join-Path $PSScriptRoot 'Acceptance.java'
    $files += Join-Path $PSScriptRoot 'AcceptanceCorpus.java'
    Get-FileHash -LiteralPath ($files + $PSCommandPath) -Algorithm SHA256 |
        ForEach-Object { $_.Hash + '  ' + [IO.Path]::GetFileName($_.Path) } |
        Set-Content -LiteralPath (Join-Path $run 'source-sha256.txt') -Encoding UTF8
    & $javac -encoding UTF-8 -proc:none -cp "$lib\*" -d $classes @files
    if ($LASTEXITCODE -ne 0) { throw 'Compilation failed.' }
    Invoke-FolioAcceptanceJvm 'generate' $scratch 'AcceptanceCorpus'
    foreach ($choice in @(0,2)) {
        $mode = if ($choice -eq 0) { 'standard' } else { 'ansj' }
        $dir = (New-Item -ItemType Directory -Path (Join-Path $scratch $mode)).FullName
        Invoke-FolioAcceptanceJvm $mode $dir "Acceptance $choice $Trials"
    }
    Write-Host "PASS. Summary and per-query TSV files in $run"
} finally {
    # Never recursively remove a user profile, a supplied path or a linked directory.
    if (!$KeepFixtures) {
        $resolved = (Resolve-Path -LiteralPath $scratch).Path
        $expected = [IO.Path]::GetFullPath((Join-Path $run 'work'))
        if ($resolved -ne $expected -or (Split-Path $run -Parent) -ne $base -or (Split-Path $run -Leaf) -notmatch '^run-[a-f0-9]{10}$') {
            throw 'Unexpected scratch path, cleanup skipped.'
        }
        foreach ($path in @((Join-Path $root 'build'),$base,$run,$resolved)) {
            if ((Get-Item -LiteralPath $path -Force).Attributes -band [IO.FileAttributes]::ReparsePoint) {
                throw 'Linked scratch path, cleanup skipped.'
            }
        }
        if (Get-ChildItem -LiteralPath $resolved -Force -Recurse -Attributes ReparsePoint) {
            throw 'Linked scratch contents, cleanup skipped.'
        }
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
