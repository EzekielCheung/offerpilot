# OfferPilot 客户端运行时装配
#
# 安装包里不能指望用户机器上有 JDK 21 和 Node.js，所以打包前先把两样东西做成
# 自包含的 runtime：
#   runtime/jre            jlink 裁剪出的最小 JRE（Spring Boot + Tomcat + SQLite 够用）
#   runtime/node/node.exe  单独一个 node.exe，给 patchright driver 跑 cli.js
#   runtime/offerpilot.jar 后端产物（版本号从文件名里剥掉，避免每次升级改配置）
#
# 用法（在 electron/ 目录下）：npm run runtime

param(
    [string]$Jdk = $env:JAVA_HOME,
    [string]$NodeExe = ''
)

$ErrorActionPreference = 'Stop'

$electronDir = Split-Path -Parent $PSScriptRoot
$repoRoot = Split-Path -Parent $electronDir
$runtimeDir = Join-Path $electronDir 'runtime'
$jreDir = Join-Path $runtimeDir 'jre'
$nodeDir = Join-Path $runtimeDir 'node'

function Info($msg) { Write-Host "  $msg" -ForegroundColor Gray }
function Ok($msg)   { Write-Host "  [OK] $msg" -ForegroundColor Green }
function Warn($msg) { Write-Host "  [!] $msg" -ForegroundColor Yellow }
function Fail($msg) { Write-Host "  [X] $msg" -ForegroundColor Red; exit 1 }

Write-Host "`n=== 装配客户端运行时 ===" -ForegroundColor Cyan

# ---------- JDK ----------
if (-not $Jdk -or -not (Test-Path (Join-Path $Jdk 'bin\jlink.exe'))) {
    $candidates = @(
        'E:\Git_doc\jdk-21',
        'D:\tools\JDK21',
        'C:\Program Files\Java\jdk-21',
        'C:\Program Files\Eclipse Adoptium\jdk-21.0.13.9-hotspot'
    )
    if ($env:ProgramFiles) {
        $adoptium = Join-Path $env:ProgramFiles 'Eclipse Adoptium'
        if (Test-Path $adoptium) {
            Get-ChildItem $adoptium -Directory | ForEach-Object { $candidates += $_.FullName }
        }
        $candidates += (Join-Path $env:ProgramFiles 'Java')
    }
    foreach ($c in $candidates) {
        if ($c -and (Test-Path (Join-Path $c 'bin\jlink.exe'))) { $Jdk = $c; break }
    }
}
if (-not $Jdk -or -not (Test-Path (Join-Path $Jdk 'bin\jlink.exe'))) {
    Fail "没找到 JDK 21（需要 bin\jlink.exe）。请设置 JAVA_HOME 或用 -Jdk 指定路径。"
}
Ok "JDK: $Jdk"

# ---------- 后端 jar ----------
$libs = Join-Path $repoRoot 'build\libs'
if (-not (Test-Path $libs)) { Fail "没有 build\libs，请先在仓库根目录执行 gradlew bootJar" }
$jar = Get-ChildItem $libs -Filter 'offerpilot-*.jar' | Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $jar) { Fail "build\libs 里没有 offerpilot-*.jar，请先执行 gradlew bootJar" }
New-Item -ItemType Directory -Force -Path $runtimeDir | Out-Null
Copy-Item $jar.FullName (Join-Path $runtimeDir 'offerpilot.jar') -Force
Ok "后端 jar: $($jar.Name) -> runtime\offerpilot.jar"

# ---------- 模块依赖 ----------
# 先用 jdeps 算出真实依赖，再并上一份固定清单兜底：
# Spring Boot 的反射 / SPI 加载 jdeps 看不出来，少一个模块就是启动期 NoClassDefFoundError。
$baseModules = @(
    'java.base', 'java.compiler', 'java.datatransfer', 'java.desktop', 'java.instrument',
    'java.logging', 'java.management', 'java.naming', 'java.net.http', 'java.prefs',
    'java.scripting', 'java.security.jgss', 'java.security.sasl', 'java.sql', 'java.sql.rowset',
    'java.transaction.xa', 'java.xml', 'java.xml.crypto',
    'jdk.charsets', 'jdk.crypto.ec', 'jdk.jfr', 'jdk.unsupported', 'jdk.zipfs'
)

$modules = $baseModules
try {
    $jdkModules = & (Join-Path $Jdk 'bin\jdeps.exe') --ignore-missing-deps --print-module-deps --multi-release 21 $jar.FullName 2>$null
    if ($LASTEXITCODE -eq 0 -and $jdkModules) {
        $fromJdeps = ($jdkModules -join ',') -split ',' | Where-Object { $_ -and $_.Trim() -ne '' }
        $modules = @($baseModules + $fromJdeps) | Sort-Object -Unique
        Info "jdeps 依赖分析成功"
    } else {
        Warn "jdeps 分析失败，使用固定模块清单"
    }
} catch {
    Warn "jdeps 不可用，使用固定模块清单"
}
Info "模块数: $($modules.Count)"

# ---------- jlink ----------
if (Test-Path $jreDir) { Remove-Item $jreDir -Recurse -Force }
& (Join-Path $Jdk 'bin\jlink.exe') --add-modules ($modules -join ',') --strip-debug --no-header-files --no-man-pages --compress=zip-6 --output $jreDir
if ($LASTEXITCODE -ne 0 -or -not (Test-Path (Join-Path $jreDir 'bin\java.exe'))) {
    Warn "--compress=zip-6 不被支持，改用 --compress=2 重试"
    if (Test-Path $jreDir) { Remove-Item $jreDir -Recurse -Force }
    & (Join-Path $Jdk 'bin\jlink.exe') --add-modules ($modules -join ',') --strip-debug --no-header-files --no-man-pages --compress=2 --output $jreDir
}
if (-not (Test-Path (Join-Path $jreDir 'bin\java.exe'))) { Fail "jlink 失败，runtime\jre 里没有 java.exe" }
$jreSize = [math]::Round((Get-ChildItem $jreDir -Recurse | Measure-Object Length -Sum).Sum / 1MB, 1)
Ok "JRE: $jreSize MB"

# ---------- Node ----------
# 先看标准安装目录，再退回 PATH：PATH 里可能排着 nvm / 便携版 / 其他工具自带的 node，
# 那些不是用户机器上"正式安装"的那一份，打进安装包不合适。
if (-not $NodeExe -and $env:ProgramFiles) {
    $standard = Join-Path $env:ProgramFiles 'nodejs\node.exe'
    if (Test-Path $standard) { $NodeExe = $standard }
}
if (-not $NodeExe) {
    $cmd = Get-Command node -ErrorAction SilentlyContinue
    if ($cmd) { $NodeExe = $cmd.Source }
}
if (-not $NodeExe -and $env:ProgramFiles) {
    $guess = Join-Path $env:ProgramFiles 'nodejs\node.exe'
    if (Test-Path $guess) { $NodeExe = $guess }
}
if (-not $NodeExe -or -not (Test-Path $NodeExe)) { Fail "没找到 node.exe，请先安装 Node.js 或用 -NodeExe 指定" }
New-Item -ItemType Directory -Force -Path $nodeDir | Out-Null
Copy-Item $NodeExe (Join-Path $nodeDir 'node.exe') -Force
Ok "Node: $NodeExe"

# ---------- 汇总 ----------
$total = [math]::Round((Get-ChildItem $runtimeDir -Recurse | Measure-Object Length -Sum).Sum / 1MB, 1)
Write-Host "  运行时总计: $total MB（不含 patchright driver）" -ForegroundColor Gray
Write-Host "完成`n" -ForegroundColor Green
