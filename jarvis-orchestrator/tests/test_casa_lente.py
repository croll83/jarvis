"""Test del menu Casa degli occhiali: casa_lente (logica pura) e /api/casa con una Home
Assistant finta (ai-glasses/DESIGN-casa-occhiali.md, sezioni 5 e 14).

Il più importante è SenzaConferma: per run, por e tutto ciò che è L3, finché Marco non
conferma, a HA non arriva nessun comando.

La parte pura gira con python3 e basta; gli endpoint vogliono fastapi, aiohttp, websockets e
httpx (come nell'immagine dell'orchestrator):
  cd jarvis-orchestrator && python -m unittest -v tests.test_casa_lente

Il repo è pubblico: qui solo entità inventate (esempio_*), e un test lo controlla.
"""
import asyncio
import copy
import json
import os
import re
import sys
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

QUI = Path(__file__).resolve()
sys.path.insert(0, str(QUI.parents[1]))
os.environ.setdefault("REDIS_URL", "redis://127.0.0.1:1/0")
os.environ.setdefault("JARVIS_MEMORY_TOKEN", "test")
import casa_lente as cl  # noqa: E402
import security_levels as sl  # noqa: E402

try:
    import httpx
    from aiohttp import web
    from fastapi import FastAPI
    import config  # noqa: E402
    import casa_api as api  # noqa: E402
    from multi_ha import HomeAssistantClient  # noqa: E402
    HAVE_FASTAPI = True
except ImportError:  # pragma: no cover - fuori dall'immagine dell'orchestrator
    HAVE_FASTAPI = False

L1, L2, L3 = sl.SecurityLevel.L1_SAFE, sl.SecurityLevel.L2_SENSITIVE, sl.SecurityLevel.L3_PROTECTED


def rid(n):
    return f"{n:012x}"


LUCE, GRUPPO, CLIMA, SCENARIO, VARCO, PORTA, TEMP, LITRI, ALLARME, PROTETTA, UMIDITA = map(rid, range(1, 12))

EXPORT = {
    "v": 1, "casa": "casa_a", "nome": "Casa A", "rev": "9f31c2a4b7d0", "dash": "1.30.0",
    "home": ["accese", "preferiti", "stanze", "scenari", "varchi", "letture"],
    "pagine": {
        "preferiti": {"t": "Preferiti", "r": [GRUPPO, SCENARIO]},
        "stanze": {"t": "Stanze", "p": ["z.uno"]},
        "z.uno": {"t": "Zona 1", "su": "stanze", "p": ["s.uno", "s.due"]},
        "s.uno": {"t": "Stanza 1", "su": "z.uno", "testa": [TEMP, UMIDITA], "r": [LUCE, PROTETTA]},
        "s.due": {"t": "Stanza 2", "su": "z.uno", "r": [CLIMA]},
        "scenari": {"t": "Scenari", "r": [SCENARIO]},
        "varchi": {"t": "Varchi", "r": [VARCO, PORTA]},
        "letture": {"t": "Letture", "r": [LITRI, ALLARME]},
    },
    "righe": {
        LUCE: {"t": "Luce 1", "k": "tog", "e": ["light.esempio_luce"], "z": "Stanza 1"},
        GRUPPO: {"t": "Gruppo 1", "k": "tog", "e": ["light.esempio_1", "light.esempio_2"]},
        CLIMA: {"t": "Clima 1", "k": "tog", "e": ["climate.esempio_clima"], "c": "Accendere il Clima 1?"},
        SCENARIO: {"t": "Scenario 1", "k": "run", "e": ["script.esempio_scenario"]},
        VARCO: {"t": "Varco 1", "k": "run", "e": ["button.esempio_varco"], "c": "Aprire il Varco 1?"},
        PORTA: {"t": "Porta 1", "k": "por", "e": ["cover.esempio_porta"], "c": "Aprire la Porta 1?"},
        TEMP: {"t": "Temperatura", "k": "val", "e": ["climate.esempio_zona"], "a": "current_temperature",
               "u": "°", "d": 1},
        UMIDITA: {"t": "Umidità", "k": "val", "e": ["sensor.esempio_umidita"], "u": "%", "d": 0},
        LITRI: {"t": "Litri", "k": "val", "e": ["sensor.esempio_litri"], "u": "L", "d": 0},
        ALLARME: {"t": "Antifurto", "k": "val", "e": ["alarm_control_panel.esempio"]},
        PROTETTA: {"t": "Protetta", "k": "tog", "e": ["light.esempio_protetta"]},
    },
}
STATI = {
    "light.esempio_luce": "on", "light.esempio_1": "on", "light.esempio_2": "off",
    "light.esempio_protetta": "off", "climate.esempio_clima": "off", "script.esempio_scenario": "off",
    "button.esempio_varco": "unknown", "cover.esempio_porta": "closed",
    "climate.esempio_zona": ("heat", {"current_temperature": 21.44}),
    "sensor.esempio_umidita": "45.2", "sensor.esempio_litri": "682.7",
    "alarm_control_panel.esempio": "armed_away", "sensor.esempio_fuori_menu": "1",
}


def stati(**cambi):
    """Stati nel formato di multi_ha; le chiavi di `cambi` sono la parte dopo il dominio."""
    out = {}
    for e, v in STATI.items():
        v = cambi.get(e.split(".", 1)[1], v)
        if v is not None:
            s, a = v if isinstance(v, tuple) else (v, {})
            out[e] = {"state": s, "attributes": a}
    return out


def vista(st=None, export=None, online=True, eta=0):
    return cl.costruisci_vista("casa_a", cl.leggi_export(export or EXPORT), stati() if st is None else st,
                               online, eta, [{"id": "casa_a", "nome": "Casa A"}])


def con_riga(riga, k=rid(99)):
    e = copy.deepcopy(EXPORT)
    e["righe"][k] = riga
    e["pagine"]["preferiti"]["r"].append(k)
    return e


class LeggiExport(unittest.TestCase):
    def rifiuta(self, valore, errore):
        with self.assertRaises(cl.CasaErrore) as e:
            cl.leggi_export(valore)
        self.assertEqual(e.exception.errore, errore)

    def test_buono(self):
        e = cl.leggi_export(EXPORT)
        self.assertEqual((len(e.righe), len(e.pagine), e.scartate), (11, 8, []))

    def test_assente_versione_limiti(self):
        for v in (None, [], "x", {**EXPORT, "righe": []}, {**EXPORT, "pagine": None}):
            self.rifiuta(v, "export_assente")
        for v in ({}, {**EXPORT, "v": 2}, {**EXPORT, "v": True}, {**EXPORT, "v": "1"}):
            self.rifiuta(v, "export_versione")
        riga = EXPORT["righe"][LUCE]
        self.rifiuta({**EXPORT, "righe": {rid(n): riga for n in range(301)}}, "export_assente")
        self.rifiuta({**EXPORT, "pagine": {f"p{n}": {"t": "x", "r": [LUCE]} for n in range(121)}},
                     "export_assente")
        self.rifiuta({**EXPORT, "altro": "x" * 65536}, "export_assente")

    def test_mai_dalla_lente_scartate_in_ogni_tipo(self):
        for prefisso in sl.MAI_DALLA_LENTE:
            for eid in (prefisso, prefisso + "x"):
                for k in cl.DOMINI:
                    with self.subTest(eid=eid, k=k):
                        e = cl.leggi_export(con_riga({"t": "x", "k": k, "e": [eid]}))
                        self.assertNotIn(rid(99), e.righe)
                        self.assertNotIn(rid(99), e.pagine["preferiti"].righe)
                        self.assertEqual(e.scartate, ["mai dalla lente"])

    def test_domini_non_ammessi(self):
        domini = set(sl.DEFAULT_DOMAIN_LEVELS) | {"group", "homeassistant", "scene", "vacuum"}
        for k, ammessi in cl.DOMINI.items():
            for d in domini - set(ammessi):
                with self.subTest(k=k, d=d):
                    e = cl.leggi_export(con_riga({"t": "x", "k": k, "e": [f"{d}.esempio"]}))
                    self.assertNotIn(rid(99), e.righe)

    def test_righe_illeggibili(self):
        buona = {"t": "x", "k": "tog", "e": ["light.esempio"]}
        self.assertIn(rid(99), cl.leggi_export(con_riga(buona)).righe)
        for cambio in ({"k": "cov"}, {"k": ["tog"]}, {"k": None}, {"t": ""}, {"t": 3},
                       {"e": []}, {"e": "light.esempio"},
                       {"e": ["light.esempio, light.esempio_2"]}, {"e": ["light.esempio\n"]}, {"e": ["Light.esempio"]},
                       {"e": ["all"]}, {"e": [["light.esempio"]]}, {"e": ["light.esempio", "climate.esempio"]},
                       {"e": [f"light.esempio_{n}" for n in range(21)]},
                       {"k": "run", "e": ["script.esempio_a", "script.esempio_b"]},
                       {"k": "por", "e": ["cover.esempio_a", "cover.esempio_b"]}):
            with self.subTest(cambio=str(cambio)[:60]):
                self.assertNotIn(rid(99), cl.leggi_export(con_riga({**buona, **cambio})).righe)
        for chiave in ("light.esempio", "ABCDEF012345", "a1", rid(5) + "0"):
            self.assertNotIn(chiave, cl.leggi_export(con_riga(buona, chiave)).righe)

    def test_testi_puliti(self):
        r = cl.leggi_export(con_riga({"t": "Nome\n molto  molto lungo da tagliare", "k": "tog",
                                      "e": ["light.esempio"], "c": "x" * 80})).righe[rid(99)]
        self.assertEqual((r.titolo, len(r.domanda)), ("Nome molto molto lung…", 60))

    def test_pagine_vuote_e_rimandi(self):
        e = copy.deepcopy(EXPORT)
        e["righe"][LUCE]["k"] = e["righe"][PROTETTA]["k"] = e["righe"][CLIMA]["k"] = "futuro"
        e["pagine"]["varchi"]["su"] = "sparita"
        e["pagine"]["varchi"]["r"].append(rid(77))
        x = cl.leggi_export(e)
        self.assertEqual(set(x.pagine), {"preferiti", "scenari", "varchi", "letture"})
        self.assertEqual(x.home, ["accese", "preferiti", "scenari", "varchi", "letture"])
        self.assertEqual((x.pagine["varchi"].su, x.pagine["varchi"].righe), (None, [VARCO, PORTA]))

    def test_pagine_in_cerchio(self):
        e = copy.deepcopy(EXPORT)
        e["pagine"]["s.uno"]["p"] = ["z.uno"]
        self.assertEqual(vista(export=e)["pagine"]["s.uno"]["s"], "1 accesa")


class Vista(unittest.TestCase):
    def test_testi(self):
        v = vista()
        s = {k: r["s"] for k, r in v["righe"].items()}
        self.assertEqual(s, {LUCE: "accesa", GRUPPO: "1 accesa", CLIMA: "spenta", SCENARIO: "", VARCO: "",
                             PORTA: "chiusa", LITRI: "683 L", ALLARME: "inserito", PROTETTA: "spenta"})
        self.assertTrue(all(r["ok"] for r in v["righe"].values()))
        self.assertEqual({k for k, r in v["righe"].items() if r.get("on")}, {LUCE, GRUPPO})
        self.assertEqual(v["righe"][LUCE], {"t": "Luce 1", "k": "tog", "z": "Stanza 1", "s": "accesa",
                                            "on": True, "ok": True})
        # senza icone nell'export solo la stufa ne ha una: per l'app una riga tog è una luce
        self.assertEqual({k: r["ic"] for k, r in v["righe"].items() if "ic" in r}, {CLIMA: "fire"})
        self.assertFalse(any("ic" in p for p in v["pagine"].values()))
        self.assertEqual(v["pagine"]["s.uno"], {"t": "Stanza 1", "su": "z.uno", "s": "1 accesa",
                                                    "m": "21,4° · 45%", "r": [LUCE, PROTETTA]})
        self.assertEqual(v["pagine"]["z.uno"]["s"], "1 accesa")
        self.assertNotIn("s", v["pagine"]["s.due"])
        self.assertNotIn("s", v["pagine"]["stanze"])

    def test_icone(self):
        e = copy.deepcopy(EXPORT)
        e["righe"][LUCE]["ic"] = e["pagine"]["s.uno"]["ic"] = "led-strip-variant"
        e["righe"][CLIMA]["ic"] = "radiator"
        for st, online in ((None, True), (stati(esempio_luce="off"), True), (stati(esempio_luce=None), True), ({}, False)):
            v = vista(st, e, online)
            self.assertEqual((v["righe"][LUCE]["ic"], v["righe"][CLIMA]["ic"], v["pagine"]["s.uno"]["ic"]),
                             ("led-strip-variant", "radiator", "led-strip-variant"))     # mai dagli stati
        for ic in ("", "mdi:lamp", "Lamp", "lamp_1", "lamp\n", "x" * 41, 3, None, ["lamp"], {"lamp": 1}):
            with self.subTest(ic=ic):
                e["righe"][LUCE]["ic"] = e["pagine"]["s.uno"]["ic"] = ic
                v = vista(export=e)
                self.assertNotIn("ic", v["righe"][LUCE])       # la riga resta, senza icona
                self.assertNotIn("ic", v["pagine"]["s.uno"])

    def test_altri_stati(self):
        for nome, valore, riga, atteso in (
                ("esempio_1", "off", GRUPPO, "spente"), ("esempio_2", "on", GRUPPO, "2 accese"),
                ("esempio_clima", "heat", CLIMA, "accesa"),
                ("esempio_porta", "open", PORTA, "aperta"), ("esempio_porta", "opening", PORTA, "si apre"),
                ("esempio_porta", "closing", PORTA, "si chiude"),
                ("esempio", "disarmed", ALLARME, "disinserito"), ("esempio", "armed_home", ALLARME, "parziale"),
                ("esempio", "triggered", ALLARME, "ALLARME"), ("esempio_litri", "-0.2", LITRI, "0 L")):
            with self.subTest(nome=nome, valore=valore):
                r = vista(stati(**{nome: valore}))["righe"][riga]
                self.assertEqual((r["s"], r["ok"]), (atteso, True))

    def test_non_disponibile(self):
        for valore in ("unavailable", "unknown", None):
            for nome, riga in (("esempio_luce", LUCE), ("esempio_clima", CLIMA), ("esempio_porta", PORTA),
                               ("esempio_litri", LITRI), ("esempio", ALLARME)):
                with self.subTest(nome=nome, valore=valore):
                    r = vista(stati(**{nome: valore}))["righe"][riga]
                    self.assertEqual((r["s"], r["ok"], r.get("on", False)), ("n.d.", False, False))
        # unknown è normale per script e button, le altre due no
        self.assertTrue(vista(stati(esempio_scenario="unknown"))["righe"][SCENARIO]["ok"])
        for valore in ("unavailable", None):
            self.assertEqual(vista(stati(esempio_varco=valore))["righe"][VARCO]["s"], "n.d.")
        # il gruppo resta comandabile finché uno risponde
        self.assertEqual(vista(stati(esempio_2="unavailable"))["righe"][GRUPPO]["s"], "1 accesa")
        self.assertFalse(vista(stati(esempio_1=None, esempio_2="unknown"))["righe"][GRUPPO]["ok"])
        self.assertEqual(vista(stati(esempio_zona="unavailable"))["pagine"]["s.uno"]["m"], "45%")
        self.assertEqual(vista(stati(esempio_litri="nan"))["righe"][LITRI]["s"], "n.d.")
        # un sensore impazzito non deve togliere il menu intero
        self.assertEqual(vista(stati(esempio_zona=("heat", {"current_temperature": 10 ** 400})))
                         ["pagine"]["s.uno"]["m"], "45%")

    def test_offline(self):
        v = vista(online=False, eta=40)
        self.assertEqual((v["online"], v["eta_s"], v["righe"][LUCE]["s"]), (False, 40, "accesa"))
        self.assertFalse(any(r["ok"] for r in v["righe"].values()))
        self.assertEqual({r["s"] for r in vista({}, online=False)["righe"].values()}, {"n.d."})

    def test_rev(self):
        base = vista()["rev"]
        self.assertRegex(base, r"^[0-9a-f]{12}$")
        self.assertEqual(vista(eta=9)["rev"], base)
        self.assertEqual(vista(stati(esempio_fuori_menu="2", esempio_litri="683.1"))["rev"], base)
        self.assertNotEqual(vista(stati(esempio_litri="700"))["rev"], base)
        self.assertNotEqual(vista(online=False)["rev"], base)


class Regole(unittest.TestCase):
    def setUp(self):
        self.righe = cl.leggi_export(EXPORT).righe

    def test_serve_conferma(self):
        for op in cl.OPERAZIONI["run"]:
            self.assertTrue(cl.serve_conferma(self.righe[SCENARIO], op, L1))
        for op in cl.OPERAZIONI["por"]:
            self.assertTrue(cl.serve_conferma(self.righe[PORTA], op, L1))
        for op in cl.OPERAZIONI["tog"]:
            self.assertFalse(cl.serve_conferma(self.righe[LUCE], op, L2))
            self.assertTrue(cl.serve_conferma(self.righe[LUCE], op, L3))
        self.assertTrue(cl.serve_conferma(self.righe[CLIMA], "on", L2))
        self.assertFalse(cl.serve_conferma(self.righe[CLIMA], "off", L2))

    def test_domande(self):
        for riga, op, atteso in ((SCENARIO, "avvia", "Avviare Scenario 1?"), (VARCO, "avvia", "Aprire il Varco 1?"),
                                 (PORTA, "apri", "Aprire Porta 1?"), (PORTA, "chiudi", "Chiudere Porta 1?"),
                                 (CLIMA, "on", "Accendere il Clima 1?"), (CLIMA, "off", "Spegnere Clima 1?")):
            self.assertEqual(cl.testo_conferma(self.righe[riga], op), atteso)

    def test_servizi(self):
        for riga, op, atteso in ((LUCE, "on", ("light", "turn_on")), (CLIMA, "off", ("climate", "turn_off")),
                                 (SCENARIO, "avvia", ("script", "turn_on")), (VARCO, "avvia", ("button", "press")),
                                 (PORTA, "apri", ("cover", "open_cover")), (PORTA, "chiudi", ("cover", "close_cover"))):
            self.assertEqual(cl.servizio(self.righe[riga], op), atteso)

    def test_livello_di_un_accesso(self):
        # un accesso fisico vero, preso dalla tabella: L3 e permesso (la conferma la chiede _azione)
        for p in set(sl.ACCESS_PREFIXES) - set(sl.MAI_DALLA_LENTE):
            d = p.split(".")[0]
            if d in ("button", "cover", "script"):
                r = cl.Riga(rid(1), "x", "por" if d == "cover" else "run", (p + "x",))
                self.assertEqual(cl.livello(r, cl.OPERAZIONI[r.k][0]), L3)

    def test_canale_chiuso_per_gli_altri(self):
        # /api/tools accetta il canale da chi chiama: quello della lente li' non deve valere
        for e in ("light.esempio", "button.esempio", "cover.esempio"):
            self.assertFalse(sl.check_security(e.split(".")[0], "x", cl.CANALE, entity_id=e)[0])

    def test_mai_dalla_lente_resta_accesso_fisico(self):
        for p in sl.MAI_DALLA_LENTE:
            self.assertTrue(sl.is_physical_access(p.split(".")[0], p))
            self.assertEqual(sl.get_entity_level_override(p), L3)

    def test_conferme(self):
        ora = [0.0]
        c = cl.Conferme(clock=lambda: ora[0])
        r = self.righe[SCENARIO]
        prima, seconda = (c.nuova("D1", "casa_a", r, "avvia")["id"] for _ in range(2))
        for dev, cid in (("D1", prima), ("D2", seconda), ("D1", "")):
            with self.assertRaises(cl.CasaErrore):
                c.prendi(dev, cid)
        self.assertEqual(c.prendi("D1", seconda).riga, r)     # i tentativi sbagliati non la consumano
        with self.assertRaises(cl.CasaErrore):
            c.prendi("D1", seconda)
        terza = c.nuova("D1", "casa_a", r, "avvia")["id"]
        ora[0] = 30.0
        with self.assertRaises(cl.CasaErrore) as e:
            c.prendi("D1", terza)
        self.assertEqual((e.exception.status, e.exception.errore), (410, "scaduta"))


class RepoPubblico(unittest.TestCase):
    def test_solo_entita_inventate(self):
        domini = set(sl.DEFAULT_DOMAIN_LEVELS) | {"group", "vacuum", "weather", "person"}
        servizi = {"turn_on", "turn_off", "press", "open_cover", "close_cover"}
        cerca = re.compile(r"\b(" + "|".join(sorted(domini)) + r")\.([a-z0-9_]+)")
        for f in (QUI, QUI.parents[1] / "casa_lente.py", QUI.parents[1] / "casa_api.py"):
            testo = f.read_text()
            vere = [m.group(0) for m in cerca.finditer(testo)
                    if not m.group(2).startswith("esempio") and m.group(2) not in servizi]
            self.assertEqual(vere, [], f.name)
            for p in sl.ENTITY_LEVEL_OVERRIDES:
                self.assertNotIn(p, testo)


# ---- endpoint con una HA finta -------------------------------------------------------------
class FintaHA:
    """HA finta: export via WebSocket, stati e servizi via REST. `comandi` = POST ricevuti."""

    def __init__(self):
        self.export = copy.deepcopy(EXPORT)
        self.stati = dict(STATI)
        self.comandi, self.letture_stati, self.letture_export, self.auth = [], 0, 0, set()
        self.ws_tipi = set()
        self.risposta = 200
        self.ritardo = self.ritardo_stati = self.ritardo_export = 0.0
        self.cade = False

    async def avvia(self):
        app = web.Application()
        app.router.add_get("/api/states", self._stati)
        app.router.add_get("/api/websocket", self._ws)
        app.router.add_post("/api/{resto:.*}", self._post)
        self.runner = web.AppRunner(app, shutdown_timeout=0.1)
        await self.runner.setup()
        sito = web.TCPSite(self.runner, "127.0.0.1", 0)
        await sito.start()
        self.url = f"http://127.0.0.1:{sito._server.sockets[0].getsockname()[1]}"

    async def ferma(self):
        await self.runner.cleanup()

    async def _stati(self, req):
        self.letture_stati += 1
        self.auth.add(req.headers.get("Authorization"))
        valori = [{"entity_id": e, "state": v[0] if isinstance(v, tuple) else v,
                   "attributes": v[1] if isinstance(v, tuple) else {}} for e, v in self.stati.items()]
        if self.ritardo_stati:
            await asyncio.sleep(self.ritardo_stati)
        return web.json_response(valori)

    async def _ws(self, req):
        ws = web.WebSocketResponse()
        await ws.prepare(req)
        await ws.send_json({"type": "auth_required"})
        self.auth.add("Bearer " + (await ws.receive_json())["access_token"])
        await ws.send_json({"type": "auth_ok"})
        async for msg in ws:
            m = json.loads(msg.data)
            self.ws_tipi.add(m["type"])
            self.letture_export += 1
            await asyncio.sleep(self.ritardo_export)
            await ws.send_json({"id": 99, "type": "event"})
            await ws.send_json({"id": m["id"], "type": "result", "success": True,
                                "result": {"value": self.export if m.get("key") == "jarvis_lens" else None}})
        return ws

    async def _post(self, req):
        self.comandi.append((req.path, await req.json()))
        if self.ritardo:
            await asyncio.sleep(self.ritardo)
        if self.cade:
            req.transport.close()
        return web.json_response([], status=self.risposta)


DEV, ALTRO, SENZA_UTENTE, SPENTO = "AABBCCDDEE01", "AABBCCDDEE02", "AABBCCDDEE03", "AABBCCDDEE04"
TOKEN = "token-finto-dei-device"
TOKEN_HA = "token-finto-di-ha"


@unittest.skipUnless(HAVE_FASTAPI, "serve fastapi (immagine dell'orchestrator)")
class ConHA(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.ha = FintaHA()
        await self.ha.avvia()
        self.registro = []
        self.posizione = "casa_a"

        def device(d):
            return SimpleNamespace(device_id=d, location_id="casa_b", enabled=d != SPENTO,
                                   forced_user_id=None if d == SENZA_UTENTE else 1)
        self.ore = {"t": 1000.0}
        orologio = lambda: self.ore["t"]  # noqa: E731
        clienti = {"casa_a": HomeAssistantClient("casa_a", self.ha.url, TOKEN_HA, timeout=10.0),
                   "casa_b": HomeAssistantClient("casa_b", "http://127.0.0.1:1", TOKEN_HA, timeout=10.0)}
        for bersaglio, nome, valore in (
                (config, "DEVICE_API_TOKEN", TOKEN),
                (config, "GLASSES_DEVICE_IDS", ",".join((DEV, ALTRO, SENZA_UTENTE, SPENTO))),
                (api.multi_ha, "clients", clienti), (api.multi_ha, "_loaded", True),
                (api, "get_voice_device", device),
                (api, "get_user_location", lambda uid: SimpleNamespace(location_id=self.posizione)),
                (api, "get_default_location_id", lambda: "casa_a"),
                (api, "get_all_locations", lambda: [SimpleNamespace(id="casa_a", name="Casa A"),
                                                    SimpleNamespace(id="casa_b", name="Casa B"),
                                                    SimpleNamespace(id="casa_c", name="Casa C")]),
                (api, "log_event", lambda cat, msg: self.registro.append((cat, msg))),
                (api, "_export", {}), (api, "_stati", {}), (api, "_gesti", cl.Gesti(orologio)),
                (api, "_conferme", cl.Conferme(orologio)), (api, "_pause", cl.Pause(orologio)),
                (sl, "ENTITY_LEVEL_OVERRIDES", {**sl.ENTITY_LEVEL_OVERRIDES, "light.esempio_protetta": L3})):
            p = mock.patch.object(bersaglio, nome, valore)
            p.start()
            self.addCleanup(p.stop)
        app = FastAPI()
        app.include_router(api.router)
        self.client = httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://orchestrator")
        self.gesti = 0
        self.risposte = []

    async def asyncTearDown(self):
        await self.client.aclose()
        await self.ha.ferma()
        # in nessuna risposta, buona o d'errore, c'è un'entità o un token
        for testo in self.risposte:
            for vietato in [e for e in STATI] + [TOKEN, TOKEN_HA]:
                self.assertNotIn(vietato, testo)

    def intestazioni(self, dev=DEV, token=TOKEN):
        return {"Authorization": f"Bearer {token}", "X-Device-Id": dev}

    async def vista(self, dev=DEV, **q):
        r = await self.client.get("/api/casa/vista", params=q, headers=self.intestazioni(dev))
        self.risposte.append(r.text)
        return r

    async def azione(self, riga, op, dev=DEV, gesto=None, casa="casa_a", **altro):
        self.gesti += 1
        r = await self.client.post("/api/casa/azione", headers=self.intestazioni(dev), json={
            "gesto": gesto or f"g{self.gesti}", "casa": casa, "riga": riga, "op": op, **altro})
        self.risposte.append(r.text)
        return r

    async def conferma(self, cid, risposta="si", dev=DEV):
        r = await self.client.post("/api/casa/conferma", headers=self.intestazioni(dev),
                                   json={"id": cid, "risposta": risposta})
        self.risposte.append(r.text)
        return r

    def errore(self, r, status, errore):
        self.assertEqual((r.status_code, r.json()["errore"]), (status, errore))
        self.assertEqual(r.json()["testo"], cl.ERRORI[errore][1])


PROTETTE = [(SCENARIO, "avvia"), (VARCO, "avvia"), (PORTA, "apri"), (PORTA, "chiudi"),
            (PROTETTA, "on"), (PROTETTA, "off"), (CLIMA, "on")]


class SenzaConferma(ConHA):
    """Il test più importante: senza conferma, zero comandi a HA."""

    async def test_zero_comandi(self):
        for riga, op in PROTETTE:
            with self.subTest(riga=riga, op=op):
                self.ha.stati["cover.esempio_porta"] = "open" if op == "chiudi" else "closed"
                api._dimentica_stati("casa_a")
                # chiesta più volte, con lo stesso gesto, con campi in più, da due device
                r = await self.azione(riga, op, gesto=f"{riga}{op}")
                self.assertEqual((r.status_code, r.json()["esito"], r.json()["ttl_s"]), (200, "conferma", 30))
                primo = r.json()["id"]
                self.assertEqual((await self.azione(riga, op, gesto=f"{riga}{op}")).json()["id"], primo)
                r = await self.azione(riga, op, conferma=True, risposta="si", livello=1, id=primo)
                self.assertEqual(r.json()["esito"], "conferma")
                cid = r.json()["id"]
                self.assertEqual((await self.azione(riga, op, dev=ALTRO)).json()["esito"], "conferma")
                # conferme non valide: annullata dalla nuova, inventata, di un altro device, risposta strana
                self.errore(await self.conferma(primo), 410, "scaduta")
                self.errore(await self.conferma("0" * 16), 410, "scaduta")
                self.errore(await self.conferma(cid, dev=ALTRO), 410, "scaduta")
                self.errore(await self.conferma(cid, "SI"), 400, "richiesta")
                # "no" la consuma
                self.assertEqual((await self.conferma(cid, "no")).json(), {"esito": "annullato"})
                self.errore(await self.conferma(cid), 410, "scaduta")
                # scaduta
                cid = (await self.azione(riga, op)).json()["id"]
                self.ore["t"] += 30
                self.errore(await self.conferma(cid), 410, "scaduta")
        await asyncio.sleep(0.1)
        self.assertEqual(self.ha.comandi, [])
        self.assertEqual(self.ha.ws_tipi, {"frontend/get_system_data"})   # nemmeno dalla WebSocket
        self.assertEqual(self.registro, [])

    async def test_con_la_conferma_uno_solo(self):
        attesi = {(SCENARIO, "avvia"): ("script/turn_on", "script.esempio_scenario"),
                  (VARCO, "avvia"): ("button/press", "button.esempio_varco"),
                  (PORTA, "apri"): ("cover/open_cover", "cover.esempio_porta"),
                  (PORTA, "chiudi"): ("cover/close_cover", "cover.esempio_porta"),
                  (PROTETTA, "on"): ("light/turn_on", "light.esempio_protetta"),
                  (PROTETTA, "off"): ("light/turn_off", "light.esempio_protetta"),
                  (CLIMA, "on"): ("climate/turn_on", "climate.esempio_clima")}
        for riga, op in PROTETTE:
            with self.subTest(riga=riga, op=op):
                self.ha.stati["cover.esempio_porta"] = "open" if op == "chiudi" else "closed"
                api._dimentica_stati("casa_a")
                self.ore["t"] += 10
                self.ha.comandi.clear()
                cid = (await self.azione(riga, op)).json()["id"]
                self.assertEqual(self.ha.comandi, [])
                due = await asyncio.gather(self.conferma(cid), self.conferma(cid))
                self.assertEqual(sorted(r.status_code for r in due), [200, 410])
                servizio, entita = attesi[(riga, op)]
                self.assertEqual(self.ha.comandi, [(f"/api/services/{servizio}", {"entity_id": [entita]})])
        self.assertEqual(self.registro[0], ("CASA", "Occhiali [casa_a] Scenario 1: avvia, fatto"))
        self.assertEqual(self.ha.auth, {f"Bearer {TOKEN_HA}"})

    async def test_gruppo_con_una_l3(self):
        self.ha.export["righe"][GRUPPO]["e"] = ["light.esempio_1", "light.esempio_protetta"]
        # anche se la L3 è l'unica che non risponde
        for stato in ("off", "unavailable"):
            self.ha.stati["light.esempio_protetta"] = stato
            api._dimentica_stati("casa_a")
            for op in ("on", "off"):
                self.assertEqual((await self.azione(GRUPPO, op)).json()["esito"], "conferma")
        self.assertEqual(self.ha.comandi, [])

    async def test_livello_salito_o_negato_dopo_la_richiesta(self):
        cid = (await self.azione(SCENARIO, "avvia")).json()["id"]
        with mock.patch.dict(sl.ENTITY_LEVEL_OVERRIDES, {"script.esempio": sl.SecurityLevel.L4_BLOCKED}):
            self.errore(await self.conferma(cid), 403, "non_permesso")
            self.errore(await self.azione(SCENARIO, "avvia"), 403, "non_permesso")
        self.assertEqual(self.ha.comandi, [])

    async def test_porta_cambiata_nel_frattempo(self):
        for durante, status, errore in (("open", 409, "stato_cambiato"), ("opening", 409, "stato_cambiato"),
                                        ("unavailable", 409, "non_disponibile")):
            self.ha.stati["cover.esempio_porta"] = "closed"
            api._dimentica_stati("casa_a")
            cid = (await self.azione(PORTA, "apri")).json()["id"]
            self.ha.stati["cover.esempio_porta"] = durante     # la cache di 1 s non deve nasconderlo
            self.errore(await self.conferma(cid), status, errore)
        self.errore(await self.azione(PORTA, "apri"), 409, "non_disponibile")
        self.ha.stati["cover.esempio_porta"] = "open"
        api._dimentica_stati("casa_a")
        self.errore(await self.azione(PORTA, "apri"), 409, "stato_cambiato")
        self.assertEqual(self.ha.comandi, [])

    async def test_righe_vietate_non_esistono(self):
        vietate = [(k, p + "x") for p in sl.MAI_DALLA_LENTE for k in cl.DOMINI]
        vietate += [("tog", "switch.esempio"), ("run", "automation.esempio"), ("run", "scene.esempio"),
                    ("tog", "lock.esempio"), ("por", "lock.esempio"), ("tog", "alarm_control_panel.esempio"),
                    ("tog", "script.esempio_scenario"), ("run", "cover.esempio_porta"), ("cov", "cover.esempio_porta")]
        for i, (k, e) in enumerate(vietate):
            self.ha.export["righe"][rid(1000 + i)] = {"t": "Vietata", "k": k, "e": [e]}
            self.ha.export["pagine"]["preferiti"]["r"].append(rid(1000 + i))
        self.assertNotIn("Vietata", (await self.vista()).text)
        for i in range(len(vietate)):
            for op in ("on", "avvia", "apri"):
                self.errore(await self.azione(rid(1000 + i), op), 404, "riga")
        self.assertEqual(self.ha.comandi, [])


class Azioni(ConHA):
    async def test_luce_subito(self):
        self.assertEqual((await self.azione(LUCE, "off")).json(), {"esito": "fatto"})
        self.assertEqual((await self.azione(CLIMA, "off")).json(), {"esito": "fatto"})
        self.assertEqual(self.ha.comandi, [
            ("/api/services/light/turn_off", {"entity_id": ["light.esempio_luce"]}),
            ("/api/services/climate/turn_off", {"entity_id": ["climate.esempio_clima"]})])

    async def test_gruppo_solo_a_chi_risponde(self):
        self.ha.stati["light.esempio_2"] = "unavailable"
        await self.azione(GRUPPO, "on")
        self.assertEqual(self.ha.comandi, [("/api/services/light/turn_on", {"entity_id": ["light.esempio_1"]})])

    async def test_stati_riletti_dopo_un_comando(self):
        await self.vista()
        self.ha.stati["light.esempio_luce"] = "off"
        self.assertEqual((await self.vista()).json()["righe"][LUCE]["s"], "accesa")   # cache di 1 s
        await self.azione(LUCE, "off")
        self.assertEqual((await self.vista()).json()["righe"][LUCE]["s"], "spenta")

    async def test_rifiutati(self):
        for riga, op in ((LUCE, "alterna"), (LUCE, "avvia"), (SCENARIO, "on"), (PORTA, "avvia"), (LITRI, "on"),
                         (TEMP, "off"), (rid(500), "on"), ("light.esempio_luce", "on"), ("riga\nfinta", "on")):
            with self.subTest(riga=riga, op=op):
                r = await self.client.post("/api/casa/azione", headers=self.intestazioni(), json={
                    "gesto": f"{riga}{op}", "casa": "casa_a", "riga": riga, "op": op})
                self.errore(r, 404, "riga")
        self.errore(await self.azione(LUCE, "on", casa="casa_z"), 404, "casa")
        for corpo in (b"", b"[]", b"{", b'"x"', b"null", b'{"gesto":"a","casa":"casa_a","riga":"x"}',
                      b'{"gesto":1,"casa":"casa_a","riga":"x","op":"on"}',
                      b'{"gesto":"","casa":"casa_a","riga":"x","op":"on"}',
                      b'{"gesto":"a","casa":"casa_a","riga":["x"],"op":"on"}', b"\xff\xfe"):
            r = await self.client.post("/api/casa/azione", headers=self.intestazioni(), content=corpo)
            self.errore(r, 400, "richiesta")
        self.ha.stati["light.esempio_luce"] = "unavailable"
        api._dimentica_stati("casa_a")
        self.errore(await self.azione(LUCE, "on"), 409, "non_disponibile")
        self.assertEqual(self.ha.comandi, [])

    async def test_stesso_gesto(self):
        self.ha.ritardo = 0.2
        insieme = await asyncio.gather(*(self.azione(LUCE, "off", gesto="uno") for _ in range(4)))
        dopo = await self.azione(LUCE, "off", gesto="uno")
        self.assertEqual({r.text for r in insieme + [dopo]}, {'{"esito":"fatto"}'})
        self.assertEqual(len(self.ha.comandi), 1)
        self.errore(await self.azione(LUCE, "on", gesto="uno"), 400, "richiesta")
        await self.azione(LUCE, "off", gesto="uno", dev=ALTRO)     # il gesto è del device
        self.assertEqual(len(self.ha.comandi), 2)
        self.ore["t"] += 120
        await self.azione(LUCE, "off", gesto="uno")
        self.assertEqual(len(self.ha.comandi), 3)

    async def test_telefono_che_se_ne_va(self):
        self.ha.ritardo = 0.3
        primo = asyncio.create_task(self.azione(LUCE, "off", gesto="uno"))
        while not self.ha.comandi:
            await asyncio.sleep(0.01)
        primo.cancel()
        self.assertEqual((await self.azione(LUCE, "off", gesto="uno")).json(), {"esito": "fatto"})
        self.assertEqual(len(self.ha.comandi), 1)

    async def test_pausa(self):
        cid = (await self.azione(VARCO, "avvia")).json()["id"]
        altro = (await self.azione(VARCO, "avvia", dev=ALTRO)).json()["id"]
        self.assertEqual((await self.conferma(cid)).json(), {"esito": "fatto"})
        self.errore(await self.conferma(altro, dev=ALTRO), 409, "pausa")
        self.errore(await self.azione(VARCO, "avvia"), 409, "pausa")
        self.assertEqual((await self.azione(SCENARIO, "avvia")).json()["esito"], "conferma")   # altra riga
        self.assertEqual(len(self.ha.comandi), 1)
        self.ore["t"] += 5
        self.assertEqual((await self.azione(VARCO, "avvia")).json()["esito"], "conferma")

    async def test_due_device_insieme_un_solo_comando(self):
        self.ha.ritardo = 0.2
        a = (await self.azione(VARCO, "avvia")).json()["id"]
        b = (await self.azione(VARCO, "avvia", dev=ALTRO)).json()["id"]
        r = await asyncio.gather(self.conferma(a), self.conferma(b, dev=ALTRO))
        self.assertEqual(sorted(x.status_code for x in r), [200, 409])
        self.assertEqual(len(self.ha.comandi), 1)

    async def avvia_confermato(self, riga=VARCO, op="avvia"):
        return await self.conferma((await self.azione(riga, op)).json()["id"])

    async def test_incerto(self):
        with mock.patch.object(api, "COMANDO_S", 0.3):
            self.ha.ritardo = 1.0
            self.assertEqual((await self.avvia_confermato()).json(), {"esito": "incerto"})
            self.assertEqual((await self.azione(LUCE, "off")).json(), {"esito": "incerto"})
        self.ha.ritardo = 0
        self.errore(await self.azione(VARCO, "avvia"), 409, "pausa")    # può essere partito
        self.ore["t"] += 5
        for stato in (500, 502, 504):
            self.ha.risposta = stato
            for riga, op in ((VARCO, "avvia"), (SCENARIO, "avvia"), (PORTA, "apri")):
                self.assertEqual((await self.avvia_confermato(riga, op)).json(), {"esito": "incerto"})
            self.ore["t"] += 5
        self.ha.cade = True
        self.assertEqual((await self.avvia_confermato()).json(), {"esito": "incerto"})
        self.assertEqual(len(self.ha.comandi), 2 + 9 + 1)      # ognuno una volta sola

    async def test_tempi_dentro_l_attesa_dell_app(self):
        # l'app aspetta 10 s: oltre, direbbe "incerto" di un comando che il server deve ancora mandare
        self.assertLess(api.TETTO_LETTURA_S + api.COMANDO_S, 10.0)
        await self.vista()
        api._export["casa_a"].letto -= 61
        api._dimentica_stati("casa_a")
        self.ha.ritardo_stati = self.ha.ritardo_export = 0.6      # insieme, non una dopo l'altra
        inizio = time.monotonic()
        self.assertEqual((await self.azione(LUCE, "off")).json(), {"esito": "fatto"})
        self.assertLess(time.monotonic() - inizio, 1.1)
        self.assertEqual(self.ha.letture_export, 2)

    async def test_rifiutato_da_ha(self):
        self.ha.risposta = 400
        self.errore(await self.avvia_confermato(), 502, "ha_errore")
        self.assertEqual((await self.azione(VARCO, "avvia")).json()["esito"], "conferma")   # nessuna pausa
        self.ha.risposta = 500
        self.errore(await self.azione(LUCE, "off"), 502, "ha_errore")
        self.assertEqual([m for _, m in self.registro],
                         ["Occhiali [casa_a] Varco 1: avvia, ha_errore", "Occhiali [casa_a] Luce 1: off, ha_errore"])

    async def test_ha_spenta_fra_domanda_e_conferma(self):
        cid = (await self.azione(VARCO, "avvia")).json()["id"]
        await self.ha.ferma()
        self.errore(await self.conferma(cid), 503, "ha_offline")
        self.errore(await self.azione(LUCE, "off"), 503, "ha_offline")
        # connessione rifiutata proprio al comando: di sicuro non è partito
        api._stati["casa_a"].freschi, api._stati["casa_a"].letti = True, time.monotonic()
        self.errore(await self.azione(LUCE, "off"), 503, "ha_offline")
        self.assertEqual(self.ha.comandi, [])

    async def test_varco_tolto_dall_export_non_si_comanda_piu(self):
        await self.vista()
        del self.ha.export["righe"][VARCO]
        api._export["casa_a"].letto -= 61
        self.errore(await self.azione(VARCO, "avvia"), 404, "riga")


class VistaHttp(ConHA):
    async def test_vista_e_204(self):
        r = await self.vista()
        v = r.json()
        self.assertEqual((r.status_code, v["casa"], v["nome"], v["online"], v["eta_s"]),
                         (200, "casa_a", "Casa A", True, 0))
        self.assertEqual(v["case"], [{"id": "casa_a", "nome": "Casa A"}, {"id": "casa_b", "nome": "Casa B"}])
        r = await self.vista(casa="casa_a", rev=v["rev"])
        self.assertEqual((r.status_code, r.content), (204, b""))
        self.assertEqual((await self.vista(rev="altro")).status_code, 200)
        self.errore(await self.vista(casa="casa_c"), 404, "casa")

    async def test_casa_predefinita(self):
        self.posizione = "casa_c"               # non collegata: vale la casa del device
        r = await self.vista()
        self.errore(r, 503, "ha_offline")       # casa_b, spenta
        self.assertEqual((r.json()["casa"], r.json()["qui"]), ("casa_b", "casa_b"))
        with mock.patch.object(api, "get_user_location", lambda uid: None), \
                mock.patch.dict(api.multi_ha.clients):
            del api.multi_ha.clients["casa_b"]
            v = (await self.vista()).json()
            self.assertEqual((v["casa"], v["qui"]), ("casa_a", "casa_a"))

    async def test_posizione_cambiata(self):
        v = (await self.vista()).json()
        self.assertEqual((v["qui"], [c["id"] for c in v["case"]]), ("casa_a", ["casa_a", "casa_b"]))
        self.posizione = "casa_b"
        r = await self.vista(casa="casa_a", rev=v["rev"])       # non 204: l'app deve accorgersene
        v = r.json()
        self.assertEqual((r.status_code, v["casa"], v["qui"]), (200, "casa_a", "casa_b"))
        self.assertEqual([c["id"] for c in v["case"]], ["casa_b", "casa_a"])     # prima la predefinita

    async def test_errore_con_l_elenco_delle_case(self):
        # server appena riavviato e casa predefinita spenta: l'altra si deve poter scegliere
        self.posizione = "casa_b"
        case = [{"id": "casa_b", "nome": "Casa B"}, {"id": "casa_a", "nome": "Casa A"}]
        r = await self.vista()
        self.assertEqual((r.status_code, r.json()), (503, {
            "errore": "ha_offline", "testo": "Casa non raggiungibile", "casa": "casa_b", "case": case, "qui": "casa_b"}))
        self.assertEqual((await self.vista(casa=r.json()["case"][1]["id"])).json()["casa"], "casa_a")
        r = await self.vista(casa="casa_z")
        self.errore(r, 404, "casa")
        self.assertEqual((r.json()["case"], r.json()["qui"]), (case, "casa_b"))
        self.ha.export = None
        api._export.clear()
        r = await self.vista(casa="casa_a")
        self.errore(r, 503, "export_assente")
        self.assertEqual(r.json()["case"], case)
        with mock.patch.dict(api.multi_ha.clients, clear=True):      # nessuna casa collegata
            r = await self.vista()
            self.errore(r, 404, "casa")
            self.assertEqual((r.json()["case"], r.json()["casa"], r.json()["qui"]), ([], "", ""))

    async def test_cache(self):
        await asyncio.gather(*(self.vista() for _ in range(5)))
        self.assertEqual((self.ha.letture_stati, self.ha.letture_export), (1, 1))
        # scaduta: risponde la copia e la rilettura va dietro
        self.ha.export["nome"] = "Casa Nuova"
        api._export["casa_a"].letto -= 61
        self.assertEqual((await self.vista()).json()["nome"], "Casa A")
        await api._export["casa_a"].task
        v = (await self.vista()).json()
        self.assertEqual(v["nome"], "Casa Nuova")
        # l'elenco delle case usa lo stesso nome; quella mai letta ha il nome della location
        self.assertEqual([c["nome"] for c in v["case"]], ["Casa Nuova", "Casa B"])

    async def test_ha_che_non_risponde(self):
        await self.vista()
        self.ha.stati.clear()                   # [] da HA = {} da get_states_bulk, come un errore
        api._stati["casa_a"].freschi = False
        api._stati["casa_a"].letti -= 40
        v = (await self.vista()).json()
        self.assertEqual((v["online"], v["eta_s"], v["righe"][LUCE]["s"], v["righe"][LUCE]["ok"]),
                         (False, 40, "accesa", False))
        self.ha.stati.update(STATI)
        self.assertTrue((await self.vista()).json()["online"])

    async def test_tetto_di_tempo(self):
        self.ha.ritardo_stati = 5.0
        inizio = time.monotonic()
        v = (await self.vista()).json()
        self.assertLess(time.monotonic() - inizio, 3.0)
        self.assertEqual((v["online"], {r["s"] for r in v["righe"].values()}), (False, {"n.d."}))
        self.assertEqual(self.ha.letture_stati, 1)

    async def test_lettura_partita_prima_del_comando(self):
        self.ha.ritardo_stati = 0.4
        vecchia = asyncio.create_task(self.vista())
        await asyncio.sleep(0.2)                # HA ha già fotografato gli stati
        self.ha.stati["light.esempio_luce"] = "off"
        api._dimentica_stati("casa_a")
        await vecchia
        self.assertEqual((await self.vista()).json()["righe"][LUCE]["s"], "spenta")

    async def test_export_assente_o_di_un_altra_versione(self):
        self.ha.export = None
        self.errore(await self.vista(), 503, "export_assente")
        self.ha.export = {**EXPORT, "v": 2}
        self.errore(await self.vista(), 503, "export_versione")
        self.ha.export = EXPORT                 # appena c'è, si vede: l'errore non resta in cache
        self.assertEqual((await self.vista()).status_code, 200)
        self.ha.export = None                   # tolto da HA: dopo la rilettura non vale più la copia
        api._export["casa_a"].letto -= 61
        self.errore(await self.azione(LUCE, "off"), 503, "export_assente")

    async def test_export_non_riletto_tiene_la_copia(self):
        await self.vista()
        api._export["casa_a"].letto -= 61
        await self.ha.ferma()
        api._dimentica_stati("casa_a")
        for _ in range(2):
            v = (await self.vista()).json()
            self.assertEqual((v["nome"], v["online"]), ("Casa A", False))

    async def test_log_senza_nomi(self):
        self.ha.export["righe"][rid(99)] = {"t": "Titolo Segreto", "k": "tog", "e": ["switch.esempio_segreto"]}
        with self.assertLogs("JARVIS_CASA", "DEBUG") as log:
            await self.vista()
            await self.conferma((await self.azione(VARCO, "avvia")).json()["id"])
            await self.azione(LUCE, "off")
        testo = "\n".join(log.output)
        self.assertIn(f"riga {VARCO} avvia: fatto", testo)
        for nome in ("Segreto", "esempio", "Varco 1", "Luce 1", "casa_a", TOKEN, TOKEN_HA):
            self.assertNotIn(nome, testo)


class Autenticazione(ConHA):
    async def prova(self, intest, status, errore):
        for metodo, percorso in (("GET", "vista"), ("POST", "azione"), ("POST", "conferma")):
            r = await self.client.request(metodo, f"/api/casa/{percorso}", headers=intest,
                                          params={"token": TOKEN, "device_id": DEV})
            self.errore(r, status, errore)
            self.assertEqual(set(r.json()), {"errore", "testo"})       # a uno sconosciuto niente case
        self.assertEqual((self.ha.comandi, self.ha.letture_stati, self.ha.letture_export), ([], 0, 0))

    async def test_token(self):
        for t in ({}, {"X-Device-Id": DEV}, self.intestazioni(token="sbagliato"), self.intestazioni(token=""),
                  {"Authorization": TOKEN, "X-Device-Id": DEV},
                  {"Authorization": "Bearer tokén".encode(), "X-Device-Id": DEV}):
            await self.prova(t, 401, "auth")

    async def test_device(self):
        for d in ("", "AABBCCDDEEFF", SENZA_UTENTE, SPENTO):
            await self.prova(self.intestazioni(d), 403, "device")
        with mock.patch.object(api, "get_voice_device", lambda d: None):
            await self.prova(self.intestazioni(), 403, "device")
        r = await self.client.get("/api/casa/vista", headers=self.intestazioni("aa:bb:cc:dd:ee:01"))
        self.assertEqual(r.status_code, 200)

    async def test_server_non_configurato(self):
        for nome in ("DEVICE_API_TOKEN", "GLASSES_DEVICE_IDS"):
            with mock.patch.object(config, nome, ""):
                await self.prova(self.intestazioni(), 503, "non_configurato")
                await self.prova(self.intestazioni(token=""), 503, "non_configurato")


del ConHA      # solo una base: senza questo unittest la conterebbe fra le classi di prova


if __name__ == "__main__":
    unittest.main()
