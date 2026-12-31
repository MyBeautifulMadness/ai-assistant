#!/bin/sh
set -eu
export HOME=/tmp/home DOTNET_CLI_HOME=/tmp/home NUGET_PACKAGES=/tmp/nuget
mkdir -p "$HOME/.nuget/NuGet" /tmp/project
printf '%s\n' '<configuration><packageSources><clear/><add key="offline" value="/opt/feed"/></packageSources></configuration>' > "$HOME/.nuget/NuGet/NuGet.Config"
case "$1" in partial|final) ;; *) exit 125 ;; esac
phase=$1
cp -R /src/. /tmp/project/
cd /tmp/project
python3 -I -B - <<'PY'
import json, pathlib, xml.etree.ElementTree as xml, yaml
for p in pathlib.Path('.').rglob('*'):
    if not p.is_file():
        continue
    try:
        if p.suffix == '.py':
            compile(p.read_bytes(), str(p), 'exec')
        elif p.suffix == '.json':
            json.loads(p.read_bytes())
        elif p.suffix in ('.yaml', '.yml'):
            yaml.safe_load(p.read_bytes())
        elif p.suffix in ('.csproj', '.targets', '.props', '.slnx', '.runsettings'):
            xml.parse(p)
    except Exception as exc:
        raise SystemExit(f'{p}: {exc}')
PY
checks=syntax
# Validate the immutable snapshot. The workflow runner simulates only the admission Python blocks.
cd /src
workflow=$(timeout -k 2 15 python3 -I -B /opt/checks/verify-workflows.py "$phase") || {
    echo "GitHub workflow validation failed or timed out" >&2; exit 9;
}
case "$workflow" in
    none) ;;
    workflow|admission) checks="$checks $workflow" ;;
    *) echo "Invalid workflow result" >&2; exit 9 ;;
esac
timeout -k 2 20 python3 -I -B /opt/checks/verify-python.py > /tmp/test-python.log || {
    tail -c 1000 /tmp/test-python.log; echo "Python unittest failed or timed out" >&2; exit 10;
}
case "$(tail -n 1 /tmp/test-python.log)" in
    none) ;;
    python) checks="$checks python" ;;
    *) echo "Invalid Python test result" >&2; exit 10 ;;
esac
cd /tmp/project
find . -type f -name '*.sh' -print | while read -r file; do bash -n "$file" || exit 8; done
pwsh -NoLogo -NoProfile -NonInteractive -File /opt/checks/verify-input.ps1
# Standalone .NET 10 file apps do not participate in the Rules or Client build.
# Compile against the installed framework without publishing or fetching NativeAOT.
for script in scripts/*.cs; do
    [ -f "$script" ] || continue
    dotnet build "$script" --nologo -p:NuGetAudit=false -p:PublishAot=false -p:SelfContained=false
done
if [ -f /src/scripts/check-toolchain.ps1 ]; then checks="$checks toolchain"; fi
if [ "$phase" = final ] || [ -d /src/game/Rules ]; then
    set -- game/Rules/*.csproj
    [ "$#" = 1 ] && [ -f "$1" ] || { echo 'Missing a single game/Rules project'; exit 2; }
    dotnet build "$1" --nologo -p:NuGetAudit=false
    checks="$checks rules"
fi
if [ "$phase" = final ] || [ -d /src/tests/Rules ]; then
    set -- tests/Rules/*.csproj
    [ "$#" = 1 ] && [ -f "$1" ] || { echo 'Missing a single tests/Rules project'; exit 2; }
    dotnet test "$1" --nologo -p:NuGetAudit=false --logger 'trx;LogFileName=rules.trx' --results-directory /tmp/results
    grep -Eq '<Counters .*passed="[1-9][0-9]*"' /tmp/results/rules.trx || { echo 'No passing tests'; exit 3; }
    checks="$checks xunit"
fi
if [ "$phase" = final ] || [ -d /src/game/Client ]; then
    test -f game/Client/project.godot || { echo 'Missing Godot project'; exit 4; }
    dotnet build game/Client --nologo -p:NuGetAudit=false
    timeout -k 2 30 godot --headless --path game/Client --quit-after 3 > /tmp/scene.log 2>&1 || { tail -c 2048 /tmp/scene.log; exit 5; }
    if grep -Eq 'ERROR:|SCRIPT ERROR:' /tmp/scene.log || ! grep -Fq 'Godot Engine v4.8' /tmp/scene.log; then
        tail -c 2048 /tmp/scene.log
        exit 6
    fi
    checks="$checks client godot"
    if [ -f /src/tests/Client/check-scene.ps1 ]; then
        timeout -k 2 40 pwsh -NonInteractive -NoProfile -File ./tests/Client/check-scene.ps1
        checks="$checks scene"
    fi
fi
if [ "$phase" = final ] && { [ "$workflow" = admission ] || [ -f /src/scripts/collect-coverage.py ] ||
        [ -f /src/tests/prepare_admission_fixture.py ] || [ -f /src/tests/pr-admission.md ]; }; then
    coverage=$(python3 -I -B /opt/checks/verify-coverage.py) || exit 11
    checks="$checks coverage $coverage"
fi
echo "verified $phase $checks"
