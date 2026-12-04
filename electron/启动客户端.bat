@echo off
setlocal EnableExtensions

rem Daily launch must be windowless: hand off to the script-host launcher.
rem Run with "debug" as the first argument to keep this console and see npm/tsc output.
if /i not "%~1"=="debug" (
    rem Fixed ASCII path. Full-width brackets in the Chinese launcher name
    rem break cmd's ANSI parser, so a FOR *.vbs loop never matched it and
    rem execution fell through into this visible console.
    start "" wscript.exe "%~dp0launch.vbs"
    exit /b 0
)

rem Backend output is UTF-8 (java writes UTF-8 to a pipe, Electron logs it as-is).
rem Without this, cmd renders Chinese as mojibake under the default 936 codepage.
chcp 65001 >nul
title OfferPilot

rem Electron must start as a GUI app. If this variable leaks in from the parent
rem shell, electron.exe runs as plain Node instead and dies on "app is undefined".
set "ELECTRON_RUN_AS_NODE="

rem ============================================================
rem  OfferPilot desktop client (dev mode)
rem
rem  Requires: JDK 21, Node.js, and a built backend jar.
rem
rem  NOTE: keep this file ASCII-only and CRLF. cmd.exe mis-parses
rem  batch files that mix UTF-8 Chinese with LF line endings --
rem  the parser loses track and starts running line fragments
rem  ("'exist' is not recognized as an internal or external command").
rem ============================================================

cd /d "%~dp0"

rem ---- locate JDK 21 ----
if not defined JAVA_HOME if exist "E:\Git_doc\jdk-21\bin\java.exe" set "JAVA_HOME=E:\Git_doc\jdk-21"
if not defined JAVA_HOME if exist "D:\tools\JDK21\bin\java.exe" set "JAVA_HOME=D:\tools\JDK21"
if not defined JAVA_HOME if exist "C:\Program Files\Java\jdk-21\bin\java.exe" set "JAVA_HOME=C:\Program Files\Java\jdk-21"

if not defined JAVA_HOME (
    echo [X] JDK 21 not found. Install it or set JAVA_HOME, then run again.
    pause
    exit /b 1
)

where npm >nul 2>nul
if errorlevel 1 (
    echo [X] npm not found in PATH. Install Node.js first.
    pause
    exit /b 1
)

if not exist "..\build\libs" (
    echo [!] Backend jar not found.
    echo     Build it once in the repo root:  gradlew bootJar
    pause
    exit /b 1
)

if not exist "node_modules" (
    echo [*] First run - installing client dependencies...
    call npm install --no-audit --no-fund
    if errorlevel 1 (
        echo [X] npm install failed.
        pause
        exit /b 1
    )
)

echo [*] Starting OfferPilot client...
call npm run dev
