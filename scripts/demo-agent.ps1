param(
    [string]$Maven = 'mvn',
    [switch]$VerifyChannels,
    [switch]$VerifyMemory
)

$ErrorActionPreference = 'Stop'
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

    if ($VerifyChannels) {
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
