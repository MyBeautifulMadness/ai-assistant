"""Offline checks for GitHub workflow structure and the G01 admission contract.

Only the two Python decision blocks of the project workflow run here. No shell,
actions, checkout, network, real credentials or writes to the source repository.
"""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from unittest.mock import patch

import yaml


class WorkflowLoader(yaml.BaseLoader):
    # BaseLoader keeps 'on' as a string, independent of YAML 1.1 implicit booleans.
    def construct_mapping(self, node, deep=False):
        result = super().construct_mapping(node, deep)
        if len(result) != len(node.value):
            raise ValueError(f"duplicate mapping key near line {node.start_mark.line + 1}")
        return result


def require(condition, message):
    if not condition:
        raise ValueError(message)


def validate(document):
    require(isinstance(document, dict) and document.get("on"), "missing workflow trigger (on)")
    jobs = document.get("jobs")
    require(isinstance(jobs, dict) and jobs, "missing jobs")
    deps = {}
    for key, job in jobs.items():
        require(re.fullmatch(r"[a-zA-Z_][\w-]*", key) and isinstance(job, dict), f"invalid job {key}")
        needs = job.get("needs", [])
        if isinstance(needs, str):
            needs = [needs]
        require(isinstance(needs, list) and all(n in jobs for n in needs),
                f"{key}: unknown needs dependency {needs}")
        deps[key] = set(needs)
        if job.get("uses"):
            require("steps" not in job and "runs-on" not in job, f"{key}: invalid reusable workflow")
            continue
        steps = job.get("steps")
        require(job.get("runs-on") and isinstance(steps, list) and steps, f"{key}: need runs-on and steps")
        ids = set()
        for index, step in enumerate(steps, 1):
            require(isinstance(step, dict) and bool(step.get("uses")) != bool(step.get("run")),
                    f"{key} step {index}: expected one of run/uses")
            if "id" in step:
                require(step["id"] not in ids, f"{key}: duplicate step id {step['id']}")
                ids.add(step["id"])
    while deps:
        ready = {k for k, needs in deps.items() if not needs.intersection(deps)}
        require(ready, f"needs cycle: {sorted(deps)}")
        for key in ready:
            del deps[key]
    return jobs


CHECKS = {"build", "format", "analyzers", "xunit", "godot", "gitleaks", "coverage", "export", "run-export"}


def script(step):
    # Extract the exact inline code, rejecting wrappers we cannot simulate safely.
    lines = step.get("run", "").strip().splitlines()
    require(lines and lines[0].strip() == "python3 - <<'PY'" and lines[-1].strip() == "PY",
            "expected a single Python heredoc in admission")
    return compile("\n".join(lines[1:-1]), "admission", "exec")


def admission(jobs):
    job = jobs.get("admission", {})
    require(set(job.get("needs", [])) == CHECKS, "admission needs all nine PR checks")
    require(job.get("if", "").replace(" ", "") in ("always()", "$" + "{{always()}}"), "missing always()")
    first, last = job["steps"][0], job["steps"][-1]
    require(not any(k in step for step in (job, first, last) for k in ("continue-on-error",))
            and "if" not in first and "if" not in last, "admission must not skip or ignore errors")
    judge, finish = script(first), script(last)
    template = first.get("env", {})
    fields = {"CHECK_" + key.upper().replace("-", "_"): f"needs.{key}.result" for key in CHECKS}
    fields.update(COVERAGE_PR_SHA="needs.coverage.outputs.pr_sha", COVERAGE_BASE_SHA="needs.coverage.outputs.base_sha")
    for field, binding in fields.items():
        require(template.get(field, "").replace(" ", "") == "$" + "{{" + binding + "}}",
                f"admission: wrong binding for {field}")
    head, base = "a" * 40, "b" * 40
    refs = {"refs/pull/1/head": head, "refs/heads/mock-base": base}
    with tempfile.TemporaryDirectory() as temp:
        path = Path(temp)
        event = path / "event.json"
        event.write_text(json.dumps({"pull_request": {"number": 1, "head": {"sha": head},
                                                     "base": {"ref": "mock-base"}}}))
        defaults = dict(GITHUB_EVENT_PATH=str(event), RUNNER_TEMP=temp, GITHUB_SERVER_URL="https://example.invalid",
                        GITHUB_REPOSITORY="isolated/game", GITHUB_RUN_ID="1", GITHUB_RUN_ATTEMPT="1",
                        GITHUB_STEP_SUMMARY=str(path / "summary"), COVERAGE_PR_SHA=head, COVERAGE_BASE_SHA=base)
        defaults.update({key: "success" for key in fields if key.startswith("CHECK_")})

        def case(expected=False, changed=None, **changes):
            def fake_git(command, **kwargs):
                require(command[:2] == ["git", "ls-remote"], "unexpected subprocess in admission")
                ref = command[-1]
                sha = refs[ref] if ref != changed else "c" * 40
                if changed == "offline":
                    raise subprocess.CalledProcessError(1, command)
                return subprocess.CompletedProcess(command, 0, stdout=f"{sha}\t{ref}\n")

            output = path / "admission.json"
            output.unlink(missing_ok=True)
            label = f"admission {changed or changes or 'success'}"
            with patch.dict(os.environ, dict(defaults, **changes), clear=True), patch("subprocess.run", side_effect=fake_git):
                exec(judge, {})
                result = json.loads(output.read_text())
                require(result.get("admitted") is expected and bool(result.get("reasons")) != expected,
                        f"{label}: wrong decision or reasons")
                require(result.get("head_sha") == head and set(result.get("checks", {})) == CHECKS,
                        f"{label}: incomplete decision")
                try:
                    exec(finish, {})
                except SystemExit as exc:
                    require(not expected and bool(exc.code), f"{label}: invalid final exit")
                else:
                    require(expected, f"{label}: expected non-zero exit")

        case(True)
        for key in sorted(fields):
            if key.startswith("CHECK_"):
                for status in ("skipped", "cancelled", "failure", ""):
                    case(**{key: status})
        for ref in (*refs, "offline"):
            case(changed=ref)
        case(COVERAGE_PR_SHA="c" * 40)
        case(COVERAGE_BASE_SHA="")


def main():
    directory = Path(".github/workflows")
    workflows = sorted(p for p in directory.glob("*") if p.suffix in (".yml", ".yaml"))
    checked = False
    for path in workflows:
        try:
            jobs = validate(yaml.load(path.read_text(encoding="utf-8"), Loader=WorkflowLoader))
            if path.stem == "pr-checks" and ("admission" in jobs or sys.argv[1] == "final"):
                admission(jobs)
                checked = True
        except Exception as error:
            raise SystemExit(f"{path}: {error}") from error
    require(checked or not Path("tests/pr-admission.md").exists(), "missing pr-checks admission job")
    print("admission" if checked else "workflow" if workflows else "none")


if __name__ == "__main__":
    main()
