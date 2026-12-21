@echo off
chcp 65001 >nul
cd /d "%~dp0"

rem ============================================================
rem  OfferPilot一键环境配置（双击运行）
rem  检测/安装 Python 3.11+，创建虚拟环境、装依赖、建库、检查浏览器，并运行基线测试。
rem  可重复运行，已就绪的步骤会自动跳过。
rem  配置完成后用「启动服务.bat」启动。
rem ============================================================

echo 正在启动 OfferPilot（Python 版）环境配置...
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0setup-env.ps1" %*
set "EXITCODE=%ERRORLEVEL%"

echo.
if "%EXITCODE%"=="0" (
  echo ============================================================
  echo  环境配置完成，现在可以运行：启动服务.bat
  echo ============================================================
) else (
  echo [ERROR] 环境配置失败（exit=%EXITCODE%），请查看上面的提示。
)
echo.
pause
exit /b %EXITCODE%
