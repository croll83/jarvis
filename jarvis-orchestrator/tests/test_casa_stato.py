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
    ("sensor.tel_geocoded_location", "Telefono Geocoded location", "", "", None, 0, "Via Finta 1", {}),
    ("sensor.tel_batt", "Telefono Battery level", "", "", None, 0, "77", {"device_class": "battery"}),
    ("sensor.rete", "Soundbar SSID", "Giorno", "Zona Giorno", "Salotto", 1, "RETE", {}),
    ("sensor.rientro", "Giorni al rientro", "", "", None, 0, "5", {"unit_of_measurement": "g"}),
    ("switch.cam_s", "VILLA - Salotto Sospensione", "Giorno", "Zona Giorno", "Salotto", 1, "on", {}),
    ("sensor.cam_p", "VILLA - Salotto Stato PIR", "Giorno", "Zona Giorno", "Salotto", 1, "0", {}),
    ("binary_sensor.forno", "Microonde Porta", "Giorno", "Zona Giorno", "Cucina", 1, "on", {"device_class": "door"}),
    ("sensor.lav", "Lavatrice Stato attuale", "Terra", "Depandance", "Lavanderia", 1, "spinning",
     {"device_class": "enum"}),
    ("sensor.lav_t", "Lavatrice Tempo rimanente", "Terra", "Depandance", "Lavanderia", 1,
     "2020-07-01T21:40:00+00:00", {"device_class": "timestamp"}),
    ("sensor.maxa", "MAXA Temperatura esterna", "Impianti", "Impianti", "Impianti", 1, "1", _T),
    ("vacuum.v", "Filippo", "Giorno", "Zona Giorno", "Salotto", 1, "cleaning", {}),
    ("sensor.z4", "Studio temperature", "Notte", "Notte", "Studio", 1, "25.3", _T),
    ("sensor.z4s", "Sonda Studio Temperatura", "Notte", "Notte", "Studio", 1, "22.5", _T),
    ("light.cucina", "Frigo", "Giorno", "Zona Giorno", "Cucina", 1, "off", {}),
    ("light.piscina", "Luci Piscina", "Terra", "Giardino", "Giardino", 1, "on", {}),
    ("light.led_doccia", "Led Doccia Piscina", "", "", None, 1, "off", {}),
    ("binary_sensor.t", "Sensore Tapparella Vetrata", "Giorno", "Zona Giorno", "Salotto", 1, "on",
     {"device_class": "moving"}),
    ("sensor.meter", "Meter Power", "Impianti", "Impianti", "Impianti", 1, "55", _W),
    ("camera.c", "Cam Salotto", "Giorno", "Zona Giorno", "Salotto", 1, "idle", {"access_token": "segreto"}),
]
STATI = {e[0]: {"state": e[6], "attributes": {"friendly_name": e[1], **e[7]}} for e in CASA}
MAPPA = [{"entity_id": e[0], "entity_name": e[1], "zone": e[2], "area": e[3], "room": e[4], "visible": e[5]}
         for e in CASA if e[4] is not None]
RISERVATE = ("Porta Box", "Centrale", "Portoncino", "Blindata", "Movimento", "Antifurto", "Livello assenza",
             "Modalità casa", "rientro", "Sospensione", "PIR", "Battery", "Microonde Porta")


def leggi(riconosciuto=True, **k):
    return cs.leggi(STATI, MAPPA, riconosciuto=riconosciuto, **k)


def righe(riconosciuto=True, **k):
    return leggi(riconosciuto, **k).get("righe", [])


class LeggiTest(unittest.TestCase):
    def test_temperatura_di_una_stanza(self):
        out = leggi(cosa="temperatura", stanza="camera")
        self.assertEqual((out["righe"], out["dove"]), (["Camera temperature: 21,5 °C"], "Camera"))

    def test_la_stanza_detta_dentro_il_nome(self):
        for k in ({"nome": "luce cucina"}, {"nome": "luce della cucina"}, {"nome": "luce cucina", "stanza": "cucina"}):
            self.assertEqual(righe(cosa="luci", **k), ["Frigo (Cucina): spenta"], k)
        self.assertEqual(leggi(cosa="temperatura", stanza="nello studio")["dove"], "Studio")
        for k in ({"nome": "luci piscina"}, {"stanza": "piscina"}):
            self.assertIn("Luci Piscina (Giardino): accesa", righe(cosa="luci", **k), k)

    def test_luci_accese_vale_tutte_le_luci(self):
        self.assertEqual(righe(cosa="luci", nome="luci accese"), righe(cosa="luci"))
        self.assertEqual(righe(cosa="tutto", nome="luci"), righe(cosa="luci"))

    def test_meteo_non_e_un_contatore(self):
        self.assertEqual(righe(cosa="tutto", nome="meteo"), ["Meteo: pioggia, 8,2 °C, umidità 90%"])

    def test_dove_non_c_e_un_sensore_vale_il_clima(self):
        self.assertEqual(righe(cosa="temperatura", stanza="pergotenda"),
                         ["Fan coil Pergotenda: in raffrescamento, temperatura 24 °C, obiettivo 23 °C"])

    def test_fuori(self):
        r = righe(cosa="temperatura", stanza="fuori")
        self.assertEqual(set(r), {"Sonda Esterna Temperatura (Giardino): 0 °C", "Meteo: pioggia, 8,2 °C, umidità 90%"})

    def test_fuori_prima_la_sonda_che_concorda_con_le_altre(self):
        def prima(**sonde):
            stati = {f"sensor.{k}": {"state": v, "attributes": {"friendly_name": f"Sonda esterna {k}", **_T}}
                     for k, v in sonde.items()}
            stati["weather.casa"] = {"state": "sunny", "attributes": {"friendly_name": "Meteo", "temperature": 8.6}}
            mappa = [{"entity_id": e, "entity_name": x["attributes"]["friendly_name"], "zone": "Terra",
                      "area": "Giardino", "room": "Giardino", "visible": 1} for e, x in stati.items()]
            return cs.leggi(stati, mappa, cosa="temperatura", stanza="fuori", riconosciuto=True)["righe"]
        self.assertIn("8,4", prima(a="13.3", b="8.4")[0])      # la "a" sta al riparo
        self.assertIn("8,4", prima(a="8.4", b="13.3")[0])
        self.assertIn("8,4", prima(a="unavailable", b="8.4")[0])
        for k in ({"nome": "temperatura esterna"}, {"stanza": "in giardino"}, {"nome": "fuori"}):
            self.assertEqual(righe(cosa="temperatura", **k), righe(cosa="temperatura", stanza="fuori"), k)

    def test_sinonimi_zone_e_storpiature(self):
        for detto in ("soggiorno", "Salòtto", "il salotto", "salone"):
            self.assertEqual(leggi(cosa="tapparelle", stanza=detto).get("righe"), ["Tapparella Salotto: aperta al 40%"],
                             detto)
        self.assertEqual(leggi(cosa="prese", stanza="dependance")["righe"], ["Presa Lavatrice (Lavanderia): acceso"])
        for detto in ("la camera", "in camera", "nella camera"):
            self.assertEqual(leggi(cosa="temperatura", stanza=detto)["dove"], "Camera", detto)
        self.assertEqual(righe(cosa="temperatura", stanza="bagno"), ["Bagno Camera temperature: 23 °C"])

    def test_il_piano_vince_sull_area_con_lo_stesso_nome(self):
        r = " ".join(righe(cosa="temperatura", stanza="notte"))      # l'area "Notte" ha solo scale e studio
        self.assertIn("Camera temperature", r)

    def test_la_sonda_vince_sul_termostato(self):
        self.assertEqual(righe(cosa="temperatura", stanza="studio"), ["Sonda Studio Temperatura: 22,5 °C"])

    def test_nomi_di_tutti_i_giorni(self):
        self.assertEqual(righe(cosa="temperatura", nome="pompa di calore"), ["MAXA Temperatura esterna: 1 °C"])
        self.assertEqual(righe(cosa="tutto", nome="robot"), ["Filippo (Salotto): sta pulendo"])
        self.assertEqual(righe(cosa="consumi", nome="totale")[0], "Casa Potenza Istantanea: 300 W")
        self.assertEqual(righe(cosa="clima", nome="riscaldamento"), righe(cosa="clima"))

    def test_la_porta_non_e_quella_del_microonde(self):
        for nome in ("porta", "la porta d'ingresso"):
            r = righe(cosa="sicurezza", nome=nome)
            self.assertIn("Sensore Blindata (Salotto): aperto", r)
            self.assertNotIn("Microonde", " ".join(r))

    def test_programmi_e_orari_in_italiano(self):
        r = righe(cosa="tutto", nome="lavatrice")
        self.assertIn("Lavatrice Stato attuale (Lavanderia): in centrifuga", r)
        self.assertIn("Lavatrice Tempo rimanente (Lavanderia): il 1/7/2020 alle 23:40", r)   # ora di Roma

    def test_un_altro_tipo_si_dice(self):
        out = leggi(cosa="consumi", nome="cisterna")
        self.assertEqual(out["righe"], ["Cisterna Acqua disponibile: 678 L"])
        self.assertIn("consumi", out["nota"])

    def test_altra_casa(self):
        case = [SimpleNamespace(id="casa1", name="CASA Mare", city="Napoli", keywords=["mare"]),
                SimpleNamespace(id="monti20", name="Monti20", city="Milano", keywords=[])]
        for testo in ("salotto a Milano", "fuori ai Monti", "monti"):
            self.assertEqual(cs.altra_casa(testo, "casa1", case).id, "monti20", testo)
        for testo in ("salotto", "", "salotto a Napoli", "casa", "montingegnoli"):
            self.assertIsNone(cs.altra_casa(testo, "casa1", case), testo)

    def test_clima_con_obiettivo_dal_setpoint(self):
        self.assertEqual(righe(cosa="clima", stanza="camera"),
                         ["Clima Camera: in riscaldamento, temperatura 21,5 °C, obiettivo 22,5 °C, sta scaldando"])

    def test_luci_di_tutta_la_casa(self):
        self.assertEqual(righe(cosa="luci", stanza="tutta la casa"),
                         ["Luce Camera: accesa al 50%", "Luci Piscina (Giardino): accesa", "Luce Scale: non raggiungibile",
                          "Tutte le altre luci sono spente (2): Divano, Frigo"])

    def test_consumi_prima_il_totale(self):
        self.assertEqual(righe(cosa="consumi"), ["Casa Potenza Istantanea: 300 W", "Pompa Potenza: 2946 W", "Meter Power: 55 W"])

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
        self.assertEqual(leggi(cosa="temperatura", stanza="mansarda")["motivo"], "stanza")
        # la stanza c'è, la lettura no: si dice, senza ripiegare su un'altra stanza o un contatore
        self.assertEqual(leggi(cosa="temperatura", stanza="lavanderia")["motivo"], "vuoto")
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
                           "assenza", "modalità", "sala", "sensore", "rientro", "sospensione", "pir", "villa",
                           "telefono", "porta", "microonde")]
        for k in prove:
            testo = " ".join(righe(False, **k))
            for vietata in RISERVATE:
                self.assertNotIn(vietata, testo, k)

    def test_a_uno_sconosciuto_si_dice_che_e_riservato(self):
        # "vuoto" manderebbe Gemini a chiederlo a Hermes
        for nome in ("antifurto", "allarme", "serratura", "cancello", "telecamere", "porta", "porta del box"):
            self.assertEqual(leggi(False, cosa="tutto", nome=nome)["motivo"], "riservato", nome)
        self.assertEqual(righe(False, cosa="tutto", nome="cisterna"), [])      # nel test non ha classe
        self.assertTrue(righe(False, cosa="luci", stanza="camera"))

    def test_una_persona_riconosciuta_si(self):
        r = " | ".join(righe(cosa="sicurezza"))
        for attesa in ("Centrale: inserito", "Portoncino (Salotto): aperta", "Porta Box: aperta",
                       "Sensore Blindata (Salotto): aperto", "Sala Movimento (Salotto): movimento rilevato"):
            self.assertIn(attesa, r)

    def test_l_allarme_e_la_centrale_non_le_porte(self):
        for k in ({"cosa": "sicurezza", "nome": "allarme"}, {"cosa": "tutto", "nome": "allarme inserito"},
                  {"cosa": "sicurezza", "nome": "antifurto", "stanza": "casa"}):
            r = righe(**k)
            self.assertEqual(r[0], "Centrale: inserito", k)
            self.assertNotIn("Sensore Blindata", " | ".join(r), k)

    def test_porte_e_finestre(self):
        for nome in ("finestre", "porte aperte", "le porte"):
            r = " | ".join(righe(cosa="sicurezza", nome=nome))
            self.assertIn("Sensore Blindata (Salotto): aperto", r, nome)
            self.assertNotIn("Tapparella", r, nome)
        # lì non ce n'è: le altre si dicono, ma non come se fossero lì
        out = leggi(cosa="sicurezza", nome="porta dello studio")
        self.assertTrue(out["nota"].startswith(cs.ALTROVE))
        self.assertNotIn("dove", out)
        for k in ({"nome": "finestre"}, {"stanza": "vetrata"}, {"stanza": "porta ingresso"}):
            self.assertEqual(leggi(False, cosa="tutto", **k)["motivo"], "riservato", k)

    def test_nessuno_legge_pin_posizione_o_telecamere(self):
        for k in ({"nome": "pin antifurto"}, {"nome": "Tizio"}, {"nome": "telefono di tizio"}, {"nome": "cam salotto"},
                  {"nome": "location"}, {"nome": "telefono"}, {"nome": "ssid"},
                  {"stanza": "salotto"}):
            testo = str(leggi(**k))
            for vietato in ("1234", "'home'", ": home", "segreto", "Via Finta", "RETE", "Cam Salotto"):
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

    def test_l_altra_casa_non_si_legge_con_i_dati_di_questa(self):
        m, prima = self.main, self.main.get_all_locations
        m.get_all_locations = lambda *a: [SimpleNamespace(id="casa_b", name="B", city="Napoli", keywords=[]),
                                          SimpleNamespace(id="casa_a", name="A", city="Milano", keywords=[])]
        try:
            out, lette = self.chiama(sessione=self.sessione("Marco"), call_id="L1", cosa="luci", stanza="camera a Milano")
        finally:
            m.get_all_locations = prima
        self.assertEqual((out["motivo"], lette), ("altra_casa", []))

    def test_home_assistant_spento_o_lento(self):
        for stati in ({}, "lento"):
            self.assertEqual(self.chiama(stati=stati, speaker="Marco", cosa="luci")[0]["motivo"], "offline")


if __name__ == "__main__":
    unittest.main()
