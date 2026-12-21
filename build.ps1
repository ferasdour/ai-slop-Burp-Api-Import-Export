# Builds the Burp Site Map Exporter extension.
#
# Requirements:
#   - JDK 17 or newer (javac/jar on PATH or JAVA_HOME set)
#   - Montoya API jar: pass -MontoyaJar, set MONTOYA_JAR, place
#     lib\montoya-api-2026.7.jar, or use -DownloadMontoya.

param(
    [string]$MontoyaJar = $env:MONTOYA_JAR,
    [string]$OutputJar = '',
    [switch]$DownloadMontoya
)

$ErrorActionPreference = 'Stop'

if (-not $OutputJar) {
    $OutputJar = Join-Path $PSScriptRoot 'dist\burp-soapui-exporter.jar'
}

$MontoyaVersion = '2026.7'
$MontoyaUrl = "https://repo1.maven.org/maven2/net/portswigger/burp/extensions/montoya-api/$MontoyaVersion/montoya-api-$MontoyaVersion.jar"
$MontoyaSha256 = 'cb852b7b883290fcc1d21b13d80fa10f5b13a0f57335d710d2b1e5956ecb2a94'

if (-not $MontoyaJar) {
    $MontoyaJar = Join-Path $PSScriptRoot "lib\montoya-api-$MontoyaVersion.jar"
}

if ($DownloadMontoya -and -not (Test-Path $MontoyaJar)) {
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $MontoyaJar) | Out-Null
    Write-Host "Downloading Montoya API $MontoyaVersion..."
    Invoke-WebRequest -Uri $MontoyaUrl -OutFile $MontoyaJar -UseBasicParsing

    $actualHash = (Get-FileHash -Algorithm SHA256 $MontoyaJar).Hash.ToLowerInvariant()
    if ($actualHash -ne $MontoyaSha256) {
        Remove-Item -Force $MontoyaJar -ErrorAction SilentlyContinue
        throw "Montoya API jar checksum mismatch: expected $MontoyaSha256, got $actualHash"
    }
}

if (-not (Test-Path $MontoyaJar)) {
    throw "Montoya API jar not found: $MontoyaJar`nDownload it from $MontoyaUrl`nor run: .\build.ps1 -DownloadMontoya"
}

if ($env:JAVA_HOME) {
    $exe = if ($env:OS -eq 'Windows_NT') { '.exe' } else { '' }
    $javac = Join-Path (Join-Path $env:JAVA_HOME 'bin') "javac$exe"
    $jarTool = Join-Path (Join-Path $env:JAVA_HOME 'bin') "jar$exe"
    if (-not (Test-Path $javac)) {
        throw "javac not found under JAVA_HOME: $javac"
    }
    if (-not (Test-Path $jarTool)) {
        throw "jar not found under JAVA_HOME: $jarTool"
    }
}
else {
    $javac = 'javac'
    $jarTool = 'jar'
}

$classes = Join-Path $PSScriptRoot 'build\classes'
Remove-Item -Recurse -Force $classes -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $classes | Out-Null

& $javac -encoding UTF-8 --release 17 -classpath $MontoyaJar -d $classes (Get-ChildItem (Join-Path $PSScriptRoot 'src\soapui\*.java')).FullName
if ($LASTEXITCODE -ne 0) { throw 'Compilation failed' }

Copy-Item -Recurse -Force (Join-Path $PSScriptRoot 'resources\*') $classes
Copy-Item -Force (Join-Path $PSScriptRoot 'LICENSE') $classes
Copy-Item -Force (Join-Path $PSScriptRoot 'README.md') $classes

$outputDir = Split-Path -Parent $OutputJar
if ($outputDir) {
    New-Item -ItemType Directory -Force -Path $outputDir | Out-Null
}
Remove-Item -Force $OutputJar -ErrorAction SilentlyContinue
& $jarTool --create --file $OutputJar -C $classes .
if ($LASTEXITCODE -ne 0) { throw 'Packaging failed' }

Write-Host "Built $OutputJar"
