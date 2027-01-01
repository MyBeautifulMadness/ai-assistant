"""Run with the same LiteLLM image as the gateway. No real account or inference required."""
import asyncio
import json
import os
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

import httpx
import litellm

import plan_auth as auth
import plan_provider as bridge


def event(kind, **fields):
    return "data: " + json.dumps(dict(type=kind, **fields)) + "\n\n"


def completed(output, model=auth.ASTRA):
    return event("response.completed", response=dict(model=model, output=output,
                 usage=dict(input_tokens=42, output_tokens=7, total_tokens=49)))


class GatewayTest(unittest.IsolatedAsyncioTestCase):
    def test_refusal_prevents_tool_execution_and_preserves_usage(self):
        response = dict(model=auth.SOL, usage=dict(input_tokens=42,output_tokens=7,total_tokens=49),
                        output=[dict(type="message", content=[dict(type="refusal", refusal="Declined")]),
                                dict(type="function_call",call_id="1",name="demo",arguments="{}")])
        reply = bridge.completion(response, 100)
        self.assertEqual(reply.choices[0].finish_reason, "content_filter")
        self.assertFalse(reply.choices[0].message.tool_calls)
        self.assertEqual(reply.usage.completion_tokens, 7)

    def test_usage_preserves_cached_reads_and_writes(self):
        response = dict(model=auth.ASTRA,
                        output=[dict(type="message", content=[dict(type="output_text", text="ok")])],
                        usage=dict(input_tokens=42, output_tokens=7, total_tokens=49,
                                   input_tokens_details=dict(cached_tokens=20, cache_write_tokens=12)))
        details = bridge.completion(response, 100).model_dump()["usage"]["prompt_tokens_details"]
        self.assertEqual(details["cached_tokens"], 20)
        self.assertEqual(details["cache_write_tokens"], 12)
        response["usage"]["input_tokens_details"] = {"cached_tokens": 0}
        details = bridge.completion(response, 100).model_dump()["usage"]["prompt_tokens_details"]
        self.assertEqual(details["cached_tokens"], 0)
        self.assertIsNone(details.get("cache_write_tokens"))
        response["usage"].pop("input_tokens_details")
        self.assertFalse(bridge.completion(response, 100).model_dump()["usage"].get("prompt_tokens_details"))

    async def test_cache_counts_from_stream_to_chat_completions(self):
        # Match the two distinct wire formats. A missing counter must not turn into zero.
        for read, write in [(0, 0), (0, 1300), (1300, 40), (1234, None), (None, None)]:
            with self.subTest(read=read, write=write):
                details = {k: v for k, v in (("cached_tokens", read), ("cache_write_tokens", write)) if v is not None}
                usage = dict(input_tokens=2100, output_tokens=7, total_tokens=2107, input_tokens_details=details)
                response = dict(model=auth.SOL, usage=usage, id="do-not-log-this-id",
                                output=[dict(type="message", content=[dict(type="output_text", text="private-reply")])])

                def upstream(request):
                    body = json.loads(request.content)
                    self.assertNotIn("prompt_cache_options", body)
                    self.assertNotIn("prompt_cache_breakpoint", json.dumps(body))
                    return httpx.Response(200, text=event("response.completed", response=response))

                client = httpx.AsyncClient(transport=httpx.MockTransport(upstream))
                litellm.custom_provider_map = [{"provider": "chatgpt_plan", "custom_handler": bridge.provider}]
                litellm.utils.custom_llm_setup()
                with patch.object(bridge, "access_token", return_value="fake-test-token"), \
                        patch.object(bridge.httpx, "AsyncClient", return_value=client), \
                        patch.dict(os.environ, CONTEXT_CACHE_DIAGNOSTICS="true"), \
                        patch.object(bridge, "print", create=True) as diagnostic:
                    result = await litellm.acompletion(model="chatgpt_plan/" + auth.SOL, stream=False,
                        messages=[dict(role="user", content="private-question")], num_retries=0)
                diagnostic.assert_called_once()
                self.assertEqual(json.loads(diagnostic.call_args.args[0]), dict(event="plan_cache_usage",
                        transport="http", model=auth.SOL, input_tokens=2100, cached_tokens=read, cache_write_tokens=write))
                forwarded = result.model_dump()["usage"].get("prompt_tokens_details") or {}
                self.assertEqual(forwarded.get("cached_tokens"), read)
                self.assertEqual(forwarded.get("cache_write_tokens"), write)

    async def test_native_tool_loop_through_litellm(self):
        for model in (auth.ASTRA, auth.SOL):
            with self.subTest(model=model):
                await self.tool_loop(model)

    async def tool_loop(self, model):
        requests = []

        def upstream(request):
            self.assertEqual(str(request.url), auth.API + "/responses")
            self.assertEqual(request.headers["authorization"], "Bearer fake-test-token")
            requests.append(json.loads(request.content))
            if len(requests) == 1:
                output = [dict(type="function_call", namespace="assistant_tools",
                               name="lookup_demo", call_id="call_7", arguments='{"id":7}')]
            else:
                output = [dict(type="message", content=[dict(type="output_text", text="OK-427")])]
            self.assertEqual(requests[-1]["model"], model)
            return httpx.Response(200, text=completed(output, model))

        client = httpx.AsyncClient(transport=httpx.MockTransport(upstream))
        litellm.custom_provider_map = [{"provider": "chatgpt_plan", "custom_handler": bridge.provider}]
        litellm.utils.custom_llm_setup()
        messages = [dict(role="system", content="Use lookup."), dict(role="user", content="Test")]
        params = dict(model="chatgpt_plan/" + model, stream=False, n=1, max_completion_tokens=1024,
                      tools=[dict(type="function", function=dict(name="lookup_demo", description="Test",
                                  parameters={"type": "object", "properties": {"id": {"type": "integer"}}}))])
        with patch.object(bridge, "access_token", return_value="fake-test-token"), \
                patch.object(bridge.httpx, "AsyncClient", return_value=client):
            result = await litellm.acompletion(messages=messages, **params)
        self.assertEqual(result.choices[0].finish_reason, "tool_calls")
        self.assertEqual(result.usage.total_tokens, 49)
        first = requests[0]
        self.assertTrue(first["stream"])
        self.assertFalse(first["store"])
        self.assertNotIn("max_output_tokens", first)
        self.assertEqual(first["input"][0]["role"], "developer")
        self.assertNotIn("tools", first)
        addition = first["input"][-1]
        self.assertEqual(addition["type"], "additional_tools")
        self.assertEqual(addition["role"], "developer")
        self.assertEqual(addition["tools"][0]["name"], bridge.NAMESPACE)
        self.assertEqual(addition["tools"][0]["tools"][0]["name"], "lookup_demo")
        messages.extend([result.choices[0].message.model_dump(exclude_none=True),
                         dict(role="tool", tool_call_id="call_7", content="OK-427")])
        client = httpx.AsyncClient(transport=httpx.MockTransport(upstream))
        with patch.object(bridge, "access_token", return_value="fake-test-token"), \
                patch.object(bridge.httpx, "AsyncClient", return_value=client):
            result = await litellm.acompletion(messages=messages, **params)
        self.assertEqual(requests[1]["input"][:-2], first["input"])
        self.assertEqual(requests[1]["input"][-2]["call_id"], "call_7")
        self.assertEqual(requests[1]["input"][-1]["type"], "function_call_output")
        self.assertEqual(result.choices[0].message.content, "OK-427")

    def test_dynamic_tools_leave_the_prior_user_prefix_unchanged(self):
        def schema(name):
            return dict(type="function", function=dict(name=name,
                        parameters=dict(type="object", properties={"z": {"type": "integer"}, "a": {"type": "string"}})))
        past = [dict(role="system", content="Stable"), dict(role="user", content="First question")]
        current = past + [dict(role="assistant", content="First answer"), dict(role="user", content="Next")]
        tools = [schema("read_file"), schema("execute_shell")]
        for model in (auth.ASTRA, auth.SOL):
            first = bridge.request_body(past, tools, model, optimize=True)
            reordered = bridge.request_body(past, list(reversed(tools)), model, optimize=True)
            self.assertEqual(json.dumps(first), json.dumps(reordered))
            second = bridge.request_body(current, [schema("remember")], model, optimize=True)
            self.assertEqual(first["input"][:-1], second["input"][:len(past)])
            self.assertEqual(second["input"][-1]["tools"][0]["tools"][0]["name"], "remember")
            self.assertEqual(second["input"][-2]["content"], "Next")
            self.assertNotIn("prompt_cache_retention", second)
            self.assertNotIn("previous_response_id", second)
            old = bridge.request_body(past, tools, model, optimize=False)
            self.assertIn("tools", old)
            self.assertEqual(first["input"][:-1], old["input"])
            self.assertNotIn("tools", bridge.request_body(past, [], model))

    async def test_bounded_text_route_rejects_bad_inputs_before_login(self):
        with patch.object(bridge, "access_token") as token:
            for model, content in ((auth.SOL, "я" * 32768), (auth.ASTRA, [{"type": "input_image"}]),
                                   ("unlisted", "hi")):
                with self.assertRaises(litellm.APIError):
                    await bridge.provider.acompletion(model, [dict(role="user", content=content)], {})
            token.assert_not_called()
        with self.assertRaises(litellm.APIError):
            await bridge.consume(httpx.Response(200, text=completed([])), 100, auth.SOL)

    async def test_partial_or_failed_stream_never_executes_tools(self):
        partial = event("response.output_text.delta", delta="partial")
        with self.assertRaises(litellm.APIError):
            await bridge.consume(httpx.Response(200, text=partial), 10)
        failure = event("response.failed", response={"error": {"code": "subscription_sharing_usage_limit_exceeded"}})
        with self.assertRaises(litellm.RateLimitError):
            await bridge.consume(httpx.Response(200, text=partial + failure), 10)
        call = dict(type="function_call", name="lookup_demo", call_id="call_7", arguments="{}")
        limited = await bridge.consume(httpx.Response(200, text=completed([call])), 5)
        self.assertEqual(limited.choices[0].finish_reason, "length")
        self.assertFalse(limited.choices[0].message.tool_calls)


class FakeSocket:
    def __init__(self, *events):
        self.state = bridge.State.OPEN
        self.events = list(events)
        self.requests = []

    async def close(self):
        self.state = bridge.State.CLOSED

    async def send(self, payload):
        self.requests.append(json.loads(payload))

    async def __aiter__(self):
        while self.events:
            yield json.dumps(self.events.pop(0))


def ws_answer(read=0, model=auth.SOL):
    return dict(type="response.completed", response=dict(model=model,
                output=[dict(type="message", content=[dict(type="output_text", text="ok")])],
                usage=dict(input_tokens=2100, output_tokens=7, total_tokens=2107,
                           input_tokens_details=dict(cached_tokens=read, cache_write_tokens=0))))


class SocketTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.provider = bridge.PlanProvider()
        self.scope = "a" * 64
        self.messages = [dict(role="user", content="First")]
        self.enterContext(patch.dict(os.environ, CONTEXT_PROMPT_CACHE="true", CONTEXT_CACHE_WEBSOCKET="true"))
        self.enterContext(patch.object(bridge, "access_token", return_value="test"))
        self.connect = self.enterContext(patch.object(bridge, "connect", new_callable=AsyncMock))

    async def call(self):
        return await self.provider.acompletion(auth.SOL, self.messages, dict(prompt_cache_key=self.scope))

    async def test_larger_byte_limit_is_scoped_to_development_on_both_transports(self):
        messages = [dict(role="user", content="я" * 60_000)]
        for model in (auth.SOL, auth.ASTRA):
            with self.assertRaises(litellm.APIError):
                bridge.request_body(messages, [], model)
        patch = "development_patch_v2"
        body = bridge.request_body(messages, [], auth.SOL, patch=patch)
        ws = FakeSocket(ws_answer())
        await bridge.websocket_completion((ws, False), body, self.scope, 50)
        self.assertEqual(len(ws.requests), 1)
        with self.assertRaises(litellm.APIError):
            bridge.request_body([dict(role="user", content="я" * 65_536)], [], auth.SOL, patch=patch)
        # A valid HTTP body can exceed the limit after adding the socket envelope.
        used = len(json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))
        body["input"][0]["content"] += "a" * (131_072 - used)
        with self.assertRaises(litellm.APIError):
            await bridge.websocket_completion((ws, False), body, self.scope, 50)
        self.assertEqual(len(ws.requests), 1)

    async def test_patch_schema_from_litellm_is_fixed_and_scoped_to_one_development_call(self):
        ws = self.connect.return_value = FakeSocket(ws_answer(), ws_answer())
        litellm.custom_provider_map = [{"provider":"chatgpt_plan","custom_handler":self.provider}]
        litellm.utils.custom_llm_setup()
        await litellm.acompletion(model="chatgpt_plan/"+auth.SOL, stream=False, num_retries=0,
                messages=self.messages, prompt_cache_key=self.scope,
                extra_body={"assistant_patch_format":"development_patch_v1","assistant_development_timeout_s":239})
        await self.call()
        patch_request, chat = ws.requests
        fmt = patch_request["text"]["format"]
        self.assertEqual((fmt["type"], fmt["name"], fmt["strict"]), ("json_schema","development_patch_v1",True))
        schema = fmt["schema"]
        for obj, keys in [(schema, ["summary","files","blocked"]),
                          (schema["properties"]["files"]["items"], ["path","content"])]:
            self.assertFalse(obj["additionalProperties"])
            self.assertCountEqual(obj["required"], keys)
            self.assertCountEqual(obj["properties"], keys)
        self.assertCountEqual(schema["properties"]["blocked"]["type"], ["string","null"])
        self.assertNotIn("assistant_patch_format", json.dumps(ws.requests))
        self.assertNotIn("text", chat)
        for model, tools in [(auth.ASTRA, None), (auth.SOL, [{}])]:
            with self.assertRaises(litellm.APIError):
                bridge.request_body(self.messages, tools, model, patch=True)

    async def test_http_development_uses_same_schema_and_does_not_forward_custom_schema(self):
        requests = []
        def respond(req):
            requests.append(json.loads(req.content))
            return httpx.Response(200, text=event("response.completed", response=ws_answer()["response"]))
        client = httpx.AsyncClient(transport=httpx.MockTransport(respond))
        with patch.object(bridge.httpx, "AsyncClient", return_value=client):
            await self.provider.acompletion(auth.SOL, self.messages,
                    {"assistant_patch_format":"development_patch_v1","text":{"format":"untrusted"}})
        self.assertEqual(requests[0]["text"]["format"], bridge.PATCH_FORMAT)
        self.assertNotIn("untrusted", json.dumps(requests))

    async def test_development_v2_supports_context_requests_only_on_marked_calls(self):
        ws = self.connect.return_value = FakeSocket(ws_answer(), ws_answer())
        litellm.custom_provider_map = [{"provider":"chatgpt_plan","custom_handler":self.provider}]
        litellm.utils.custom_llm_setup()
        await litellm.acompletion(model="chatgpt_plan/"+auth.SOL, stream=False, num_retries=0,
                messages=self.messages, prompt_cache_key=self.scope,
                extra_body={"assistant_patch_format":"development_patch_v2"})
        await self.call()
        fmt = ws.requests[0]["text"]["format"]
        self.assertEqual(fmt["name"],"development_patch_v2")
        self.assertTrue(fmt["strict"])
        self.assertFalse(fmt["schema"]["additionalProperties"])
        self.assertIn("requestedFiles",fmt["schema"]["required"])
        self.assertEqual(fmt["schema"]["properties"]["requestedFiles"], {"type":"array","items":{"type":"string"}})
        self.assertNotIn("text",ws.requests[1])
        self.assertNotIn("requestedFiles",bridge.PATCH_FORMAT["schema"]["properties"])

    async def test_development_timeout_passes_litellm_but_is_not_forwarded(self):
        for invalid in [True, 241, -1, "300", None]:
            self.assertEqual(bridge.generation_timeout({"assistant_development_timeout_s":invalid}), 120)
        ws = self.connect.return_value = FakeSocket(ws_answer())
        litellm.custom_provider_map = [{"provider":"chatgpt_plan","custom_handler":self.provider}]
        litellm.utils.custom_llm_setup()
        with patch.object(bridge.asyncio, "timeout", wraps=asyncio.timeout) as timeout:
            await litellm.acompletion(model="chatgpt_plan/" + auth.SOL, stream=False, num_retries=0,
                    messages=self.messages, prompt_cache_key=self.scope,
                    extra_body={"assistant_development_timeout_s":237})
            timeout.assert_any_call(237)
        self.assertNotIn("assistant_development_timeout_s",json.dumps(ws.requests))

    async def test_schema_error_is_redacted_and_does_not_trigger_a_second_request(self):
        error = dict(code="invalid_json_schema", param="text.format.schema", message="PRIVATE_FRAGMENT")
        ws = self.connect.return_value = FakeSocket(dict(type="error",error=error))
        with patch("builtins.print") as log, patch.object(bridge.httpx, "AsyncClient") as http:
            with self.assertRaises(litellm.APIError):
                await self.provider.acompletion(auth.SOL, self.messages, dict(prompt_cache_key=self.scope,
                        assistant_patch_format="development_patch_v1"))
            http.assert_not_called()
        self.assertEqual(len(ws.requests), 1)
        self.assertIn("development_schema_rejected",str(log.call_args_list))
        self.assertNotIn("PRIVATE_FRAGMENT",str(log.call_args_list))

    async def test_timeout_after_send_is_504_without_replay(self):
        class SlowSocket(FakeSocket):
            async def send(self, payload):
                await super().send(payload)
                await asyncio.sleep(10)
        ws = self.connect.return_value = SlowSocket()
        with patch.object(bridge.httpx, "AsyncClient") as http, self.assertRaises(litellm.APIError) as error:
            await self.provider.acompletion(auth.SOL,self.messages,
                    dict(prompt_cache_key=self.scope,assistant_development_timeout_s=1))
        self.assertEqual(error.exception.status_code,504)
        self.assertEqual(len(ws.requests),1)
        self.assertEqual(ws.state,bridge.State.CLOSED)
        http.assert_not_called()

    async def test_http_timeout_uses_the_same_504(self):
        self.connect.side_effect = OSError("no handshake")
        def delayed(request):
            raise httpx.ReadTimeout("upstream timeout")
        client = httpx.AsyncClient(transport=httpx.MockTransport(delayed))
        with patch.object(bridge.httpx,"AsyncClient",return_value=client) as factory, self.assertRaises(litellm.APIError) as error:
            await self.provider.acompletion(auth.SOL,self.messages,
                    dict(prompt_cache_key=self.scope,assistant_development_timeout_s=180))
        self.assertEqual(error.exception.status_code,504)
        factory.assert_called_once_with(timeout=180)

    async def test_real_litellm_dispatch_replays_only_current_java_input(self):
        ws = self.connect.return_value = FakeSocket(ws_answer(), ws_answer(1700))
        litellm.custom_provider_map = [{"provider": "chatgpt_plan", "custom_handler": self.provider}]
        litellm.utils.custom_llm_setup()
        for i in range(2):
            tool = dict(type="function", function=dict(name=["read_file", "remember"][i],
                        parameters=dict(type="object", properties={})))
            response = await litellm.acompletion(model="chatgpt_plan/" + auth.SOL, stream=False,
                        messages=self.messages, tools=[tool], prompt_cache_key=self.scope, num_retries=0)
            self.messages.extend([dict(role="assistant", content="ok"), dict(role="user", content="Next")])
        self.connect.assert_awaited_once()
        self.assertEqual(self.connect.call_args.args[0], "wss://api.openai.com/v1/responses")
        first, second = ws.requests
        self.assertFalse(second["store"])
        self.assertEqual(second["type"], "response.create")
        self.assertEqual(second["prompt_cache_key"], self.scope)
        self.assertNotIn("previous_response_id", second)
        self.assertNotIn("stream", second)
        self.assertEqual(second["input"][:1], first["input"][:1])
        self.assertNotIn("read_file", json.dumps(second))
        self.assertIn("remember", json.dumps(second))
        self.assertEqual(response.usage.prompt_tokens_details.cached_tokens, 1700)

    async def test_isolation_expiry_and_concurrent_request(self):
        pool = self.provider.sockets
        self.connect.side_effect = lambda *a, **k: FakeSocket()
        pool.CAPACITY = 2
        key = (auth.SOL, self.scope, "test")
        async with pool.acquire(*key) as (first, reused):
            self.assertFalse(reused)
            async with pool.acquire(*key) as concurrent:
                self.assertIsNone(concurrent)
        for new_key in [(auth.SOL, "b" * 64, "test"), (auth.ASTRA, self.scope, "test"),
                        (auth.ASTRA, self.scope, "renewed")]:
            async with pool.acquire(*new_key) as (other, reused):
                self.assertFalse(reused)
                self.assertIsNot(first, other)
        await asyncio.sleep(0)
        self.assertEqual(first.state, bridge.State.CLOSED)
        self.assertEqual(len(pool.idle), 2)
        with patch.object(bridge.time, "time", return_value=time.time() + 700):
            async with pool.acquire(*new_key) as (_, reused):
                self.assertFalse(reused)
        self.assertEqual(other.state, bridge.State.CLOSED)

    async def test_stale_socket_after_sleep_is_replaced_before_sending(self):
        stale = FakeSocket(ws_answer())
        stale.ping = AsyncMock(side_effect=TimeoutError())
        fresh = FakeSocket(ws_answer())
        self.connect.side_effect = [stale, fresh]
        await self.call()
        with patch.object(bridge.time, "time", return_value=time.time() + 90):
            await self.call()
        stale.ping.assert_awaited_once()
        self.assertEqual(stale.state, bridge.State.CLOSED)
        self.assertEqual([len(s.requests) for s in (stale, fresh)], [1, 1])

    async def test_astra_tool_call_round_trip_and_output_limit(self):
        output = dict(type="function_call", namespace=bridge.NAMESPACE, name="demo",
                      call_id="abc", arguments='{"id":7}')
        event = ws_answer(model=auth.ASTRA)
        event["response"]["output"] = [output]
        ws = self.connect.return_value = FakeSocket(event, ws_answer(1700, auth.ASTRA), event)
        options = dict(prompt_cache_key=self.scope, tools=[dict(type="function",
                       function=dict(name="demo", parameters={"type": "object"}))])
        first = await self.provider.acompletion(auth.ASTRA, self.messages, options)
        self.assertEqual(first.choices[0].finish_reason, "tool_calls")
        self.messages.extend([first.choices[0].message.model_dump(exclude_none=True),
                              dict(role="tool", tool_call_id="abc", content="result")])
        second = await self.provider.acompletion(auth.ASTRA, self.messages, options)
        self.assertEqual(second.choices[0].message.content, "ok")
        self.assertEqual(ws.requests[1]["input"][:-2], ws.requests[0]["input"])
        self.assertEqual(ws.requests[1]["input"][-1]["call_id"], "abc")
        limited = await self.provider.acompletion(auth.ASTRA, self.messages, dict(options, max_completion_tokens=2))
        self.assertEqual(limited.choices[0].finish_reason, "length")
        self.assertFalse(limited.choices[0].message.tool_calls)

    async def test_http_only_if_no_generation_was_submitted(self):
        self.connect.side_effect = OSError("handshake unavailable")
        for enabled in ("false", "true"):
            client = httpx.AsyncClient(transport=httpx.MockTransport(
                lambda req: httpx.Response(200, text=event("response.completed", response=ws_answer()["response"]))))
            with patch.dict(os.environ, CONTEXT_CACHE_WEBSOCKET=enabled), \
                    patch.object(bridge.httpx, "AsyncClient", return_value=client):
                self.assertEqual((await self.call()).choices[0].message.content, "ok")
        self.connect.assert_awaited_once()

    async def test_incomplete_or_wrong_model_never_replayed(self):
        for events in [[], [dict(type="response.incomplete")], [ws_answer(model=auth.ASTRA)]]:
            ws = self.connect.return_value = FakeSocket(*events)
            with patch.object(bridge.httpx, "AsyncClient") as http, self.assertRaises(litellm.APIError):
                await self.call()
            http.assert_not_called()
            self.assertEqual(len(ws.requests), 1)
            self.assertEqual(ws.state, bridge.State.CLOSED)
            self.assertFalse(self.provider.sockets.idle)
            self.assertFalse(self.provider.sockets.busy)


class SessionTest(unittest.TestCase):
    def test_expired_session_is_refreshed_once_and_rotated(self):
        with tempfile.TemporaryDirectory() as path, patch.object(auth, "DIRECTORY", Path(path)), \
                patch.object(auth, "PROFILE", Path(path) / "test.json"):
            with self.assertRaises(auth.SignInRequired):
                auth.access_token()
            auth.save(dict(subject="test", expires=0, client_id="id", scopes=[auth.PERMISSION],
                           refresh_token="old", access_token="expired"))
            result = httpx.Response(200, request=httpx.Request("POST", "https://example.invalid"),
                                    json=dict(access_token="fresh", refresh_token="new",
                                              token_type="Bearer", expires_in=3600))
            with patch.object(httpx.Client, "post", return_value=result) as post:
                self.assertEqual(auth.access_token(), "fresh")
                self.assertEqual(auth.access_token(), "fresh")
                post.assert_called_once()
            with auth.locked() as profile:
                self.assertGreater(profile["expires"], time.time())
                self.assertEqual(profile["refresh_token"], "new")
                self.assertEqual(auth.PROFILE.stat().st_mode & 0o777, 0o600)

    def test_signin_without_grant_is_rejected(self):
        response = httpx.Response(200, request=httpx.Request("POST", "https://example.invalid"),
                                  json=dict(scope="openid", token_type="Bearer"))
        with httpx.Client(transport=httpx.MockTransport(lambda req: response)) as client:
            with self.assertRaises(auth.SignInRequired):
                auth.exchange(client, {"client_id": "id"}, grant_type="authorization_code")


if __name__ == "__main__":
    unittest.main()
