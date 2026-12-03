@echo off
chcp 65001 >nul
cd /d "%~dp0"

rem ============================================================
rem  停止 OfferPilot 客户端（后台服务 + Edge 应用窗口）
rem ============================================================

echo Stopping OfferPilot client...
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0停止客户端.ps1"
set "EXITCODE=%ERRORLEVEL%"

echo.
if "%EXITCODE%"=="0" (
  echo OfferPilot stopped.
) else (
  echo [ERROR] Stop failed (exit=%EXITCODE%). See messages above.
)
echo.
pause
exit /b %EXITCODE%
