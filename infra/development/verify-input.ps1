$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$root = '/tmp/project'
Set-Location $root
foreach ($file in Get-ChildItem -LiteralPath $root -File -Recurse -Force -Filter '*.ps1') {
    $tokens = $errors = $null
    $null = [System.Management.Automation.Language.Parser]::ParseFile($file.FullName, [ref]$tokens, [ref]$errors)
    if ($errors.Count) {
        $e = $errors[0]
        throw "$($file.FullName):$($e.Extent.StartLineNumber) $($e.ErrorId) $($e.Message)"
    }
}

$script = './scripts/check-toolchain.ps1'
if (!(Test-Path -LiteralPath $script -PathType Leaf)) { exit 0 }

# Exercise the script, never the Windows executables. These files are deliberately inert.
$templates = '/tmp/template-fixture'
$version = (& godot --version).Split('.')[0..3] -join '.'
$null = New-Item -ItemType Directory -Path "$templates/$version" -Force
foreach ($mode in 'debug','release') {
    [IO.File]::WriteAllText("$templates/$version/windows_" + $mode + '_x86_64.exe','test fixture')
}
$cache = '/tmp/fixture-packages'
$null = New-Item -ItemType Directory -Path /tmp/fixture
Copy-Item /opt/checks/dependencies.csproj /tmp/fixture/
& dotnet restore /tmp/fixture/dependencies.csproj --source /opt/feed --packages $cache --verbosity quiet
if ($LASTEXITCODE) { throw 'Offline fixture restore failed.' }

function Test-Toolchain([string] $caseName, [string] $templatePath, [string] $packagePath, [bool] $expectSuccess) {
    $log = & timeout -k 2 15 pwsh -NoLogo -NoProfile -NonInteractive -File $script -TemplatesRoot $templatePath -PackagesRoot $packagePath 2>&1
    $code = $LASTEXITCODE
    if ($code -ge 124 -or ($code -eq 0) -ne $expectSuccess) {
        [Console]::Error.WriteLine("$script · PowerShell on Linux · $caseName · exit $code")
        $log | Select-Object -Last 10 | ForEach-Object { [Console]::Error.WriteLine("$_") }
        exit 7
    }
}
Test-Toolchain 'valid offline NuGet cache with metadata and nonempty Windows template fixtures' $templates $cache $true
Test-Toolchain 'missing Windows template directory must fail' '/tmp/missing-templates' $cache $false
Test-Toolchain 'missing NuGet cache must fail' $templates '/tmp/missing-packages' $false
foreach ($name in '.nupkg.metadata','*.nupkg') {
    $item = Get-ChildItem -LiteralPath "$cache/coverlet.collector" -Recurse -Force -Filter $name -File | Select-Object -First 1
    if (!$item) { throw 'Incomplete offline package fixture' }
    $saved = $item.FullName
    Move-Item -LiteralPath $saved -Destination '/tmp/omitted-file' -Force
    Test-Toolchain "missing $name must fail" $templates $cache $false
    Move-Item -LiteralPath '/tmp/omitted-file' -Destination $saved -Force
}
Write-Output 'toolchain OK'
