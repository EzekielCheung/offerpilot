# OfferPilot 客户端停止器
# 杀掉 PID 文件记录的 javaw 进程，并关闭 Edge 应用窗口。

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

function Info { param([string]$Msg) Write-Host "  $Msg" -ForegroundColor Gray }
function Ok   { param([string]$Msg) Write-Host "  [OK] $Msg" -ForegroundColor Green }
function Warn { param([string]$Msg) Write-Host "  [!]  $Msg" -ForegroundColor Yellow }

Write-Host "`n=== OfferPilot 客户端停止 ===" -ForegroundColor Cyan

# ---------- 停后端 ----------
$pidFile = Join-Path $PSScriptRoot 'build\client.pid'
if (Test-Path $pidFile) {
    $procId = (Get-Content $pidFile -Raw).Trim()
    $proc = Get-Process -Id $procId -ErrorAction SilentlyContinue
    if ($proc) {
        Stop-Process -Id $procId -Force
        Ok "后端服务已停止（PID $procId）"
    } else {
        Info "后端进程 $procId 已不在运行"
    }
    Remove-Item $pidFile -Force
} else {
    # 没PID文件时按端口兜底：找 9527 的监听进程
    $conn = Get-NetTCPConnection -LocalPort 9527 -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($conn) {
        $procId = $conn.OwningProcess
        Stop-Process -Id $procId -Force
        Ok "后端服务已停止（按端口找到 PID $procId）"
    } else {
        Info "没有运行中的后端服务"
    }
}

# ---------- 关 Edge 应用窗口 ----------
# 只关 user-data-dir 是 browser-data-app 的窗口，不影响用户日常浏览器
$appProfile = Join-Path $PSScriptRoot 'browser-data-app'
$edges = Get-CimInstance Win32_Process -Filter "name = 'msedge.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like "*$appProfile*" }
if ($edges) {
    foreach ($e in $edges) {
        Stop-Process -Id $e.ProcessId -Force -ErrorAction SilentlyContinue
    }
    Ok "客户端窗口已关闭"
} else {
    Info "没有运行中的客户端窗口"
}

Write-Host "`n  客户端已完全停止" -ForegroundColor Cyan
exit 0
