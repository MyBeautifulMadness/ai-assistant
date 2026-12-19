@echo off
setlocal
pushd "%~dp0" || exit /b 1
set "JAR=target\ai-assistant-0.1.0-SNAPSHOT.jar"
if not exist "%JAR%" (
    echo Build the project first: mvn -B package -DskipTests
    popd
    exit /b 1
)
rem Windows can use different code pages for keyboard input and console output.
powershell.exe -NoProfile -Command ^
    "$oldIn = [Console]::InputEncoding; $oldOut = [Console]::OutputEncoding;" ^
    "try {" ^
    "    $utf8 = [System.Text.UTF8Encoding]::new($false);" ^
    "    [Console]::InputEncoding = $utf8; [Console]::OutputEncoding = $utf8;" ^
    "    java '-Dloader.main=com.aiassistant.cli.AssistantCli' -cp $env:JAR org.springframework.boot.loader.launch.PropertiesLauncher chat;" ^
    "    exit $LASTEXITCODE" ^
    "} finally {" ^
    "    [Console]::InputEncoding = $oldIn; [Console]::OutputEncoding = $oldOut" ^
    "}"
set "RESULT=%ERRORLEVEL%"
popd
exit /b %RESULT%
