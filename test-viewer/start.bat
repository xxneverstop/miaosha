@echo off
setlocal
rem Launch the test viewer and keep its port-conflict menu and password prompts in this window.
rem Keep this file ASCII so cmd.exe can read it with any console code page.
set "PYTHONUTF8=1"

where.exe python.exe >nul 2>nul
if errorlevel 1 (
    echo Python 3 was not found. Install it and add it to PATH.
    pause
    exit /b 1
)

python.exe "%~dp0console.py" %*
set "viewer_exit=%errorlevel%"
if not "%viewer_exit%"=="0" (
    echo.
    echo The test viewer exited with code %viewer_exit%. See the message above.
    pause
)
exit /b %viewer_exit%
