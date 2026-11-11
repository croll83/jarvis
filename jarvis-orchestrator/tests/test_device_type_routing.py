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


if __name__ == "__main__":
    unittest.main()
