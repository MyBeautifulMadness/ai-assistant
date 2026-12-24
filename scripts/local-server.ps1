param([string]$Command)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location -LiteralPath $root
$name = "AI Assistant - $env:USERNAME"
$state = Join-Path $root '.local-server'
$jar = Join-Path $state 'assistant.jar'
$pidFile = Join-Path $state 'backend.pid'
$stopFile = Join-Path $state 'stop'
$serverLog = Join-Path $state 'supervisor.log'
$backendLog = Join-Path $state 'backend.log'
$compose = @('compose','--profile','llm','--profile','observability')
$port = 8080
if (Test-Path -LiteralPath '.env') {
    foreach ($line in Get-Content -LiteralPath '.env' -Encoding UTF8) {
        if ($line -match '^SERVER_PORT=(\d+)\s*$') { $port = [int]$Matches[1] }
    }
}

function Write-ServerEvent([string]$Message) {
    if ((Test-Path $serverLog) -and (Get-Item $serverLog).Length -gt 1MB) {
        Move-Item -LiteralPath $serverLog -Destination "$serverLog.old" -Force
    }
    Add-Content -LiteralPath $serverLog -Encoding UTF8 -Value "$(Get-Date -Format s) $Message"
}

function Get-AssistantTask {
    $task = Get-ScheduledTask -TaskName $name -TaskPath '\' -ErrorAction SilentlyContinue
    if ($task -and ($task.Actions[0].WorkingDirectory -ne $root -or
            !$task.Actions[0].Arguments.Contains($PSCommandPath))) {
        throw "Task '$name' belongs to another installation."
    }
    return $task
}

function Install-AssistantTask {
    $null = Get-AssistantTask
    $user = [Security.Principal.WindowsIdentity]::GetCurrent().Name
    $action = New-ScheduledTaskAction -Execute "$PSHOME\powershell.exe" -WorkingDirectory $root -Argument (
        '-NoLogo -NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy RemoteSigned -File "' +
        $PSCommandPath + '" supervise')
    $principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited
    $trigger = New-ScheduledTaskTrigger -AtLogOn -User $user
    $settings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit ([TimeSpan]::Zero) -AllowStartIfOnBatteries `
        -DontStopIfGoingOnBatteries -MultipleInstances IgnoreNew -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)
    Register-ScheduledTask -TaskName $name -Action $action -Principal $principal -Trigger $trigger -Settings $settings `
        -Description 'Run local AI Assistant at Windows sign-in' -Force | Out-Null
    Write-Output "Windows sign-in task installed: $name"
}

function Get-AssistantProcess {
    if (!(Test-Path -LiteralPath $pidFile)) { return }
    $number = Get-Content -LiteralPath $pidFile -First 1
    if ($number -notmatch '^\d+$') { return }
    $process = Get-CimInstance Win32_Process -Filter "ProcessId=$number AND Name='java.exe'"
    if ($process -and $process.CommandLine.Contains('-Dassistant.local.server=true') -and
            $process.CommandLine.Contains('-jar .local-server/assistant.jar')) { return $process }
}

function Get-AssistantJava {
    # Oracle's javapath launcher may spawn a second java.exe. Track the JVM itself.
    $ErrorActionPreference = 'Continue'
    $properties = java.exe -XshowSettings:properties -version 2>&1
    foreach ($line in $properties) {
        if ("$line" -match '^\s*java.home = (.+)$') {
            $jdk = $Matches[1].Trim()
            if (Test-Path -LiteralPath "$jdk\bin\javac.exe") { return "$jdk\bin\java.exe" }
        }
    }
    throw 'Install JDK 21 and add its bin directory to PATH.'
}

function Test-AssistantHealth {
    try {
        $response = Invoke-RestMethod -Uri "http://127.0.0.1:$port/actuator/health" -TimeoutSec 3
        return $response.status -eq 'UP'
    } catch { return $false }
}

function Test-AssistantPort {
    $tcp = [Net.Sockets.TcpClient]::new()
    try { $tcp.Connect('127.0.0.1', $port); return $true }
    catch { return $false }
    finally { $tcp.Dispose() }
}

function Test-DockerReady {
    $ErrorActionPreference = 'Continue'
    docker info --format '{{.OSType}}' 2>$null | Out-Null
    return $LASTEXITCODE -eq 0
}

function Start-AssistantStack {
    if (!(Test-DockerReady)) {
        if (!(Get-Process 'Docker Desktop' -ErrorAction SilentlyContinue)) {
            $desktop = @("$env:LOCALAPPDATA\Programs\DockerDesktop\Docker Desktop.exe",
                "$env:ProgramFiles\Docker\Docker\Docker Desktop.exe") | Where-Object { Test-Path -LiteralPath $_ } |
                Select-Object -First 1
            if ($desktop) { Start-Process -FilePath $desktop -WindowStyle Hidden }
        }
        Write-ServerEvent 'Waiting for Docker Desktop.'
        while (!(Test-DockerReady)) {
            if (Test-Path $stopFile) { return }
            Start-Sleep -Seconds 5
        }
    }
    docker @compose up -d --no-recreate --wait --wait-timeout 100 postgres litellm jaeger
    if ($LASTEXITCODE -ne 0) { throw 'Compose failed. Check docker compose ps and service logs.' }
}

function Invoke-AssistantSupervisor {
    # Task Scheduler ignores duplicate starts. A new logon always resumes a manually stopped instance.
    Remove-Item -LiteralPath $stopFile -Force -ErrorAction SilentlyContinue
    Write-ServerEvent 'Supervisor started.'
    $nextCheck = Get-Date
    $heartbeat = [DateTime]::UtcNow
    $process = Get-AssistantProcess
    while (!(Test-Path $stopFile)) {
        try {
            $now = [DateTime]::UtcNow
            if (($now - $heartbeat).TotalSeconds -ge 90) {
                Write-ServerEvent 'Long pause detected. Rechecking Docker and local services.'
                $nextCheck = Get-Date
            }
            $heartbeat = $now
            if (!$process) {
                if (Test-AssistantPort) {
                    Write-ServerEvent "Port $port already occupied. Leaving the existing application alone."
                    return
                }
                Start-AssistantStack
                if (Test-Path $stopFile) { break }
                $options = @('-Dfile.encoding=UTF-8','-Dassistant.local.server=true',
                    '-Dspring.application.admin.enabled=true','-Dspring.jmx.enabled=true',
                    '-jar','.local-server/assistant.jar','--spring.config.import=file:./.env[.properties]',
                    '--server.address=127.0.0.1',"--server.port=$port",
                    '--logging.file.name=.local-server/backend.log','--logging.structured.format.file=ecs',
                    '--logging.logback.rollingpolicy.max-file-size=10MB','--logging.logback.rollingpolicy.max-history=7',
                    '--logging.logback.rollingpolicy.total-size-cap=100MB')
                $java = Start-Process -FilePath (Get-AssistantJava) -ArgumentList $options -WorkingDirectory $root `
                    -WindowStyle Hidden -PassThru
                Set-Content -LiteralPath $pidFile -Encoding ASCII -Value $java.Id
                Write-ServerEvent "Started backend PID $($java.Id)."
                $process = Get-AssistantProcess
                $nextCheck = (Get-Date).AddSeconds(60)
            }
            if (!$process) { throw 'Backend did not start.' }
            $running = Get-Process -Id $process.ProcessId -ErrorAction SilentlyContinue
            if (!$running -or $running.WaitForExit(2000)) {
                Write-ServerEvent "Backend exited (PID $($process.ProcessId))."
                $process = $null
                if (!(Test-Path $stopFile)) { Start-Sleep -Seconds 8 }
            } elseif ((Get-Date) -ge $nextCheck) {
                $nextCheck = (Get-Date).AddSeconds(60)
                if (!(Test-DockerReady)) { Start-AssistantStack }
                if (Test-Path $stopFile) { break }
                $active = @(docker @compose ps --status running --services)
                if ($LASTEXITCODE -ne 0 -or ($services | Where-Object { $_ -notin $active })) {
                    Start-AssistantStack
                }
                if (!(Test-AssistantHealth)) {
                    Write-ServerEvent 'Backend health pending. Retrying after 15 seconds.'
                    $nextCheck = (Get-Date).AddSeconds(15)
                }
            }
        } catch {
            Write-ServerEvent "Retrying in 15 seconds. $($_.Exception.Message)"
            Start-Sleep -Seconds 15
            $process = Get-AssistantProcess
        }
    }
    Write-ServerEvent 'Supervisor stopped.'
}

function Start-AssistantServer {
    $task = Get-AssistantTask
    if (!$task) { throw 'Run server.cmd install first.' }
    if (!(Get-AssistantProcess) -and (Test-AssistantPort)) {
        throw "Port $port is in use. Stop the IDEA backend first."
    }
    if ($task.State -ne 'Running') { Start-ScheduledTask -InputObject $task }
    Write-Output 'Waiting for Docker and the local backend...'
    $until = (Get-Date).AddMinutes(3)
    do {
        Start-Sleep -Seconds 2
        $process = Get-AssistantProcess
        if ($process -and (Test-AssistantHealth)) {
            Write-Output "UP http://127.0.0.1:$port  PID $($process.ProcessId)"
            return
        }
        if ((Get-AssistantTask).State -ne 'Running') { break }
    } while ((Get-Date) -lt $until)
    throw 'No healthy backend yet. Check server.cmd logs and server.cmd status.'
}

function Stop-AssistantServer {
    $task = Get-AssistantTask
    Set-Content -LiteralPath $stopFile -Value 'stop' -Encoding ASCII
    $until = (Get-Date).AddSeconds(125)
    while ($task -and $task.State -eq 'Running' -and (Get-Date) -lt $until) {
        Start-Sleep -Seconds 1
        $task = Get-AssistantTask
    }
    if ($task -and $task.State -eq 'Running') { throw 'Supervisor is still stopping. Retry later.' }
    $process = Get-AssistantProcess
    if ($process) {
        & $process.ExecutablePath --add-modules jdk.attach scripts/StopAssistant.java $process.ProcessId
        $java = Get-Process -Id $process.ProcessId -ErrorAction SilentlyContinue
        if ($java -and !$java.WaitForExit(30000)) { throw 'Backend has not stopped. Check server.cmd logs.' }
    }
    Remove-Item -LiteralPath $pidFile -Force -ErrorAction SilentlyContinue
    Write-Output 'Local backend stopped. Docker services remain available.'
}

function Publish-AssistantJar([switch]$Build) {
    $artifact = Join-Path $root 'target\ai-assistant-0.1.0-SNAPSHOT.jar'
    if ($Build -or !(Test-Path $artifact)) {
        $maven = (Get-Command mvn.cmd -ErrorAction SilentlyContinue).Source
        if (!$maven) {
            $maven = Get-ChildItem "$env:ProgramFiles\JetBrains\*\plugins\maven\lib\maven3\bin\mvn.cmd" `
                -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName
        }
        if (!$maven) { throw 'Install Maven or build the JAR in IDEA.' }
        $artifact = Join-Path $root 'target\local-server\ai-assistant-0.1.0-SNAPSHOT.jar'
        & $maven -B -Plocal-server -DskipTests package
        if ($LASTEXITCODE -ne 0) { throw 'Build failed. The running backend was not changed.' }
    }
    Copy-Item -LiteralPath $artifact -Destination "$jar.new" -Force
    if (Get-AssistantProcess) { Stop-AssistantServer }
    Move-Item -LiteralPath "$jar.new" -Destination $jar -Force
}

try {
    if (!$Command -or $Command -eq 'help') {
        Write-Output 'server.cmd install | start | stop | restart | status | logs | update | uninstall'
        exit 0
    }
    New-Item -ItemType Directory -Force -Path $state | Out-Null
    if ($Command -in @('install','start','update','restart','supervise')) {
        if (!(Test-Path '.env')) { throw 'Missing project .env' }
        if ($Command -eq 'supervise') {
            $services = @(docker @compose config --services)
            if ($LASTEXITCODE -ne 0) { throw 'Invalid Docker Compose configuration.' }
        }
    }
    switch ($Command) {
        'install' {
            if (!(Test-Path $jar)) { Publish-AssistantJar }
            Install-AssistantTask
        }
        'supervise' { Invoke-AssistantSupervisor }
        'start' { Start-AssistantServer }
        'stop' { Stop-AssistantServer }
        'restart' { Stop-AssistantServer; Start-AssistantServer }
        'update' { Publish-AssistantJar -Build; Start-AssistantServer }
        'uninstall' {
            $task = Get-AssistantTask
            if ($task) {
                Stop-AssistantServer
                Unregister-ScheduledTask -InputObject $task -Confirm:$false
                Write-Output 'Sign-in task removed. Data and logs kept.'
            }
        }
        'status' {
            $task = Get-AssistantTask
            if ($task) { Write-Output "Sign-in task: $($task.State)" } else { Write-Output 'Sign-in task: not installed' }
            $process = Get-AssistantProcess
            if ($process) {
                Write-Output "Managed PID: $($process.ProcessId)"
            } elseif (Test-AssistantPort) {
                Write-Output "Port $port is used by another process (possibly IDEA)."
            } else { Write-Output 'Backend stopped.' }
            if (Test-AssistantHealth) { Write-Output "Health: UP http://127.0.0.1:$port" } else { Write-Output 'Health: unavailable' }
            docker @compose ps --format '{{.Name}} {{.Status}}'
        }
        'logs' {
            foreach ($path in @($serverLog, $backendLog)) {
                if (Test-Path $path) { Write-Output $path; Get-Content -LiteralPath $path -Encoding UTF8 -Tail 25 }
            }
        }
        default { throw 'Unknown command. Run server.cmd help.' }
    }
} catch {
    if ($Command -eq 'supervise') { Write-ServerEvent $_.Exception.Message }
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
