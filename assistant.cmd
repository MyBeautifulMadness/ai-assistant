@echo off
setlocal
pushd "%~dp0" || exit /b 1
set "JAR=target\ai-assistant-0.1.0-SNAPSHOT.jar"
if not exist "%JAR%" (
    echo Build the project first: mvn -B package -DskipTests
    popd
    exit /b 1
)
java -Dloader.main=com.aiassistant.cli.AssistantCli -cp "%JAR%" org.springframework.boot.loader.launch.PropertiesLauncher chat
set "RESULT=%ERRORLEVEL%"
popd
exit /b %RESULT%
