# OfferPilot一键环境配置（Windows / PowerShell）
#
# 做这些事，已就绪的自动跳过：
#   1. 找 Python 3.11+（OFFERPILOT_PYTHON / py 启动器 / PATH / 常见安装目录 / winget 安装）
#   2. 创建虚拟环境 .venv
#   3. 安装运行依赖（pip install -r requirements.txt 与 requirements-ai.txt）
#   4. 从 offerpilot.db.template 建 db/offerpilot.db（兼容旧版 getjobs.db）
#   5. 检查浏览器（Edge / Chrome，都不可用时安装 Patchright 自带 Chromium）
#   6. 语法编译、模块导入与静态页面检查
#   7. 基线自检（安装测试依赖并运行 tests/ 单元测试；加 -SkipTests 可跳过）
#
# 用法：
#   双击「一键配置环境.bat」，或在 PowerShell 里：
#     powershell -ExecutionPolicy Bypass -File .\setup-env.ps1
#     powershell -ExecutionPolicy Bypass -File .\setup-env.ps1 -SkipTests

param(
    [switch]$SkipTests
)

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

# ---------- 输出helper ----------
function Step { param([string]$Msg) Write-Host "`n=== $Msg ===" -ForegroundColor Cyan }
function Ok   { param([string]$Msg) Write-Host "  [OK] $Msg" -ForegroundColor Green }
function Warn { param([string]$Msg) Write-Host "  [!]  $Msg" -ForegroundColor Yellow }
function Fail { param([string]$Msg) Write-Host "  [X]  $Msg" -ForegroundColor Red }
function Info { param([string]$Msg) Write-Host "       $Msg" -ForegroundColor Gray }

$failures = New-Object System.Collections.Generic.List[string]

# ---------- pip 国内镜像源 ----------
# 按顺序尝试国内镜像，某个源失败时自动切换下一个
$script:PipMirrors = @(
    'https://mirrors.cloud.tencent.com/pypi/simple',
    'https://pypi.tuna.tsinghua.edu.cn/simple',
    'https://mirrors.aliyun.com/pypi/simple/'
)

function Install-PipPackages {
    param([string]$PythonExe, [string[]]$PipArgs, [string]$Label)
    foreach ($mirror in $script:PipMirrors) {
        Info "通过国内镜像安装 ${Label}：$mirror"
        & $PythonExe -u -m pip install --disable-pip-version-check --timeout 60 --retries 2 -i $mirror @PipArgs | Out-Host
        if ($LASTEXITCODE -eq 0) { return $true }
        Warn "镜像源 $mirror 安装失败（exit=$LASTEXITCODE），尝试下一个镜像源..."
    }
    return $false
}

# ---------- PATH 工具 ----------
function Refresh-Path {
    $machine = [Environment]::GetEnvironmentVariable('Path', 'Machine')
    $user    = [Environment]::GetEnvironmentVariable('Path', 'User')
    $env:PATH = "$machine;$user"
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

# ---------- Python 探测 ----------
# 运行候选解释器并返回版本与真实路径；不可用时返回 $null
function Get-PythonInfo {
    param([string]$Exe, [string[]]$PrefixArgs = @())
    if (-not $Exe) { return $null }
    try {
        $cmdArgs = @()
        if ($PrefixArgs) { $cmdArgs += $PrefixArgs }
        $cmdArgs += @('-c', "import sys; print('%d.%d.%d' % sys.version_info[:3]); print(sys.executable)")
        $out = & $Exe @cmdArgs 2>$null
        if ($LASTEXITCODE -ne 0 -or -not $out) { return $null }
        $lines = @($out | ForEach-Object { "$_".Trim() } | Where-Object { $_ })
        if ($lines.Count -lt 2) { return $null }
        $parts = $lines[0] -split '\.'
        if ($parts.Count -lt 2) { return $null }
        return [pscustomobject]@{
            Version = $lines[0]
            Major   = [int]$parts[0]
            Minor   = [int]$parts[1]
            Path    = $lines[1]
        }
    } catch {
        return $null
    }
}

function Test-PythonVersionOk {
    param($Info)
    if (-not $Info) { return $false }
    return ($Info.Major -gt 3) -or ($Info.Major -eq 3 -and $Info.Minor -ge 11)
}

# 查找 Python 3.11+，找不到时返回找到的最高版本（供提示）或 $null
function Find-Python {
    $candidates = New-Object System.Collections.Generic.List[object]

    # 1) 显式指定的解释器
    if ($env:OFFERPILOT_PYTHON) {
        $candidates.Add([pscustomobject]@{ Exe = $env:OFFERPILOT_PYTHON; Args = @() })
    }

    # 2) py 启动器（Windows 官方安装包自带，能定位到已注册的 Python 3）
    $pyLauncher = Get-Command 'py' -ErrorAction SilentlyContinue
    if ($pyLauncher) {
        $candidates.Add([pscustomobject]@{ Exe = $pyLauncher.Source; Args = @('-3') })
    }

    # 3) PATH 里的 python / python3（跳过 Microsoft Store 的占位别名）
    foreach ($name in @('python', 'python3')) {
        $cmd = Get-Command $name -ErrorAction SilentlyContinue
        if ($cmd -and $cmd.Source -notlike '*\WindowsApps\*') {
            $candidates.Add([pscustomobject]@{ Exe = $cmd.Source; Args = @() })
        }
    }

    # 4) 常见安装目录（官方安装包 / winget / 便携版）
    foreach ($parent in @(
        "$env:LOCALAPPDATA\Programs\Python",
        "$env:ProgramFiles",
        "${env:ProgramFiles(x86)}",
        "C:\",
        "D:\tools",
        "E:\Git_doc"
    )) {
        if (-not $parent -or -not (Test-Path $parent)) { continue }
        foreach ($dir in @(Get-ChildItem $parent -Directory -Filter 'Python*' -ErrorAction SilentlyContinue)) {
            $exe = Join-Path $dir.FullName 'python.exe'
            if (Test-Path $exe) {
                $candidates.Add([pscustomobject]@{ Exe = $exe; Args = @() })
            }
        }
    }

    $best = $null
    foreach ($c in $candidates) {
        $info = Get-PythonInfo -Exe $c.Exe -PrefixArgs $c.Args
        if (-not $info) { continue }
        if (Test-PythonVersionOk $info) { return $info }
        if (-not $best) { $best = $info }
    }
    return $best
}

# ---------- 浏览器探测 ----------
function Find-BrowserPath {
    param([string]$ExeName, [string[]]$CandidatePaths)
    foreach ($p in $CandidatePaths) {
        if ($p -and (Test-Path $p)) { return $p }
    }
    foreach ($hive in @('HKLM:', 'HKCU:')) {
        $keyPath = "$hive\SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths\$ExeName"
        try {
            $regKey = Get-Item -Path $keyPath -ErrorAction SilentlyContinue
            if ($regKey) {
                $value = $regKey.GetValue('')
                if ($value) {
                    $value = "$value".Trim().Trim('"')
                    if ($value -and (Test-Path $value)) { return $value }
                }
            }
        } catch { }
    }
    return $null
}

function Test-PatchrightChromium {
    $cacheRoot = $env:PLAYWRIGHT_BROWSERS_PATH
    if (-not $cacheRoot) {
        $cacheRoot = Join-Path $env:LOCALAPPDATA 'ms-playwright'
    } elseif ($cacheRoot -eq '0') {
        $cacheRoot = Join-Path $PSScriptRoot '.venv\Lib\site-packages\patchright\driver\package\.local-browsers'
    }
    if (-not (Test-Path $cacheRoot)) { return $false }
    return [bool](Get-ChildItem $cacheRoot -Directory -Filter 'chromium-*' -ErrorAction SilentlyContinue | Select-Object -First 1)
}

# ================================================================
Step "1/7 检查 Python 3.11+"

$pyInfo = Find-Python
$pyOk = Test-PythonVersionOk $pyInfo

if ($pyOk) {
    Ok "Python $($pyInfo.Version) : $($pyInfo.Path)"
} else {
    if ($pyInfo) { Warn "当前 Python 版本为 $($pyInfo.Version)（$($pyInfo.Path)），需要 3.11+" }
    else { Warn "未找到 Python" }
    $installed = Install-WithWinget 'Python.Python.3.13' 'Python 3.13' `
        '从 https://www.python.org/downloads/ 下载 Python 3.11+（安装时勾选 Add python.exe to PATH）'
    if ($installed) {
        $pyInfo = Find-Python
        $pyOk = Test-PythonVersionOk $pyInfo
    }
    if ($pyOk) {
        Ok "Python $($pyInfo.Version) 已就绪：$($pyInfo.Path)"
    } else {
        Fail "Python 3.11+ 未就绪，后续步骤无法继续"
        $failures.Add('Python 3.11+')
    }
}

# ================================================================
Step "2/7 创建虚拟环境 .venv"

$venvDir = Join-Path $PSScriptRoot '.venv'
$venvPython = Join-Path $venvDir 'Scripts\python.exe'
$venvOk = $false

if ($pyOk) {
    if (Test-Path $venvPython) {
        $venvInfo = Get-PythonInfo -Exe $venvPython
        if (Test-PythonVersionOk $venvInfo) {
            Ok "虚拟环境已就绪：Python $($venvInfo.Version)（$venvPython）"
            $venvOk = $true
        } else {
            Warn "现有 .venv 版本过低或已损坏，将重新创建"
            try { Remove-Item -Recurse -Force $venvDir } catch { }
        }
    }
    if (-not $venvOk) {
        Info "python -m venv .venv ..."
        try {
            & $pyInfo.Path -m venv $venvDir
            if ($LASTEXITCODE -eq 0 -and (Test-Path $venvPython)) {
                $venvInfo = Get-PythonInfo -Exe $venvPython
                Ok "虚拟环境已创建：Python $($venvInfo.Version)"
                $venvOk = $true
            } else {
                Fail "虚拟环境创建失败（exit=$LASTEXITCODE）"
                $failures.Add('虚拟环境')
            }
        } catch {
            Fail "虚拟环境创建失败：$($_.Exception.Message)"
            $failures.Add('虚拟环境')
        }
    }
} else {
    Fail "跳过虚拟环境创建（Python 3.11+ 未就绪）"
}

# ================================================================
Step "3/7 安装 Python 依赖"

$depsOk = $false
if ($venvOk) {
    $reqFile = Join-Path $PSScriptRoot 'requirements.txt'
    Info "pip install -r requirements.txt ..."
    try {
        if (Install-PipPackages -PythonExe $venvPython -PipArgs @('-r', $reqFile) -Label '运行依赖') {
            $aiReqFile = Join-Path $PSScriptRoot 'requirements-ai.txt'
            if (Test-Path $aiReqFile) {
                Info "pip install -r requirements-ai.txt（BGE / LangGraph / 简历解析 / OCR）..."
                if (-not (Install-PipPackages -PythonExe $venvPython -PipArgs @('-r', $aiReqFile) -Label 'AI 依赖')) {
                    Fail "AI 依赖安装失败，AI 匹配将降级本地规则"
                    Info "可手动执行：.\.venv\Scripts\python.exe -m pip install -i https://mirrors.cloud.tencent.com/pypi/simple -r requirements-ai.txt"
                    $failures.Add('AI 依赖')
                } else {
                    Ok "Python 依赖已安装（含 AI 匹配依赖）"
                    $depsOk = $true
                }
            } else {
                Ok "Python 依赖已安装"
                $depsOk = $true
            }
        } else {
            Fail "Python 依赖安装失败"
            Info "可检查网络后手动执行：.\.venv\Scripts\python.exe -m pip install -i https://pypi.tuna.tsinghua.edu.cn/simple -r requirements.txt"
            $failures.Add('Python 依赖')
        }
    } catch {
        Fail "Python 依赖安装失败：$($_.Exception.Message)"
        $failures.Add('Python 依赖')
    }
} else {
    Fail "跳过依赖安装（虚拟环境未就绪）"
}

# ================================================================
Step "4/7 准备数据库"

$dbDir = Join-Path $PSScriptRoot 'db'
$dbFile = Join-Path $dbDir 'offerpilot.db'
$legacyDb = Join-Path $dbDir 'getjobs.db'

if (Test-Path $dbFile) {
    Ok "数据库已存在：$dbFile"
} elseif (Test-Path $legacyDb) {
    Info "发现旧版 getjobs.db，启动时会自动迁移到 offerpilot.db"
    Ok "数据库可用（旧版）"
} else {
    $template = $null
    foreach ($candidate in @(
        (Join-Path $PSScriptRoot 'offerpilot.db.template'),
        (Join-Path $PSScriptRoot 'app\resources\defaults\offerpilot.db.template')
    )) {
        if (Test-Path $candidate) { $template = $candidate; break }
    }
    if ($template) {
        New-Item -ItemType Directory -Force -Path $dbDir | Out-Null
        Copy-Item $template $dbFile -Force
        Ok "已从模板创建 $dbFile"
    } else {
        Fail "找不到 offerpilot.db.template，且 db/ 下没有数据库"
        $failures.Add('数据库模板')
    }
}

# ================================================================
Step "5/7 检查浏览器"

$edgePath = Find-BrowserPath 'msedge.exe' @(
    "${env:ProgramFiles(x86)}\Microsoft\Edge\Application\msedge.exe",
    "$env:ProgramFiles\Microsoft\Edge\Application\msedge.exe",
    "$env:LOCALAPPDATA\Microsoft\Edge\Application\msedge.exe"
)
$chromePath = Find-BrowserPath 'chrome.exe' @(
    "$env:ProgramFiles\Google\Chrome\Application\chrome.exe",
    "${env:ProgramFiles(x86)}\Google\Chrome\Application\chrome.exe",
    "$env:LOCALAPPDATA\Google\Chrome\Application\chrome.exe"
)

# 与 app/config.py 保持一致：未设置时默认使用 msedge
$channel = 'msedge'
if ($null -ne $env:OFFERPILOT_BROWSER_CHANNEL) {
    $channel = "$($env:OFFERPILOT_BROWSER_CHANNEL)".Trim()
}

$browserOk = $false
if ($channel -eq '') {
    Info "OFFERPILOT_BROWSER_CHANNEL 为空，将使用 Patchright 自带 Chromium"
} elseif ($channel -eq 'msedge') {
    if ($edgePath) {
        Ok "Microsoft Edge 已安装：$edgePath"
        $browserOk = $true
    } else {
        Warn "未找到 Microsoft Edge"
    }
} elseif ($channel -eq 'chrome') {
    if ($chromePath) {
        Ok "Google Chrome 已安装：$chromePath"
        $browserOk = $true
    } else {
        Warn "未找到 Google Chrome"
    }
} else {
    Warn "配置的浏览器通道为 $channel，本脚本只自动检测 msedge / chrome"
}

# 指定通道不可用时，程序启动会自动回退：配置通道 -> 本机 Chrome -> 自带 Chromium
if (-not $browserOk -and $channel -ne 'chrome' -and $channel -ne '' -and $chromePath) {
    Warn "将回退到本机 Chrome：$chromePath"
    $browserOk = $true
}

if (-not $browserOk) {
    if (Test-PatchrightChromium) {
        Ok "Patchright 自带 Chromium 已就绪"
        $browserOk = $true
    } elseif ($venvOk -and $depsOk) {
        Info "patchright install chromium ..."
        try {
            & $venvPython -m patchright install chromium
            if ($LASTEXITCODE -eq 0 -and (Test-PatchrightChromium)) {
                Ok "Patchright 自带 Chromium 已安装"
                $browserOk = $true
            } else {
                Fail "Patchright Chromium 安装失败（exit=$LASTEXITCODE）"
                Info "可手动执行：.\.venv\Scripts\python.exe -m patchright install chromium"
                $failures.Add('浏览器')
            }
        } catch {
            Fail "Patchright Chromium 安装失败：$($_.Exception.Message)"
            Info "可手动执行：.\.venv\Scripts\python.exe -m patchright install chromium"
            $failures.Add('浏览器')
        }
    } else {
        Fail "无法安装 Patchright Chromium（虚拟环境或依赖未就绪）"
        $failures.Add('浏览器')
    }
}

# ================================================================
Step "6/7 语法编译与模块导入验证"

if ($venvOk -and $depsOk) {
    try {
        & $venvPython -m compileall -q (Join-Path $PSScriptRoot 'app') (Join-Path $PSScriptRoot 'run.py') (Join-Path $PSScriptRoot 'tests')
        if ($LASTEXITCODE -eq 0) { Ok "Python 源码语法编译通过" }
        else { Fail "Python 源码语法编译失败（exit=$LASTEXITCODE）"; $failures.Add('语法编译') }
    } catch {
        Fail "Python 源码语法编译失败：$($_.Exception.Message)"
        $failures.Add('语法编译')
    }

    try {
        & $venvPython -c "import app.main; print('import-ok')"
        if ($LASTEXITCODE -eq 0) { Ok "应用模块导入通过" }
        else { Fail "应用模块导入失败（exit=$LASTEXITCODE）"; $failures.Add('模块导入') }
    } catch {
        Fail "应用模块导入失败：$($_.Exception.Message)"
        $failures.Add('模块导入')
    }

    $staticIndex = Join-Path $PSScriptRoot 'static\index.html'
    if (Test-Path $staticIndex) {
        Ok "管理页面静态产物已就绪"
    } else {
        Fail "缺少 static\index.html，管理页面无法访问"
        $failures.Add('管理页面静态产物')
    }
} else {
    Fail "跳过验证（虚拟环境或依赖未就绪）"
}

# ================================================================
Step "7/7 基线自检（单元测试）"

if ($SkipTests) {
    Info "已指定 -SkipTests，跳过基线自检"
} elseif ($venvOk -and $depsOk) {
    $hasHttpx = $false
    try {
        & $venvPython -c "import httpx" 2>$null
        $hasHttpx = ($LASTEXITCODE -eq 0)
    } catch {
        $hasHttpx = $false
    }

    if (-not $hasHttpx) {
        $devReq = Join-Path $PSScriptRoot 'requirements-dev.txt'
        if (Test-Path $devReq) {
            Info "安装测试依赖（requirements-dev.txt）..."
            try {
                if (Install-PipPackages -PythonExe $venvPython -PipArgs @('-r', $devReq) -Label '测试依赖') {
                    $hasHttpx = $true
                } else {
                    Warn "测试依赖安装失败，跳过基线自检"
                }
            } catch {
                Warn "测试依赖安装失败：$($_.Exception.Message)，跳过基线自检"
            }
        }
    }

    if ($hasHttpx) {
        $testsDir = Join-Path $PSScriptRoot 'tests'
        try {
            & $venvPython -m unittest discover -s $testsDir
            if ($LASTEXITCODE -eq 0) { Ok "基线单元测试全部通过" }
            else { Fail "基线单元测试失败（exit=$LASTEXITCODE）"; $failures.Add('基线自检') }
        } catch {
            Fail "基线单元测试失败：$($_.Exception.Message)"
            $failures.Add('基线自检')
        }
    }
} else {
    Fail "跳过基线自检（虚拟环境或依赖未就绪）"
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
