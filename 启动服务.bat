@echo off
setlocal EnableExtensions
cd /d "%~dp0"

rem ---- Console codepage ----
rem JVM/Logback print UTF-8, but cmd defaults to 936 (GBK) -> Chinese log lines show up as mojibake
rem in this window (log file itself is fine). Switch this console to UTF-8 before running.
chcp 65001 >nul

rem ============================================================
rem  OfferPilot launcher (double-click to run)
rem  Service runs in this window. Close this window to stop.
rem ============================================================

rem ---- Locate JDK ----
set "JDK_HOME="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JDK_HOME=%JAVA_HOME%"
if not defined JDK_HOME if exist "D:\tools\JDK21\bin\java.exe" set "JDK_HOME=D:\tools\JDK21"
if not defined JDK_HOME if exist "E:\Git_doc\jdk-21\bin\java.exe" set "JDK_HOME=E:\Git_doc\jdk-21"
if not defined JDK_HOME if exist "C:\Program Files\Java\jdk-21\bin\java.exe" set "JDK_HOME=C:\Program Files\Java\jdk-21"

if not defined JDK_HOME (
    echo [ERROR] JDK 21 not found. Please install JDK 21 or edit the JDK path in this script.
    echo         Checked: JAVA_HOME, D:\tools\JDK21, E:\Git_doc\jdk-21, C:\Program Files\Java\jdk-21
    pause
    exit /b 1
)

set "JAVA_HOME=%JDK_HOME%"
set "PATH=%JAVA_HOME%\bin;%PATH%"

rem ---- Check database ----
rem db/ is gitignored, so a fresh clone has no database at all -- only the
rem template ships with the repo. Seed it automatically instead of asking the
rem user to rename a file by hand; the template is an empty schema, and
rem DefaultPageConfigInitializer fills in the default config/blacklist on boot.
if not exist "%~dp0db\offerpilot.db" (
    if exist "%~dp0offerpilot.db.template" (
        if not exist "%~dp0db" mkdir "%~dp0db"
        copy /y "%~dp0offerpilot.db.template" "%~dp0db\offerpilot.db" >nul
        echo [INFO] Created db\offerpilot.db from offerpilot.db.template
    )
)
rem Legacy installs used getjobs.db; on startup the app copies it to
rem offerpilot.db automatically. Accept either filename here -- checking
rem only the new name would lock old users out before migration runs.
if not exist "%~dp0db\offerpilot.db" (
    if not exist "%~dp0db\getjobs.db" (
        echo [ERROR] db\offerpilot.db not found.
        echo         Download offerpilot.db.template from Releases and rename it to offerpilot.db.
        pause
        exit /b 1
    )
    echo Found legacy db\getjobs.db, it will be migrated to offerpilot.db on startup.
)

echo Using JDK: %JAVA_HOME%
echo Database ready. Starting service...
echo.
echo ============================================================
echo  When you see "Started OfferPilotApplication", it is ready.
echo  Web UI : http://localhost:9527/boss
echo  Close this window to STOP the service.
echo ============================================================
echo.

rem Do NOT start a "wait for port, then open browser" powershell watcher here:
rem   1) start /b + powershell still spawns a second console window under
rem      Windows Terminal, and it idles 90 x 2s before exiting on its own --
rem      that extra window is what shows up next to this one;
rem   2) it probed port 6866 (the standalone frontend dev port) while the
rem      packaged service runs on 9527, so it never fired and never opened
rem      anything at all. Open the URL printed above manually when needed.

rem Run service in foreground (this window stays open, logs shown here)
rem -PrebuildFrontend forces the frontend to rebuild, so any UI changes take effect.
rem Startup only opens the admin page when no "OfferPilot" window is found,
rem   so restarting the service no longer piles up duplicate tabs.
call gradlew.bat bootRun -PrebuildFrontend --args=--server.port=9527

echo.
echo Service stopped.
pause
