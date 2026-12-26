@echo off
setlocal
title Horizon JVM Bridge - Install to Official Horizon Launcher
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\install-to-horizon-launcher.ps1" %*
if errorlevel 1 (
    echo.
    echo [Horizon JVM Bridge] Install failed with error code %errorlevel%.
    pause
) else (
    echo.
    pause
)
endlocal
