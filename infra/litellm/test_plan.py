"""Run with the same LiteLLM image as the gateway. No real account or inference required."""
import json
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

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
    def test_usage_preserves_cached_reads_and_writes(self):
        response = dict(model=auth.ASTRA,
                        output=[dict(type="message", content=[dict(type="output_text", text="ok")])],
                        usage=dict(input_tokens=42, output_tokens=7, total_tokens=49,
                                   input_tokens_details=dict(cached_tokens=20, cache_write_tokens=12)))
        details = bridge.completion(response, 100).model_dump()["usage"]["prompt_tokens_details"]
        self.assertEqual(details["cached_tokens"], 20)
        self.assertEqual(details["cache_write_tokens"], 12)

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
        self.assertEqual(first["tools"][0]["tools"][0]["name"], "lookup_demo")
        messages.extend([result.choices[0].message.model_dump(exclude_none=True),
                         dict(role="tool", tool_call_id="call_7", content="OK-427")])
        client = httpx.AsyncClient(transport=httpx.MockTransport(upstream))
        with patch.object(bridge, "access_token", return_value="fake-test-token"), \
                patch.object(bridge.httpx, "AsyncClient", return_value=client):
            result = await litellm.acompletion(messages=messages, **params)
        self.assertEqual(requests[1]["input"][-2]["call_id"], "call_7")
        self.assertEqual(requests[1]["input"][-1]["type"], "function_call_output")
        self.assertEqual(result.choices[0].message.content, "OK-427")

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
