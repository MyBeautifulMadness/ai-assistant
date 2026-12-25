"""Opt-in diagnostic for the native Codex app-server. No Java server or LiteLLM required."""
import argparse
import json
import os
from pathlib import Path
import queue
import secrets
import subprocess
import sys
import tempfile
import threading
import time

MODEL = "gpt-6.2-sol"
ENV_NAMES = {"USERPROFILE", "USERNAME", "HOME", "LOCALAPPDATA", "APPDATA",
             "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "HOMEDRIVE", "HOMEPATH", "COMSPEC"}
COUNTERS = ("inputTokens", "cachedInputTokens", "cacheWriteInputTokens", "outputTokens")


def native_binary():
    key = "SUBSCRIPTION_CODEX_EXECUTABLE"
    binary = os.environ.get(key)
    config = Path(__file__).resolve().parents[1] / ".env"
    if not binary and config.is_file():
        with config.open(encoding="utf-8-sig") as file:
            binary = next((line.partition("=")[2].strip().strip('"') for line in file
                           if line.startswith(key + "=")), None)
    path = Path(binary or "")
    if not path.is_absolute() or not path.is_file() or (os.name == "nt" and path.suffix.lower() != ".exe"):
        raise RuntimeError("Set SUBSCRIPTION_CODEX_EXECUTABLE to the absolute native Codex binary path.")
    return path


class Server:
    def __init__(self, process):
        self.process = process
        self.events = queue.Queue()
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        try:
            for line in self.process.stdout:
                if line.startswith("{"):
                    self.events.put(json.loads(line))
        finally:
            self.events.put(None)

    def send(self, method, params, number=None):
        msg = dict(method=method, params=params)
        if number is not None:
            msg["id"] = number
        self.process.stdin.write(json.dumps(msg) + "\n")
        self.process.stdin.flush()

    def receive(self, deadline):
        try:
            event = self.events.get(timeout=max(0, deadline - time.monotonic()))
        except queue.Empty:
            raise RuntimeError("Timed out waiting for Codex. No automatic retry.") from None
        if event is None:
            raise RuntimeError("Codex exited before completing the probe.")
        if "method" in event and "id" in event:
            raise RuntimeError("Unexpected server request. No permissions granted.")
        return event

    def rpc(self, number, method, params):
        self.send(method, params, number)
        deadline = time.monotonic() + 30
        while True:
            msg = self.receive(deadline)
            if msg.get("id") == number:
                if "error" in msg:
                    raise RuntimeError(f"{method} failed (RPC code {msg['error'].get('code')}).")
                return msg["result"]

    def turn(self, number, thread, text, expected):
        params = dict(threadId=thread, input=[dict(type="text", text=text)], effort="low", model=MODEL)
        self.send("turn/start", params, number)
        deadline = time.monotonic() + 90
        turn_id = None
        # Some server versions deliver notifications before the RPC response.
        pending = []
        while turn_id is None:
            msg = self.receive(deadline)
            if msg.get("id") == number:
                if "error" in msg:
                    raise RuntimeError("turn/start rejected.")
                turn_id = msg["result"]["turn"]["id"]
            else:
                pending.append(msg)
        usage = None
        answer_ok = False
        completed = False
        while not completed or usage is None:
            msg = pending.pop(0) if pending else self.receive(deadline)
            method = msg.get("method")
            data = msg.get("params", {})
            if data.get("threadId") != thread or data.get("turnId", data.get("turn", {}).get("id")) != turn_id:
                continue
            if method == "thread/tokenUsage/updated":
                usage = data["tokenUsage"]
            elif method in ("item/started", "item/completed"):
                item = data["item"]
                if item["type"] not in ("agentMessage", "userMessage", "reasoning"):
                    raise RuntimeError("Unexpected item. This probe requires a text-only turn.")
                if method == "item/completed" and item["type"] == "agentMessage":
                    answer_ok = item.get("text", "").strip() == expected
            elif method == "model/rerouted":
                raise RuntimeError("Model changed during probe.")
            elif method == "turn/completed":
                if data["turn"]["status"] != "completed":
                    raise RuntimeError("Turn failed or was interrupted. No automatic retry.")
                completed = True
                deadline = min(deadline, time.monotonic() + 3)
        return usage, answer_ok


def metrics(usage, previous):
    last, total = usage["last"], usage["total"]
    values = {}
    for field in COUNTERS:
        value = last.get(field)
        if field == "cacheWriteInputTokens" and value is None:
            values[field] = None
            continue
        if type(value) is not int or value < 0 or total.get(field) != previous.get(field, 0) + value:
            raise RuntimeError(f"Missing/inconsistent {field}. Cannot isolate a single model call.")
        values[field] = value
    if not values["inputTokens"] or values["cachedInputTokens"] > values["inputTokens"]:
        raise RuntimeError("Invalid input counts.")
    return values


def probe(server, cwd, live):
    server.rpc(1, "initialize", dict(clientInfo=dict(name="ai_assistant_probe", version="1.0")))
    server.send("initialized", {})
    account = server.rpc(2, "account/read", dict(refreshToken=False)).get("account") or {}
    if account.get("type") != "chatgpt":
        raise RuntimeError("Expected an existing ChatGPT login. API keys are not used by this probe.")
    models = server.rpc(3, "model/list", dict(limit=100))["data"]
    if not any(model["model"] == MODEL and not model.get("hidden") for model in models):
        raise RuntimeError("Sol is not listed for the current account.")
    result = server.rpc(4, "thread/start", dict(
        cwd=cwd, model=MODEL, modelProvider="openai", ephemeral=True, sandbox="read-only", approvalPolicy="never",
        baseInstructions="Reply with the requested text only. Never use tools, open files or run commands."))
    sandbox = result["sandbox"]
    if (result["model"] != MODEL or result["modelProvider"] != "openai" or not result["thread"]["ephemeral"]
            or sandbox["type"] != "readOnly" or sandbox.get("networkAccess") or result["approvalPolicy"] != "never"):
        raise RuntimeError("Unexpected thread configuration. Stopping before generation.")
    print("ChatGPT login OK. Plus:", account.get("planType") == "plus", "Model:", MODEL, "Ephemeral read-only thread.")
    if not live:
        print("No turns sent. Pass --live to use ChatGPT quota for two turns.")
        return 0
    tag = secrets.token_hex(4)
    table = "".join(f"Unit {i} hp={100+i} atk={i%20}\n" for i in range(390))
    turns = [(f"Test game catalogue. Reference code: {tag}.\n{table}Reply only OK.", "OK"),
             ("What was the reference code in my previous message? Reply with the code only.", tag)]
    prior = {}
    answers_ok = True
    for i, (prompt, expected) in enumerate(turns, 1):
        usage, ok = server.turn(i + 4, result["thread"]["id"], prompt, expected)
        values = metrics(usage, prior)
        prior = usage["total"]
        answers_ok &= ok
        print(json.dumps(dict(turn=i, answerCorrect=ok, **values)), flush=True)
        if i == 1:
            time.sleep(3)
    print("Second turn read share: %.2f%%" % (100 * values["cachedInputTokens"] / values["inputTokens"]))
    print("Whole thread: %d / %d input tokens read from cache (%.2f%%)" % (
        prior["cachedInputTokens"], prior["inputTokens"], 100 * prior["cachedInputTokens"] / prior["inputTokens"]))
    print("Both answers correct:", answers_ok)
    return 0 if answers_ok and values["cachedInputTokens"] > 0 else 2


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live", action="store_true", help="Send two synthetic Sol turns using your ChatGPT quota.")
    args = parser.parse_args()
    env = {k: v for k, v in os.environ.items() if k.upper() in ENV_NAMES}
    env["PATH"] = os.path.join(env["SYSTEMROOT"], "System32") if os.name == "nt" else "/usr/bin:/bin"
    cmd = [str(native_binary()), "app-server", "--stdio", "-c", 'web_search="disabled"', "-c", "project_doc_max_bytes=0"]
    for feature in ("hooks", "apps", "plugins", "shell_tool", "memories"):
        cmd.extend(["--disable", feature])
    with tempfile.TemporaryDirectory() as cwd:
        with subprocess.Popen(cmd, cwd=cwd, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, encoding="utf-8", bufsize=1) as proc:
            try:
                return probe(Server(proc), cwd, args.live)
            finally:
                proc.stdin.close()
                try:
                    proc.wait(3)
                except subprocess.TimeoutExpired:
                    proc.kill()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except RuntimeError as err:
        sys.exit(str(err))
    except (OSError, KeyError, ValueError, TypeError) as err:
        sys.exit(f"Probe failed ({type(err).__name__}). Check the installed app-server version.")
