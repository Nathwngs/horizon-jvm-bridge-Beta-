@echo off
setlocal
set "MODS_DIR=%~dp0java-mods"
if not exist "%MODS_DIR%" mkdir "%MODS_DIR%"
start "" explorer.exe "%MODS_DIR%"
endlocal
