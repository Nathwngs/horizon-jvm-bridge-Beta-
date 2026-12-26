@echo off
setlocal
title Horizon JVM Bridge - Sync Java Mods
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\sync-java-mods.ps1" %*
if errorlevel 1 (
    echo.
    echo [Horizon JVM Bridge] Sync failed with error code %errorlevel%.
    pause
) else (
    echo.
    pause
)
endlocal
