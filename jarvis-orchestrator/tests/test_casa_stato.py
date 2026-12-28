"""/api/tools/casa_stato: la lettura degli stati di casa per Gemini Live (leggi_casa).

Case inventate: qui si provano la scelta delle entità, le frasi e soprattutto chi può leggere
che cosa. Nell'immagine dell'orchestrator, senza rete:
  docker run --rm --network none -v $PWD/jarvis-orchestrator/tests:/app/tests:ro \
    jarvis-orchestrator python -m unittest -v tests.test_casa_stato
"""
import asyncio
import os
import unittest
from types import SimpleNamespace

os.environ.update({
    "AI_BACKEND": "local", "SKIP_PRE_ROUTE": "true", "AI_AGENT_TOKEN": "test-token",
    "JARVIS_MEMORY_URL": "http://127.0.0.1:1", "JARVIS_MEMORY_TOKEN": "test",
    "REDIS_URL": os.environ.get("REDIS_URL", "redis://127.0.0.1:1/0"),
    "MEM0_BASE_URL": os.environ.get("MEM0_BASE_URL", "http://127.0.0.1:1"),
})

import casa_stato as cs  # noqa: E402

# (entity_id, nome, zona, area, stanza, visibile, stato, attributi); stanza None = fuori dalla mappa
_T = {"device_class": "temperature", "unit_of_measurement": "°C"}
_W = {"device_class": "power", "unit_of_measurement": "W"}
CASA = [
    ("sensor.z1", "Camera temperature", "Notte", "Camera", "Camera", 1, "21.46", _T),
    ("sensor.z1_set", "Camera setpoint", "Notte", "Camera", "Camera", 1, "22.5", _T),
    ("climate.z1", "Camera", "Notte", "Camera", "Camera", 1, "heat",
     {"current_temperature": 21.5, "temperature": None, "hvac_action": "heating"}),
    ("sensor.z2", "Bagno Camera temperature", "Notte", "Camera", "Bagno Camera", 1, "23", _T),
    ("climate.fc", "Fan coil Pergotenda", "Terra", "Depandance", "Pergotenda", 1, "cool",
     {"current_temperature": 24.0, "temperature": 23}),
    ("sensor.fc_batt", "Fan coil Pergotenda temperatura batteria", "Terra", "Depandance", "Pergotenda", 1, "9", _T),
    ("sensor.est", "Sonda Esterna Temperatura", "Terra", "Giardino", "Giardino", 1, "-0.04", _T),
    ("weather.casa", "Meteo", "", "", None, 0, "rainy", {"temperature": 8.2, "humidity": 90}),
    ("light.camera", "Camera", "Notte", "Camera", "Camera", 1, "on", {"brightness": 128}),
    ("light.divano", "Divano", "Giorno", "Zona Giorno", "Salotto", 1, "off", {}),
    ("light.scale", "Scale", "Notte", "Notte", "Scale", 1, "unavailable", {}),
    ("cover.t", "Tapparella Salotto", "Giorno", "Zona Giorno", "Salotto", 1, "open",
     {"device_class": "shutter", "current_position": 40}),
    ("cover.g", "Porta Box", "Garage", "Garage", "Box", 1, "open", {"device_class": "garage"}),
    ("switch.p", "Presa Lavatrice", "Terra", "Depandance", "Lavanderia", 1, "on", {}),
    ("switch.dnd", "Echo Camera Non disturbare", "Notte", "Camera", "Camera", 1, "off", {}),
    ("sensor.tot", "Casa Potenza Istantanea", "Non classificato", "Non classificato", "Sconosciuto", 1, "300", _W),
    ("sensor.pdc", "Pompa Potenza", "Impianti", "Impianti", "Impianti", 1, "2946.4", _W),
    ("sensor.lamp_w", "Lampioni Power", "Terra", "Giardino", "Giardino", 0, "90", _W),
    ("sensor.cist", "Cisterna Acqua disponibile", "Impianti", "Impianti", "Impianti", 1, "677.9",
     {"unit_of_measurement": "L"}),
    ("media_player.echo", "Echo Camera", "Notte", "Camera", "Camera", 1, "playing",
     {"media_title": "Una\ncanzone", "media_artist": "Tizio", "volume_level": 0.5}),
    ("alarm_control_panel.a", "Centrale", "Impianti", "Impianti", "Impianti", 1, "armed_away", {}),
    ("lock.p", "Portoncino", "Giorno", "Zona Giorno", "Salotto", 1, "unlocked", {}),
    ("binary_sensor.b", "Sensore Blindata", "Giorno", "Zona Giorno", "Salotto", 1, "on", {"device_class": "opening"}),
    ("binary_sensor.m", "Sala Movimento", "Giorno", "Zona Giorno", "Salotto", 1, "on", {"device_class": "motion"}),
    ("sensor.zona", "Zona Antifurto Casa", "Impianti", "Impianti", "Impianti", 1, "DISARMED", {}),
    ("sensor.liv", "Livello assenza", "", "", None, 0, "lunga", {}),
    ("input_select.mod", "Modalità casa", "", "", None, 0, "Fuori casa", {}),
    ("input_text.pin", "PIN antifurto", "", "", None, 0, "1234", {}),
    ("person.x", "Tizio", "", "", None, 0, "home", {}),
    ("device_tracker.x", "Telefono di Tizio", "", "", None, 0, "home", {}),
    ("camera.c", "Cam Salotto", "Giorno", "Zona Giorno", "Salotto", 1, "idle", {"access_token": "segreto"}),
]
STATI = {e[0]: {"state": e[6], "attributes": {"friendly_name": e[1], **e[7]}} for e in CASA}
MAPPA = [{"entity_id": e[0], "entity_name": e[1], "zone": e[2], "area": e[3], "room": e[4], "visible": e[5]}
         for e in CASA if e[4] is not None]
RISERVATE = ("Porta Box", "Centrale", "Portoncino", "Blindata", "Movimento", "Antifurto", "Livello assenza",
             "Modalità casa")


def leggi(riconosciuto=True, **k):
    return cs.leggi(STATI, MAPPA, riconosciuto=riconosciuto, **k)


def righe(riconosciuto=True, **k):
    return leggi(riconosciuto, **k).get("righe", [])


class LeggiTest(unittest.TestCase):
    def test_temperatura_di_una_stanza(self):
        out = leggi(cosa="temperatura", stanza="camera")
        self.assertEqual((out["righe"], out["dove"]), (["Camera temperature: 21,5 °C"], "Camera"))

    def test_dove_non_c_e_un_sensore_vale_il_clima(self):
        self.assertEqual(righe(cosa="temperatura", stanza="pergotenda"),
                         ["Fan coil Pergotenda: in raffrescamento, temperatura 24 °C, obiettivo 23 °C"])

    def test_fuori(self):
        r = righe(cosa="temperatura", stanza="fuori")
        self.assertEqual(set(r), {"Sonda Esterna Temperatura (Giardino): 0 °C", "Meteo: pioggia, 8,2 °C, umidità 90%"})

    def test_sinonimi_zone_e_storpiature(self):
        for detto in ("soggiorno", "Salòtto", "il salotto", "salone"):
            self.assertEqual(leggi(cosa="tapparelle", stanza=detto).get("righe"), ["Tapparella Salotto: aperta al 40%"],
                             detto)
        self.assertEqual(leggi(cosa="prese", stanza="dependance")["righe"], ["Presa Lavatrice (Lavanderia): acceso"])
        self.assertEqual(righe(cosa="temperatura", stanza="bagno"), ["Bagno Camera temperature: 23 °C"])

    def test_clima_con_obiettivo_dal_setpoint(self):
        self.assertEqual(righe(cosa="clima", stanza="camera"),
                         ["Clima Camera: in riscaldamento, temperatura 21,5 °C, obiettivo 22,5 °C, sta scaldando"])

    def test_luci_di_tutta_la_casa(self):
        self.assertEqual(righe(cosa="luci", stanza="tutta la casa"),
                         ["Luce Camera: accesa al 50%", "Luce Scale: non raggiungibile",
                          "Tutte le altre luci sono spente (1): Divano"])

    def test_consumi_prima_il_totale(self):
        self.assertEqual(righe(cosa="consumi"), ["Casa Potenza Istantanea: 300 W", "Pompa Potenza: 2946 W"])

    def test_per_nome_anche_le_entita_nascoste(self):
        self.assertEqual(righe(cosa="consumi", nome="lampioni"), ["Lampioni Power (Giardino): 90 W"])
        for k in ({"nome": "cisterna"}, {"stanza": "cisterna"}):
            self.assertEqual(righe(cosa="tutto", **k), ["Cisterna Acqua disponibile: 678 L"])

    def test_i_titoli_sono_testo_esterno_su_una_riga(self):
        out = leggi(cosa="musica_tv")
        self.assertTrue(out["testo_esterno"])
        self.assertEqual(out["righe"], ["Echo Camera: in riproduzione: Una canzone di Tizio, volume 50%"])
        self.assertNotIn("testo_esterno", leggi(cosa="luci"))

    def test_quando_non_trova(self):
        self.assertEqual(leggi(cosa="tutto")["motivo"], "generico")
        self.assertEqual(leggi(cosa="temperatura", stanza="mansarda")["motivo"], "vuoto")
        self.assertEqual(leggi(cosa="luci", stanza="mansarda", nome="divano")["motivo"], "stanza")
        self.assertEqual(cs.leggi({}, [], cosa="luci")["motivo"], "vuoto")

    def test_input_strani(self):
        for strano in ("", "  ", "(((", "a" * 5000, "%'\"--", "è"):
            for campo in ("cosa", "stanza", "nome"):
                self.assertIsInstance(leggi(**{"cosa": "luci", campo: strano}), dict)

    def test_valori_mancanti(self):
        v = {"sensor.x": {"state": None, "attributes": None}, "climate.y": {"state": "heat", "attributes": {}},
             "sensor.n": {"state": "nan", "attributes": dict(_T)}, "sensor.i": {"state": "inf", "attributes": dict(_W)}}
        m = [{"entity_id": k, "entity_name": k, "zone": "A", "area": "A", "room": "A", "visible": 1} for k in v]
        for cosa in cs.COSE:
            self.assertIsInstance(cs.leggi(v, m, cosa=cosa, stanza="A", riconosciuto=True), dict)

    def test_tetto_alle_righe(self):
        v = {f"light.l{i}": {"state": "on", "attributes": {}} for i in range(60)}
        m = [{"entity_id": k, "entity_name": k, "zone": "A", "area": "A", "room": "A", "visible": 1} for k in v]
        out = cs.leggi(v, m, cosa="luci")
        self.assertEqual((len(out["righe"]), out["non_mostrate"]), (cs.MAX_RIGHE, 60 - cs.MAX_RIGHE))


class ChiPuoLeggereTest(unittest.TestCase):
    def test_uno_sconosciuto_non_vede_sicurezza_ne_presenze(self):
        self.assertEqual(leggi(False, cosa="sicurezza")["motivo"], "riservato")
        prove = [{"cosa": c, "stanza": s, "nome": n} for c in cs.COSE for s in ("", "salotto", "box", "casa", "impianti")
                 for n in ("", "antifurto", "centrale", "portoncino", "blindata", "movimento", "porta box",
                           "assenza", "modalità", "sala", "sensore")]
        for k in prove:
            testo = " ".join(righe(False, **k))
            for vietata in RISERVATE:
                self.assertNotIn(vietata, testo, k)

    def test_una_persona_riconosciuta_si(self):
        r = " | ".join(righe(cosa="sicurezza"))
        for attesa in ("Centrale: inserito", "Portoncino (Salotto): aperta", "Porta Box: aperta",
                       "Sensore Blindata (Salotto): aperto", "Sala Movimento (Salotto): movimento rilevato"):
            self.assertIn(attesa, r)

    def test_nessuno_legge_pin_posizione_o_telecamere(self):
        for k in ({"nome": "pin antifurto"}, {"nome": "Tizio"}, {"nome": "telefono di tizio"}, {"nome": "cam salotto"},
                  {"stanza": "salotto"}):
            testo = str(leggi(**k))
            for vietato in ("1234", "home", "segreto", "Telefono", "Cam Salotto"):
                self.assertNotIn(vietato, testo, k)


class EndpointTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        import database
        import main
        database.init_db()
        if not database.get_user_by_name("Marco"):
            database.create_user("Marco")
        cls.main = main

    def chiama(self, stati=STATI, sessione=None, **k):
        m = self.main
        lette = []

        async def bulk(location, ids=None):
            lette.append(location)
            if stati == "lento":
                await asyncio.sleep(5)
            return stati

        cambi = [(m.multi_ha, "get_states_bulk", bulk), (cs, "leggi_mappa", lambda loc: MAPPA),
                 (m, "find_hub_session_by_call_id", lambda cid: sessione if cid == "L1" else None),
                 (m, "CASA_STATO_TIMEOUT_S", 0.1)]
        prima = [(o, n, getattr(o, n)) for o, n, _ in cambi]
        for o, n, v in cambi:
            setattr(o, n, v)
        try:
            return asyncio.run(m.tool_casa_stato(m.CasaStatoRequest(**k), None)), lette
        finally:
            for o, n, v in prima:
                setattr(o, n, v)

    def sessione(self, nome=None):
        import database
        u = database.get_user_by_name(nome) if nome else None
        return SimpleNamespace(user_id=u.id if u else None, speaker_name=nome or "Sconosciuto", location_id="casa_b",
                               last_activity=0, room="Camera", device_id="X")

    def test_la_casa_e_chi_parla_vengono_dalla_sessione(self):
        s = self.sessione()
        out, lette = self.chiama(sessione=s, call_id="L1", speaker="Marco", cosa="sicurezza")
        self.assertEqual((out["motivo"], lette), ("riservato", ["casa_b"]))   # il nome dato dall'hub non basta
        self.assertGreater(s.last_activity, 0)
        out, _ = self.chiama(sessione=self.sessione("Marco"), call_id="L1", cosa="sicurezza")
        self.assertIn("righe", out)

    def test_senza_sessione_serve_un_utente_noto(self):
        self.assertEqual(self.chiama(speaker="Nessuno", cosa="luci")[0]["motivo"], "utente")
        self.assertEqual(self.chiama(call_id="altro", cosa="luci")[0]["motivo"], "sessione")
        self.assertIn("righe", self.chiama(speaker="Marco", cosa="luci")[0])

    def test_home_assistant_spento_o_lento(self):
        for stati in ({}, "lento"):
            self.assertEqual(self.chiama(stati=stati, speaker="Marco", cosa="luci")[0]["motivo"], "offline")


if __name__ == "__main__":
    unittest.main()
