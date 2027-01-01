"""LiteLLM provider for the assistant's non-streaming Chat Completions contract."""
import asyncio
import hashlib
import json
import os
import re
import time
from contextlib import asynccontextmanager

import httpx
import litellm
from websockets.asyncio.client import connect
from websockets.exceptions import InvalidStatus, WebSocketException
from websockets.protocol import State

from plan_auth import API, ASTRA, SOL, SignInRequired, access_token

NAMESPACE = "assistant_tools"

# Never forward a client-supplied schema or arbitrary extra_body to the subscription.
PATCH_FORMAT = {
    "type": "json_schema", "name": "development_patch_v1", "strict": True,
    "schema": {
        "type": "object", "additionalProperties": False, "required": ["summary", "files", "blocked"],
        "properties": {
            "summary": {"type": "string"},
            "files": {"type": "array", "items": {
                "type": "object", "additionalProperties": False, "required": ["path", "content"],
                "properties": {"path": {"type": "string"}, "content": {"type": "string"}}
            }},
            "blocked": {"type": ["string", "null"]}
        }
    }
}

# Keep v1 for backends that are still running during a rolling update.
PATCH_FORMAT_V2 = {
    **PATCH_FORMAT, "name": "development_patch_v2",
    "schema": {
        **PATCH_FORMAT["schema"],
        "required": [*PATCH_FORMAT["schema"]["required"], "requestedFiles"],
        "properties": {**PATCH_FORMAT["schema"]["properties"],
                       "requestedFiles": {"type": "array", "items": {"type": "string"}}}
    }
}


def payload_limit(body):
    # Only the server-defined Sol development schema gets the larger envelope.
    return 131_072 if (body.get("model") == SOL and
                       body.get("text", {}).get("format") in (PATCH_FORMAT, PATCH_FORMAT_V2)) else 65_536


def request_body(messages, tools, model=ASTRA, *, optimize=None, patch=False):
    if model not in (ASTRA, SOL):
        fail(None, 400)
    if optimize is None:
        optimize = os.getenv("CONTEXT_PROMPT_CACHE", "true").lower() == "true"
    items = []
    after_user = None
    for msg in messages:
        role = msg["role"]
        if msg.get("content") is not None and not isinstance(msg["content"], str):
            fail(None, 400, model)
        if role == "tool":
            items.append(dict(type="function_call_output", call_id=msg["tool_call_id"],
                              output=msg["content"]))
            continue
        if msg.get("content") is not None:
            items.append(dict(role="developer" if role == "system" else role, content=msg["content"]))
            if role == "user":
                after_user = len(items)
        for call in msg.get("tool_calls") or []:
            function = call["function"]
            items.append(dict(type="function_call", namespace=NAMESPACE, call_id=call["id"],
                              name=function["name"], arguments=function["arguments"]))
    body = dict(model=model, store=False, stream=True, input=items)
    if patch:
        if model != SOL or tools:
            fail(None, 400, model)
        body["text"] = {"format": PATCH_FORMAT_V2 if patch == PATCH_FORMAT_V2["name"] else PATCH_FORMAT}
    if tools:
        functions = [dict(type="function", name=f["name"], description=f.get("description", ""),
                          parameters=f["parameters"], strict=False)
                     for f in (tool["function"] for tool in tools)]
        namespace = dict(type="namespace", name=NAMESPACE,
                         description="Local AI Assistant tools", tools=functions)
        if optimize and after_user is not None:
            # Keep changing schemas out of the global prefix. Place them at the same
            # boundary for all iterations of this turn, before its tool-call groups.
            functions.sort(key=lambda tool: tool["name"])
            for function in functions:
                # Normalize object key order, without reordering schema arrays.
                function["parameters"] = json.loads(json.dumps(function["parameters"], sort_keys=True))
            items.insert(after_user, dict(type="additional_tools", role="developer", tools=[namespace]))
        else:
            body["tools"] = [namespace]
    # Keep the short-context budget envelope independent of prompt estimates.
    # Bound the final text-only Responses payload, including tools and their schemas.
    if len(items) > 512 or len(tools or []) > 128 or len(json.dumps(
            body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")) > payload_limit(body):
        fail(None, 413, model)
    return body


def completion(response, limit, transport="http"):
    text, calls = [], []
    refused = False
    for item in response["output"]:
        if item["type"] == "function_call":
            if item.get("namespace", NAMESPACE) != NAMESPACE:
                raise ValueError("Unexpected tool namespace")
            calls.append(dict(type="function", id=item["call_id"],
                              function=dict(name=item["name"], arguments=item["arguments"])))
        elif item["type"] == "message":
            for part in item["content"]:
                if part["type"] == "output_text":
                    text.append(part["text"])
                elif part["type"] == "refusal":
                    refused = True
                    text.append(part["refusal"])
    if not text and not calls:
        raise ValueError("Empty ChatGPT response")
    usage = response["usage"]
    details = usage.get("input_tokens_details") or {}
    prompt_details = {key: details[key] for key in ("cached_tokens", "cache_write_tokens")
                      if details.get(key) is not None}
    if os.getenv("CONTEXT_CACHE_DIAGNOSTICS", "false").lower() == "true":
        # Inspect the Responses stream before LiteLLM normalizes it. Never log the body,
        # a request ID, a cache key or an unvalidated upstream value.
        def count(value):
            return value if type(value) is int and value >= 0 else None
        print(json.dumps({
            "event": "plan_cache_usage",
            "transport": transport,
            "model": next((m for m in (ASTRA, SOL) if response["model"].startswith(m)), None),
            "input_tokens": count(usage.get("input_tokens")),
            "cached_tokens": count(details.get("cached_tokens")),
            "cache_write_tokens": count(details.get("cache_write_tokens")),
        }), flush=True)
    reason = "tool_calls" if calls else "stop"
    if refused:
        reason, calls = "content_filter", []
    # This route rejects max_output_tokens. Never run a tool from an over-limit answer.
    if limit is not None and usage["output_tokens"] > limit:
        reason, text, calls = "length", [], []
    return litellm.ModelResponse(
        model=response["model"],
        choices=[dict(index=0, finish_reason=reason,
                      message=dict(role="assistant", content="".join(text) or None, tool_calls=calls or None))],
        usage=dict(prompt_tokens=usage["input_tokens"], completion_tokens=usage["output_tokens"],
                   prompt_tokens_details=prompt_details,
                   total_tokens=usage["total_tokens"]))


def fail(code, status, model=ASTRA):
    if code in ("subscription_sharing_usage_limit_exceeded", "subscription_sharing_usage_unavailable"):
        raise litellm.RateLimitError(message="ChatGPT plan allowance unavailable. Check ChatGPT Settings > Usage.",
                                     model=model, llm_provider="chatgpt_plan")
    if status in (401, 403):
        raise litellm.AuthenticationError(message="Sign in to ChatGPT again.", model=model, llm_provider="chatgpt_plan")
    if status == 429:
        raise litellm.RateLimitError(message="ChatGPT rate limit.", model=model, llm_provider="chatgpt_plan")
    message = "Plan generation timed out." if status in (408, 504) else "ChatGPT plan request failed."
    raise litellm.APIError(status_code=status, message=message,
                           model=model, llm_provider="chatgpt_plan")


def error_code(error, transport):
    # Log only the category. Provider messages can contain fragments of the request.
    if not isinstance(error, dict):
        return None
    param = str(error.get("param", ""))
    if param.startswith("text.format") or error.get("code") == "invalid_json_schema":
        print(json.dumps({"event":"development_schema_rejected","transport":transport}), flush=True)
    return error.get("code")


def result(event, limit, model, transport):
    if event["type"] == "response.completed":
        fmt = (event["response"].get("text") or {}).get("format") or {}
        if fmt.get("name") in (PATCH_FORMAT["name"], PATCH_FORMAT_V2["name"]) and fmt.get("type") == "json_schema":
            print(json.dumps({"event":"development_schema","transport":transport,
                              "strict":fmt.get("strict") is True}), flush=True)
        actual = event["response"]["model"]
        if actual != model and not actual.startswith(model + "-"):
            fail(None, 502, model)
        return completion(event["response"], limit, transport)
    if event["type"] in ("response.failed", "response.incomplete", "error"):
        error = event.get("response", event).get("error") or event
        fail(error_code(error, transport), 502, model)


async def consume(response, limit, model=ASTRA):
    if response.status_code != 200:
        raw = await response.aread()
        try:
            code = error_code(json.loads(raw)["error"], "http")
        except (ValueError, KeyError, TypeError):
            code = None
        fail(code, response.status_code, model)
    async for line in response.aiter_lines():
        if not line.startswith("data:"):
            continue
        payload = line[5:].strip()
        if payload == "[DONE]":
            break
        answer = result(json.loads(payload), limit, model, "http")
        if answer is not None:
            return answer
    fail(None, 502, model)


class PlanSockets:
    """One in-flight request per connection. Never hold prompts, answers or response IDs."""
    CAPACITY = 8
    IDLE_SECONDS = 600

    def __init__(self):
        self.idle = {}
        self.busy = set()

    def expire(self, key):
        ws, timer, _ = self.idle.pop(key)
        timer.cancel()
        asyncio.create_task(ws.close())

    async def reusable(self, ws, expires):
        remaining = expires - time.time()
        if ws.state != State.OPEN or remaining <= 0:
            return False
        if remaining > self.IDLE_SECONDS - 30:
            return True
        # A Windows sleep/resume can leave a half-open TCP connection. Ping before submitting.
        try:
            async with asyncio.timeout(3):
                pong = await ws.ping()
                await pong
            return True
        except (OSError, WebSocketException):
            return False

    @asynccontextmanager
    async def acquire(self, model, scope, token):
        # A renewed grant or account change must never inherit an authenticated connection.
        loop = asyncio.get_running_loop()
        key = (loop, model, scope, hashlib.sha256(token.encode()).digest())
        if key in self.busy or len(self.busy) >= self.CAPACITY:
            yield None
            return
        self.busy.add(key)
        ws = None
        try:
            if key in self.idle:
                ws, timer, expires = self.idle.pop(key)
                timer.cancel()
                if not await self.reusable(ws, expires):
                    await ws.close()
                    ws = None
            elif len(self.idle) + len(self.busy) > self.CAPACITY:
                self.expire(next(iter(self.idle)))
            reused = ws is not None
            if ws is None:
                try:
                    ws = await connect(API.replace("https://", "wss://") + "/responses",
                                       additional_headers={"Authorization": "Bearer " + token},
                                       open_timeout=10, close_timeout=2)
                except InvalidStatus as error:
                    if error.response.status_code in (401, 403, 429):
                        fail(None, error.response.status_code, model)
                except (OSError, WebSocketException):
                    pass  # No inference submitted. HTTP is still safe.
            if ws is None:
                yield None
                return
            yield ws, reused
            # Only a successfully completed, fully consumed response reaches this point.
            if ws.state == State.OPEN:
                timer = loop.call_later(self.IDLE_SECONDS, self.expire, key)
                self.idle[key] = (ws, timer, time.time() + self.IDLE_SECONDS)
                ws = None
        finally:
            self.busy.discard(key)
            if ws is not None:
                await ws.close()


async def websocket_completion(connection, body, scope, limit):
    ws, reused = connection
    model = body["model"]
    # Full replay keeps Java's compaction, memory deletions and tool selection authoritative.
    request = dict(body, type="response.create", prompt_cache_key=scope)
    del request["stream"]
    payload = json.dumps(request, ensure_ascii=False, separators=(",", ":"))
    if len(payload.encode("utf-8")) > payload_limit(body):
        fail(None, 413, model)
    await ws.send(payload)
    async for message in ws:
        answer = result(json.loads(message), limit, model, "ws_reused" if reused else "ws_new")
        if answer is not None:
            return answer
    fail(None, 502, model)


def local_option(params, name):
    # Proxy versions can either flatten extra_body or pass it through as a dict.
    extra = params.get("extra_body")
    nested = extra.get(name) if isinstance(extra, dict) else None
    return params.get(name, nested)


def generation_timeout(params):
    seconds = local_option(params, "assistant_development_timeout_s")
    return seconds if type(seconds) is int and 1 <= seconds <= 240 else 120


class PlanProvider(litellm.CustomLLM):
    def __init__(self):
        super().__init__()
        self.sockets = PlanSockets()

    async def acompletion(self, model, messages, optional_params, **kwargs):
        if model not in (ASTRA, SOL) or optional_params.get("stream"):
            fail(None, 400)
        requested = local_option(optional_params, "assistant_patch_format")
        patch = requested if requested in (PATCH_FORMAT["name"], PATCH_FORMAT_V2["name"]) else False
        body = request_body(messages, optional_params.get("tools"), model, patch=patch)
        if patch:
            print('{"event":"development_schema_requested","strict":true}', flush=True)
        limit = optional_params.get("max_completion_tokens", optional_params.get("max_tokens"))
        seconds = generation_timeout(optional_params)
        try:
            # One deadline across auth, transport setup, safe pre-send fallback and streaming.
            async with asyncio.timeout(seconds):
                token = await asyncio.to_thread(access_token)
                scope = optional_params.get("prompt_cache_key")
                if (isinstance(scope, str) and re.fullmatch("[0-9a-f]{64}", scope)
                        and os.getenv("CONTEXT_PROMPT_CACHE", "true").lower() == "true"
                        and os.getenv("CONTEXT_CACHE_WEBSOCKET", "true").lower() == "true"):
                    async with self.sockets.acquire(model, scope, token) as connection:
                        if connection is not None:
                            return await websocket_completion(connection, body, scope, limit)
                async with httpx.AsyncClient(timeout=seconds) as client:
                    async with client.stream("POST", API + "/responses", json=body,
                                             headers={"Authorization": "Bearer " + token}) as response:
                        return await consume(response, limit, model)
        except (TimeoutError, httpx.TimeoutException):
            fail(None, 504, model)
        except SignInRequired:
            fail(None, 401, model)
        except (httpx.HTTPError, WebSocketException, OSError, KeyError, TypeError, ValueError):
            fail(None, 502, model)


provider = PlanProvider()
