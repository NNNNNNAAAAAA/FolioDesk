# SPDX-License-Identifier: EPL-1.0
# Windows x64, PowerShell 7. Use a clean, extracted DocFetcher 1.1.27 portable runtime.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$DocFetcherHome,
    [Parameter(Mandatory)][string]$JdkHome
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$engine = (Resolve-Path -LiteralPath $DocFetcherHome).Path
$jdk = (Resolve-Path -LiteralPath $JdkHome).Path
if ($engine.Contains(';') -or $root.Contains(';')) { throw 'Unexpected classpath separator.' }

# Avoid TestAll here. Desktop integration and system OCR depend on the host.
& (Join-Path $root 'build.ps1') -DocFetcherHome $engine -JdkHome $jdk -Test

$classes = Join-Path $root 'build\classes'
$tests = @('ParserSmoke281', 'SearchSmoke27')
$files = foreach ($case in $tests) { Join-Path $PSScriptRoot "$case.java" }
& (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -proc:none -cp "$classes;$engine\lib\*" -d $classes @files
if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed.' }

Push-Location -LiteralPath $engine
try {
    foreach ($case in $tests) {
        $scratch = Join-Path $root ('build\checks-' + [guid]::NewGuid().ToString('N'))
        [void][IO.Directory]::CreateDirectory($scratch)
        & .\jre\bin\java.exe '-Xmx512m' '-Xss2m' '-Dfile.encoding=UTF-8' '-Djava.library.path=lib' `
            "-Duser.home=$scratch" "-Djava.io.tmpdir=$scratch" -cp "$classes;lib/*;lang" $case search
        if ($LASTEXITCODE -ne 0) { throw "$case failed." }
        Write-Host "Passed $case"
    }
} finally { Pop-Location }

# Includes edit, insert, rename, removal and exclusion checks in both analyzers.
& (Join-Path $PSScriptRoot 'acceptance.ps1') -DocFetcherHome $engine -JdkHome $jdk -Trials 1
