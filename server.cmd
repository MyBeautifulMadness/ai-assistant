@echo off
setlocal
pushd "%~dp0" || exit /b 1
powershell.exe -NoLogo -NoProfile -ExecutionPolicy RemoteSigned -File "%~dp0scripts\local-server.ps1" "%~1"
set "RESULT=%ERRORLEVEL%"
popd
exit /b %RESULT%
