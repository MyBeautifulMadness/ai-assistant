"""One local ChatGPT account per assistant installation. Runs in the pinned LiteLLM image."""
import base64
import fcntl
import hashlib
import json
import os
import secrets
import sys
import time
import uuid
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlencode, urlsplit

import httpx
import jwt

ISSUER = "https://auth.openai.com"
API = "https://api.openai.com/v1"
REDIRECT = "http://127.0.0.1:17455/auth/callback"
ASTRA = "gpt-6.3-astra"
SOL = "gpt-6.2-sol"
PERMISSION = "chatgpt.tokens.use.direct"
DIRECTORY = Path("/session")
PROFILE = DIRECTORY / "profile.json"


class SignInRequired(Exception):
    pass


@contextmanager
def locked():
    with (DIRECTORY / "lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        yield json.loads(PROFILE.read_text()) if PROFILE.exists() else {}


def save(profile):
    tmp = PROFILE.with_suffix(".tmp")
    with os.fdopen(os.open(tmp, os.O_CREAT | os.O_WRONLY | os.O_TRUNC, 0o600), "w") as file:
        json.dump(profile, file)
        file.flush()
        os.fsync(file.fileno())
    tmp.replace(PROFILE)


def exchange(client, profile, **grant):
    response = client.post(ISSUER + "/api/accounts/oauth/token",
                           data=dict(grant, resource=API, client_id=profile["client_id"]))
    if response.status_code in (400, 401, 403):
        raise SignInRequired("ChatGPT declined token exchange. Sign in again.")
    response.raise_for_status()
    tokens = response.json()
    scopes = tokens["scope"].split() if "scope" in tokens else profile.get("scopes", [])
    if PERMISSION not in scopes or tokens.get("token_type", "").lower() != "bearer":
        raise SignInRequired("ChatGPT plan usage permission missing.")
    return dict(profile, scopes=scopes, access_token=tokens["access_token"],
                refresh_token=tokens.get("refresh_token", profile.get("refresh_token")),
                id_token=tokens.get("id_token"), expires=time.time() + int(tokens["expires_in"]))


def access_token():
    with locked() as profile:
        if not profile.get("subject") or PERMISSION not in profile.get("scopes", []):
            raise SignInRequired("Sign in to ChatGPT first.")
        if profile["expires"] < time.time() + 90:
            if not profile.get("refresh_token"):
                raise SignInRequired("ChatGPT session expired.")
            with httpx.Client(timeout=15) as client:
                profile = exchange(client, profile, grant_type="refresh_token",
                                   refresh_token=profile["refresh_token"])
            save(profile)
        return profile["access_token"]


def authorize(profile):
    state, nonce, verifier = (secrets.token_urlsafe(48) for _ in range(3))
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
    params = dict(client_id=profile.get("client_id", "dynamic_agent_client"),
                  ext_agent_host_id=profile["host"], resource=API, redirect_uri=REDIRECT,
                  response_type="code", state=state, nonce=nonce, code_challenge_method="S256",
                  code_challenge=challenge, scope="openid profile email offline_access resource.invoke " + PERMISSION)
    if "client_id" not in profile:
        params["agent_name_hint"] = "AI Assistant"
    link = ISSUER + "/api/accounts/authorize?" + urlencode(params)
    result = {}

    class Callback(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass  # The query string contains the authorization code.

        def do_GET(self):
            url = urlsplit(self.path)
            if self.headers.get("Host") != urlsplit(REDIRECT).netloc:
                return self.send_error(400)
            if url.path == "/login":
                self.send_response(302)
                self.send_header("Location", link)
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                return
            query = parse_qs(url.query)
            if url.path != "/auth/callback" or query.get("state") != [state]:
                return self.send_error(400)
            result.update(query)
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Referrer-Policy", "no-referrer")
            self.end_headers()
            self.wfile.write(b"Return to AI Assistant to check the sign-in result. You can close this tab.")

    with HTTPServer(("0.0.0.0", 17455), Callback) as server:
        server.timeout = 1
        print("Continue with ChatGPT at http://127.0.0.1:17455/login (10 minutes)")
        end = time.monotonic() + 600
        while not result and time.monotonic() < end:
            server.handle_request()
    if "error" in result or len(result.get("code", [])) != 1:
        raise SignInRequired("Login cancelled or timed out.")
    issued = result.get("client_id", [profile.get("client_id")])[0]
    if not issued or issued == "dynamic_agent_client" or issued != profile.get("client_id", issued):
        raise SignInRequired("Invalid client registration.")
    registration = dict(host=profile["host"], client_id=issued)
    with httpx.Client(timeout=20) as client:
        fresh = exchange(client, registration, grant_type="authorization_code",
                         code=result["code"][0], code_verifier=verifier, redirect_uri=REDIRECT)
        key = jwt.PyJWKClient(ISSUER + "/.well-known/jwks.json").get_signing_key_from_jwt(fresh["id_token"])
        identity = jwt.decode(fresh["id_token"], key.key, algorithms=["RS256"], issuer=ISSUER,
                              audience=issued, options={"require": ["exp", "sub", "nonce"]})
        if identity["nonce"] != nonce or identity["sub"] != profile.get("subject", identity["sub"]):
            raise SignInRequired("Account or nonce mismatch.")
        fresh["subject"] = identity["sub"]
        return fresh


def main(action):
    # The named volume starts root-owned. Drop privileges before opening a listener.
    os.umask(0o077)
    if os.getuid() == 0:
        os.chown(DIRECTORY, 65532, 65532)
        os.setgroups([])
        os.setgid(65532)
        os.setuid(65532)
    DIRECTORY.chmod(0o700)
    if action == "login":
        with locked() as profile:
            if not profile:
                profile = {"host": "urn:uuid:" + str(uuid.uuid4())}
                save(profile)
        fresh = authorize(profile)
        with locked() as current:
            if current != profile:
                raise SignInRequired("Session changed. Retry login.")
            save(fresh)
    elif action == "logout":
        with locked() as profile:
            if profile.get("refresh_token"):
                try:
                    discovery = httpx.get(ISSUER + "/.well-known/openid-configuration").json()
                    endpoint = discovery["revocation_endpoint"]
                    if not endpoint.startswith(ISSUER + "/"):
                        raise ValueError()
                    httpx.post(endpoint, data=dict(token=profile["refresh_token"],
                               token_type_hint="refresh_token", client_id=profile["client_id"])).raise_for_status()
                except Exception:
                    print("Remote logout unconfirmed. Disconnect in ChatGPT settings.")
            save({k: profile[k] for k in ("host", "client_id", "subject") if k in profile})
        print("Local credentials removed.")
        return
    elif action != "models":
        raise SystemExit("Use login, models or logout.")
    headers = {"Authorization": "Bearer " + access_token()}
    result = httpx.get(API + "/models", headers=headers, timeout=20)
    result.raise_for_status()
    models = [m["slug"] for m in result.json()["models"] if m["visibility"] == "list"]
    print("ChatGPT plan enabled. Models:", ", ".join(models))
    for model in (ASTRA, SOL):
        if model not in models:
            raise SystemExit(f"{model} is not listed for this account.")


if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except SignInRequired as error:
        raise SystemExit(str(error)) from None
    except httpx.HTTPStatusError as error:
        raise SystemExit(f"ChatGPT HTTP {error.response.status_code}") from None
    except Exception as error:
        raise SystemExit(f"ChatGPT setup failed ({type(error).__name__})") from None
