"""GET /api/tools/user_context: user_id numerico o nome, 404 se sconosciuto, provenienza della casa.

Caso reale del 14/12/2026 (prova sul campo degli occhiali): Hermes ha chiamato
user_context?user_id=marco, come insegna la skill jarvis-orchestrator. get_user_location()
cercava 'marco' nella colonna INTEGER user_locations.user_id, non trovava niente e la
risposta ripiegava in silenzio su DEFAULT_LOCATION_ID ('wagmi', Castel Volturno) mentre
Marco era ad Albani20. Ora il nome si risolve (senza badare alle maiuscole), un utente
sconosciuto da' 404 e la risposta dice da dove viene la casa (source, updated_at), che e'
l'ultima casa nota e non il GPS.

DB SQLite temporaneo, niente rete. Serve fastapi e httpx (immagine dell'orchestrator o un venv):
  cd jarvis-orchestrator && python3 -m unittest -v tests.test_user_context
"""
import os
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
os.environ.setdefault("REDIS_URL", "redis://127.0.0.1:1/0")
os.environ.setdefault("MEM0_BASE_URL", "http://127.0.0.1:1")
os.environ.setdefault("JARVIS_MEMORY_URL", "http://127.0.0.1:1")
os.environ.setdefault("JARVIS_MEMORY_TOKEN", "test")

try:
    import httpx
    from fastapi import FastAPI
    import config  # noqa: E402
    import database  # noqa: E402
    import tools_api  # noqa: E402
    HAVE_FASTAPI = True
except ImportError:  # pragma: no cover - fuori dall'immagine dell'orchestrator
    HAVE_FASTAPI = False

TOKEN = "agent-token-test"


@unittest.skipUnless(HAVE_FASTAPI, "serve fastapi e httpx (immagine dell'orchestrator)")
class UserContextEndpoint(unittest.IsolatedAsyncioTestCase):

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self._old_db = database.DB_PATH
        database.DB_PATH = Path(self._tmp.name) / "jarvis_state.db"
        database.init_db()
        for loc_id, name in (("wagmi", "WAGMI Villa"), ("albani20", "Albani20")):
            if database.get_location(loc_id) is None:
                database.create_location(loc_id, name, "x", "http://127.0.0.1:1", "t")
        self.marco = database.create_user("Marco", role="admin")
        self.ada = database.create_user("Ada")
        self.giorgio = database.create_user("Giorgio")
        database.set_user_location(self.marco, "albani20", "voice")
        database.set_user_location(self.ada, "albani20", "telegram_sticky")
        self._saved = (config.AI_AGENT_TOKEN, config.DEFAULT_LOCATION_ID)
        config.AI_AGENT_TOKEN, config.DEFAULT_LOCATION_ID = TOKEN, "wagmi"
        app = FastAPI()
        app.include_router(tools_api.router)
        # ASGITransport e non TestClient: funziona con ogni versione di httpx
        self.client = httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                        base_url="http://orchestrator")

    async def asyncTearDown(self):
        await self.client.aclose()

    def tearDown(self):
        config.AI_AGENT_TOKEN, config.DEFAULT_LOCATION_ID = self._saved
        database.DB_PATH = self._old_db
        self._tmp.cleanup()

    async def get(self, user_id, token=TOKEN):
        return await self.client.get("/api/tools/user_context", params={"user_id": user_id},
                                     headers={"Authorization": f"Bearer {token}"})

    async def test_name_lowercase_resolves_to_last_voice_home(self):
        # il caso del 14/12: prima rispondeva wagmi con user_name null
        r = await self.get("marco")
        self.assertEqual(200, r.status_code, r.text)
        d = r.json()
        self.assertEqual(str(self.marco), d["user_id"])
        self.assertEqual("Marco", d["user_name"])
        self.assertEqual("admin", d["role"])
        self.assertEqual("albani20", d["location_id"])
        self.assertEqual("Albani20", d["location_name"])
        self.assertEqual("last_voice_location", d["source"])
        self.assertEqual("voice", d["set_via"])
        self.assertTrue(d["updated_at"])
        self.assertIn("GPS", d["note"])

    async def test_name_any_case_and_spaces(self):
        for ref in ("Marco", "MARCO", "  marco "):
            r = await self.get(ref)
            self.assertEqual(200, r.status_code, ref)
            self.assertEqual("albani20", r.json()["location_id"], ref)

    async def test_numeric_id_backward_compatible(self):
        r = await self.get(str(self.marco))
        self.assertEqual(200, r.status_code, r.text)
        d = r.json()
        self.assertEqual(str(self.marco), d["user_id"])
        self.assertEqual("Marco", d["user_name"])
        self.assertEqual("albani20", d["location_id"])
        self.assertEqual("Albani20", d["location_name"])
        self.assertEqual("admin", d["role"])
        self.assertIsInstance(d["preferences"], dict)

    async def test_telegram_home_is_last_known_not_voice(self):
        d = (await self.get("ada")).json()
        self.assertEqual("albani20", d["location_id"])
        self.assertEqual("last_known_location", d["source"])
        self.assertEqual("telegram_sticky", d["set_via"])

    async def test_no_stored_home_says_default(self):
        d = (await self.get("Giorgio")).json()
        self.assertEqual("wagmi", d["location_id"])
        self.assertEqual("WAGMI Villa", d["location_name"])
        self.assertEqual("default", d["source"])
        self.assertIsNone(d["set_via"])
        self.assertIsNone(d["updated_at"])

    async def test_unknown_name_or_id_is_404_not_default(self):
        for ref in ("mario", "999", ""):
            r = await self.get(ref)
            self.assertEqual(404, r.status_code, ref)
            self.assertIn("Utente sconosciuto", r.json()["detail"], ref)

    async def test_odd_digits_are_404_not_500(self):
        # "²".isdigit() e' vero ma int() solleva: era un 500
        for ref in ("²", "１"):
            r = await self.get(ref)
            self.assertEqual(404, r.status_code, ref)

    async def test_db_error_is_503(self):
        from unittest import mock
        with mock.patch.object(database, "get_user_by_name", side_effect=RuntimeError("db locked")):
            r = await self.get("marco")
        self.assertEqual(503, r.status_code, r.text)

    async def test_token_still_required(self):
        r = await self.client.get("/api/tools/user_context", params={"user_id": "marco"})
        self.assertEqual(401, r.status_code)
        r = await self.get("marco", token="sbagliato")
        self.assertEqual(403, r.status_code)


if __name__ == "__main__":
    unittest.main()
