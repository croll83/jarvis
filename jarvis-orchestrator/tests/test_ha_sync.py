"""Sync della mappa entity da HA (12/11/2026).

La sync era solo manuale, cancellava la mappa PRIMA di leggere HA (se HA rispondeva
a meta', la mappa restava vuota o monca) e ripristinava solo le entity nascoste a
mano: un button reso visibile tornava nascosto alla sync dopo.

  docker run --rm --network none -e REDIS_URL=redis://127.0.0.1:1/0 -e JARVIS_MEMORY_TOKEN=test \
    -e JARVIS_MEMORY_URL=http://127.0.0.1:1 -v $PWD/jarvis-orchestrator/tests:/app/tests:ro \
    jarvis-orchestrator:stt-test python -m unittest -v tests.test_ha_sync
"""
import asyncio
import os
import unittest
from types import SimpleNamespace
from unittest import mock

os.environ.setdefault("REDIS_URL", "redis://127.0.0.1:1/0")
os.environ.setdefault("MEM0_BASE_URL", "http://127.0.0.1:1")

import database  # noqa: E402
database.init_db()
import ha_sync  # noqa: E402
import security_levels as sl  # noqa: E402

LOC = "test_sync_loc"


def _state(eid, name):
    return {"entity_id": eid, "state": "off", "attributes": {"friendly_name": name}}


def _ha(extra_states=(), missing=()):
    states = [
        _state("light.sala", "Luce Sala"),
        _state("switch.echo_luminosita_adattiva", "Echo Luminosità adattiva"),
        _state("switch.echo_non_disturbare", "Echo Non disturbare"),
        _state("switch.impianti_antifurto_bticino_camera", "Esclusione Sensore Camera"),
        _state("button.tapparella_camera_livello_predefinito", "Tapparella Camera Livello predefinito"),
        _state("button.cancello_apri", "Cancello"),
        _state("cover.lame", "Lame"),
    ] + list(extra_states)
    states = [s for s in states if s["entity_id"] not in missing]
    reg = {s["entity_id"]: {"entity_id": s["entity_id"], "area_id": "sala"} for s in states}
    for eid in ("switch.echo_luminosita_adattiva", "switch.echo_non_disturbare",
                "switch.impianti_antifurto_bticino_camera"):
        if eid in reg:
            reg[eid]["entity_category"] = "config"
    return states, ({"sala": "Sala"}, reg, {})


def _sync(states, regs, **kw):
    async def go():
        with mock.patch.object(ha_sync, "fetch_ha_states", mock.AsyncMock(return_value=states)), \
             mock.patch.object(ha_sync, "fetch_ha_registries", mock.AsyncMock(return_value=regs)):
            if kw.pop("resync", False):
                loc = SimpleNamespace(hass_url="http://ha", hass_token="t")
                with mock.patch.object(database, "get_location", return_value=loc):
                    return await ha_sync.resync_location(LOC)
            return await ha_sync.sync_entities_from_ha(LOC, "http://ha", "t", **kw)
    return asyncio.run(go())


def _vis():
    conn = database._get_conn()
    rows = conn.execute("SELECT entity_id, COALESCE(visible,1) v FROM entity_maps WHERE location_id=?",
                        (LOC,)).fetchall()
    conn.close()
    return {r["entity_id"]: r["v"] for r in rows}


class HASync(unittest.TestCase):
    def setUp(self):
        database.clear_entity_map(LOC)

    def test_new_entities_get_the_default_visibility(self):
        _sync(*_ha(), replace_all=True)
        v = _vis()
        self.assertEqual(v["light.sala"], 1)
        self.assertEqual(v["cover.lame"], 1)
        self.assertEqual(v["switch.echo_luminosita_adattiva"], 0, "impostazione del device")
        self.assertEqual(v["switch.impianti_antifurto_bticino_camera"], 0, "esclusione zona")
        self.assertEqual(v["switch.echo_non_disturbare"], 1, "il non disturbare resta a voce")
        self.assertEqual(v["button.tapparella_camera_livello_predefinito"], 0)
        self.assertEqual(v["button.cancello_apri"], 1, "le aperture entrano visibili")

    def test_manual_choices_survive_a_resync_both_ways(self):
        _sync(*_ha(), replace_all=True)
        conn = database._get_conn()
        conn.execute("UPDATE entity_maps SET visible=1 WHERE location_id=? AND entity_id=?",
                     (LOC, "button.tapparella_camera_livello_predefinito"))
        conn.execute("UPDATE entity_maps SET visible=0 WHERE location_id=? AND entity_id=?",
                     (LOC, "light.sala"))
        conn.commit(); conn.close()
        res = _sync(*_ha(extra_states=[_state("switch.nuovo", "Presa Nuova")]), resync=True)
        self.assertTrue(res["success"], res)
        v = _vis()
        self.assertEqual(v["button.tapparella_camera_livello_predefinito"], 1, "mostrato a mano")
        self.assertEqual(v["light.sala"], 0, "nascosto a mano")
        self.assertEqual(v["switch.nuovo"], 1, "entity nuova: default")

    def test_removed_entities_leave_the_map(self):
        _sync(*_ha(), replace_all=True)
        _sync(*_ha(missing={"cover.lame"}), resync=True)
        self.assertNotIn("cover.lame", _vis())

    def test_a_restarting_ha_does_not_empty_the_map(self):
        _sync(*_ha(), replace_all=True)
        before = _vis()
        states, regs = _ha(missing={"light.sala", "cover.lame", "button.cancello_apri"})
        res = _sync(states, regs, resync=True)
        self.assertFalse(res["success"])
        self.assertEqual(_vis(), before, "mappa invariata")
        res = _sync(_ha()[0], ({}, _ha()[1][1], {}), resync=True)  # aree non ancora caricate
        self.assertFalse(res["success"])
        self.assertEqual(_vis(), before)

    def test_ha_unreachable_keeps_the_map(self):
        _sync(*_ha(), replace_all=True)
        before = _vis()
        res = _sync([], ({}, {}, {}), resync=True)
        self.assertFalse(res["success"])
        self.assertEqual(_vis(), before)


    def test_same_name_keeps_the_best_integration(self):
        tv = [_state("media_player.camera_tv_camera", "TV Camera"),
              _state("media_player.camera_da_letto_tv_camera", "TV Camera"),
              _state("media_player.tv_camera_dlna", "TV Camera"),
              _state("light.lampada_cucina", "Lampada")]
        states, (areas, reg, devs) = _ha(extra_states=tv)
        areas = {**areas, "camera": "Camera", "cucina": "Cucina"}
        for eid, plat in (("media_player.camera_tv_camera", "samsungtv"),
                          ("media_player.camera_da_letto_tv_camera", "smartthings"),
                          ("media_player.tv_camera_dlna", "dlna_dmr")):
            reg[eid].update(platform=plat, area_id="camera")
        reg["light.lampada_cucina"]["area_id"] = "cucina"
        states.append(_state("light.lampada_sala", "Lampada"))
        reg["light.lampada_sala"] = {"entity_id": "light.lampada_sala", "area_id": "sala"}
        _sync(states, (areas, reg, devs), replace_all=True)
        v = _vis()
        self.assertIn("media_player.camera_da_letto_tv_camera", v, "SmartThings accende da spento")
        self.assertNotIn("media_player.camera_tv_camera", v)
        self.assertEqual(v.get("media_player.tv_camera_dlna"), 0,
                         "il DLNA resta per le proiezioni, nascosto e rinominato")
        conn = database._get_conn()
        name = conn.execute("SELECT entity_name FROM entity_maps WHERE location_id=? AND entity_id=?",
                            (LOC, "media_player.tv_camera_dlna")).fetchone()[0]
        conn.close()
        self.assertIn("DLNA", name)
        self.assertIn("light.lampada_cucina", v, "omonime in stanze diverse restano entrambe")
        self.assertIn("light.lampada_sala", v)


    def test_music_assistant_mirrors_enter_hidden(self):
        states, (areas, reg, devs) = _ha(extra_states=[_state("media_player.echo_ufficio_2", "Echo Ufficio MA")])
        reg["media_player.echo_ufficio_2"]["platform"] = "music_assistant"
        _sync(states, (areas, reg, devs), replace_all=True)
        self.assertEqual(_vis()["media_player.echo_ufficio_2"], 0)


class Levels(unittest.TestCase):
    def test_dangerous_covers_need_l3(self):
        for eid in ("cover.lame", "cover.lame_destro", "script.lamelle_45",
                    "button.tapparella_camera_livello_predefinito",
                    "switch.impianti_antifurto_bticino_camera", "button.bticino_hometouch_unlock"):
            self.assertEqual(sl.get_entity_level_override(eid), sl.SecurityLevel.L3_PROTECTED, eid)
        self.assertIsNone(sl.get_entity_level_override("cover.tapparella_camera"))


if __name__ == "__main__":
    unittest.main()
