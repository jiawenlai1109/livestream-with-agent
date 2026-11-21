$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$config = Join-Path $root '.local/jdk-home.txt'
if (-not (Test-Path -LiteralPath $config)) { throw "请在 $config 写入 JDK 25 根目录，参见 README.md。" }
$jdk = (Get-Content -LiteralPath $config -Raw -Encoding UTF8).Trim().Trim([char]0xFEFF)
$java = Join-Path $jdk 'bin/java.exe'
if (-not (Test-Path -LiteralPath $java)) { throw "未找到 Java：$java" }
$version = (& $java -version 2>&1 | Out-String)
if ($version -notmatch '(?m)version "25(?:[.+"]|$)') { throw "需要 JDK 25，实际版本：$version" }
if (-not (Test-Path -LiteralPath (Join-Path $jdk 'bin/javac.exe'))) { throw "需要完整 JDK：$jdk" }
$oldJavaHome = $env:JAVA_HOME
$oldMavenHome = $env:MAVEN_USER_HOME
try {
    $env:JAVA_HOME = (Resolve-Path -LiteralPath $jdk).Path
    $env:MAVEN_USER_HOME = Join-Path $root '.local/maven'
    $repo = Join-Path $env:MAVEN_USER_HOME 'repository'
    New-Item -ItemType Directory -Force -Path $repo | Out-Null
    Push-Location -LiteralPath $root
    try {
        & (Join-Path $root 'mvnw.cmd') "-Dmaven.repo.local=$repo" @args
        $result = $LASTEXITCODE
    } finally { Pop-Location }
} finally {
    $env:JAVA_HOME = $oldJavaHome
    $env:MAVEN_USER_HOME = $oldMavenHome
}
exit $result
