@echo off
chcp 65001 >nul
cd /d "%~dp0"

rem ============================================================
rem  OfferPilot 一键环境配置（双击运行）
rem  检测/安装 JDK 21 与 Node.js，建库、装前端依赖、装 Patchright driver、构建前端。
rem  可重复运行，已就绪的步骤会自动跳过。
rem  配置完成后用「启动服务.bat」启动。
rem ============================================================

echo Starting OfferPilot environment setup...
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0setup-env.ps1"
set "EXITCODE=%ERRORLEVEL%"

echo.
if "%EXITCODE%"=="0" (
  echo ============================================================
  echo  Environment ready. Now run: 启动服务.bat
  echo ============================================================
) else (
  echo [ERROR] Setup failed (exit=%EXITCODE%). See messages above.
)
echo.
pause
exit /b %EXITCODE%
