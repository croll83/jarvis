"""Test di glasses_show (logica pura) e dell'endpoint POST /api/tools/show_on_device
con un glasses-remote finto (ai-glasses/DESIGN-fase3-4.md, 5 e 7.3-7.4).

La parte pura gira con python3 e basta; l'endpoint vuole fastapi, aiohttp e httpx (come
nell'immagine dell'orchestrator):
  cd jarvis-orchestrator && python -m unittest tests.test_glasses_show -v
"""
import base64
import json
import os
import sys
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
os.environ.setdefault("REDIS_URL", "redis://127.0.0.1:1/0")
os.environ.setdefault("JARVIS_MEMORY_TOKEN", "test")
import glasses_show as gs  # noqa: E402

try:
    import httpx
    from fastapi import FastAPI
    import config  # noqa: E402
    import glasses_show_api as api  # noqa: E402
    HAVE_FASTAPI = True
except ImportError:  # pragma: no cover - fuori dall'immagine dell'orchestrator
    HAVE_FASTAPI = False

def _jpeg(w=32, h=16, pad=0):
    """JPEG minimo: SOI, APP0, SOF0 con le dimensioni, EOI."""
    return (b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00"
            + b"\xff\xc0\x00\x11\x08" + h.to_bytes(2, "big") + w.to_bytes(2, "big") + b"\x03" + b"\x00" * 9
            + b"\x00" * pad + b"\xff\xd9")


def _png(w=32, h=16, pad=0):
    """PNG minimo fino all'IHDR con le dimensioni."""
    return (b"\x89PNG\r\n\x1a\n\x00\x00\x00\x0dIHDR" + w.to_bytes(4, "big") + h.to_bytes(4, "big")
            + b"\x08\x02\x00\x00\x00\x00\x00\x00\x00" + b"\x00" * pad)


JPEG = _jpeg()
PNG = _png()


def b64(raw):
    return base64.b64encode(raw).decode()


def card(**kw):
    c = {"v": 1, "kind": "card", "title": "Lista della spesa", "body": "Latte, pane, uova"}
    c.update(kw)
    return c


class Validate(unittest.TestCase):
    def test_defaults(self):
        self.assertEqual(gs.validate_content(card()),
                         {"v": 1, "kind": "card", "title": "Lista della spesa",
                          "body": "Latte, pane, uova", "icon": "info", "ttl_s": 20})
        self.assertEqual(gs.validate_content({"v": 1, "kind": "text", "body": "x"})["title"], "Jarvis")
        out = gs.validate_content({"v": 1, "kind": "list", "title": "t", "items": ["a", "b"],
                                   "icon": "spesa", "ttl_s": 120})
        self.assertEqual((out["items"], out["icon"], out["ttl_s"]), (["a", "b"], "spesa", 120))
        out = gs.validate_content(card(image={"mime": "image/jpeg", "b64": b64(JPEG)}))
        self.assertEqual(out["image"]["mime"], "image/jpeg")

    def test_limits_ok(self):
        gs.validate_content(card(title="x" * 60, body="y" * 1200, ttl_s=5))
        gs.validate_content({"v": 1, "kind": "list", "title": "t", "items": ["z" * 80] * 10})
        big = _png(pad=256_000 - len(_png()))
        gs.validate_content(card(image={"mime": "image/png", "b64": b64(big)}))

    def test_rejects(self):
        bad = [
            None, "x", [], card(extra=1), card(v=2), card(v=True), card(kind="video"),
            {"v": 1, "kind": "card", "body": "x"}, {"v": 1, "kind": "list", "items": ["a"]},
            {"v": 1, "kind": "card", "title": "t"}, {"v": 1, "kind": "text"},
            card(title=""), card(title=" "), card(title="x" * 61), card(body="x" * 1201),
            card(body="a\tb"), card(body="a\x00b"), card(title="a\x9fb"), card(items=["a"]),
            {"v": 1, "kind": "list", "title": "t", "items": []},
            {"v": 1, "kind": "list", "title": "t", "items": ["a"] * 11},
            {"v": 1, "kind": "list", "title": "t", "items": ["x" * 81]},
            {"v": 1, "kind": "list", "title": "t", "items": [3]},
            {"v": 1, "kind": "list", "title": "t", "items": ["a"], "body": "b"},
            card(icon="razzo"), card(ttl_s=4), card(ttl_s=121), card(ttl_s="20"), card(ttl_s=False),
            card(image={"mime": "image/gif", "b64": b64(b"GIF89a")}),
            card(image={"mime": "image/jpeg", "b64": b64(PNG)}),
            card(image={"mime": "image/png", "b64": b64(JPEG)}),
            card(image={"mime": "image/jpeg", "b64": "%%%"}),
            card(image={"mime": "image/jpeg", "b64": b64(JPEG), "url": "http://x"}),
            card(image={"mime": "image/jpeg", "b64": b64(b"\xff\xd8\xff" + b"\x00" * 256_000)}),
            card(image={"mime": "image/png", "b64": b64(_png(10000, 10000))}),   # bomba di decompressione
            card(image={"mime": "image/jpeg", "b64": b64(_jpeg(4097, 10))}),
            card(image={"mime": "image/jpeg", "b64": b64(b"\xff\xd8\xff\xe0" + b"\x00" * 64)}),  # senza SOF
            {"v": 1, "kind": "text", "body": "x", "image": {"mime": "image/png", "b64": b64(PNG)}},
        ]
        for c in bad:
            with self.subTest(c=str(c)[:80]):
                with self.assertRaises(gs.ShowError) as e:
                    gs.validate_content(c)
                self.assertEqual(e.exception.status, 400)

    def test_describe_hides_body(self):
        d = gs.describe(gs.validate_content(card(title="T" * 40, body="pin 4321")))
        self.assertNotIn("4321", d)
        self.assertIn("T" * 29 + "…", d)


class Devices(unittest.TestCase):
    def test_parse_and_normalize(self):
        self.assertEqual(gs.parse_device_ids(" e2:4d:32:f6:7c:ce, AABBCCDDEEFF,,e24d32f67cce "),
                         ["E24D32F67CCE", "AABBCCDDEEFF"])
        self.assertEqual(gs.parse_device_ids(""), [])
        self.assertEqual(gs.parse_device_ids(None), [])

    def test_resolve(self):
        allowed = ["E24D32F67CCE", "AABBCCDDEEFF"]
        self.assertEqual(gs.resolve_device(None, allowed), "E24D32F67CCE")
        self.assertEqual(gs.resolve_device("", allowed), "E24D32F67CCE")
        self.assertEqual(gs.resolve_device("aa:bb:cc:dd:ee:ff", allowed), "AABBCCDDEEFF")
        with self.assertRaises(gs.ShowError) as e:
            gs.resolve_device("112233445566", allowed)
        self.assertEqual(e.exception.status, 404)
        with self.assertRaises(gs.ShowError) as e:
            gs.resolve_device(None, [])
        self.assertEqual(e.exception.status, 503)

    def test_rate_limit_per_device(self):
        t = [100.0]
        rl = gs.RateLimiter(clock=lambda: t[0])
        for _ in range(6):
            self.assertTrue(rl.hit("A"))
        self.assertFalse(rl.hit("A"))
        self.assertTrue(rl.hit("B"))  # per device
        t[0] += 59.9
        self.assertFalse(rl.hit("A"))
        t[0] += 0.2
        self.assertTrue(rl.hit("A"))


class Translate(unittest.TestCase):
    def test_translate(self):
        d = "E24D32F67CCE"
        self.assertEqual(gs.translate(200, {"delivered": True, "result": "shown", "lat_ms": 1840}, d),
                         {"delivered": True, "result": "shown", "device_id": d, "lat_ms": 1840})
        self.assertEqual(gs.translate(200, {"delivered": False, "reason": "not_worn"}, d),
                         {"delivered": False, "reason": "not_worn", "device_id": d})
        self.assertEqual(gs.translate(200, {"delivered": False, "reason": "boh"}, d)["reason"], "push_failed")
        self.assertEqual(gs.translate(429, {"err": "rate"}, d)["reason"], "rate")
        self.assertEqual(gs.translate(400, {"err": "bad_request"}, d)["reason"], "bad_request")
        for st, body in ((401, {"err": "auth"}), (413, None), (502, None), (200, None), (None, None)):
            self.assertEqual(gs.translate(st, body, d)["reason"], "push_failed")


# ---- navigazione (ai-glasses/DESIGN-nav-voce.md 3.1 e 3.3) -------------------------------
# Esempi copiati identici da DESIGN-nav-voce.md (3.1.2, 3.3.1, 3.3.2): stessi casi di
# glasses-remote (glasses-remote/tests/test_show.py) e dell'app.
NAV_RESULTS = [
    {"n": 1, "name": "Farmacia Centrale", "address": "Via Roma 3, Milano", "distance_m": 350,
     "mode": "walking", "eta_min": 6, "place_id": "ChIJx..."},
    {"n": 2, "name": "Farmacia Garibaldi", "address": "Corso Garibaldi 50, Milano", "distance_m": 820,
     "mode": "driving", "eta_min": 4, "place_id": "ChIJy..."},
]
NAV_CONTENT = {"v": 1, "kind": "nav", "nav": {"op": "search", "query": "farmacia", "nearby": True, "open_now": True}, "ttl_s": 45}
ACK_SHOWN_NAV = {"op": "search", "status": "ok", "stage": "list", "lens": "shown", "worn": True, "pick": "k3f9a2", "mode_why": "near", "results": NAV_RESULTS}
ACK_NOT_WORN_NAV = {"op": "search", "status": "ok", "stage": "none", "lens": "none", "worn": False, "pick": "k3f9a2", "results": NAV_RESULTS}
ACK_NAV_FAILED_NAV = {"op": "search", "status": "no_location", "stage": "none", "lens": "none"}
STATE = {"state": "guiding", "destination": "Duomo di Milano", "mode": "walking",
         "remaining_m": 1120, "remaining_s": 840, "eta": "18:42"}
ACK_DONE_NAV = {"op": "status", "status": "ok", "stage": "none", "lens": "none", "state": STATE}
# gli id d'esempio ("ChIJx...") non passano la regex di place_id: nelle prove del giro si
# usano id veri
PID1, PID2 = "ChIJx1Ab-_9", "ChIJy2Cd-_8"


def results_with_ids():
    return [dict(NAV_RESULTS[0], place_id=PID1), dict(NAV_RESULTS[1], place_id=PID2)]


def nav_content(**nav):
    return {"v": 1, "kind": "nav", "nav": nav}


NAV_VALID = [
    (NAV_CONTENT, {"op": "search", "query": "farmacia", "nearby": True, "open_now": True}),
    (nav_content(op="search", query="Duomo", mode="cycling"), {"op": "search", "query": "Duomo", "mode": "cycling"}),
    (nav_content(op="search", query="x" * 120, nearby=False), {"op": "search", "query": "x" * 120, "nearby": False}),
    (nav_content(op="choose", n=2, mode="cycling", pick="k3f9a2"), {"op": "choose", "n": 2, "mode": "cycling", "pick": "k3f9a2"}),
    (nav_content(op="choose", mode="walking"), {"op": "choose", "mode": "walking"}),
    (nav_content(op="choose", n=4), {"op": "choose", "n": 4}),
    (nav_content(op="start", n=2, mode="walking", pick="k3f9a2"), {"op": "start", "n": 2, "mode": "walking", "pick": "k3f9a2"}),
    (nav_content(op="start"), {"op": "start"}),
    (nav_content(op="stop"), {"op": "stop"}),
    (nav_content(op="status"), {"op": "status"}),
]

NAV_INVALID = [
    {"v": 1, "kind": "nav"},
    {**NAV_CONTENT, "title": "Farmacia"}, {**NAV_CONTENT, "body": "x"},
    {**NAV_CONTENT, "items": ["a"]}, {**NAV_CONTENT, "icon": "posto"},
    {**NAV_CONTENT, "image": {"mime": "image/png", "b64": b64(PNG)}},
    {**NAV_CONTENT, "ttl_s": 4}, {**NAV_CONTENT, "ttl_s": 121},
    card(nav={"op": "stop"}),
    {"v": 1, "kind": "nav", "nav": "search"}, {"v": 1, "kind": "nav", "nav": None},
    nav_content(op="naviga", query="x"), nav_content(query="x"),
    nav_content(op="search"), nav_content(op="search", query=""),
    nav_content(op="search", query="   "), nav_content(op="search", query="x" * 121),
    nav_content(op="search", query="a\nb"), nav_content(op="search", query="a\x85b"),
    nav_content(op="search", query=5),
    nav_content(op="search", query="x", nearby="si"), nav_content(op="search", query="x", open_now=1),
    nav_content(op="search", query="x", mode="bike"), nav_content(op="search", query="x", mode="DRIVING"),
    nav_content(op="search", query="x", n=1), nav_content(op="search", query="x", pick="k3f9a2"),
    nav_content(op="search", query="x", lat=45.46),
    nav_content(op="choose", n=0), nav_content(op="choose", n=5),
    nav_content(op="choose", n="2"), nav_content(op="choose", n=True), nav_content(op="choose", n=2.0),
    nav_content(op="choose"), nav_content(op="choose", pick="k3f9a2"),
    nav_content(op="choose", n=1, pick="K3F9A2"), nav_content(op="choose", n=1, pick="k3f9a"),
    nav_content(op="start", query="x"), nav_content(op="start", nearby=True),
    nav_content(op="stop", n=1), nav_content(op="stop", query="x"),
    nav_content(op="stop", mode="walking"), nav_content(op="status", pick="k3f9a2"),
]


class Nav(unittest.TestCase):
    def test_valid(self):
        for content, expected in NAV_VALID:
            with self.subTest(c=str(content)[:80]):
                out = gs.validate_content(content)
                self.assertEqual(out["nav"], expected)
                self.assertEqual(out.get("ttl_s"), content.get("ttl_s"))  # solo se dato
                self.assertLessEqual(set(out), {"v", "kind", "nav", "ttl_s"})

    def test_invalid(self):
        for content in NAV_INVALID:
            with self.subTest(c=str(content)[:80]):
                with self.assertRaises(gs.ShowError) as e:
                    gs.validate_content(content)
                self.assertEqual(e.exception.status, 400)

    def test_describe_never_has_query(self):
        d = gs.describe(gs.validate_content(nav_content(op="search", query="via Segreta 12")))
        self.assertEqual(d, "nav op=search query=14")

    def test_clean_nav_examples(self):
        for nav in (ACK_NAV_FAILED_NAV, ACK_DONE_NAV):
            self.assertEqual(gs.clean_nav(nav), nav)
        for nav in (ACK_SHOWN_NAV, ACK_NOT_WORN_NAV):
            with_ids = dict(nav, results=results_with_ids())
            self.assertEqual(gs.clean_nav(with_ids), with_ids)
            doc = gs.clean_nav(nav)   # id d'esempio non validi: tolti, voci tenute
            self.assertEqual([r.get("place_id") for r in doc["results"]], [None, None])

    def test_clean_nav_trims_and_drops(self):
        out = gs.clean_nav({
            "op": "search", "status": "ok", "lat": 45.4, "worn": "si", "pick": "XYZ",
            "results": [
                {"n": 1, "name": "N" * 200, "address": "A" * 300, "distance_m": 350,
                 "place_id": "ChIJ x", "lng": 9.1},
                {"n": 2, "name": "a\nb", "distance_m": -3, "eta_min": 10_001},
                {"n": 9, "name": "fuori"}, "voce",
                {"n": 3, "name": "c"}, {"n": 4, "name": "d"}, {"n": 4, "name": "quinta"},
            ]})
        self.assertNotIn("lat", out)
        self.assertNotIn("worn", out)
        self.assertNotIn("pick", out)
        res = out["results"]
        self.assertEqual([r["n"] for r in res], [1, 2, 3, 4])
        self.assertEqual((res[0]["name"], res[0]["address"]), ("N" * 80, "A" * 120))
        self.assertNotIn("place_id", res[0])
        self.assertNotIn("lng", res[0])
        self.assertEqual((res[1]["name"], res[1]["distance_m"], res[1]["eta_min"]), ("a b", None, None))
        for bad in (None, "x", {}, {"op": "search"}, {"op": "search", "status": "boh"}):
            self.assertIsNone(gs.clean_nav(bad))

    def test_translate_with_nav(self):
        d = "E24D32F67CCE"
        shown = dict(ACK_SHOWN_NAV, results=results_with_ids())
        self.assertEqual(gs.translate(200, {"delivered": True, "result": "shown", "lat_ms": 2310, "nav": shown}, d),
                         {"delivered": True, "result": "shown", "device_id": d, "lat_ms": 2310, "nav": shown})
        self.assertEqual(gs.translate(200, {"delivered": True, "result": "deferred", "nav": shown}, d)["result"],
                         "deferred")
        self.assertEqual(gs.translate(200, {"delivered": True, "result": "done", "lat_ms": None, "nav": ACK_DONE_NAV}, d),
                         {"delivered": True, "result": "done", "device_id": d, "nav": ACK_DONE_NAV})
        self.assertEqual(gs.translate(200, {"delivered": True, "result": "boh"}, d)["result"], "shown")
        self.assertEqual(gs.translate(200, {"delivered": False, "reason": "nav_failed", "nav": ACK_NAV_FAILED_NAV}, d),
                         {"delivered": False, "reason": "nav_failed", "device_id": d, "nav": ACK_NAV_FAILED_NAV})
        nw = gs.translate(200, {"delivered": False, "reason": "not_worn", "nav": ACK_NOT_WORN_NAV}, d)
        self.assertEqual((nw["reason"], len(nw["nav"]["results"])), ("not_worn", 2))
        # blocco illeggibile: tolto, l'esito resta
        self.assertEqual(gs.translate(200, {"delivered": True, "result": "shown", "nav": {"op": "x"}}, d),
                         {"delivered": True, "result": "shown", "device_id": d})


# ---- endpoint con glasses-remote finto ----------------------------------------------------
class FakeRemote:
    """glasses-remote finto: registra le richieste e risponde come configurato."""

    def __init__(self):
        self.requests = []
        self.reply = (200, {"delivered": True, "result": "shown", "lat_ms": 1840})
        self.delay = 0.0
        fake = self

        class H(BaseHTTPRequestHandler):
            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(n) or b"null")
                fake.requests.append({"path": self.path, "auth": self.headers.get("Authorization"),
                                      "body": body})
                if fake.delay:
                    time.sleep(fake.delay)
                status, payload = fake.reply
                data = json.dumps(payload).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                try:
                    self.wfile.write(data)
                except (BrokenPipeError, ConnectionResetError):
                    pass  # il client ha già rinunciato (prova del timeout)

            def log_message(self, *a):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.server.daemon_threads = True
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}/svc/show"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


@unittest.skipUnless(HAVE_FASTAPI, "serve fastapi (immagine dell'orchestrator)")
class Endpoint(unittest.IsolatedAsyncioTestCase):
    AGENT = "agent-token-test"
    SHOW = "show-token-test-" + "x" * 32

    def setUp(self):
        self.remote = FakeRemote()
        self.saved = {k: getattr(config, k, None) for k in
                      ("AI_AGENT_TOKEN", "GLASSES_SHOW_URL", "GLASSES_SHOW_TOKEN", "GLASSES_DEVICE_IDS")}
        config.AI_AGENT_TOKEN = self.AGENT
        config.GLASSES_SHOW_URL = self.remote.url
        config.GLASSES_SHOW_TOKEN = self.SHOW
        config.GLASSES_DEVICE_IDS = "E24D32F67CCE,AABBCCDDEEFF"
        self.saved_rate, self.saved_timeout, self.saved_audit = api._rate, api.HTTP_TIMEOUT_S, api._audit
        api._rate = gs.RateLimiter()
        self.audit = []
        api._audit = self.audit.append
        app = FastAPI()
        app.include_router(api.router)
        # ASGITransport e non TestClient: funziona con ogni versione di httpx
        self.client = httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                        base_url="http://orchestrator")

    async def asyncTearDown(self):
        await self.client.aclose()

    def tearDown(self):
        for k, v in self.saved.items():
            setattr(config, k, v)
        api._rate, api.HTTP_TIMEOUT_S, api._audit = self.saved_rate, self.saved_timeout, self.saved_audit
        self.remote.close()

    async def post(self, body, token=None):
        return await self.client.post("/api/tools/show_on_device", json=body,
                                headers={"Authorization": f"Bearer {token or self.AGENT}"})

    async def test_delivered(self):
        r = await self.post({"content": card(icon="spesa"), "source": "hermes-marco:glasses-display"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json(), {"delivered": True, "result": "shown",
                                    "device_id": "E24D32F67CCE", "lat_ms": 1840})
        req = self.remote.requests[0]
        self.assertEqual(req["auth"], f"Bearer {self.SHOW}")
        self.assertEqual(req["body"]["source"], "hermes-marco:glasses-display")
        self.assertEqual(req["body"]["content"]["icon"], "spesa")
        self.assertEqual(req["body"]["content"]["ttl_s"], 20)   # normalizzato
        self.assertEqual(len(self.audit), 1)
        self.assertNotIn("Latte", self.audit[0])

    async def test_nav_roundtrip(self):
        shown = dict(ACK_SHOWN_NAV, results=results_with_ids())
        self.remote.reply = (200, {"delivered": True, "result": "shown", "lat_ms": 2310, "nav": shown})
        content = {"v": 1, "kind": "nav", "nav": {"op": "search", "query": "via Segreta 12", "open_now": True}}
        with self.assertLogs("JARVIS_GLASSES_SHOW", "INFO") as logs:
            r = await self.post({"content": content, "source": "hermes-marco:glasses-display"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json(), {"delivered": True, "result": "shown", "device_id": "E24D32F67CCE",
                                    "lat_ms": 2310, "nav": shown})
        # null tenuti dentro nav (worn, distance_m), tolti solo i campi vuoti della risposta
        self.remote.reply = (200, {"delivered": False, "reason": "not_worn",
                                   "nav": dict(ACK_NOT_WORN_NAV, worn=None)})
        r = await self.post({"content": content})
        self.assertEqual(r.json()["nav"]["worn"], None)
        self.assertEqual(self.remote.requests[0]["body"]["content"], content)
        text = "\n".join(logs.output) + "\n".join(self.audit)
        self.assertIn("nav op=search query=14", text)
        self.assertIn("nav op=search status=ok stage=list lens=shown results=2", text)
        for secret in ("Segreta", "Farmacia", "Via Roma", PID1):
            self.assertNotIn(secret, text)

    async def test_nav_done_deferred_failed(self):
        for reply, expected in (
            ({"delivered": True, "result": "done", "lat_ms": 40, "nav": ACK_DONE_NAV},
             {"delivered": True, "result": "done", "device_id": "E24D32F67CCE", "lat_ms": 40, "nav": ACK_DONE_NAV}),
            ({"delivered": True, "result": "deferred", "lat_ms": 900},
             {"delivered": True, "result": "deferred", "device_id": "E24D32F67CCE", "lat_ms": 900}),
            ({"delivered": False, "reason": "nav_failed", "nav": ACK_NAV_FAILED_NAV},
             {"delivered": False, "reason": "nav_failed", "device_id": "E24D32F67CCE", "nav": ACK_NAV_FAILED_NAV}),
        ):
            with self.subTest(result=reply.get("result") or reply.get("reason")):
                self.remote.reply = (200, reply)
                r = await self.post({"content": nav_content(op="status")})
                self.assertEqual(r.json(), expected)
        self.assertIn("done", self.audit[0])

    async def test_nav_bad_content_400(self):
        for c in (nav_content(op="stop", n=1), nav_content(op="choose", n=5), nav_content(op="search", query=""),
                  {**NAV_CONTENT, "title": "x"}):
            with self.subTest(c=c):
                self.assertEqual((await self.post({"content": c})).status_code, 400)
        self.assertEqual(self.remote.requests, [])

    async def test_not_worn(self):
        self.remote.reply = (200, {"delivered": False, "reason": "not_worn"})
        r = await self.post({"content": card(), "device_id": "aa:bb:cc:dd:ee:ff"})
        self.assertEqual(r.json(), {"delivered": False, "reason": "not_worn",
                                    "device_id": "AABBCCDDEEFF"})

    async def test_phone_timeout_from_remote(self):
        self.remote.reply = (200, {"delivered": False, "reason": "phone_timeout"})
        self.assertEqual((await self.post({"content": card()})).json()["reason"], "phone_timeout")

    async def test_http_timeout(self):
        api.HTTP_TIMEOUT_S = 0.3
        self.remote.delay = 1.0
        r = await self.post({"content": card()})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json(), {"delivered": False, "reason": "phone_timeout",
                                    "device_id": "E24D32F67CCE"})

    async def test_network_error_is_push_failed(self):
        self.remote.close()
        config.GLASSES_SHOW_URL = self.remote.url  # porta chiusa
        r = await self.post({"content": card()})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json(), {"delivered": False, "reason": "push_failed",
                                    "device_id": "E24D32F67CCE"})

    async def test_remote_rejects_token(self):
        self.remote.reply = (401, {"err": "auth"})
        self.assertEqual((await self.post({"content": card()})).json()["reason"], "push_failed")

    async def test_remote_rate(self):
        self.remote.reply = (429, {"err": "rate"})
        self.assertEqual((await self.post({"content": card()})).json()["reason"], "rate")

    async def test_auth(self):
        r = await self.client.post("/api/tools/show_on_device", json={"content": card()})
        self.assertEqual(r.status_code, 401)
        self.assertEqual((await self.post({"content": card()}, token="sbagliato")).status_code, 403)
        self.assertEqual(self.remote.requests, [])

    async def test_bad_content_400(self):
        for c in (card(kind="video"), card(icon="razzo"), card(extra=1), None, "testo"):
            with self.subTest(c=c):
                self.assertEqual((await self.post({"content": c})).status_code, 400)
        self.assertEqual(self.remote.requests, [])

    async def test_other_hermes_profiles_403(self):
        for src in ("hermes-ada:glasses-display", "hermes-shared:glasses-display", "HERMES-DARK"):
            with self.subTest(src=src):
                self.assertEqual((await self.post({"content": card(), "source": src})).status_code, 403)
        self.assertEqual(self.remote.requests, [])
        for src in ("hermes-marco:glasses-display", "hermes:glasses-display", "deploy-test", None):
            with self.subTest(src=src):
                self.assertTrue(gs.source_allowed(gs.clean_source(src)))

    async def test_device_not_allowed_404(self):
        self.assertEqual((await self.post({"content": card(), "device_id": "112233445566"})).status_code, 404)

    async def test_not_configured_503(self):
        config.GLASSES_DEVICE_IDS = ""
        self.assertEqual((await self.post({"content": card()})).status_code, 503)
        config.GLASSES_DEVICE_IDS = "E24D32F67CCE"
        config.GLASSES_SHOW_TOKEN = ""
        self.assertEqual((await self.post({"content": card()})).status_code, 503)
        self.assertEqual(self.remote.requests, [])

    async def test_rate_limit_429(self):
        for _ in range(gs.RATE_PER_MIN):
            self.assertEqual((await self.post({"content": card()})).status_code, 200)
        self.assertEqual((await self.post({"content": card()})).status_code, 429)
        # l'altro device ha il suo limite
        self.assertEqual((await self.post({"content": card(), "device_id": "AABBCCDDEEFF"})).status_code, 200)
        self.assertEqual(len(self.remote.requests), gs.RATE_PER_MIN + 1)


if __name__ == "__main__":
    unittest.main()
