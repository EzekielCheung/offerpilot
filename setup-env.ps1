# OfferPilot 一键环境配置（Windows / PowerShell）
#
# 做这些事，已就绪的自动跳过：
#   1. 找 JDK 21（JAVA_HOME / 常见路径 / Gradle toolchain 目录 / winget 安装）
#   2. 找 Node.js + npm + corepack（PATH / 常见路径 / winget 安装）
#   3. 从 offerpilot.db.template 建 db/offerpilot.db
#   4. 装前端依赖（corepack pnpm install）
#   5. 装 Patchright driver（gradlew installPatchrightDriver）
#   6. 构建管理页面（gradlew buildFrontend -PrebuildFrontend）
#   7. 编译验证（gradlew compileJava）
#
# 用法：
#   双击「配置环境.bat」，或在 PowerShell 里：
#     powershell -ExecutionPolicy Bypass -File .\setup-env.ps1

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

# ---------- 输出helper ----------
function Step { param([string]$Msg) Write-Host "`n=== $Msg ===" -ForegroundColor Cyan }
function Ok   { param([string]$Msg) Write-Host "  [OK] $Msg" -ForegroundColor Green }
function Warn { param([string]$Msg) Write-Host "  [!]  $Msg" -ForegroundColor Yellow }
function Fail { param([string]$Msg) Write-Host "  [X]  $Msg" -ForegroundColor Red }
function Info { param([string]$Msg) Write-Host "       $Msg" -ForegroundColor Gray }

$failures = New-Object System.Collections.Generic.List[string]

# ---------- PATH 工具 ----------
function Refresh-Path {
    $machine = [Environment]::GetEnvironmentVariable('Path', 'Machine')
    $user    = [Environment]::GetEnvironmentVariable('Path', 'User')
    $env:PATH = "$machine;$user"
}

function Find-Executable {
    param([string]$Name, [string[]]$ExtraCandidates = @())
    $cmd = Get-Command $Name -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }

    $names = if ($IsWindows -or $env:OS -eq 'Windows_NT') {
        @("$Name.exe", "$Name.cmd", "$Name.bat", $Name)
    } else { @($Name) }
    $dirs = @(
        "$env:ProgramFiles\nodejs",
        "${env:ProgramFiles(x86)}\nodejs",
        "$env:LOCALAPPDATA\Programs\nodejs",
        "$env:USERPROFILE\.gradle\jdks"
    ) + $ExtraCandidates

    foreach ($dir in $dirs) {
        if (-not $dir -or -not (Test-Path $dir)) { continue }
        # 目录本身可能就是 JDK 根（E:\Git_doc\jdk-21），可执行文件在 bin\ 下
        foreach ($n in $names) {
            $candidate = Join-Path $dir "bin\$n"
            if (Test-Path $candidate) { return $candidate }
            $candidate = Join-Path $dir $n
            if (Test-Path $candidate) { return $candidate }
        }
        # Gradle 下载的 JDK 在 <dir>\<jdk-x>\bin\java.exe
        # 用普通 foreach 而不是 ForEach-Object：后者的 return 只从管道块返回，不会返回到函数外
        foreach ($child in (Get-ChildItem $dir -Directory -ErrorAction SilentlyContinue)) {
            foreach ($n in $names) {
                $candidate = Join-Path $child.FullName "bin\$n"
                if (Test-Path $candidate) { return $candidate }
            }
        }
    }
    return $null
}

# 尝试用 winget 安装，失败时给出手动指引
function Install-WithWinget {
    param([string]$Id, [string]$Label, [string]$ManualHint)
    if (-not (Get-Command winget -ErrorAction SilentlyContinue)) {
        Warn "winget 不可用，请手动安装：$Label"
        Info $ManualHint
        return $false
    }
    Info "winget 安装 $Label ..."
    try {
        & winget install --id $Id --accept-source-agreements --accept-package-agreements --exact --disable-interactivity
        if ($LASTEXITCODE -ne 0) {
            Warn "winget 返回 $LASTEXITCODE，请手动安装：$Label"
            Info $ManualHint
            return $false
        }
        Refresh-Path
        return $true
    } catch {
        Warn "winget 安装失败：$($_.Exception.Message)"
        Info $ManualHint
        return $false
    }
}

# ================================================================
Step "1/7 检查 JDK 21"

$javaExe = $null
if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    $javaExe = Join-Path $env:JAVA_HOME 'bin\java.exe'
}
if (-not $javaExe) {
    $javaExe = Find-Executable 'java' @('D:\tools\JDK21', 'E:\Git_doc\jdk-21')
}

function Get-JavaMajor {
    param([string]$Exe)
    if (-not $Exe) { return 0 }
    try {
        # java -version 输出到 stderr，PowerShell 5.1 的 2>&1 会包成 ErrorRecord，
        # 直接 -match 可能匹配不到。用 cmd /c 拿纯文本最稳。
        $out = cmd /c "`"$Exe`" -version 2>&1" | Out-String
        if ($out -match 'version\s+"?(\d+)') {
            $v = [int]$Matches[1]
            if ($v -eq 1 -and $out -match '1\.(\d+)') { $v = [int]$Matches[1] }
            return $v
        }
    } catch { }
    return 0
}

$major = Get-JavaMajor $javaExe
if ($major -ge 21) {
    Ok "JDK $major : $javaExe"
} else {
    if ($javaExe) { Warn "当前 Java 主版本为 $major（$javaExe），需要 21" }
    else { Warn "未找到 JDK" }
    $installed = Install-WithWinget 'EclipseAdoptium.Temurin.21.JDK' 'Temurin JDK 21' `
        '从 https://adoptium.net 下载 JDK 21 并设置 JAVA_HOME'
    if ($installed) {
        $javaExe = Find-Executable 'java'
        $major = Get-JavaMajor $javaExe
    }
    if ($major -ge 21) {
        Ok "JDK $major 已就绪：$javaExe"
    } else {
        Fail "JDK 21 未就绪，后续步骤无法继续"
        $failures.Add('JDK 21')
    }
}

# 把找到的 JDK 暴露给当前进程与 Gradle toolchain
if ($javaExe -and $major -ge 21) {
    $jdkHome = Split-Path (Split-Path $javaExe -Parent) -Parent
    $env:JAVA_HOME = $jdkHome
    $env:PATH = "$jdkHome\bin;$env:PATH"
    Ok "JAVA_HOME = $jdkHome"
}

# ================================================================
Step "2/7 检查 Node.js / npm / corepack"

$nodeExe = Find-Executable 'node'
$nodeMajor = 0
if ($nodeExe) {
    try {
        $v = (& $nodeExe -v).Trim().TrimStart('v')
        $nodeMajor = [int]($v -split '\.')[0]
    } catch { }
}

if ($nodeMajor -ge 20) {
    Ok "Node.js $v : $nodeExe"
} else {
    if ($nodeExe) { Warn "Node.js 版本为 $v，需要 20+" }
    else { Warn "未找到 Node.js" }
    $installed = Install-WithWinget 'OpenJS.NodeJS.LTS' 'Node.js LTS' `
        '从 https://nodejs.org 下载 Node.js 20+（安装时勾选 npm）'
    if ($installed) {
        $nodeExe = Find-Executable 'node'
        if ($nodeExe) {
            $v = (& $nodeExe -v).Trim().TrimStart('v')
            $nodeMajor = [int]($v -split '\.')[0]
        }
    }
    if ($nodeMajor -ge 20) {
        Ok "Node.js $v 已就绪"
    } else {
        Fail "Node.js 20+ 未就绪"
        $failures.Add('Node.js 20+')
    }
}

if ($nodeMajor -ge 20) {
    if (Get-Command npm -ErrorAction SilentlyContinue) {
        Ok "npm $((npm -v).Trim())"
    } else {
        Warn "npm 未找到（Node.js 安装时应自带）"
        $failures.Add('npm')
    }

    # corepack：pnpm 由它提供，前端依赖安装要用
    if (Get-Command corepack -ErrorAction SilentlyContinue) {
        Ok "corepack 已就绪"
        try {
            & corepack enable 2>$null
            $pnpmVer = & corepack pnpm --version 2>$null
            if ($LASTEXITCODE -eq 0) { Ok "pnpm $($pnpmVer.Trim())" }
            else { Warn "pnpm 暂不可用，首次构建时会由 Gradle 自动安装" }
        } catch {
            Warn "corepack enable 失败：$($_.Exception.Message)"
        }
    } else {
        Warn "corepack 未找到，Gradle 构建时会跳过前端依赖自动安装"
        Info "可手动执行：cd front; npm install -g pnpm; pnpm install"
    }
}

# ================================================================
Step "3/7 准备数据库"

$dbDir = Join-Path $PSScriptRoot 'db'
$dbFile = Join-Path $dbDir 'offerpilot.db'
$legacyDb = Join-Path $dbDir 'getjobs.db'
$template = Join-Path $PSScriptRoot 'offerpilot.db.template'

if (Test-Path $dbFile) {
    Ok "数据库已存在：$dbFile"
} elseif (Test-Path $legacyDb) {
    Info "发现旧版 getjobs.db，启动时会自动迁移到 offerpilot.db"
    Ok "数据库可用（旧版）"
} elseif (Test-Path $template) {
    New-Item -ItemType Directory -Force -Path $dbDir | Out-Null
    Copy-Item $template $dbFile -Force
    Ok "已从模板创建 $dbFile"
} else {
    Fail "找不到 offerpilot.db.template，且 db/ 下没有数据库"
    $failures.Add('数据库模板')
}

# ================================================================
Step "4/7 安装前端依赖"

$frontDir = Join-Path $PSScriptRoot 'front'
$nextDir = Join-Path $frontDir 'node_modules\next'

if (Test-Path $nextDir) {
    Ok "前端依赖已安装"
} elseif (-not (Test-Path $frontDir)) {
    Warn "没有 front/ 目录，跳过（不影响后端启动）"
} else {
    if (-not (Get-Command corepack -ErrorAction SilentlyContinue)) {
        Warn "corepack 不可用，跳过；请手动在 front 目录执行 npm install"
        $failures.Add('前端依赖')
    } else {
        Info "corepack pnpm install ..."
        try {
            Push-Location $frontDir
            # pnpm 因忽略 sharp/unrs-resolver 构建脚本会以 1 退出，不算真失败，
            # 所以不检查退出码，改为检查 node_modules/next 是否到位。
            & corepack pnpm install 2>&1 | Select-Object -Last 15
            Pop-Location
            if (Test-Path $nextDir) { Ok "前端依赖已安装" }
            else { Fail "pnpm install 后仍找不到 next"; $failures.Add('前端依赖') }
        } catch {
            Pop-Location
            Fail "前端依赖安装失败：$($_.Exception.Message)"
            $failures.Add('前端依赖')
        }
    }
}

# ================================================================
Step "5/7 安装 Patchright driver"

$driverMarker = Join-Path $PSScriptRoot 'build\patchright-driver\.version'
if ((Test-Path $driverMarker) -and ((Get-Content $driverMarker -Raw).Trim() -eq '1.62.1')) {
    Ok "Patchright driver 1.62.1 已就绪"
} else {
    Info "gradlew installPatchrightDriver ..."
    try {
        & .\gradlew.bat installPatchrightDriver --no-daemon
        if ($LASTEXITCODE -eq 0 -and (Test-Path $driverMarker)) { Ok "Patchright driver 已安装" }
        else { Fail "Patchright driver 安装失败（exit=$LASTEXITCODE）"; $failures.Add('Patchright driver') }
    } catch {
        Fail "Patchright driver 安装失败：$($_.Exception.Message)"
        $failures.Add('Patchright driver')
    }
}

# ================================================================
Step "6/7 构建管理页面"

$distIndex = Join-Path $PSScriptRoot 'src\main\resources\dist\index.html'
if (Test-Path $distIndex) {
    Info "已有前端产物，强制重建以包含最新代码"
}
try {
    & .\gradlew.bat buildFrontend -PrebuildFrontend --no-daemon
    if ($LASTEXITCODE -eq 0 -and (Test-Path $distIndex)) { Ok "管理页面已构建" }
    elseif (Test-Path $distIndex) { Warn "构建未成功（exit=$LASTEXITCODE），将沿用旧产物" }
    else { Fail "管理页面构建失败且无旧产物"; $failures.Add('前端构建') }
} catch {
    Fail "管理页面构建失败：$($_.Exception.Message)"
    $failures.Add('前端构建')
}

# ================================================================
Step "7/7 编译验证"

try {
    & .\gradlew.bat compileJava --no-daemon
    if ($LASTEXITCODE -eq 0) { Ok "后端编译通过" }
    else { Fail "后端编译失败（exit=$LASTEXITCODE）"; $failures.Add('后端编译') }
} catch {
    Fail "后端编译失败：$($_.Exception.Message)"
    $failures.Add('后端编译')
}

# ================================================================
Write-Host "`n================================================================" -ForegroundColor Cyan
if ($failures.Count -eq 0) {
    Write-Host "  环境配置完成，可以双击「启动服务.bat」启动" -ForegroundColor Green
    Write-Host "  管理界面：http://localhost:9527/boss" -ForegroundColor Green
    Write-Host "================================================================" -ForegroundColor Cyan
    exit 0
} else {
    Write-Host "  以下步骤未成功：$($failures -join ', ')" -ForegroundColor Yellow
    Write-Host "  请按上面的提示处理后重新运行本脚本（可重复运行）" -ForegroundColor Yellow
    Write-Host "================================================================" -ForegroundColor Cyan
    exit 1
}
