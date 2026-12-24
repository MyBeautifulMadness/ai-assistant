@echo off
setlocal
pushd "%~dp0" || exit /b 1
rem Use the latest build, including server.cmd update. Keep Maven's output unlocked.
rem Windows can use different code pages for keyboard input and console output.
powershell.exe -NoProfile -Command ^
    "$ErrorActionPreference = 'Stop';" ^
    "$jar = Get-Item -LiteralPath 'target\ai-assistant-0.1.0-SNAPSHOT.jar', 'target\local-server\ai-assistant-0.1.0-SNAPSHOT.jar' -ErrorAction SilentlyContinue | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1;" ^
    "if (!$jar) { throw 'Build the project first: mvn -B package -DskipTests' };" ^
    "$session = Join-Path $jar.DirectoryName ('cli-' + [guid]::NewGuid().ToString('N') + '.jar');" ^
    "$oldIn = [Console]::InputEncoding; $oldOut = [Console]::OutputEncoding;" ^
    "try {" ^
    "    [IO.File]::Copy($jar.FullName, $session);" ^
    "    $utf8 = [System.Text.UTF8Encoding]::new($false);" ^
    "    [Console]::InputEncoding = $utf8; [Console]::OutputEncoding = $utf8;" ^
    "    java '-Dloader.main=com.aiassistant.cli.AssistantCli' -cp $session org.springframework.boot.loader.launch.PropertiesLauncher chat;" ^
    "    exit $LASTEXITCODE" ^
    "} finally {" ^
    "    Remove-Item -LiteralPath $session -ErrorAction SilentlyContinue;" ^
    "    [Console]::InputEncoding = $oldIn; [Console]::OutputEncoding = $oldOut" ^
    "}"
set "RESULT=%ERRORLEVEL%"
popd
exit /b %RESULT%
