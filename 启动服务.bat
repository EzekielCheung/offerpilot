@echo off
chcp 936 >nul
cd /d "%~dp0"

rem ============================================================
rem  OfferPilot启动器（双击运行）
rem  服务在当前窗口前台运行，关闭窗口即停止。
rem  首次使用请先双击「一键配置环境.bat」完成环境配置。
rem ============================================================

set "PYTHON_EXE="
if exist ".venv\Scripts\python.exe" set "PYTHON_EXE=.venv\Scripts\python.exe"
if not defined PYTHON_EXE (
    python --version >nul 2>nul && set "PYTHON_EXE=python"
)
if not defined PYTHON_EXE (
    echo [ERROR] 未找到可用的 Python 环境。
    echo         请先双击「一键配置环境.bat」完成一键环境配置，或手动安装 Python 3.11+。
    pause
    exit /b 1
)

rem 数据库不存在时先从模板创建（run.py 启动时也会自动建库）
if not exist "db\offerpilot.db" (
    if exist "offerpilot.db.template" (
        if not exist "db" mkdir "db"
        copy /y "offerpilot.db.template" "db\offerpilot.db" >nul
        echo [INFO] 已从 offerpilot.db.template 创建 db\offerpilot.db
    )
)

echo 使用解释器：%PYTHON_EXE%
echo 数据库已就绪，正在启动服务...
echo.
echo ============================================================
echo  看到 "OfferPilot 已启动" 后即可访问管理界面。
echo  管理界面：http://localhost:9527/boss
echo  关闭此窗口即可停止服务。
echo ============================================================
echo.

%PYTHON_EXE% run.py
set "EXITCODE=%ERRORLEVEL%"

echo.
echo 服务已停止（exit=%EXITCODE%）。
pause
exit /b %EXITCODE%
