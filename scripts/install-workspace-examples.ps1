$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$source = Join-Path $project 'examples/assistant-workspace'
$settings = @{ WORKSPACE_ROOT = './workspace'; SKILL_DIRECTORIES = '.agents/skills' }
foreach ($line in Get-Content -LiteralPath (Join-Path $project '.env') -Encoding UTF8) {
    if ($line -match '^\s*(OWNER_ID|WORKSPACE_ID|WORKSPACE_ROOT|SKILL_DIRECTORIES)\s*=\s*(.*?)\s*$') {
        $settings[$Matches[1]] = $Matches[2].Trim('"', "'")
    }
}

foreach ($key in 'OWNER_ID', 'WORKSPACE_ID') {
    $id = [guid]::Empty
    if (-not [guid]::TryParseExact($settings[$key], 'D', [ref]$id)) {
        throw "Set $key to a UUID in .env before installing the examples."
    }
    $settings[$key] = $id.ToString('D')
}
if ([string]::IsNullOrWhiteSpace($settings.WORKSPACE_ROOT)) { throw 'WORKSPACE_ROOT is empty.' }
if ('.agents/skills' -cnotin ($settings.SKILL_DIRECTORIES -split '\s*,\s*')) {
    throw 'Include .agents/skills in SKILL_DIRECTORIES or install the skills manually.'
}

$root = $settings.WORKSPACE_ROOT
if (-not [IO.Path]::IsPathRooted($root)) { $root = Join-Path $project $root }
$root = [IO.Path]::GetFullPath($root)
function Get-ExampleDirectory([string]$Parent, [string]$RelativePath) {
    foreach ($part in $RelativePath.Split('/')) {
        if (!$part) { continue }
        $Parent = Join-Path $Parent $part
        $directory = [IO.Directory]::CreateDirectory($Parent)
        if ($directory.Attributes -band [IO.FileAttributes]::ReparsePoint) {
            throw "Refusing to install through a redirected directory: $Parent"
        }
    }
    return $Parent
}

$workspace = Get-ExampleDirectory $root "$($settings.OWNER_ID)/$($settings.WORKSPACE_ID)"
$files = @(
    'AGENTS.md'
    'reports/AGENTS.md'
    '.agents/skills/create-report/SKILL.md'
    '.agents/skills/defense-quiz/SKILL.md'
    '.agents/skills/check-criteria/SKILL.md'
)

foreach ($file in $files) {
    $folder = Get-ExampleDirectory $workspace ([IO.Path]::GetDirectoryName($file).Replace('\', '/'))
    $target = Join-Path $folder ([IO.Path]::GetFileName($file))
    if (Test-Path -LiteralPath $target) {
        Write-Output "Skipped existing file: $target"
        continue
    }
    [IO.File]::Copy((Join-Path $source $file), $target, $false)
    Write-Output "Installed: $target"
}
