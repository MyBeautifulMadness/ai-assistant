param(
    [string]$Maven = 'mvn',
    [switch]$VerifyChannels,
    [switch]$VerifyMemory,
    [switch]$CompareContext
)

$ErrorActionPreference = 'Stop'
if ($CompareContext) {
    [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
    if ($VerifyChannels -or $VerifyMemory) { throw 'Run -CompareContext separately.' }
    if ($Maven -eq 'mvn' -and !(Get-Command mvn -ErrorAction SilentlyContinue)) {
        $Maven = Get-ChildItem "$env:ProgramFiles\JetBrains\*\plugins\maven*\lib\maven3\bin\mvn.cmd" -ErrorAction SilentlyContinue |
            Sort-Object FullName | Select-Object -First 1 -ExpandProperty FullName
        if (!$Maven) { throw 'Install Maven or use -Maven <path to mvn.cmd>.' }
    }
}
Get-Command docker, $Maven -ErrorAction Stop | Out-Null
$container = 'assistant-demo-' + [guid]::NewGuid().ToString('N')
$dbPassword = [guid]::NewGuid().ToString('N')
$variables = @('D_TASK_TEST_DB_URL', 'D_TASK_TEST_DB_USER', 'D_TASK_TEST_DB_PASSWORD')
if ($VerifyMemory) {
    $variables += @('C_HISTORY_TEST_DB_URL', 'C_HISTORY_TEST_DB_USER', 'C_HISTORY_TEST_DB_PASSWORD',
        'C_VECTOR_TEST_DB_URL', 'C_VECTOR_TEST_DB_PASSWORD')
}
$saved = @{}
foreach ($name in $variables) {
    $saved[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
}

$started = $false
Push-Location (Join-Path $PSScriptRoot '..')
try {
    docker run --detach --rm --name $container --env "POSTGRES_PASSWORD=$dbPassword" `
        --publish '127.0.0.1::5432' pgvector/pgvector:pg16 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not start the demo database.' }
    $started = $true

    $ready = $false
    for ($attempt = 0; $attempt -lt 30; $attempt++) {
        docker exec $container pg_isready -q -h 127.0.0.1 -U postgres -d postgres
        if ($LASTEXITCODE -eq 0) {
            $ready = $true
            break
        }
        Start-Sleep -Seconds 1
    }
    if (-not $ready) { throw 'The demo database did not become ready.' }

    $binding = docker port $container '5432/tcp'
    if ($LASTEXITCODE -ne 0 -or $binding -notmatch '^127\.0\.0\.1:(\d+)$') {
        throw 'Could not determine the demo database port.'
    }
    $env:D_TASK_TEST_DB_URL = "jdbc:postgresql://127.0.0.1:$($Matches[1])/postgres"
    $env:D_TASK_TEST_DB_USER = 'postgres'
    $env:D_TASK_TEST_DB_PASSWORD = $dbPassword
    if ($VerifyMemory) {
        $env:C_HISTORY_TEST_DB_URL = $env:D_TASK_TEST_DB_URL
        $env:C_HISTORY_TEST_DB_USER = $env:D_TASK_TEST_DB_USER
        $env:C_HISTORY_TEST_DB_PASSWORD = $dbPassword
        $env:C_VECTOR_TEST_DB_URL = $env:D_TASK_TEST_DB_URL
        $env:C_VECTOR_TEST_DB_PASSWORD = $dbPassword
    }

    if ($CompareContext) {
        $reportDir = New-Item -Force -ItemType Directory -Path 'target\context-demo'
        $log = Join-Path $reportDir.FullName 'test.log'
        $start = [DateTime]::UtcNow
        Write-Host 'Лабораторная № 2 · Четыре режима, временная база и локальный тестовый шлюз'
        $test = 'ContextBenchmarkTest,TaskChannelsIntegrationTest#comparesContextCostsOnBattleLog'
        & $Maven -B -ntp -l $log "-Dtest=$test" test
        if ($LASTEXITCODE -ne 0) {
            Get-Content -LiteralPath $log -Encoding UTF8 -Tail 30
            throw "Context demo failed. See $log"
        }
        $path = Join-Path $reportDir.FullName 'report.json'
        if (!(Test-Path -LiteralPath $path) -or (Get-Item -LiteralPath $path).LastWriteTimeUtc -lt $start) {
            throw "No fresh report. See $log"
        }
        $report = Get-Content -LiteralPath $path -Raw -Encoding UTF8 | ConvertFrom-Json
        $names = @{BASE='Без оптимизаций'; SELECT='Отбор инструментов'; LIMIT='Лимит вывода'; BOTH='Оба механизма'}
        $report.runs | Select-Object @{N='Режим';E={$names[$_.mode]}}, @{N='Вызовы';E={$_.steps.Count}},
            @{N='Вход';E={$_.input}}, @{N='Выход';E={$_.output}}, @{N='Всего';E={$_.total}},
            @{N='USD';E={$_.usd.ToString('F6')}} | Format-Table -AutoSize
        Write-Host 'Ответы совпали во всех режимах'
        $report.runs[0].answers | ForEach-Object { Write-Host "  $_" }
        Write-Host "Экономия токенов чата · $($report.savedTokens) ($($report.tokenPercent)%)"
        Write-Host "По тарифу Sol · экономия USD $($report.savedUsd) ($($report.costPercent)%)"
        Write-Host "Локальный подсчёт o200k_base. Обращений к подписке нет."
        Write-Host "Открыть отчёт · $(Join-Path $reportDir.FullName 'report.html')"
    } elseif ($VerifyChannels) {
        & $Maven -B verify
    } elseif ($VerifyMemory) {
        $tests = 'DefaultContextManagerTest,JdbcMessageHistoryTest,VectorMemoryTest,StdioMcpClientTest,TaskChannelsIntegrationTest#runsQueuedTaskThroughProductionAgentWithNativeAndMcpTools'
        & $Maven -B "-Dtest=$tests" verify
    } else {
        $tests = 'TaskChannelsIntegrationTest#demonstratesAgentFailureHandlingThroughHttpGateway+runsQueuedTaskThroughProductionAgentWithNativeAndMcpTools,TaskTelemetryTest'
        & $Maven -B "-Dtest=$tests" test
    }
    if ($LASTEXITCODE -ne 0) { throw "Maven verification failed (exit code $LASTEXITCODE)." }
} finally {
    try {
        if ($started) {
            docker stop $container | Out-Null
        }
    } finally {
        foreach ($name in $variables) {
            [Environment]::SetEnvironmentVariable($name, $saved[$name], 'Process')
        }
        Pop-Location
    }
}
