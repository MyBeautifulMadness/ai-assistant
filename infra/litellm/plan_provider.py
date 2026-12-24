"""LiteLLM provider for the assistant's non-streaming Chat Completions contract."""
import asyncio
import json

import httpx
import litellm

from plan_auth import API, ASTRA, SignInRequired, access_token

NAMESPACE = "assistant_tools"


def request_body(messages, tools):
    items = []
    for msg in messages:
        role = msg["role"]
        if role == "tool":
            items.append(dict(type="function_call_output", call_id=msg["tool_call_id"],
                              output=msg["content"]))
            continue
        if msg.get("content") is not None:
            items.append(dict(role="developer" if role == "system" else role, content=msg["content"]))
        for call in msg.get("tool_calls") or []:
            function = call["function"]
            items.append(dict(type="function_call", namespace=NAMESPACE, call_id=call["id"],
                              name=function["name"], arguments=function["arguments"]))
    body = dict(model=ASTRA, store=False, stream=True, input=items)
    if tools:
        functions = [dict(type="function", name=f["name"], description=f.get("description", ""),
                          parameters=f["parameters"], strict=False)
                     for f in (tool["function"] for tool in tools)]
        body["tools"] = [dict(type="namespace", name=NAMESPACE,
                              description="Local AI Assistant tools", tools=functions)]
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


def fail(code, status):
    if code in ("subscription_sharing_usage_limit_exceeded", "subscription_sharing_usage_unavailable"):
        raise litellm.RateLimitError(message="ChatGPT plan allowance unavailable. Check ChatGPT Settings > Usage.",
                                     model=ASTRA, llm_provider="chatgpt_plan")
    if status in (401, 403):
        raise litellm.AuthenticationError(message="Sign in to ChatGPT again.", model=ASTRA, llm_provider="chatgpt_plan")
    if status == 429:
        raise litellm.RateLimitError(message="ChatGPT rate limit.", model=ASTRA, llm_provider="chatgpt_plan")
    raise litellm.APIError(status_code=status, message="ChatGPT plan request failed.",
                           model=ASTRA, llm_provider="chatgpt_plan")


async def consume(response, limit):
    if response.status_code != 200:
        raw = await response.aread()
        try:
            code = json.loads(raw)["error"]["code"]
        except (ValueError, KeyError, TypeError):
            code = None
        fail(code, response.status_code)
    async for line in response.aiter_lines():
        if not line.startswith("data:"):
            continue
        payload = line[5:].strip()
        if payload == "[DONE]":
            break
        event = json.loads(payload)
        if event["type"] == "response.completed":
            return completion(event["response"], limit)
        if event["type"] in ("response.failed", "response.incomplete", "error"):
            error = event.get("response", event).get("error") or event
            fail(error.get("code"), 502)
    fail(None, 502)


class PlanProvider(litellm.CustomLLM):
    async def acompletion(self, model, messages, optional_params, **kwargs):
        if model != ASTRA or optional_params.get("stream"):
            fail(None, 400)
        body = request_body(messages, optional_params.get("tools"))
        limit = optional_params.get("max_completion_tokens", optional_params.get("max_tokens"))
        try:
            token = await asyncio.to_thread(access_token)
            async with httpx.AsyncClient(timeout=120) as client:
                async with client.stream("POST", API + "/responses", json=body,
                                         headers={"Authorization": "Bearer " + token}) as response:
                    return await consume(response, limit)
        except SignInRequired:
            fail(None, 401)
        except (httpx.HTTPError, KeyError, TypeError, ValueError):
            fail(None, 502)


provider = PlanProvider()
