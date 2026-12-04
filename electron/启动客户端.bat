@echo off
setlocal EnableExtensions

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
