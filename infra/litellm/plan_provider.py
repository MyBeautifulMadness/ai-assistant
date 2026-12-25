"""LiteLLM provider for the assistant's non-streaming Chat Completions contract."""
import asyncio
import json
import os

import httpx
import litellm

from plan_auth import API, ASTRA, SOL, SignInRequired, access_token

NAMESPACE = "assistant_tools"


def request_body(messages, tools, model=ASTRA, *, optimize=None):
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
            body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")) > 65536:
        fail(None, 413, model)
    return body


def completion(response, limit):
    text, calls = [], []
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
                    text.append(part["refusal"])
    if not text and not calls:
        raise ValueError("Empty ChatGPT response")
    usage = response["usage"]
    details = usage.get("input_tokens_details") or {}
    prompt_details = {key: details[key] for key in ("cached_tokens", "cache_write_tokens")
                      if details.get(key) is not None}
    reason = "tool_calls" if calls else "stop"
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
    raise litellm.APIError(status_code=status, message="ChatGPT plan request failed.",
                           model=model, llm_provider="chatgpt_plan")


async def consume(response, limit, model=ASTRA):
    if response.status_code != 200:
        raw = await response.aread()
        try:
            code = json.loads(raw)["error"]["code"]
        except (ValueError, KeyError, TypeError):
            code = None
        fail(code, response.status_code, model)
    async for line in response.aiter_lines():
        if not line.startswith("data:"):
            continue
        payload = line[5:].strip()
        if payload == "[DONE]":
            break
        event = json.loads(payload)
        if event["type"] == "response.completed":
            actual = event["response"]["model"]
            if actual != model and not actual.startswith(model + "-"):
                fail(None, 502, model)
            return completion(event["response"], limit)
        if event["type"] in ("response.failed", "response.incomplete", "error"):
            error = event.get("response", event).get("error") or event
            fail(error.get("code"), 502, model)
    fail(None, 502, model)


class PlanProvider(litellm.CustomLLM):
    async def acompletion(self, model, messages, optional_params, **kwargs):
        if model not in (ASTRA, SOL) or optional_params.get("stream"):
            fail(None, 400)
        body = request_body(messages, optional_params.get("tools"), model)
        limit = optional_params.get("max_completion_tokens", optional_params.get("max_tokens"))
        try:
            token = await asyncio.to_thread(access_token)
            async with httpx.AsyncClient(timeout=120) as client:
                async with client.stream("POST", API + "/responses", json=body,
                                         headers={"Authorization": "Bearer " + token}) as response:
                    return await consume(response, limit, model)
        except SignInRequired:
            fail(None, 401, model)
        except (httpx.HTTPError, KeyError, TypeError, ValueError):
            fail(None, 502, model)


provider = PlanProvider()
