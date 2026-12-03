@echo off
chcp 65001 >nul
setlocal

rem OfferPilot 桌面客户端（开发态启动）
rem 需要：JDK 21、Node.js、已执行过 gradlew bootJar

cd /d "%~dp0"

if not defined JAVA_HOME (
    if exist "E:\Git_doc\jdk-21\bin\java.exe" set "JAVA_HOME=E:\Git_doc\jdk-21"
)

if not exist "..\build\libs" (
    echo [!] 没有找到后端产物，请先在仓库根目录执行: gradlew bootJar
    pause
    exit /b 1
)

if not exist "node_modules" (
    echo [*] 首次运行，正在安装依赖...
    call npm install --no-audit --no-fund
    if errorlevel 1 (
        echo [X] 依赖安装失败
        pause
        exit /b 1
    )
)

echo [*] 启动 OfferPilot 客户端...
call npm run dev
