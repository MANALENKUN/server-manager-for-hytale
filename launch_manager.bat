@echo off
cd /d "%~dp0"
if not exist "ServerManager.jar" powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build_manager.ps1"
start "" javaw -jar "%~dp0ServerManager.jar"
