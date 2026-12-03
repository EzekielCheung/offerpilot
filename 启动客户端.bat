@echo off
chcp 65001 >nul
cd /d "%~dp0"

rem ============================================================
rem  OfferPilot 客户端（双击运行）
rem  后台无窗口启动服务，自动打开 Edge 应用模式独立窗口。
rem  停止请双击「停止客户端.bat」
rem ============================================================

echo Starting OfferPilot client...
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0启动客户端.ps1"
set "EXITCODE=%ERRORLEVEL%"

echo.
if "%EXITCODE%"=="0" (
  echo ============================================================
  echo  Client started. Close the app window or run 停止客户端.bat to stop.
  echo ============================================================
) else (
  echo [ERROR] Client failed to start (exit=%EXITCODE%). See messages above.
)
echo.
pause
exit /b %EXITCODE%
