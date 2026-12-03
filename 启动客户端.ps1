# OfferPilot 客户端启动器（核心逻辑）
#
# 做三件事：
#   1. 用 javaw 后台启动打好的 jar（无控制台窗口）
#   2. 等 9527 端口就绪
#   3. 用 Edge 应用模式打开管理页（独立窗口，无地址栏/标签栏）
#
# 由「启动客户端.bat」调用，不要直接双击本文件。

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

function Info { param([string]$Msg) Write-Host "  $Msg" -ForegroundColor Gray }
function Ok   { param([string]$Msg) Write-Host "  [OK] $Msg" -ForegroundColor Green }
function Warn { param([string]$Msg) Write-Host "  [!]  $Msg" -ForegroundColor Yellow }
function Fail { param([string]$Msg) Write-Host "  [X]  $Msg" -ForegroundColor Red }

# ---------- 找 JDK ----------
function Find-Jdk {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\javaw.exe'))) {
        return $env:JAVA_HOME
    }
    foreach ($p in @('D:\tools\JDK21', 'E:\Git_doc\jdk-21', 'C:\Program Files\Java\jdk-21',
                     "$env:ProgramFiles\Eclipse Adoptium")) {
        if (Test-Path (Join-Path $p 'bin\javaw.exe')) { return $p }
    }
    $cmd = Get-Command javaw -ErrorAction SilentlyContinue
    if ($cmd) { return Split-Path (Split-Path $cmd.Source -Parent) -Parent }
    return $null
}

# ---------- 找 node ----------
function Find-Node {
    $cmd = Get-Command node -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($p in @("$env:ProgramFiles\nodejs\node.exe",
                     "${env:ProgramFiles(x86)}\nodejs\node.exe",
                     "$env:LOCALAPPDATA\Programs\nodejs\node.exe")) {
        if (Test-Path $p) { return $p }
    }
    return $null
}

# ---------- 找 Edge ----------
function Find-Edge {
    $cmd = Get-Command msedge -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($p in @("${env:ProgramFiles(x86)}\Microsoft\Edge\Application\msedge.exe",
                     "$env:ProgramFiles\Microsoft\Edge\Application\msedge.exe",
                     "$env:LOCALAPPDATA\Microsoft\Edge\Application\msedge.exe")) {
        if (Test-Path $p) { return $p }
    }
    return $null
}

# ================================================================
Write-Host "`n=== OfferPilot 客户端启动 ===" -ForegroundColor Cyan

$jdk = Find-Jdk
if (-not $jdk) {
    Fail "没找到 JDK 21，请先双击「配置环境.bat」"
    exit 1
}
$javaw = Join-Path $jdk 'bin\javaw.exe'
# gradle 子进程要靠 JAVA_HOME 找 java，脚本内必须显式设置
$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$env:PATH"
Ok "JDK: $jdk"

$node = Find-Node
if (-not $node) {
    Fail "没找到 Node.js，请先双击「配置环境.bat」"
    exit 1
}
Ok "Node: $node"

# ---------- 检查 jar ----------
$jar = Join-Path $PSScriptRoot 'build\libs\offerpilot-2.0.1.jar'
if (-not (Test-Path $jar)) {
    Info "首次启动，正在打包后端（gradlew bootJar）..."
    & .\gradlew.bat bootJar --no-daemon
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $jar)) {
        Fail "打包失败，请先双击「配置环境.bat」"
        exit 1
    }
    Ok "后端打包完成"
} else {
    Ok "后端 jar 已就绪"
}

# ---------- 检查 Patchright driver ----------
$driverDir = Join-Path $PSScriptRoot 'build\patchright-driver'
if (-not (Test-Path (Join-Path $driverDir 'package\cli.js'))) {
    Info "正在安装浏览器驱动..."
    & .\gradlew.bat installPatchrightDriver --no-daemon
    if ($LASTEXITCODE -ne 0) { Fail "浏览器驱动安装失败"; exit 1 }
}
Ok "浏览器驱动就绪"

# ---------- 检查前端产物 ----------
$distIndex = Join-Path $PSScriptRoot 'src\main\resources\dist\index.html'
if (-not (Test-Path $distIndex)) {
    Info "正在构建管理页面..."
    & .\gradlew.bat buildFrontend --no-daemon
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $distIndex)) {
        Fail "管理页面构建失败"
        exit 1
    }
}
Ok "管理页面就绪"

# ---------- 检查端口 ----------
$port = 9527
$existing = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue
if ($existing) {
    Ok "服务已在运行（端口 $port）"
} else {
    # ---------- 后台启动 ----------
    # bootJar 不带 bootRun 里的 JVM 参数，这里显式补齐；
    # app.open-browser=false 关掉程序自带的浏览器打开，改由本脚本用应用模式打开。
    $driverAbs = (Resolve-Path $driverDir).Path
    $env:PLAYWRIGHT_NODEJS_PATH = $node
    $jvmArgs = @(
        '-Dfile.encoding=UTF-8',
        '-Dstdout.encoding=UTF-8',
        '-Dstderr.encoding=UTF-8',
        "-Dplaywright.cli.dir=$driverAbs",
        '-jar', "`"$jar`"",
        '--server.port=9527',
        '--app.open-browser=false'
    )

    Info "后台启动服务..."
    # 用 cmd /c start 后台拉起 javaw：
    #   - Start-Process 在环境变量有大小写重复键（HTTPS_PROXY/https_proxy）时会抛异常
    #   - ProcessStartInfo.EnvironmentVariables 在当前 PowerShell 里返回 null
    #   - javaw 本身无控制台，start /B 不新开窗口
    $argLine = ($jvmArgs -join ' ')
    & cmd /c "start `"OfferPilot`" /B `"$javaw`" $argLine"
    Start-Sleep -Seconds 2
    # 从端口反查 PID 记下来，供停止脚本用
    $started = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($started) {
        $started.OwningProcess | Set-Content (Join-Path $PSScriptRoot 'build\client.pid')
        Ok "服务已启动（PID $($started.OwningProcess)）"
    } else {
        Warn "已发出启动命令，但端口尚未监听（继续等待）"
    }

    # ---------- 等端口就绪 ----------
    $ready = $false
    for ($i = 0; $i -lt 90; $i++) {
        if (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) {
            $ready = $true
            break
        }
        Start-Sleep -Milliseconds 1000
    }
    if (-not $ready) {
        Fail "服务 90 秒内未就绪，请看 target\logs\offerpilot.log"
        exit 1
    }
    Ok "服务就绪"
}

# ---------- Edge 应用模式打开 ----------
$edge = Find-Edge
if (-not $edge) {
    Warn "没找到 Edge，请在浏览器打开 http://localhost:$port/boss"
    exit 0
}

# 独立 user-data-dir：和用户日常浏览器完全隔离，更像独立客户端
$appProfile = Join-Path $PSScriptRoot 'browser-data-app'
$edgeArgs = @(
    "--app=http://localhost:$port/boss",
    "--user-data-dir=`"$appProfile`"",
    '--no-first-run',
    '--no-default-browser-check',
    '--window-size=1440,900'
)
Start-Process -FilePath $edge -ArgumentList $edgeArgs
Ok "客户端窗口已打开"

Write-Host "`n  停止服务请双击「停止客户端.bat」" -ForegroundColor Cyan
exit 0
