# Runs the standalone test harnesses for the extension.
#
# Requirements:
#   - JDK 17 or newer (javac/java on PATH or JAVA_HOME set)
#   - Montoya API jar: pass -MontoyaJar, set MONTOYA_JAR, place
#     lib\montoya-api-2026.7.jar, or use -DownloadMontoya.

param(
    [string]$MontoyaJar = $env:MONTOYA_JAR,
    [switch]$DownloadMontoya
)

$ErrorActionPreference = 'Stop'

$MontoyaVersion = '2026.7'
if (-not $MontoyaJar) {
    $MontoyaJar = "$PSScriptRoot\lib\montoya-api-$MontoyaVersion.jar"
}

if ($env:JAVA_HOME) {
    $javac = Join-Path $env:JAVA_HOME 'bin\javac.exe'
    $java = Join-Path $env:JAVA_HOME 'bin\java.exe'
    if (-not (Test-Path $javac)) {
        throw "javac not found under JAVA_HOME: $javac"
    }
    if (-not (Test-Path $java)) {
        throw "java not found under JAVA_HOME: $java"
    }
}
else {
    $javac = 'javac'
    $java = 'java'
}

$buildArgs = @{
    MontoyaJar = $MontoyaJar
    OutputJar  = "$PSScriptRoot\dist\burp-soapui-exporter.jar"
}
if ($DownloadMontoya) {
    $buildArgs.DownloadMontoya = $true
}
& "$PSScriptRoot\build.ps1" @buildArgs

$out = "$PSScriptRoot\out"
Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $out | Out-Null

function New-TestClasses([string]$name)
{
    $path = "$PSScriptRoot\build\$name"
    Remove-Item -Recurse -Force $path -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force -Path $path | Out-Null
    return $path
}

Write-Host '=== builder tests ==='
$builderClasses = New-TestClasses 'test-builder'
& $javac -encoding UTF-8 --release 17 -Xlint:all -d $builderClasses `
    "$PSScriptRoot\src\soapui\Sample.java" `
    "$PSScriptRoot\src\soapui\Json.java" `
    "$PSScriptRoot\src\soapui\SoapUiProjectBuilder.java" `
    "$PSScriptRoot\src\soapui\PostmanCollectionBuilder.java" `
    "$PSScriptRoot\src\soapui\PostmanV1CollectionBuilder.java" `
    "$PSScriptRoot\test\BuilderTest.java" `
    "$PSScriptRoot\test\PostmanBuilderTest.java"
if ($LASTEXITCODE -ne 0) { throw 'Builder test compilation failed' }

& $java -cp $builderClasses soapui.BuilderTest "$out\generated-soapui-project.xml"
if ($LASTEXITCODE -ne 0) { throw 'BuilderTest failed' }
& $java -cp $builderClasses soapui.PostmanBuilderTest `
    "$out\generated-postman-collection.json" `
    "$out\generated-postman-v1-collection.json"
if ($LASTEXITCODE -ne 0) { throw 'PostmanBuilderTest failed' }

Write-Host '=== import tests ==='
$importClasses = New-TestClasses 'test-import'
& $javac -encoding UTF-8 --release 17 -Xlint:all -d $importClasses `
    "$PSScriptRoot\src\soapui\Json.java" `
    "$PSScriptRoot\src\soapui\JsonParser.java" `
    "$PSScriptRoot\src\soapui\ImportedRequest.java" `
    "$PSScriptRoot\src\soapui\RawHttpRequest.java" `
    "$PSScriptRoot\src\soapui\SoapUiProjectImporter.java" `
    "$PSScriptRoot\src\soapui\PostmanCollectionImporter.java" `
    "$PSScriptRoot\test\ImportUnitTest.java" `
    "$PSScriptRoot\test\ImportTest.java"
if ($LASTEXITCODE -ne 0) { throw 'Import test compilation failed' }

& $java -cp $importClasses soapui.ImportUnitTest
if ($LASTEXITCODE -ne 0) { throw 'ImportUnitTest failed' }
& $java -cp $importClasses soapui.ImportTest `
    "$out\generated-soapui-project.xml" `
    "$out\generated-postman-v1-collection.json" `
    "$out\generated-postman-collection.json"
if ($LASTEXITCODE -ne 0) { throw 'ImportTest failed' }

Write-Host '=== resolver tests ==='
$resolverClasses = New-TestClasses 'test-resolver'
& $javac -encoding UTF-8 --release 17 -Xlint:all -classpath $MontoyaJar -d $resolverClasses `
    "$PSScriptRoot\src\soapui\Reflect.java" `
    "$PSScriptRoot\src\soapui\SelectionResolver.java" `
    "$PSScriptRoot\test\fake\burp\Z_s6.java" `
    "$PSScriptRoot\test\fake\burp\Zqpd.java" `
    "$PSScriptRoot\test\fake\burp\Zpif.java" `
    "$PSScriptRoot\test\ResolverUnitTest.java"
if ($LASTEXITCODE -ne 0) { throw 'Resolver test compilation failed' }

& $java -classpath "$resolverClasses;$MontoyaJar" soapui.ResolverUnitTest
if ($LASTEXITCODE -ne 0) { throw 'ResolverUnitTest failed' }

Write-Host '=== jar smoke test ==='
$smokeClasses = New-TestClasses 'test-smoke'
& $javac -encoding UTF-8 --release 17 -Xlint:all -classpath $MontoyaJar -d $smokeClasses `
    "$PSScriptRoot\test\JarSmokeTest.java"
if ($LASTEXITCODE -ne 0) { throw 'Jar smoke test compilation failed' }

& $java -classpath "$smokeClasses;$MontoyaJar" JarSmokeTest `
    "$PSScriptRoot\dist\burp-soapui-exporter.jar"
if ($LASTEXITCODE -ne 0) { throw 'JarSmokeTest failed' }

Write-Host 'All tests passed.'
