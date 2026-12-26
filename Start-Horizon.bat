@echo off
setlocal
title Horizon JVM Bridge - Smart Launcher
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\launch-starter.ps1" %*
if errorlevel 1 (
    echo.
    echo [Horizon JVM Bridge] Launcher exited with error code %errorlevel%.
    pause
)
endlocal
