"""Run the project's real collector. Never use an admission fixture for the candidate score."""
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

COLLECT = "scripts/collect-coverage.py"
FIXTURE = "tests/prepare_admission_fixture.py"
MODULES = ("Rules", "Client")


def require(ok, message):
    if not ok:
        raise ValueError(message)


def execute(*args):
    with tempfile.TemporaryFile() as log:
        process = subprocess.run([sys.executable, "-I", "-B", *args], stdout=log, stderr=subprocess.STDOUT)
        if process.returncode:
            log.seek(max(0, log.tell() - 32768))
            lines = log.read().decode(errors="replace").splitlines()
            useful = [s for s in lines[:-4] if any(word in s.lower() for word in
                      ("error ", "exception", "rollforward", "invalid", "ошиб", "прерван"))]
            detail = "\n".join(useful[:5])[:700] + "\n" + "\n".join(lines[-4:])[-590:]
            raise ValueError(f"{args[0]} (exit {process.returncode}): {detail}")


def verified_lines(root, output):
    report = json.loads((output / "merged.json").read_bytes())
    lines = {}
    paths = set()
    for entry in report["files"]:
        path = entry["path"]
        require(path not in paths and path.startswith(("game/Rules/", "game/Client/"))
                and ".." not in path and path == Path(path).as_posix()
                and not (set(Path(path).parts) & {"obj", "bin", ".godot"})
                and path.endswith(".cs") and (root / path).is_file()
                and entry["lines"], f"invalid production source {path}")
        paths.add(path)
        size = len((root / path).read_bytes().splitlines())
        for line in entry["lines"]:
            number, hit = line["number"], line["covered"]
            require(type(number) is int and 0 < number <= size and type(hit) is bool
                    and (path, number) not in lines, f"invalid/duplicate line {path}:{number}")
            lines[path, number] = hit
    require(type(report["covered"]) is int and type(report["total"]) is int
            and (report["covered"], report["total"]) == (sum(lines.values()), len(lines)),
            "merged.json counters disagree with lines")
    # Cross-check actual per-line hits against both Coverlet reports, independently of merged.json.
    for module in MODULES:
        xml = ET.parse(output / f"{module}.cobertura.xml")
        actual = {}
        for cls in xml.findall(f"./packages/package[@name='{module}']/classes/class"):
            name = cls.attrib["filename"].replace("\\", "/")
            matches = [p for p in paths if p.startswith(f"game/{module}/")
                       and (name == p or name.endswith("/" + p) or p.endswith("/" + name))]
            if not matches:
                # The collector may include generated sources and the external test exit helper.
                require((set(Path(name).parts) & {"obj", "bin", ".godot"})
                        or name.endswith("CoverageExit.cs") or "SourceGenerators/" in name
                        or ".Generator/" in name or ".NetAnalyzers/" in name,
                        f"{module}: source missing from merged.json: {name}")
                continue
            require(len(matches) == 1, f"ambiguous {module} document {name}")
            for line in cls.findall("./lines/line"):
                key = matches[0], int(line.attrib["number"])
                hits = int(line.attrib["hits"])
                require(hits >= 0, f"negative hits: {key}")
                actual[key] = actual.get(key, False) or hits > 0
        expected = {k: v for k, v in lines.items() if k[0].startswith(f"game/{module}/")}
        require(any(actual.values()) and expected == actual, f"{module}: Cobertura and merged.json disagree or empty")
    return lines


def collect(root, output):
    execute(COLLECT, output, "--root", root, "--merge")
    return verified_lines(root, output)


def verify():
    with tempfile.TemporaryDirectory() as tmp:
        base = Path(tmp)
        candidate = base / "candidate"
        lines = collect(Path.cwd(), candidate)
        covered, total = sum(lines.values()), len(lines)
        detail = f"{covered}/{total} ({100 * covered / total:.2f}%)"
        missed = {}
        for (path, number), hit in sorted(lines.items()):
            if not hit:
                missed.setdefault(path, []).append(str(number))
        holes = "; ".join(p + ":" + ",".join(ns) for p, ns in missed.items())
        require(100 * covered >= 70 * total, f"{detail} < 70%. Uncovered: {holes[:1000]}")
        if not Path("/src", FIXTURE).exists() and not Path("/src/tests/pr-admission.md").exists():
            return f"{covered}/{total}"
        # Separate clean roots. No edits to /src and no reuse of instrumented binaries across cases.
        for case, expected in (("healthy", 80), ("regression", 79)):
            root = base / case
            generated = base / (case + "-generated")
            execute(FIXTURE, candidate / "merged.json", generated, case)
            shutil.copytree("/src", root)
            for path in ("game/Rules/AdmissionCoverageFixture.cs", "tests/Rules/AdmissionCoverageFixtureTests.cs",
                         "tests/admission-fixture-case.json"):
                require(not (root / path).exists(), f"test fixture found in candidate: {path}")
                shutil.copyfile(generated / path, root / path)
            measured = collect(root, base / (case + "-reports"))
            require((sum(measured.values()), len(measured)) == (expected, 100)
                    and all(measured.get(k) == v for k, v in lines.items()),
                    f"{case}: got {sum(measured.values())}/{len(measured)}, expected {expected}/100 with unchanged candidate")
            shutil.rmtree(root)
        return f"{covered}/{total} healthy=80/100 regression=79/100"


if __name__ == "__main__":
    try:
        print(verify())
    except (OSError, ValueError, TypeError, KeyError, ET.ParseError) as error:
        sys.exit(f"COVERAGE: {str(error)[:1500]}")
