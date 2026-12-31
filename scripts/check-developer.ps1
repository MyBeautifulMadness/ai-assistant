# Run in a fresh PowerShell process. Uses only synthetic GitHub and LiteLLM responses.
[CmdletBinding()]
param([switch]$BuildImage)
$ErrorActionPreference = 'Stop'
Push-Location (Split-Path -Parent $PSScriptRoot)
$container = $null
try {
    $maven = (Get-Command mvn.cmd -ErrorAction SilentlyContinue).Source
    if (!$maven) {
        $maven = Get-ChildItem "$env:ProgramFiles\JetBrains\*\plugins\maven\lib\maven3\bin\mvn.cmd" -ErrorAction SilentlyContinue |
            Select-Object -First 1 -ExpandProperty FullName
    }
    if (!$maven) { throw 'Maven is required.' }
    if ($BuildImage) {
        & docker build -t assistant-game-checks:local infra/development
        if ($LASTEXITCODE -ne 0) { throw 'Cannot build development image.' }
    }
    $version = & docker image inspect --format '{{.Config.Labels.assistant_checks}}' assistant-game-checks:local
    if ($LASTEXITCODE -ne 0 -or $version -ne '4') { throw 'Rebuild the development image with -BuildImage.' }

    $env:POSTGRES_PASSWORD = [guid]::NewGuid().ToString('N')
    $container = & docker run --rm --detach -p 127.0.0.1::5432 -e POSTGRES_PASSWORD pgvector/pgvector:pg16
    if ($LASTEXITCODE -ne 0 -or $container -notmatch '^[0-9a-f]{64}$') { throw 'Cannot start isolated PostgreSQL.' }
    $address = & docker port $container 5432/tcp
    if ($LASTEXITCODE -ne 0 -or $address -notmatch '^127\.0\.0\.1:\d+$') { throw 'Unexpected database port.' }
    $env:D_TASK_TEST_DB_URL = "jdbc:postgresql://$address/postgres"
    $env:D_TASK_TEST_DB_USER = 'postgres'
    $env:D_TASK_TEST_DB_PASSWORD = $env:POSTGRES_PASSWORD
    $env:RUN_DEVELOPMENT_TEST = 'true'
    $env:PROJECT_DEVELOPMENT_IMAGE = 'assistant-game-checks:local'
    $env:PROJECT_GITHUB_TOKEN = ''
    $env:GITHUB_MCP_TOKEN = ''
    Write-Output 'Testing local Git, offline .NET + Godot, a failing xUnit test and a repair after restart.'
    & $maven -B '-Dtest=DevelopmentContextTest,DevelopmentPlanTest,DevelopmentPatchTest,DevelopmentGitTest,DevelopmentSandboxTest,LiteLlmClientTest,TaskChannelsIntegrationTest#developsApprovedPlanAndRepairsFailingTestAcrossRestarts+stopsAfterTwoRejectedCorrectionsAcrossRestarts+rechecksLegacyTipAndStopsAfterTwoFailedCodeFixes' test
    if ($LASTEXITCODE -ne 0) { throw 'Development test failed. See target/surefire-reports.' }
    $report = 'target/surefire-reports/TEST-com.aiassistant.interfaces.telegram.TaskChannelsIntegrationTest.xml'
    [xml]$result = Get-Content -Raw -Encoding UTF8 $report
    foreach ($name in 'developsApprovedPlanAndRepairsFailingTestAcrossRestarts','stopsAfterTwoRejectedCorrectionsAcrossRestarts','rechecksLegacyTipAndStopsAfterTwoFailedCodeFixes') {
        $test = $result.testsuite.testcase | Where-Object { $_.name -match "^$name(\(Path\))?$" }
        if (!$test -or $test.SelectSingleNode('skipped|failure|error')) { throw "End-to-end test did not pass: $name." }
    }
    Write-Output 'Verified intermediate checks, recovery of old commits, bounded repairs, offline test and review handoff. No push or merge.'
} finally {
    if ($container -match '^[0-9a-f]{64}$') { & docker stop $container | Out-Null }
    Pop-Location
}
