# SPDX-License-Identifier: EPL-1.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$DocFetcherHome,
    [string]$JdkHome = $env:JAVA_HOME,
    [switch]$Test,
    [switch]$TestOcr,
    [switch]$TestAll,
    [switch]$TestMultilingual,
    [switch]$Start
)
$ErrorActionPreference = 'Stop'
if ($TestMultilingual) { $TestAll = $true; $TestOcr = $true }
$engine = (Resolve-Path -LiteralPath $DocFetcherHome).Path
$out = Join-Path $PSScriptRoot 'build\classes'
$java = Join-Path $engine 'jre\bin\java.exe'
$javaw = Join-Path $engine 'jre\bin\javaw.exe'
$lib = Join-Path $engine 'lib'
if (!(Test-Path -LiteralPath $java) -or !(Test-Path -LiteralPath $javaw) -or
    !(Get-ChildItem -LiteralPath $lib -Filter 'net.sourceforge.docfetcher-1.1.27-portable*.jar')) {
    throw 'Expected the extracted DocFetcher 1.1.27 portable Windows x64 directory.'
}
$javac = if ($JdkHome) { Join-Path $JdkHome 'bin\javac.exe' } else { (Get-Command javac.exe -ErrorAction Stop).Source }
$src = Join-Path $PSScriptRoot 'src'
[void][IO.Directory]::CreateDirectory($out)
$tests = @('Smoke')
if ($TestAll) {
    $tests += @('FragmentSmoke', 'IndexSmoke', 'WorkflowSmoke', 'OcrSmoke', 'SearchSmoke', 'IndexSmoke13', 'WorkspaceSmoke',
        'IndexSmoke16', 'SearchSmoke16', 'PreviewSmoke', 'DeskSmoke16', 'StartupSmoke18',
        'OcrSettings17', 'OcrFusion17', 'OcrSession17', 'OcrMultilingual17',
        'SearchSmoke24', 'OcrBackground21', 'FormatSmoke22', 'PreviewSmoke23', 'ShareSmoke24',
        'ScheduleSmoke28', 'ArchiveSmoke25', 'OcrSmoke26', 'SearchSmoke27', 'PreviewSmoke28', 'ParserSmoke281')
}
elseif ($TestOcr) { $tests += 'OcrSmoke' }
$files = @(Get-ChildItem -LiteralPath $src -Filter '*.java' -File | ForEach-Object { $_.FullName })
if ($Test -or $TestOcr -or $TestAll) {
    foreach ($case in $tests) { $files += Join-Path $PSScriptRoot "test\$case.java" }
    if ($TestAll) { $files += Join-Path $PSScriptRoot 'test\SearchStress16.java' }
}
& $javac -encoding UTF-8 -proc:none -cp "$lib\*" -d $out @files
if ($LASTEXITCODE -ne 0) { throw 'Compilation failed.' }
Copy-Item -LiteralPath (Join-Path $src 'DeskOCR.ps1') -Destination $out -Force
Write-Host 'Compiled FolioDesk.'
if ($Test -or $TestOcr -or $TestAll) {
    Push-Location -LiteralPath $engine
    try {
        $mode = if ($TestOcr) { 'ocr' } else { 'search' }
        $scratch = Join-Path $PSScriptRoot ('build\checks-' + [guid]::NewGuid().ToString('N'))
        [void][IO.Directory]::CreateDirectory($scratch)
        foreach ($case in $tests) {
            $option = $mode
            if ($TestMultilingual -and $case -eq 'OcrSettings17') { $option = 'probe' }
            if ($TestMultilingual -and $case -eq 'OcrMultilingual17') { $option = 'full' }
            & $java '-Xmx768m' '-Xss2m' '-Dfile.encoding=UTF-8' '-Djava.library.path=lib' "-Duser.home=$scratch" "-Djava.io.tmpdir=$scratch" -cp "$out;lib/*;lang" $case $option
            if ($LASTEXITCODE -ne 0) { throw "$case failed." }
            Write-Host "Passed $case"
        }
        Write-Host "Generated test files: $scratch"
    } finally { Pop-Location }
}
if ($Start) {
    $launcher = '-Xmx48m -cp "' + $out + ';lib/*;lang" DeskStart'
    Start-Process -FilePath $javaw -ArgumentList $launcher -WorkingDirectory $engine
}
