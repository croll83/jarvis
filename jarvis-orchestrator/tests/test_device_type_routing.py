"""The device type named in a home command ("la TV", "le lampade") drives the target.

Bugs seen on 2026-11-11 (albani20, voice_live), reproduced here with the exact phrases:
  1. "accendi la TV in cameretta" / "... della cameretta" / "spegni la TV in cameretta" came out
     of GLiNER as scope Cameretta + domain light: bulk on the two lights, the TV lost.
  2. "accendi le lampade in cameretta" switched on every light of the room instead of the
     device "Lampade Giorgio".
  3. "accendi la TV Cameretta" with media_player.tv_cameretta unavailable: turn_on not sent, but
     the answer could be read as done and Gemini said "fatto".
Plain room commands ("spegni le luci della cameretta") must keep acting on all the room's lights.

The entity map is the real Cameretta/Camera of albani20 (names, domains, visibility), reduced.
GLiNER's HTTP answer, Home Assistant and the router are fakes. Runs like the other tests:
  docker run --rm --network none -v $PWD/jarvis-orchestrator/tests:/app/tests:ro \
    jarvis-orchestrator python -m unittest -v tests.test_device_type_routing
"""
import asyncio
import os
import unittest

os.environ.update({
    "AI_BACKEND": "local",
    "SKIP_PRE_ROUTE": "true",
    "AI_AGENT_TOKEN": "test-token",
    "JARVIS_MEMORY_URL": "http://127.0.0.1:1",
    "JARVIS_MEMORY_TOKEN": "test",
    "REDIS_URL": os.environ.get("REDIS_URL", "redis://127.0.0.1:1/0"),
    "MEM0_BASE_URL": os.environ.get("MEM0_BASE_URL", "http://127.0.0.1:1"),
})

import config  # noqa: E402
import database  # noqa: E402
import gliner_engine  # noqa: E402
import main  # noqa: E402
import router_model as rm  # noqa: E402
from tests.test_voice_command import Fakes, call  # noqa: E402

database.init_db()
if not database.get_user_by_name("Marco"):
    database.create_user("Marco")

LOC = "albani20"
# (room, domain, name, entity_id, visible) — from the live entity map, 2026-11-11
ROWS = [
    ("Cameretta", "light", "Cameretta", "light.cameretta", 1),
    ("Cameretta", "light", "Lampade Giorgio", "light.lampade_giorgio", 1),
    ("Cameretta", "media_player", "TV Cameretta", "media_player.tv_cameretta", 1),
    ("Cameretta", "media_player", "TV Cameretta DLNA", "media_player.tv_cameretta_dlna", 1),
    ("Cameretta", "media_player", "Echo Giorgio Echo Dot Giorgio", "media_player.echo_dot_giorgio", 1),
    ("Cameretta", "climate", "Rehom Cameretta", "climate.rehom_c_giorgio", 1),
    ("Cameretta", "switch", "Cam Cameretta Riservatezza", "switch.cam_cameretta_riservatezza", 1),
    ("Cameretta", "switch", "Cam Cameretta Luce di stato", "switch.cam_cameretta_luce_di_stato", 0),
    ("Cameretta", "camera", "Cam Cameretta", "camera.cam_cameretta", 1),
    ("Camera", "light", "Camera", "light.camera", 1),
    ("Camera", "light", "Abat Jour Marco", "light.abat_jour_marco", 1),
    ("Camera", "media_player", "TV Camera", "media_player.tv_camera", 1),
    ("Camera", "cover", "Tapparella Camera Sinistra", "cover.tapparella_camera_sx", 1),
    ("Camera", "cover", "Tapparella Camera Destra", "cover.tapparella_camera_dx", 1),
    ("Soggiorno", "light", "Divano", "light.divano", 1),
    ("Soggiorno", "light", "Sala", "light.sala", 1),
    ("Soggiorno", "media_player", "TV Soggiorno", "media_player.tv_soggiorno", 1),
    # added by the adversarial review: a scene whose NAME holds a type word, a climate with no
    # area in HA (Sconosciuto), the garage door
    ("Camera", "scene", "Lampada Allattamento", "scene.camera_da_letto_allattamento", 1),
    ("Sconosciuto", "climate", "Rehom Soggiorno", "climate.rehom_soggiorno", 1),
    ("Box", "cover", "Porta Box Garage", "cover.smart_garage_door_garage", 1),
]


def _load_map():
    conn = database._get_conn()
    c = conn.cursor()
    c.execute("DELETE FROM entity_maps WHERE location_id = ?", (LOC,))
    for room, dom, name, eid, vis in ROWS:
        c.execute("INSERT INTO entity_maps (location_id, zone, area, room, entity_type, entity_name,"
                  " entity_id, visible) VALUES (?, 'Piano 1', ?, ?, ?, ?, ?, ?)",
                  (LOC, "Zona Giorno" if room == "Soggiorno" else "Zona Notte", room, dom, name, eid, vis))
    conn.commit()
    conn.close()


_load_map()
CAMERETTA = [(n, d) for r, d, n, _, v in ROWS if r == "Cameretta" and v]
CAMERA = [(n, d) for r, d, n, _, v in ROWS if r == "Camera" and v]


class TypeRule(unittest.TestCase):
    """router_model.apparecchi_del_tipo: the rule shared by GLiNER and the resolver."""

    def pick(self, text, cands=CAMERETTA, room="Cameretta"):
        out = rm.apparecchi_del_tipo(text, cands, room)
        return None if out is None else [n for n, _ in out]

    def test_tv_in_the_room_is_the_tv_not_the_lights(self):
        for text in ("accendi la TV in cameretta", "accendi la TV della cameretta",
                     "spegni la TV in cameretta", "accendi la tv nella cameretta",
                     "accendi il televisore in cameretta", "accendi la tivù in cameretta"):
            self.assertEqual(self.pick(text), ["TV Cameretta"], text)

    def test_the_dlna_twin_only_when_asked_for(self):
        self.assertEqual(self.pick("accendi la tv dlna in cameretta"), ["TV Cameretta DLNA"])

    def test_plural_lamps_in_the_room_is_the_device_named_lamps(self):
        self.assertEqual(self.pick("accendi le lampade in cameretta"), ["Lampade Giorgio"])
        self.assertEqual(self.pick("accendi le lampade di Giorgio in cameretta"), ["Lampade Giorgio"])

    def test_luce_luci_are_not_a_type(self):
        for text in ("spegni le luci della cameretta", "accendi la luce della cameretta",
                     "spegni le luci in cameretta", "accendi la luce della tv in cameretta",
                     "spegni le luci della cameretta, tenendo accese le lampade di Giorgio"):
            self.assertIsNone(self.pick(text), text)

    def test_a_lamp_word_with_no_lamp_named_changes_nothing(self):
        cands = [("Divano", "light"), ("Sala", "light")]
        self.assertIsNone(self.pick("accendi la lampada in soggiorno", cands, "Soggiorno"))

    def test_a_type_missing_from_the_room_is_none_found(self):
        self.assertEqual(self.pick("accendi la presa in cameretta"), [])
        self.assertEqual(self.pick("accendi il ventilatore in cameretta"), [])

    def test_cover_plural_keeps_all_the_room_covers(self):
        self.assertEqual(sorted(self.pick("chiudi le tapparelle della camera", CAMERA, "Camera")),
                         ["Tapparella Camera Destra", "Tapparella Camera Sinistra"])
        self.assertEqual(self.pick("chiudi la tapparella sinistra della camera", CAMERA, "Camera"),
                         ["Tapparella Camera Sinistra"])

    def test_singular_cover_is_the_rooms_own_plural_is_all(self):
        # wagmi: the area Cameretta holds the room and its bathroom, each with a cover
        cands = [("Tapparella Cameretta", "cover"), ("Tapparella Bagno Cameretta", "cover")]
        self.assertEqual(self.pick("apri tapparella cameretta", cands), ["Tapparella Cameretta"])
        self.assertEqual(sorted(self.pick("apri le tapparelle della cameretta", cands)),
                         ["Tapparella Bagno Cameretta", "Tapparella Cameretta"])
        # two covers equally named: singular still means both, as the scope did
        self.assertEqual(len(self.pick("chiudi la tapparella della camera", CAMERA, "Camera")), 2)

    def test_plural_detection(self):
        for text in ("chiudi le tapparelle della camera", "chiudi tapparelle camera",
                     "chiudi tutte le persiane", "spegni tutte le tv"):
            self.assertTrue(rm.tipo_plurale(text), text)
        for text in ("chiudi la tapparella", "accendi la televisione", "accendi il televisore"):
            self.assertFalse(rm.tipo_plurale(text), text)

    def test_clima_is_the_room_climate(self):
        self.assertEqual(self.pick("imposta il clima a 22 in cameretta"), ["Rehom Cameretta"])

    def test_first_type_word_wins(self):
        self.assertEqual(rm.tipo_nel_testo("spegni la presa della tv").nome, "una presa")
        self.assertIsNone(rm.tipo_nel_testo("accendi la luce della tv"))
        self.assertIsNone(rm.tipo_nel_testo("accendi la telecamera"))


# ── GLiNER: the HTTP answer that produced the bug, through the real post-processing ──
def _gliner_answer(bersaglio, azione="turn_on", conf=0.91):
    return {
        "intent": {"value": gliner_engine._A_ETICHETTA["HOME_CONTROL"], "confidence": conf},
        "bersaglio": {"value": bersaglio, "confidence": 0.6,
                      "probabilities": {bersaglio: 0.6, "TV Cameretta": 0.1, "Lampade Giorgio": 0.1}},
        "azione": {"value": azione, "confidence": 0.95},
        "ms": 30,
    }


class _Resp:
    def __init__(self, data):
        self.status, self._data = 200, data

    async def json(self):
        return self._data

    async def text(self):
        return ""

    async def __aenter__(self):
        return self

    async def __aexit__(self, *a):
        return False


class _Session:
    def __init__(self, data):
        self.data = data

    def post(self, url, json=None):
        return _Resp(self.data)


class GlinerTypeTest(unittest.TestCase):
    def setUp(self):
        self._saved = (config.GLINER_ENABLED, config.GLINER_DEFER_ABSENT_TARGET, gliner_engine._get_session)
        config.GLINER_ENABLED = True
        config.GLINER_DEFER_ABSENT_TARGET = True
        gliner_engine._CACHE_VOCAB.clear()

    def tearDown(self):
        config.GLINER_ENABLED, config.GLINER_DEFER_ABSENT_TARGET, gliner_engine._get_session = self._saved
        gliner_engine._CACHE_VOCAB.clear()

    def route(self, text, bersaglio, azione="turn_on"):
        async def session():
            return _Session(_gliner_answer(bersaglio, azione))
        gliner_engine._get_session = session
        return asyncio.run(gliner_engine.route(text, {"location": LOC, "room": "Soggiorno"}))

    def test_tv_in_cameretta_is_the_tv_device(self):
        for text, az in (("accendi la TV in cameretta", "turn_on"), ("accendi la TV della cameretta", "turn_on"),
                         ("spegni la TV in cameretta", "turn_off")):
            p = self.route(text, "Cameretta", az)["payload"]
            self.assertEqual((p["domain"], p.get("device"), p["action"]),
                             ("media_player", "TV Cameretta", az), (text, p))
            self.assertNotIn("scope", p)

    def test_lamps_in_cameretta_is_lampade_giorgio(self):
        # the model chose either the room or the device; the plural rule used to turn the device
        # back into the room
        for chosen in ("Cameretta", "Lampade Giorgio"):
            out = self.route("accendi le lampade in cameretta", chosen)
            self.assertIsNotNone(out, chosen)
            p = out["payload"]
            self.assertEqual((p["domain"], p.get("device")), ("light", "Lampade Giorgio"), (chosen, p))

    def test_lights_of_the_room_stay_the_room(self):
        p = self.route("spegni le luci della cameretta", "Cameretta", "turn_off")["payload"]
        self.assertEqual((p["domain"], p.get("scope")), ("light", "Cameretta"), p)

    def test_named_tv_unchanged(self):
        p = self.route("accendi la TV Cameretta", "TV Cameretta")["payload"]
        self.assertEqual((p["domain"], p.get("device")), ("media_player", "TV Cameretta"))

    def test_type_absent_from_the_room_defers(self):
        self.assertIsNone(self.route("accendi la presa in cameretta", "Cameretta"))

    def test_cover_plural_stays_scope_on_cover(self):
        p = self.route("chiudi le tapparelle della camera", "Camera", "close_cover")["payload"]
        self.assertEqual((p["domain"], p.get("scope")), ("cover", "Camera"), p)


# ── Resolver: whichever router produced the payload ──
class ResolverTypeTest(unittest.TestCase):
    def resolve(self, text, entity, domain="light", kind="scope"):
        return main._resolve_home_control_target(LOC, domain, entity, "Soggiorno",
                                                 user_text=text, target_kind=kind)

    def test_scope_plus_tv_word_is_the_tv(self):
        for text in ("accendi la TV in cameretta", "accendi la TV della cameretta", "spegni la TV in cameretta"):
            t = self.resolve(text, "Cameretta")
            self.assertEqual((t["mode"], t["entity_ids"]), ("single", ["media_player.tv_cameretta"]), text)

    def test_scope_plus_lamps_is_lampade_giorgio(self):
        t = self.resolve("accendi le lampade in cameretta", "Cameretta")
        self.assertEqual((t["mode"], t["entity_ids"]), ("single", ["light.lampade_giorgio"]))

    def test_room_lights_still_bulk(self):
        t = self.resolve("spegni le luci della cameretta", "Cameretta")
        self.assertEqual(t["mode"], "bulk")
        self.assertEqual(sorted(t["entity_ids"]), ["light.cameretta", "light.lampade_giorgio"])

    def test_qwen_style_payload_without_kind(self):
        # entity = the room, domain light, no scope/device field: B0 must not grab light.cameretta
        t = self.resolve("accendi la TV in cameretta", "Cameretta", kind=None)
        self.assertEqual(t["entity_ids"], ["media_player.tv_cameretta"], t)

    def test_declared_device_of_another_domain_is_not_executed(self):
        t = self.resolve("accendi la TV in cameretta", "Cameretta", kind="device")
        self.assertEqual(t["entity_ids"], ["media_player.tv_cameretta"], t)

    def test_camera_does_not_pick_cameretta(self):
        t = self.resolve("accendi la tv in camera", "Camera", domain="light")
        self.assertEqual(t["entity_ids"], ["media_player.tv_camera"], t)

    def test_type_missing_says_so(self):
        t = self.resolve("accendi la presa in cameretta", "Cameretta", domain="switch")
        self.assertEqual((t["mode"], t["entity_ids"]), ("clarify", []))
        self.assertIn("non trovo una presa", t["clarify_message"])

    def test_covers_plural_bulk(self):
        t = self.resolve("chiudi le tapparelle della camera", "Camera", domain="cover")
        self.assertEqual(t["mode"], "bulk")
        self.assertEqual(sorted(t["entity_ids"]), ["cover.tapparella_camera_dx", "cover.tapparella_camera_sx"])

    def test_singular_cover_with_two_equal_covers_still_bulk(self):
        t = self.resolve("chiudi la tapparella della camera", "Camera", domain="cover")
        self.assertEqual((t["mode"], len(t["entity_ids"])), ("bulk", 2))

    def test_hidden_entities_are_not_candidates(self):
        # "Cam Cameretta Luce di stato" is a hidden switch: never a target
        t = self.resolve("accendi la presa in cameretta", "Cameretta", domain="switch")
        self.assertNotIn("switch.cam_cameretta_luce_di_stato", t["entity_ids"])

    def test_named_device_unchanged(self):
        t = self.resolve("accendi la TV Cameretta", "TV Cameretta", domain="media_player", kind="device")
        self.assertEqual(t["entity_ids"], ["media_player.tv_cameretta"])


# ── voice_command end to end ──
GLINER_BUG_PAYLOAD = {"intent": "HOME_CONTROL", "confidence": 0.91,
                      "payload": {"domain": "light", "action": "turn_on", "entity": "Cameretta",
                                  "scope": "Cameretta", "location": LOC, "via": "gliner"}}
TV_DEVICE = {"intent": "HOME_CONTROL", "confidence": 0.94,
             "payload": {"domain": "media_player", "action": "turn_on", "entity": "TV Cameretta",
                         "device": "TV Cameretta", "location": LOC, "via": "gliner"}}


def _state(value):
    async def get_state(location, entity_id):
        return {"state": value, "attributes": {"friendly_name": "TV Cameretta"}}
    return get_state


class VoiceCommandOutcomeTest(unittest.TestCase):
    def test_old_scope_payload_now_turns_on_the_tv(self):
        with Fakes(GLINER_BUG_PAYLOAD) as f:
            main._resolve_home_control_target = f._saved[(main, "_resolve_home_control_target")]
            out = call("accendi la TV in cameretta")
        self.assertEqual(f.ha_calls, [("media_player", "turn_on", "media_player.tv_cameretta")], out)
        self.assertTrue(out["handled"])
        self.assertIs(out["executed"], True)

    def test_unavailable_target_is_not_done(self):
        with Fakes(TV_DEVICE, entity_ids=["media_player.tv_cameretta"]) as f:
            main.multi_ha.get_state = _state("unavailable")
            out = call("accendi la TV Cameretta")
        self.assertEqual(f.ha_calls, [])
        self.assertTrue(out["handled"], out)   # answered: Hermes must not retry it behind
        self.assertIs(out["executed"], False)
        self.assertEqual(out["failure"], "unavailable")
        self.assertIn("Non l'ho fatto", out["response_text"])
        self.assertNotIn("Fatto", out["response_text"].replace("Non l'ho fatto", ""))

    def test_missing_state_is_unavailable_too(self):
        with Fakes(TV_DEVICE, entity_ids=["media_player.tv_cameretta"]) as f:
            async def none_state(location, entity_id):
                return None
            main.multi_ha.get_state = none_state
            out = call("accendi la TV Cameretta")
        self.assertEqual((f.ha_calls, out["executed"], out["failure"]), ([], False, "unavailable"))

    def test_unknown_state_is_sent_but_not_claimed(self):
        with Fakes(TV_DEVICE, entity_ids=["media_player.tv_cameretta"]) as f:
            main.multi_ha.get_state = _state("unknown")
            out = call("accendi la TV Cameretta")
        self.assertEqual(f.ha_calls, [("media_player", "turn_on", "media_player.tv_cameretta")])
        self.assertIsNone(out["executed"])
        self.assertEqual(out["failure"], "state_unknown")
        self.assertNotIn("Fatto", out["response_text"])
        self.assertIn("non posso confermare", out["response_text"])

    def test_bulk_all_offline_is_not_done(self):
        ids = ["light.cameretta", "light.lampade_giorgio"]
        lights = {"intent": "HOME_CONTROL", "confidence": 0.91,
                  "payload": {"domain": "light", "action": "turn_off", "scope": "Cameretta"}}
        with Fakes(lights, entity_ids=ids) as f:
            async def offline_bulk(location, eids):
                return {e: {"state": "unavailable"} for e in eids}
            main.multi_ha.get_states_bulk = offline_bulk
            out = call("spegni le luci della cameretta")
        self.assertEqual(f.ha_calls, [])
        self.assertIs(out["executed"], False)
        self.assertIn("Non l'ho fatto", out["response_text"])

    def test_success_is_executed(self):
        with Fakes(TV_DEVICE, entity_ids=["media_player.tv_cameretta"]) as f:
            out = call("accendi la TV Cameretta")
        self.assertEqual(len(f.ha_calls), 1)
        self.assertIs(out["executed"], True)
        self.assertIsNone(out["failure"])



# ── Adversarial review (2026-11-11): what the type rule must NOT change ──
WAGMI = "wagmi"
# (zone, area, room, domain, name, entity_id) — real rows of wagmi (Napoli), 2026-11-11
WAGMI_ROWS = [
    ("Piano Notte", "Camera", "Camera", "light", "Lampada", "light.camera_lampada"),
    ("Piano Notte", "Camera", "Camera", "light", "Full Camera", "light.full_camera"),
    ("Piano Notte", "Camera", "Camera", "light", "Soft Camera", "light.soft_camera"),
    ("Piano Notte", "Camera", "Camera", "cover", "Tapparella Camera", "cover.tapparella_camera"),
    ("Piano Notte", "Camera", "Camera", "climate", "Camera", "climate.setecna_dot_ofpghene_lavand_pt"),
    ("Piano Notte", "Camera", "Camera", "media_player", "TV Camera DLNA TV Camera", "media_player.tv_camera"),
    ("Piano Notte", "Camera", "Camera", "media_player", "TV Camera", "media_player.camera_tv_camera"),
    ("Piano Notte", "Camera", "Camera", "media_player", "Echo Camera", "media_player.echo_camera"),
    ("Piano Notte", "Camera", "Bagno Camera", "light", "Bagno Camera", "light.bagno_camera"),
    ("Piano Notte", "Camera", "Bagno Camera", "cover", "Tapparella Bagno Camera", "cover.tapparella_bagno_camera"),
    ("Piano Notte", "Camera", "Bagno Camera", "climate", "Bagno Camera", "climate.setecna_dot_ofpghene_wc_soggiorno"),
    ("Piano Notte", "Camera", "Cabina Armadio", "climate", "Cabina Armadio", "climate.setecna_dot_ofpghene_wc_matrim"),
    ("Piano Notte", "Cameretta", "Cameretta", "light", "Lampada Giorgio", "light.cameretta_lampada_giorgio"),
    ("Piano Notte", "Cameretta", "Cameretta", "light", "Cameretta Grandi", "light.cameretta_grandi"),
    ("Piano Notte", "Cameretta", "Cameretta", "media_player", "TV Cameretta", "media_player.cameretta_tv_cameretta_3"),
    ("Piano Terra", "Depandance", "Pergotenda", "light", "Led Sinistro", "light.led_sinistro_led_sinistro"),
    ("Piano Terra", "Depandance", "Pergotenda", "cover", "Lame Destro", "cover.lame_destro"),
    ("Piano Terra", "Depandance", "Pergotenda", "media_player", "TV Depandance DLNA", "media_player.pergotenda_tv_depandance_dlna_2"),
    ("Piano Terra", "Depandance", "Pergotenda", "media_player", "TV Depandance", "media_player.pergotenda_tv_depandance"),
    ("Piano Giorno", "Zona Giorno", "Salotto", "light", "Divano", "light.divano"),
    ("Piano Giorno", "Zona Giorno", "Salotto", "light", "Strip Led", "light.strip_led"),
    ("Piano Giorno", "Zona Giorno", "Salotto", "media_player", "TV Salotto", "media_player.salotto_tv_salotto"),
    ("Piano Giorno", "Zona Giorno", "Salotto", "media_player", "Tv Salotto MASS", "media_player.marco_s_2023_samsung_smart_qled_tv_w_far_field_voice"),
    ("Piano Giorno", "Zona Giorno", "Salotto", "climate", "Salotto", "climate.setecna_dot_ofpghene_camera"),
    ("Piano Terra", "Piscina", "Piscina", "media_player", "Sonos Piscina", "media_player.echo_piscina_4"),
    ("Piano Terra", "Piscina", "Piscina", "switch", "Sonos Piscina TV autoplay", "switch.echo_piscina_tv_autoplay"),
    ("Piano Terra", "Piscina", "Piscina", "light", "Piscina", "light.piscina"),
]


def _load_wagmi():
    conn = database._get_conn()
    c = conn.cursor()
    c.execute("DELETE FROM entity_maps WHERE location_id = ?", (WAGMI,))
    for zone, area, room, dom, name, eid in WAGMI_ROWS:
        c.execute("INSERT INTO entity_maps (location_id, zone, area, room, entity_type, entity_name,"
                  " entity_id, visible) VALUES (?, ?, ?, ?, ?, ?, ?, 1)",
                  (WAGMI, zone, area, room, dom, name, eid))
    conn.commit()
    conn.close()


_load_wagmi()


class TypeRuleLimits(unittest.TestCase):
    def test_a_type_named_as_an_exception_is_not_the_target(self):
        # "spegni tutto ... tranne la tv" used to switch off ONLY the TV (the opposite)
        for text in ("spegni tutto in cameretta tranne la tv", "spegni tutto in cameretta eccetto la TV",
                     "spegni tutto e lascia accesa la tv", "spegni tutto in cameretta a parte la tv",
                     "turn off everything in cameretta but the tv"):
            self.assertIsNone(rm.tipo_nel_testo(text), text)
        # alone, "lascia accesa la tv" is a command ON the TV
        self.assertEqual(rm.tipo_nel_testo("lascia accesa la tv in cameretta").nome, "una TV")

    def test_english_lights_are_generic_too(self):
        self.assertIsNone(rm.tipo_nel_testo("turn on the lights near the TV"))
        self.assertEqual(rm.tipo_nel_testo("turn on the TV in cameretta").nome, "una TV")

    def test_tele_is_a_tv(self):
        self.assertEqual(rm.apparecchi_del_tipo("accendi la tele in cameretta", CAMERETTA, "Cameretta"),
                         [("TV Cameretta", "media_player")])
        self.assertIsNone(rm.tipo_nel_testo("accendi la telecamera della cameretta"))

    def test_a_type_word_inside_a_scene_name(self):
        cands = CAMERA + [("Lampada Allattamento", "scene")]
        self.assertEqual(rm.apparecchi_del_tipo("attiva la lampada allattamento in camera", cands, "Camera"),
                         [("Lampada Allattamento", "scene")])
        # without the extra word the lamp stays the light, never the scene
        self.assertEqual(rm.apparecchi_del_tipo("accendi la lampada in camera", cands, "Camera"),
                         [("Abat Jour Marco", "light")])

    def test_another_domain_never_stands_in_for_a_missing_type(self):
        cands = [("Sonos Piscina", "media_player"), ("Sonos Piscina TV autoplay", "switch"),
                 ("Piscina", "light")]
        self.assertEqual(rm.apparecchi_del_tipo("spegni la tv in piscina", cands, "Piscina"), [])
        self.assertEqual(rm.apparecchi_del_tipo("spegni l'autoplay della tv in piscina", cands, "Piscina"),
                         [("Sonos Piscina TV autoplay", "switch")])

    def test_wagmi_names(self):
        cam = [(n, d) for _, a, _, d, n, _ in WAGMI_ROWS if a == "Camera"]
        pick = lambda t, c=cam, r="Camera": [n for n, _ in rm.apparecchi_del_tipo(t, c, r)]
        # two TVs in the room: the plain name, not the DLNA renderer
        self.assertEqual(pick("accendi la tv in camera"), ["TV Camera"])
        # the area Camera holds three climates named after their rooms
        self.assertEqual(pick("accendi il clima in camera"), ["Camera"])
        self.assertEqual(pick("chiudi la tapparella della camera"), ["Tapparella Camera"])
        self.assertEqual(sorted(pick("chiudi le tapparelle della camera")),
                         ["Tapparella Bagno Camera", "Tapparella Camera"])
        sal = [(n, d) for _, _, r, d, n, _ in WAGMI_ROWS if r == "Salotto"]
        self.assertEqual(pick("accendi la tv in salotto", sal, "Salotto"), ["TV Salotto"])
        self.assertEqual(pick("accendi la tv mass in salotto", sal, "Salotto"), ["Tv Salotto MASS"])
        dep = [(n, d) for _, a, _, d, n, _ in WAGMI_ROWS if a == "Depandance"]
        self.assertEqual(pick("accendi la tv in depandance", dep, "Depandance"), ["TV Depandance"])
        # "pergotenda" holds "tenda" but is a room, not a type word
        self.assertIsNone(rm.tipo_nel_testo("accendi le luci della pergotenda"))
        self.assertIsNone(rm.tipo_nel_testo("accendi la pergotenda"))

    def test_type_detection_is_cheap(self):
        import time
        t0 = time.perf_counter()
        for _ in range(2000):
            rm.apparecchi_del_tipo("accendi la TV in cameretta", CAMERETTA, "Cameretta")
            rm.tipo_nel_testo("spegni le luci della cameretta")
        self.assertLess(time.perf_counter() - t0, 1.0)


class GlinerTypeLimits(GlinerTypeTest):
    def test_exception_keeps_the_room(self):
        p = self.route("spegni tutto in cameretta tranne la tv", "Cameretta", "turn_off")["payload"]
        self.assertEqual(p.get("scope"), "Cameretta", p)
        self.assertNotIn("device", p)

    def test_right_type_outside_the_named_room_is_kept(self):
        # "Rehom Soggiorno" has no area in HA: it is not inside Soggiorno, but it is the thermostat
        out = self.route("imposta il termostato del soggiorno a 21", "Rehom Soggiorno", "set_temperature")
        self.assertIsNotNone(out)
        p = out["payload"]
        self.assertEqual((p["domain"], p.get("device")), ("climate", "Rehom Soggiorno"), p)

    def test_scene_with_type_word_in_its_name(self):
        for chosen in ("Lampada Allattamento", "Camera"):
            p = self.route("attiva la lampada allattamento in camera", chosen)["payload"]
            self.assertEqual((p["domain"], p.get("device")), ("scene", "Lampada Allattamento"), (chosen, p))

    def test_light_behind_the_tv_stays_a_light(self):
        p = self.route("accendi la luce dietro la TV in cameretta", "Cameretta")["payload"]
        self.assertEqual((p["domain"], p.get("scope")), ("light", "Cameretta"), p)

    def test_garage_door_by_type(self):
        p = self.route("apri la serranda del box", "Box", "open_cover")["payload"]
        self.assertEqual((p["domain"], p.get("device")), ("cover", "Porta Box Garage"), p)

    def test_wagmi_tv_in_camera(self):
        async def session():
            return _Session(_gliner_answer("Camera"))
        gliner_engine._get_session = session
        p = asyncio.run(gliner_engine.route("accendi la tv in camera",
                                            {"location": WAGMI, "room": "Salotto"}))["payload"]
        self.assertEqual((p["domain"], p.get("device")), ("media_player", "TV Camera"), p)


class ResolverTypeLimits(unittest.TestCase):
    def resolve(self, text, entity, domain="light", kind="scope", loc=LOC):
        return main._resolve_home_control_target(loc, domain, entity, "Soggiorno",
                                                 user_text=text, target_kind=kind)

    def test_exception_keeps_the_room_bulk(self):
        t = self.resolve("spegni tutto in cameretta tranne la tv", "Cameretta", domain=None)
        self.assertEqual(t["mode"], "bulk")
        self.assertIn("light.cameretta", t["entity_ids"])

    def test_declared_scene_with_type_word_in_its_name(self):
        for kind in ("device", None):
            t = self.resolve("attiva la lampada allattamento", "Lampada Allattamento",
                             domain="scene", kind=kind)
            self.assertEqual(t["entity_ids"], ["scene.camera_da_letto_allattamento"], (kind, t))

    def test_scene_through_the_room(self):
        t = self.resolve("attiva la lampada allattamento in camera", "Camera", domain="scene")
        self.assertEqual(t["entity_ids"], ["scene.camera_da_letto_allattamento"], t)

    def test_declared_climate_outside_the_room(self):
        t = self.resolve("imposta il termostato del soggiorno a 21", "Rehom Soggiorno",
                         domain="climate", kind="device")
        self.assertEqual(t["entity_ids"], ["climate.rehom_soggiorno"], t)

    def test_light_behind_the_tv_stays_the_lights(self):
        t = self.resolve("accendi la luce dietro la TV in cameretta", "Cameretta")
        self.assertEqual(sorted(t["entity_ids"]), ["light.cameretta", "light.lampade_giorgio"], t)

    def test_wagmi(self):
        for text, scope, dom, want in (
                ("accendi la tv in camera", "Camera", "light", ["media_player.camera_tv_camera"]),
                ("accendi il clima in camera", "Camera", "climate", ["climate.setecna_dot_ofpghene_lavand_pt"]),
                ("accendi il clima in bagno camera", "Bagno Camera", "light",
                 ["climate.setecna_dot_ofpghene_wc_soggiorno"]),
                ("accendi la tv in depandance", "Depandance", "light", ["media_player.pergotenda_tv_depandance"]),
                ("accendi la tv in cameretta", "Cameretta", "light", ["media_player.cameretta_tv_cameretta_3"]),
                ("chiudi le tende della pergotenda", "Pergotenda", "cover", ["cover.lame_destro"])):
            t = self.resolve(text, scope, domain=dom, loc=WAGMI)
            self.assertEqual(t["entity_ids"], want, (text, t))
        t = self.resolve("chiudi le tapparelle della camera", "Camera", domain="cover", loc=WAGMI)
        # la stanza Camera, non la zona omonima che comprende il bagno (30/12/2026)
        self.assertEqual(t["entity_ids"], ["cover.tapparella_camera"])
        t = self.resolve("spegni la tv in piscina", "Piscina", loc=WAGMI)
        self.assertEqual((t["mode"], t["entity_ids"]), ("clarify", []), t)
        self.assertIn("non trovo una TV", t["clarify_message"])


class VoiceCommandPartialTest(unittest.TestCase):
    def test_bulk_with_a_failed_domain_is_not_a_plain_done(self):
        ids = ["light.cameretta", "media_player.tv_cameretta"]
        payload = {"intent": "HOME_CONTROL", "confidence": 0.9,
                   "payload": {"domain": None, "action": "turn_off", "scope": "Cameretta"}}
        with Fakes(payload, entity_ids=ids) as f:
            async def bulk(location, domain, service, eids, params=None):
                for e in eids:
                    f.ha_calls.append((domain, service, e))
                return (domain == "light"), (None if domain == "light" else "HTTP 500")
            main.call_hass_service_bulk = bulk
            out = call("spegni tutto in cameretta")
        self.assertIs(out["executed"], True)
        self.assertEqual(out["failure"], "partly_failed")
        self.assertIn("non su tutto", out["response_text"])

    def test_single_success_is_not_partial(self):
        # call_service answers (True, "OK"): an error string on success must not read as partial
        with Fakes(TV_DEVICE, entity_ids=["media_player.tv_cameretta"]) as f:
            async def ok(location, domain, service, data):
                f.ha_calls.append((domain, service, data.get("entity_id")))
                return True, "OK"
            main.call_hass_service = ok
            out = call("accendi la TV Cameretta")
        self.assertIs(out["executed"], True)
        self.assertIsNone(out["failure"])


if __name__ == "__main__":
    unittest.main()
