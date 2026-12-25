@echo off
setlocal
powershell.exe -NoLogo -NoProfile -ExecutionPolicy RemoteSigned -File "%~dp0scripts\demo-agent.ps1" -CompareContext
exit /b %ERRORLEVEL%
