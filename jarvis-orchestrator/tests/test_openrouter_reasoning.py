"""Fallback OpenRouter: ogni chiamata deve spegnere il ragionamento.

Il finto server si comporta come un Qwen 3.5: se il ragionamento non e' spento i
max_tokens finiscono in catena di pensiero e `content` torna vuoto.
"""
import asyncio
import json
import re
import unittest
from pathlib import Path
from unittest import mock

from aiohttp import web

import ai_engines
import config
import internal_tts

PARAMS = {"temperature": 0.1, "max_tokens": 200, "timeout": 5}


class OpenRouterReasoning(unittest.TestCase):
    def _call(self, make_coro, content):
        bodies = []

        async def handler(request):
            body = await request.json()
            bodies.append(body)
            spento = body.get("reasoning") == {"effort": "none"}
            return web.json_response({"choices": [{
                "finish_reason": "stop" if spento else "length",
                "message": {"content": content if spento else ""},
            }]})

        async def run():
            app = web.Application()
            app.router.add_post("/chat/completions", handler)
            runner = web.AppRunner(app)
            await runner.setup()
            site = web.TCPSite(runner, "127.0.0.1", 0)
            await site.start()
            port = runner.addresses[0][1]
            try:
                with mock.patch.object(config, "OPENROUTER_API_URL", f"http://127.0.0.1:{port}"), \
                        mock.patch.object(config, "OPENROUTER_API_KEY", "test"), \
                        mock.patch.object(config, "AI_BACKEND", "api"), \
                        mock.patch.object(config, "TTS_PREPROCESS_LLM", True), \
                        mock.patch.object(ai_engines, "get_llm_params", return_value=PARAMS), \
                        mock.patch.object(ai_engines, "_build_routing_prompt", return_value="prompt"), \
                        mock.patch.object(ai_engines, "_validate_routing", side_effect=lambda r: r):
                    return await make_coro()
            finally:
                await runner.cleanup()

        result = asyncio.run(run())
        self.assertEqual(len(bodies), 1)
        self.assertEqual(bodies[0]["model"], config.OPENROUTER_ROUTER_MODEL)
        return result

    def test_normalize(self):
        self.assertEqual(self._call(
            lambda: ai_engines._normalize_openrouter("spini la luce", PARAMS), "spegni la luce"), "spegni la luce")

    def test_pre_route(self):
        esito = {"classification": "ALTRO"}
        self.assertEqual(self._call(
            lambda: ai_engines._pre_route_openrouter("che ore sono", PARAMS), json.dumps(esito)), esito)

    def test_routing(self):
        esito = {"intent": "HOME_CONTROL"}
        self.assertEqual(self._call(
            lambda: ai_engines._get_routing_openrouter("accendi la luce", {}), json.dumps(esito)), esito)

    def test_quick_response(self):
        self.assertEqual(self._call(
            lambda: ai_engines._quick_response_openrouter("ciao", "sistema", PARAMS), "Ciao!"), "Ciao!")

    def test_summary(self):
        self.assertEqual(self._call(lambda: ai_engines.call_qwen_summary("riassumi"), "riassunto"), "riassunto")

    def test_tts_preprocess(self):
        self.assertEqual(self._call(
            lambda: internal_tts._preprocess_tts_text_llm("il server e' acceso"), "il sèrver è acceso"),
            "il sèrver è acceso")

    def test_no_call_forgets_the_flag(self):
        root = Path(ai_engines.__file__).parent
        for path in root.glob("*.py"):
            src = path.read_text(encoding="utf-8")
            uses = len(re.findall(r'"model": _?c(?:onfi|f)g\.OPENROUTER_ROUTER_MODEL', src))
            flags = len(re.findall(r'"reasoning": _?c(?:onfi|f)g\.OPENROUTER_REASONING', src))
            self.assertEqual(uses, flags, path.name)


if __name__ == "__main__":
    unittest.main()
