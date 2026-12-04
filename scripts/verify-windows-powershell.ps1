#requires -Version 7.0
param(
    [Parameter(Mandatory)]
    [ValidateSet('Windows Sandbox', 'Windows VM', 'Windows container')]
    [string] $Environment
)

$ErrorActionPreference = 'Stop'
if (-not $IsWindows) {
    throw 'This verification must run under a Windows kernel.'
}

$tempName = 'ai-assistant-b06-' + [Guid]::NewGuid().ToString('N')
$workspace = [System.IO.Directory]::CreateDirectory((Join-Path ([System.IO.Path]::GetTempPath()) $tempName))
$fixture = Join-Path $workspace.FullName 'fixture.txt'
$process = $null

try {
    Set-Content -LiteralPath $fixture -Value 'B06 Windows PowerShell' -Encoding utf8 -NoNewline
    if ((Get-Content -LiteralPath $fixture -Raw) -cne 'B06 Windows PowerShell') {
        throw 'PowerShell could not read back the workspace fixture.'
    }

    $start = [System.Diagnostics.ProcessStartInfo]::new()
    $start.FileName = Join-Path $PSHOME 'pwsh.exe'
    $start.WorkingDirectory = $workspace.FullName
    $start.UseShellExecute = $false
    $start.RedirectStandardOutput = $true
    foreach ($arg in @('-NoProfile', '-NonInteractive', '-Command', '[Console]::WriteLine("ready"); Start-Sleep -Seconds 30')) {
        $start.ArgumentList.Add($arg)
    }
    $process = [System.Diagnostics.Process]::Start($start)
    $startup = $process.StandardOutput.ReadLineAsync()
    if (-not $startup.Wait(10000) -or $startup.GetAwaiter().GetResult() -cne 'ready') {
        throw 'The verification process did not reach its wait command.'
    }

    $timeoutMs = 2000
    if ($process.WaitForExit($timeoutMs)) {
        throw 'The verification process exited before its timeout.'
    }
    $process.Kill($true)
    if (-not $process.WaitForExit(5000)) {
        throw 'The verification process stayed alive after termination.'
    }

    [ordered] @{
        checkedAt = [DateTimeOffset]::UtcNow.ToString('o')
        environment = $Environment
        os = [System.Runtime.InteropServices.RuntimeInformation]::OSDescription
        architecture = [System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString()
        powerShell = $PSVersionTable.PSVersion.ToString()
        workspaceReadWrite = $true
        timeoutMs = $timeoutMs
        processTerminated = $true
    } | ConvertTo-Json
} finally {
    if ($null -ne $process) {
        try {
            if (-not $process.HasExited) {
                $process.Kill($true)
                $null = $process.WaitForExit(5000)
            }
        } finally {
            $process.Dispose()
        }
    }
    [System.IO.File]::Delete($fixture)
    $workspace.Delete()
}
