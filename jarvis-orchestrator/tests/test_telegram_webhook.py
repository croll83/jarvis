"""Webhook Telegram: solo Telegram, con il segreto di setWebhook (attacco del 23/11/2026).

Da un IP esterno sono arrivati finti update al webhook pubblico: messaggi da tg_id
inventati e callback "confirm_' OR 1=1--", "confirm_x`[clicca](https://...)`".
L'orchestrator trattava from.id come autenticato: con l'id di Marco si mandavano
comandi L3 a nome suo e si approvavano azioni in attesa.

  docker run --rm --network none -e REDIS_URL=redis://127.0.0.1:1/0 -e JARVIS_MEMORY_TOKEN=test \
    -e JARVIS_MEMORY_URL=http://127.0.0.1:1 -v $PWD/jarvis-orchestrator/tests:/app/tests:ro \
    jarvis-orchestrator:stt-test python -m unittest -v tests.test_telegram_webhook
"""
import asyncio
import json
import os
import unittest

os.environ.setdefault("REDIS_URL", "redis://127.0.0.1:1/0")
os.environ.setdefault("MEM0_BASE_URL", "http://127.0.0.1:1")

import database  # noqa: E402
database.init_db()
import main  # noqa: E402
from starlette.requests import Request  # noqa: E402

SEGRETO = "segreto-di-prova"


def _richiesta(update: dict, segreto=None):
    corpo = json.dumps(update).encode()
    headers = [(b"content-type", b"application/json"), (b"cf-connecting-ip", b"113.81.4.245")]
    if segreto is not None:
        headers.append((b"x-telegram-bot-api-secret-token", segreto.encode()))

    async def receive():
        return {"type": "http.request", "body": corpo, "more_body": False}
    return Request({"type": "http", "method": "POST", "path": "/telegram_webhook", "headers": headers,
                    "query_string": b"", "client": ("127.0.0.1", 1234)}, receive)


class Webhook(unittest.TestCase):
    def setUp(self):
        self._saved = (main.config.TELEGRAM_WEBHOOK_SECRET, main._handle_approval_update)
        main.config.TELEGRAM_WEBHOOK_SECRET = SEGRETO
        self.gestiti = []

        async def gestisci(update):
            self.gestiti.append(update)
        main._handle_approval_update = gestisci

    def tearDown(self):
        main.config.TELEGRAM_WEBHOOK_SECRET, main._handle_approval_update = self._saved

    def test_without_secret_nothing_is_processed(self):
        for segreto in (None, "", "sbagliato", SEGRETO + "x"):
            r = asyncio.run(main.telegram_webhook(_richiesta({"message": {"text": "apri il cancello"}}, segreto)))
            self.assertEqual(getattr(r, "status_code", None), 403, segreto)
        self.assertEqual(self.gestiti, [])

    def test_legacy_alias_is_protected_too(self):
        r = asyncio.run(main.telegram_callback(_richiesta({"message": {"text": "x"}})))
        self.assertEqual(r.status_code, 403)

    def test_telegram_with_the_secret_goes_through(self):
        r = asyncio.run(main.telegram_webhook(_richiesta({"update_id": 1}, SEGRETO)))
        self.assertEqual(r, {"status": "ok"})
        self.assertEqual(self.gestiti, [{"update_id": 1}])

    def test_no_secret_configured_means_closed(self):
        main.config.TELEGRAM_WEBHOOK_SECRET = ""
        r = asyncio.run(main.telegram_webhook(_richiesta({"update_id": 1}, "")))
        self.assertEqual(r.status_code, 403)

    def test_secret_is_derived_from_the_bot_token(self):
        import importlib
        os.environ["JARVIS_APPROVAL_BOT_TOKEN"] = "123:abc"
        os.environ.pop("TELEGRAM_WEBHOOK_SECRET", None)
        import config
        importlib.reload(config)
        try:
            self.assertRegex(config.TELEGRAM_WEBHOOK_SECRET, r"^[0-9a-f]{64}$")
        finally:
            os.environ.pop("JARVIS_APPROVAL_BOT_TOKEN", None)
            importlib.reload(config)


class Callback(unittest.TestCase):
    def setUp(self):
        self.chiamate, self.inviati = [], []
        self._saved = {n: getattr(main, n) for n in ("_tg_bot_api", "send_telegram", "get_action",
                                                       "call_hass_service")}

        async def tg(*a, **k):
            return {"ok": True}

        async def invia(testo, *a, **k):
            self.inviati.append(testo)

        async def ha(*a, **k):
            self.chiamate.append(a)
            return True, None
        main._tg_bot_api, main.send_telegram, main.call_hass_service = tg, invia, ha
        main.get_action = lambda aid: {"domain": "lock", "action": "unlock",
                                       "data": {"entity_id": "lock.porta"}, "location": "albani20"}

    def tearDown(self):
        for n, v in self._saved.items():
            setattr(main, n, v)

    def test_unlinked_sender_cannot_approve(self):
        upd = {"callback_query": {"id": "1", "data": "confirm_deadbeef", "from": {"id": 999999}}}
        asyncio.run(main._handle_approval_update(upd))
        self.assertEqual(self.chiamate, [])

    def test_injected_id_is_never_echoed(self):
        if not database.get_user_by_name("Marco"):
            database.create_user("Marco")
        marco = database.get_user_by_name("Marco")
        main.get_action = lambda aid: None
        linked = main.get_user_by_telegram_id
        main.get_user_by_telegram_id = lambda tg: marco
        try:
            upd = {"callback_query": {"id": "1", "data": "confirm_x`\n[clicca](https://example.com)`",
                                      "from": {"id": 4242}}}
            asyncio.run(main._handle_approval_update(upd))
        finally:
            main.get_user_by_telegram_id = linked
        self.assertEqual(self.inviati, ["⚠️ Azione scaduta o non trovata."])


if __name__ == "__main__":
    unittest.main()
