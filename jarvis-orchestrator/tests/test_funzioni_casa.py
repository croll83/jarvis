"""Funzioni oltre on/off (12/11/2026): clima, deumidificatore, robot, lame, antifurto, TV.

Gli attributi delle entita' sono quelli veri letti da HA (Wagmi/Albani) il 12/11/2026.

  docker run --rm --network none -e REDIS_URL=redis://127.0.0.1:1/0 -e JARVIS_MEMORY_TOKEN=test \
    -e JARVIS_MEMORY_URL=http://127.0.0.1:1 -v $PWD/jarvis-orchestrator/tests:/app/tests:ro \
    jarvis-orchestrator:stt-test python -m unittest -v tests.test_funzioni_casa
"""
import asyncio
import unittest

from tests.test_voice_command import Fakes  # noqa: E402  (imposta l'ambiente)

import database  # noqa: E402
import funzioni_casa as fc  # noqa: E402
import main  # noqa: E402

MARCO = database.get_user_by_name("Marco")
DEV = "ATOMFUNZ01"

SETECNA = {"hvac_modes": ["heat", "cool", "off"], "min_temp": 15, "max_temp": 30,
           "preset_modes": ["none", "forced off", "forced economy", "forced comfort"],
           "preset_mode": "none", "target_temp_high": 24.0, "target_temp_low": 22.0,
           "supported_features": 22, "humidity": 50.0, "min_humidity": 45, "max_humidity": 75}
INVERPAC = {"preset_modes": ["Turbo", "Smart", "Silent"], "hvac_modes": ["auto", "cool", "heat", "off"],
            "temperature": 36.0, "min_temp": 6, "max_temp": 41, "supported_features": 401}
FANCOIL = {"hvac_modes": ["off", "heat", "cool", "auto", "dry", "fan_only"],
           "fan_modes": ["auto", "low", "medium", "high"], "temperature": 25.0, "supported_features": 393}
COMFEE = {"available_modes": ["Manual", "Continuous", "Auto", "Clothes-Dry", "Shoes-Dry"],
          "min_humidity": 35, "max_humidity": 85, "supported_features": 1}
KSENIA = {"supported_features": 7, "code_format": "number", "code_arm_required": True}
KSENIA_ALBANI = {"supported_features": 3, "code_format": "number", "code_arm_required": True}
LAME = {"supported_features": 251}

STATI = {
    "climate.setecna_camera": {"state": "heat", "attributes": SETECNA},
    "climate.setecna_eco": {"state": "heat", "attributes": {**SETECNA, "preset_mode": "forced economy"}},
    "climate.inverpac": {"state": "heat", "attributes": INVERPAC},
    "climate.fan_coil_pergotenda": {"state": "heat", "attributes": FANCOIL},
    "humidifier.comfee_dependance": {"state": "on", "attributes": COMFEE},
    "vacuum.roomba_wagmi": {"state": "docked", "attributes": {"supported_features": 13116}},
    "alarm_control_panel.impianti_antifurto_bticino_panel_bt_4200_16ip": {"state": "disarmed",
                                                                           "attributes": KSENIA},
    "alarm_control_panel.ezviz_alarm": {"state": "armed_away", "attributes": {"supported_features": 3}},
    "cover.lame": {"state": "closed", "attributes": LAME},
    "cover.lame_destro": {"state": "closed", "attributes": LAME},
    "cover.lame_sinistro": {"state": "closed", "attributes": LAME},
    "remote.tv_soggiorno": {"state": "on", "attributes": {}},
    "remote.tv_camera": {"state": "off", "attributes": {}},
}


def _home(action, domain=None):
    return {"intent": "HOME_CONTROL", "confidence": 0.99,
            "payload": {"action": action, "domain": domain, "device": "x"}}


class Casa(Fakes):
    """Fakes del voice_command con HA che risponde con gli attributi veri e registra i dati."""

    def __init__(self, router_data, entity_ids=("climate.setecna_camera",)):
        super().__init__(router_data, entity_ids)
        self.calls, self.said = [], []

    def _set(self, obj, name, value):
        self._saved.setdefault((obj, name), getattr(obj, name))
        setattr(obj, name, value)

    def __enter__(self):
        super().__enter__()

        async def ha(location, domain, service, data):
            self.calls.append((domain, service, dict(data)))
            return True, None

        async def ha_bulk(location, domain, service, ids, params=None):
            for eid in ids:
                self.calls.append((domain, service, {"entity_id": eid, **(params or {})}))
            return True, None

        async def get_state(location, eid):
            return STATI.get(eid, {"state": "on", "attributes": {}})

        async def states_bulk(location, ids):
            return {e: STATI.get(e, {"state": "on", "attributes": {}}) for e in ids}

        async def deliver(text, context, sound_type=None):
            self.said.append(text)

        self._set(main, "call_hass_service", ha)
        self._set(main, "call_hass_service_bulk", ha_bulk)
        self._set(main.multi_ha, "get_state", get_state)
        self._set(main.multi_ha, "get_states_bulk", states_bulk)
        self._set(main, "deliver_final_response", deliver)
        self._set(main, "_resolve_home_control_target", lambda *a, **k: {
            "mode": "single" if len(self.entity_ids) == 1 else "bulk",
            "entity_ids": list(self.entity_ids), "description": "bersaglio"})
        main._l3_confirm_pending.clear()
        return self


def turn(text, source="AtomS3R", room="Unknown"):
    ctx = {"source": source, "room": room, "mic_id": DEV, "device_id": DEV, "location": "albani20",
           "device_config": None, "chat_id": "voice", "speaker_id": MARCO.id,
           "speaker_name": MARCO.name, "speaker_identified": True, "is_admin": False}
    asyncio.run(main.process_jarvis_logic(text, ctx))


def _riga(entity_id, tipo, nome, stanza):
    conn = database._get_conn()
    conn.execute("DELETE FROM entity_maps WHERE location_id='albani20' AND entity_id=?", (entity_id,))
    conn.execute("INSERT INTO entity_maps (location_id, zone, area, room, entity_type, entity_name, entity_id,"
                 " visible) VALUES ('albani20', 'Piano', 'Zona', ?, ?, ?, ?, 1)", (stanza, tipo, nome, entity_id))
    conn.commit()
    conn.close()


_riga("alarm_control_panel.ezviz_alarm", "alarm_control_panel", "EZVIZ Alarm", "Impianti")
_riga("alarm_control_panel.impianti_antifurto_bticino_panel_bt_4200_16ip", "alarm_control_panel",
      "Centrale Antifurto", "Impianti")
_riga("remote.tv_soggiorno", "remote", "TV Soggiorno", "Soggiorno")
_riga("remote.tv_camera", "remote", "TV Camera", "Camera")


class Clima(unittest.TestCase):
    def test_preset_comfort_on_setecna(self):
        with Casa(_home("set_hvac_mode", "climate")) as f:
            turn("metti il salotto in comfort")
        self.assertEqual(f.calls, [("climate", "set_preset_mode",
                                    {"entity_id": "climate.setecna_camera", "preset_mode": "forced comfort"})])
        # sui device voce un comando riuscito suona il segnale rapido; la frase serve agli altri canali
        r = fc.raffina("metti il salotto in comfort", "set_hvac_mode", ["climate.setecna_camera"],
                       {"climate.setecna_camera": STATI["climate.setecna_camera"]})
        self.assertEqual(r.frase, "Imposto comfort.")

    def test_preset_names_follow_the_entity(self):
        self.assertEqual(fc.preset_dal_testo("piscina in modalita silenziosa", INVERPAC["preset_modes"]), "Silent")
        self.assertEqual(fc.preset_dal_testo("metti la camera in economy", SETECNA["preset_modes"]), "forced economy")
        self.assertEqual(fc.preset_dal_testo("torna al programma automatico", SETECNA["preset_modes"]), "none")
        self.assertIsNone(fc.preset_dal_testo("accendi la luce", SETECNA["preset_modes"]))

    def test_temperature_on_a_range_zone_sets_comfort_or_economy(self):
        with Casa(_home("set_temperature", "climate")) as f:
            turn("metti 25 gradi in camera")
        self.assertEqual(f.calls, [("climate", "set_temperature", {
            "entity_id": "climate.setecna_camera", "target_temp_low": 22.0, "target_temp_high": 25.0})])
        self.assertEqual(fc.dati_temperatura(STATI["climate.setecna_eco"]["attributes"], 21),
                         {"target_temp_low": 21, "target_temp_high": 24.0})
        self.assertEqual(fc.dati_temperatura(SETECNA, 20), {"target_temp_low": 20, "target_temp_high": 20})
        self.assertEqual(fc.dati_temperatura(INVERPAC, 30), {"temperature": 30})

    def test_relative_temperature(self):
        with Casa(_home("set_temperature", "climate")) as f:
            turn("alza la temperatura della camera di 2 gradi")
        self.assertEqual(f.calls[0][2]["target_temp_high"], 26.0)

    def test_off_on_a_zone_without_turn_off(self):
        with Casa(_home("turn_off", "climate")) as f:
            turn("spegni il riscaldamento in camera")
        self.assertEqual(f.calls, [("climate", "set_hvac_mode",
                                    {"entity_id": "climate.setecna_camera", "hvac_mode": "off"})])

    def test_fan_mode(self):
        with Casa(_home("turn_on", "climate"), ["climate.fan_coil_pergotenda"]) as f:
            turn("metti la ventola del fan coil al massimo")
        self.assertEqual(f.calls, [("climate", "set_fan_mode",
                                    {"entity_id": "climate.fan_coil_pergotenda", "fan_mode": "high"})])

    def test_humidity_on_setecna(self):
        with Casa(_home("set_temperature", "climate")) as f:
            turn("imposta l'umidità della camera al 55%")
        self.assertEqual(f.calls, [("climate", "set_humidity",
                                    {"entity_id": "climate.setecna_camera", "humidity": 55})])


class Deumidificatore(unittest.TestCase):
    def test_humidity_is_not_a_brightness(self):
        with Casa(_home("turn_on", "humidifier"), ["humidifier.comfee_dependance"]) as f:
            turn("metti il deumidificatore al 50%")
        self.assertEqual(f.calls, [("humidifier", "set_humidity",
                                    {"entity_id": "humidifier.comfee_dependance", "humidity": 50})])

    def test_mode(self):
        with Casa(_home("turn_on", "humidifier"), ["humidifier.comfee_dependance"]) as f:
            turn("deumidificatore in modalità asciuga panni")
        self.assertEqual(f.calls[0][1:], ("set_mode", {"entity_id": "humidifier.comfee_dependance",
                                                        "mode": "Clothes-Dry"}))


class Robot(unittest.TestCase):
    def test_start_and_base(self):
        for testo, servizio in (("avvia il roomba", "start"), ("fai partire il robot", "start"),
                                ("manda il roomba alla base", "return_to_base"),
                                ("spegni il roomba", "return_to_base"), ("metti in pausa il roomba", "pause"),
                                ("ferma il roomba", "stop")):
            with Casa(_home("turn_on", "vacuum"), ["vacuum.roomba_wagmi"]) as f:
                turn(testo, room="Salotto")
            self.assertEqual(f.calls, [("vacuum", servizio, {"entity_id": "vacuum.roomba_wagmi"})], testo)


class Lame(unittest.TestCase):
    def test_pergotenda_uses_the_script_once_after_confirmation(self):
        with Casa(_home("open_cover", "cover"), ["cover.lame_destro", "cover.lame_sinistro"]) as f:
            turn("inclina le lame della pergotenda a 45 gradi")
            self.assertEqual(f.calls, [])
            self.assertIn("confermi", f.said[-1].lower())
            turn("sì")
        self.assertEqual(f.calls, [("script", "turn_on", {"entity_id": "script.lamelle_45"})])

    def test_veranda_presets_and_nearest_point(self):
        self.assertEqual(fc.chiamate("cover", "set_cover_tilt_position", "cover.lame", {}, {"gradi": 90}),
                         [("cover", "set_cover_tilt_position", {"entity_id": "cover.lame", "tilt_position": 66})])
        self.assertEqual(fc.gradi_lame("orienta le lame a 40 gradi"), 45)
        self.assertEqual(fc.gradi_lame("lame a 100 gradi"), 90)
        self.assertIsNone(fc.gradi_lame("apri le lame"))
        self.assertIsNone(fc.gradi_lame("metti 22 gradi in camera"))


class Antifurto(unittest.TestCase):
    def test_words(self):
        for testo, atteso in (("inserisci l'antifurto", "alarm_arm_away"), ("attiva l'allarme", "alarm_arm_away"),
                              ("Jarvis, inserisci l'antifurto.", "alarm_arm_away"),
                              ("puoi disattivare l'allarme", "alarm_disarm"),
                              ("disinserisci l'antifurto", "alarm_disarm"), ("disattiva l'allarme", "alarm_disarm"),
                              ("inserisci l'antifurto perimetrale", "alarm_arm_home"),
                              ("attiva l'antifurto per la notte", "alarm_arm_night"),
                              ("metti un allarme alle 7", None), ("l'antifurto è inserito?", None),
                              ("attiva l'allarme delle telecamere", None), ("accendi la luce", None),
                              # review del 12/11/2026: verbo di un'altra frase, negazioni, sveglie, stati
                              ("inserisci l'antifurto e spegni le luci", None),
                              ("spegni le luci e inserisci l'antifurto", None),
                              ("non disinserire l'antifurto", None), ("non inserire l'antifurto", None),
                              ("metti a tacere l'allarme", None), ("l'allarme si è attivato", None),
                              ("l'antifurto è inserito", None), ("attiva l'allarme delle 7", None),
                              ("metti un allarme per le 7", None), ("attiva l'allarme di domattina", None),
                              ("è attivo l'antifurto", None), ("togli la zona garage dall'antifurto", None),
                              ("disattiva l'allarme del telefono", None)):
            self.assertEqual(fc.comando_antifurto(testo), atteso, testo)

    def test_arm_asks_then_runs_the_pin_script_on_the_central(self):
        with Casa({"intent": "AI_AGENT", "confidence": 0.1, "payload": {}}) as f:
            turn("inserisci l'antifurto")
            self.assertEqual(f.calls, [])
            self.assertIn("confermi di inserire l'antifurto in totale", f.said[-1].lower())
            turn("sì")
        self.assertEqual(f.calls, [("script", "jarvis_antifurto", {
            "panel": "alarm_control_panel.impianti_antifurto_bticino_panel_bt_4200_16ip",
            "servizio": "alarm_arm_away"})])

    def test_disarm_asks_too(self):
        with Casa({"intent": "AI_AGENT", "confidence": 0.1, "payload": {}}) as f:
            turn("disattiva l'antifurto")
            turn("no")
        self.assertEqual(f.calls, [])

    def test_night_falls_back_where_unsupported(self):
        r = fc.raffina("inserisci l'antifurto per la notte", "turn_on",
                       ["alarm_control_panel.x"], {"alarm_control_panel.x": {"attributes": KSENIA_ALBANI}})
        self.assertEqual(r.azione, "alarm_arm_home")


class Telecomando(unittest.TestCase):
    def test_keys(self):
        self.assertEqual(fc.tasti_telecomando("canale successivo"), ["KEY_CHUP"])
        self.assertEqual(fc.tasti_telecomando("metti il canale 52 sulla tv"), ["KEY_5", "KEY_2", "KEY_ENTER"])
        self.assertEqual(fc.tasti_telecomando("premi home sulla tv"), ["KEY_HOME"])
        self.assertIsNone(fc.tasti_telecomando("torna indietro"))
        self.assertIsNone(fc.tasti_telecomando("accendi la tv"))
        self.assertIsNone(fc.tasti_telecomando("alza il volume della tv"))
        for t in ("ok, spegni la tv", "ok accendi la tv del soggiorno", "cosa danno sul canale 5 stasera?",
                  "dimmi la guida tv di stasera", "metti la tv su hdmi 2", "vai su rai 1 sulla tv"):
            self.assertIsNone(fc.tasti_telecomando(t), t)
        self.assertEqual(fc.tasti_telecomando("premi ok sulla tv"), ["KEY_ENTER"])

    def test_sends_to_the_tv_of_the_room(self):
        with Casa({"intent": "AI_AGENT", "confidence": 0.1, "payload": {}}) as f:
            turn("canale successivo", room="Soggiorno")
        self.assertEqual(f.calls, [("remote", "send_command", {
            "entity_id": "remote.tv_soggiorno", "command": ["KEY_CHUP"], "delay_secs": 0.4})])

    def test_tv_off_is_said_not_sent(self):
        with Casa({"intent": "AI_AGENT", "confidence": 0.1, "payload": {}}) as f:
            turn("canale successivo sulla tv della camera", room="Soggiorno")
        self.assertEqual(f.calls, [])
        self.assertIn("spenta", f.said[-1])


class Review(unittest.TestCase):
    """Difetti trovati dalla review del 12/11/2026."""

    def test_mixed_bulk_is_not_narrowed_to_the_robot_or_the_alarm(self):
        ids = ["light.sala", "vacuum.roomba_wagmi",
               "alarm_control_panel.impianti_antifurto_bticino_panel_bt_4200_16ip"]
        with Casa(_home("turn_off"), ids) as f:
            turn("spegni tutto in salotto")
        self.assertEqual(f.calls, [("light", "turn_off", {"entity_id": "light.sala"})])

    def test_delta_wins_over_a_misread_temperature(self):
        with Casa(_home("set_temperature", "climate")) as f:
            turn("alza la temperatura della camera di 1,5 gradi")
        self.assertEqual(f.calls[0][2]["target_temp_high"], 25.5)

    def test_preset_does_not_carry_other_keys(self):
        with Casa(_home("set_hvac_mode", "climate")) as f:
            turn("metti la camera in comfort a 22 gradi")
        self.assertEqual(f.calls, [("climate", "set_preset_mode",
                                    {"entity_id": "climate.setecna_camera", "preset_mode": "forced comfort"})])

    def test_bulk_preset_per_entity(self):
        with Casa(_home("set_hvac_mode", "climate"), ["climate.setecna_camera", "climate.fan_coil_pergotenda"]) as f:
            turn("metti il clima della dependance in comfort")
        self.assertEqual(f.calls, [("climate", "set_preset_mode",
                                    {"entity_id": "climate.setecna_camera", "preset_mode": "forced comfort"})])

    def test_negated_preset_goes_back_to_the_program(self):
        with Casa(_home("turn_off", "climate")) as f:
            turn("disattiva la modalità comfort in camera")
        self.assertEqual(f.calls[0][2].get("preset_mode"), "none")

    def test_turn_on_with_preset_turns_on_too(self):
        with Casa(_home("turn_on", "climate"), ["climate.inverpac"]) as f:
            turn("accendi la pompa di calore della piscina in automatico")
        self.assertEqual([c[1] for c in f.calls], ["turn_on", "set_preset_mode"])
        self.assertEqual(f.calls[1][2]["preset_mode"], "Smart")

    def test_off_with_saving_word_turns_off(self):
        with Casa(_home("turn_off", "climate")) as f:
            turn("spegni il riscaldamento in camera, risparmiamo")
        self.assertEqual(f.calls, [("climate", "set_hvac_mode",
                                    {"entity_id": "climate.setecna_camera", "hvac_mode": "off"})])

    def test_tv_number_is_not_a_brightness(self):
        with Casa({"intent": "AI_AGENT", "confidence": 0.1, "payload": {}}) as f:
            turn("metti la tv al 5", room="Soggiorno")
        self.assertEqual(f.calls, [("remote", "send_command", {
            "entity_id": "remote.tv_soggiorno", "command": ["KEY_5", "KEY_ENTER"], "delay_secs": 0.4})])

    def test_the_pin_script_is_l3_even_through_the_bulk_api(self):
        import security_levels as sl
        ok, *_ = sl.check_security("script", "turn_on", "api_tools", entity_id="script.jarvis_antifurto")
        self.assertFalse(ok)


_riga("vacuum.pergotenda_pulitore_depandance", "vacuum", "Filippo", "Pergotenda")
_riga("vacuum.roomba_wagmi", "vacuum", "Roomba WAGMI", "Salotto")
_riga("humidifier.comfee_dependance", "humidifier", "Comfee Dependance", "Sala Depandance")
_riga("cover.lame", "cover", "Lame", "Veranda")
_riga("climate.setecna_camera", "climate", "Camera", "Camera")
_riga("cover.lame_destro", "cover", "Lame Destra", "Pergotenda")
_riga("cover.lame_sinistro", "cover", "Lame Sinistra", "Pergotenda")
SILENZIO = {"intent": "SIMPLE_CHAT", "confidence": 0.9, "payload": {}, "response": "Fatto, ho acceso Filippo."}


class Regole(unittest.TestCase):
    """Frasi che sul campo (prova del 12/11/2026) il router mandava in chat, che rispondeva
    "fatto" senza fare niente: ora il bersaglio si sceglie per regola."""

    def test_robot_by_name(self):
        with Casa(SILENZIO) as f:
            turn("fai partire Filippo", room="Salotto")
        self.assertEqual(f.calls, [("vacuum", "start", {"entity_id": "vacuum.pergotenda_pulitore_depandance"})])

    def test_robot_to_base_from_the_room(self):
        with Casa(SILENZIO) as f:
            turn("manda il roomba alla base", room="Salotto")
        self.assertEqual(f.calls, [("vacuum", "return_to_base", {"entity_id": "vacuum.roomba_wagmi"})])

    def test_dehumidifier_percentage(self):
        with Casa(SILENZIO) as f:
            turn("deumidificatore al 50%")
        self.assertEqual(f.calls, [("humidifier", "set_humidity",
                                    {"entity_id": "humidifier.comfee_dependance", "humidity": 50})])

    def test_lame_by_zone(self):
        with Casa(SILENZIO) as f:
            turn("lame della veranda a 90 gradi")
            turn("sì")
        self.assertEqual(f.calls, [("cover", "set_cover_tilt_position",
                                    {"entity_id": "cover.lame", "tilt_position": 66})])

    def test_room_beats_a_name_that_contains_it(self):
        righe = [{"entity_id": "climate.a", "name": "Camera", "room": "Camera"},
                 {"entity_id": "climate.b", "name": "Bagno Camera", "room": "Bagno Camera"},
                 {"entity_id": "climate.inverpac", "name": "Inverpac Wagmi Pool Pompa di Calore Piscina",
                  "room": "Impianti"}]
        self.assertEqual(fc.scegli_bersaglio("climate", "umidità della camera al 55%", righe, None)["entity_ids"],
                         ["climate.a"])
        self.assertEqual(fc.scegli_bersaglio("climate", "metti la piscina in modalità silenziosa", righe,
                                             None)["entity_ids"], ["climate.inverpac"])
        self.assertEqual(fc.dominio_nominato("metti la piscina in modalità silenziosa"), "climate")
        self.assertIsNone(fc.dominio_nominato("metti la tv in modalità silenziosa"))
        r = fc.raffina("metti la piscina in modalità silenziosa", "turn_on", ["climate.inverpac"],
                       {"climate.inverpac": STATI["climate.inverpac"]})
        self.assertEqual(fc.chiamate("climate", r.azione, "climate.inverpac", INVERPAC, r.parametri),
                         [("climate", "set_preset_mode", {"entity_id": "climate.inverpac", "preset_mode": "Silent"})])

    def test_questions_stay_with_the_router(self):
        self.assertIsNone(main._comando_deterministico("il roomba ha finito di pulire?"))
        self.assertIsNone(main._comando_deterministico("il deumidificatore è acceso?"))

    def test_numerals(self):
        self.assertEqual(fc.delta_temperatura("alza la temperatura di un grado"), 1)
        self.assertEqual(fc.delta_temperatura("abbassa di un grado e mezzo"), -1.5)
        self.assertEqual(fc.delta_temperatura("alza di due gradi"), 2)


class Cache(unittest.TestCase):
    def test_home_control_is_never_learned(self):
        for _ in range(8):
            main.smart_cache.learn("spegni la tv di prova 123", "Fatto! spento: TV.", "HOME_CONTROL")
        self.assertIsNone(main.smart_cache.check("spegni la tv di prova 123"))


if __name__ == "__main__":
    unittest.main()
