@echo off
rem Double-click installer for Windows. Runs install-windows.ps1 from this
rem folder without changing PowerShell's script policy for the whole machine.
setlocal
cd /d "%~dp0"
if not exist "%~dp0install-windows.ps1" (
    echo install-windows.ps1 is missing. Unzip the whole release first, then run install.cmd from that folder.
    pause
    exit /b 1
)
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0install-windows.ps1" %*
set "rc=%ERRORLEVEL%"
echo.
if "%rc%"=="0" (echo Done.) else (echo The installer stopped with an error. Read the message above.)
pause
exit /b %rc%
