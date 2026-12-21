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
    $MontoyaJar = Join-Path $PSScriptRoot "lib\montoya-api-$MontoyaVersion.jar"
}

if ($env:JAVA_HOME) {
    $exe = if ($env:OS -eq 'Windows_NT') { '.exe' } else { '' }
    $javac = Join-Path (Join-Path $env:JAVA_HOME 'bin') "javac$exe"
    $java = Join-Path (Join-Path $env:JAVA_HOME 'bin') "java$exe"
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

$src = Join-Path $PSScriptRoot 'src\soapui'
$test = Join-Path $PSScriptRoot 'test'
$out = Join-Path $PSScriptRoot 'out'
$distJar = Join-Path $PSScriptRoot 'dist\burp-soapui-exporter.jar'
$classPathSeparator = [IO.Path]::PathSeparator

$buildArgs = @{
    MontoyaJar = $MontoyaJar
    OutputJar  = $distJar
}
if ($DownloadMontoya) {
    $buildArgs.DownloadMontoya = $true
}
& (Join-Path $PSScriptRoot 'build.ps1') @buildArgs

Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $out | Out-Null

function New-TestClasses([string]$name)
{
    $path = Join-Path $PSScriptRoot "build\$name"
    Remove-Item -Recurse -Force $path -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force -Path $path | Out-Null
    return $path
}

Write-Host '=== builder tests ==='
$builderClasses = New-TestClasses 'test-builder'
& $javac -encoding UTF-8 --release 17 -Xlint:all -d $builderClasses `
    (Join-Path $src 'Sample.java') `
    (Join-Path $src 'Json.java') `
    (Join-Path $src 'SoapUiProjectBuilder.java') `
    (Join-Path $src 'PostmanCollectionBuilder.java') `
    (Join-Path $src 'PostmanV1CollectionBuilder.java') `
    (Join-Path $test 'BuilderTest.java') `
    (Join-Path $test 'PostmanBuilderTest.java')
if ($LASTEXITCODE -ne 0) { throw 'Builder test compilation failed' }

& $java -cp $builderClasses soapui.BuilderTest (Join-Path $out 'generated-soapui-project.xml')
if ($LASTEXITCODE -ne 0) { throw 'BuilderTest failed' }
& $java -cp $builderClasses soapui.PostmanBuilderTest `
    (Join-Path $out 'generated-postman-collection.json') `
    (Join-Path $out 'generated-postman-v1-collection.json')
if ($LASTEXITCODE -ne 0) { throw 'PostmanBuilderTest failed' }

Write-Host '=== import tests ==='
$importClasses = New-TestClasses 'test-import'
& $javac -encoding UTF-8 --release 17 -Xlint:all -d $importClasses `
    (Join-Path $src 'Json.java') `
    (Join-Path $src 'JsonParser.java') `
    (Join-Path $src 'ImportedRequest.java') `
    (Join-Path $src 'RawHttpRequest.java') `
    (Join-Path $src 'SoapUiProjectImporter.java') `
    (Join-Path $src 'PostmanCollectionImporter.java') `
    (Join-Path $src 'OpenApiImporter.java') `
    (Join-Path $test 'ImportUnitTest.java') `
    (Join-Path $test 'ImportTest.java')
if ($LASTEXITCODE -ne 0) { throw 'Import test compilation failed' }

& $java -cp $importClasses soapui.ImportUnitTest
if ($LASTEXITCODE -ne 0) { throw 'ImportUnitTest failed' }
& $java -cp $importClasses soapui.ImportTest `
    (Join-Path $out 'generated-soapui-project.xml') `
    (Join-Path $out 'generated-postman-v1-collection.json') `
    (Join-Path $out 'generated-postman-collection.json')
if ($LASTEXITCODE -ne 0) { throw 'ImportTest failed' }

Write-Host '=== resolver tests ==='
$resolverClasses = New-TestClasses 'test-resolver'
& $javac -encoding UTF-8 --release 17 -Xlint:all -classpath $MontoyaJar -d $resolverClasses `
    (Join-Path $src 'Reflect.java') `
    (Join-Path $src 'SelectionResolver.java') `
    (Join-Path $test 'fake\burp\Z_s6.java') `
    (Join-Path $test 'fake\burp\Zqpd.java') `
    (Join-Path $test 'fake\burp\Zpif.java') `
    (Join-Path $test 'ResolverUnitTest.java')
if ($LASTEXITCODE -ne 0) { throw 'Resolver test compilation failed' }

& $java -classpath "$resolverClasses$classPathSeparator$MontoyaJar" soapui.ResolverUnitTest
if ($LASTEXITCODE -ne 0) { throw 'ResolverUnitTest failed' }

Write-Host '=== jar smoke test ==='
$smokeClasses = New-TestClasses 'test-smoke'
& $javac -encoding UTF-8 --release 17 -Xlint:all -classpath $MontoyaJar -d $smokeClasses `
    (Join-Path $test 'JarSmokeTest.java')
if ($LASTEXITCODE -ne 0) { throw 'Jar smoke test compilation failed' }

& $java -classpath "$smokeClasses$classPathSeparator$MontoyaJar" JarSmokeTest $distJar
if ($LASTEXITCODE -ne 0) { throw 'JarSmokeTest failed' }

Write-Host 'All tests passed.'
