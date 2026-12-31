"""Giro a turni davanti a Gemini (giro.py): la frase dopo la wake passa prima dalla domotica.

Regole di Marco del 30/12/2026: comando riuscito = bip e a riposo; tapparelle = "Ok, apro ..."; porte e
cancelli = conferma; non capito = una sola ripetizione; fallito = una sola riprova; il resto a Gemini.
Il device, la STT, il router e Home Assistant sono finti; process_jarvis_logic, la conferma e i
messaggi sono quelli veri.

  docker run --rm --network none -e REDIS_URL=redis://127.0.0.1:1/0 -v $PWD/jarvis-orchestrator:/src:ro \
    --entrypoint sh jarvis-orchestrator -c "cp -r /src/. /app/ && python -m unittest tests.test_giro"
"""
import asyncio
import unittest

import numpy as np

from tests.test_voice_command import Fakes  # noqa: E402  (imposta l'ambiente)
from tests.test_live_wake import DEV, MARCO, ADA, _Base  # noqa: E402

import config  # noqa: E402
import giro  # noqa: E402
import integrations  # noqa: E402
import internal_tts  # noqa: E402
import main  # noqa: E402
import ws_audio_handler as wsh  # noqa: E402

CARRABILE = "button.bticino_hometouch_unlock_door_2"
CAPS_WW = ["phrase", "relay"]


def casa(action, domain="light", conf=0.99, **payload):
    return {"intent": "HOME_CONTROL", "confidence": conf,
            "payload": {"action": action, "domain": domain, "device": "x", **payload}}


class Parole(unittest.TestCase):
    def test_conferma(self):
        for t in ("sì", "si", "Sì, confermo.", "va bene", "sì per favore", "sì apri", "confermo", "ok vai", "certo"):
            self.assertEqual(giro.risposta_conferma(t), "si", t)
        for t in ("no", "annulla", "no lascia stare", "niente", "no grazie"):
            self.assertEqual(giro.risposta_conferma(t), "no", t)
        # "ok" da solo esce anche dalla TV; una frase che aggiunge altro non e' un si' netto
        for t in ("ok", "okay", "sì ma anche la luce", "accendi la luce", "", "sì accendi pure la luce della sala",
                  "va", "bene"):
            self.assertIsNone(giro.risposta_conferma(t), t)

    def test_chiudere(self):
        for t in ("annulla", "a nulla", "niente", "Niente, grazie.", "chiudi", "chiudi la sessione", "lascia stare",
                  "no niente", "basta così", "annulla tutto", "no annulla tutto",
                  "annulla tutto grazie", "basta tutto"):
            self.assertTrue(giro.vuole_chiudere(t), t)
        for t in ("chiudi tutto", "no chiudi tutto", "chiudi la tapparella", "chiudi tutto il box", "annulla il timer", "non c'è niente in frigo",
                  "accendi la luce", "basta luce in sala"):
            self.assertFalse(giro.vuole_chiudere(t), t)

    def test_nome_in_testa(self):
        self.assertEqual(giro.senza_nome("Ciao Jarvis, accendi la luce"), "accendi la luce")
        self.assertEqual(giro.senza_nome("vis accendi la luce"), "accendi la luce")
        self.assertEqual(giro.senza_nome("Ciao Giarbis spegni i lampioni!"), "spegni i lampioni!")
        self.assertEqual(giro.senza_nome("accendi la luce"), "accendi la luce")
        self.assertEqual(giro.senza_nome("avvia esco"), "avvia esco")
        self.assertEqual(giro.senza_nome("Ciao Jarvis"), "")

    def test_frasi(self):
        f = giro.frase_azione
        self.assertEqual(f("press", [CARRABILE], "Carrabile"), "apro il cancello Carrabile")
        self.assertEqual(f("turn_on", ["button.bticino_hometouch_unlock_door_1"], "Via Roma"), "apro la porta Via Roma")
        self.assertEqual(f("open_cover", ["cover.x_garage"], "Porta Box"), "apro la porta Box")
        self.assertEqual(f("open_cover", ["cover.x_garage"], "1 cover in Box"), "apro la porta Box")
        self.assertEqual(f("close_cover", ["cover.tapparella_camera"], "Tapparella Camera"), "chiudo la tapparella Camera")
        self.assertEqual(f("open", ["cover.tapparella_a", "cover.tapparella_b"], "2 cover in Camera, Cucina"),
                         "apro 2 tapparelle Camera, Cucina")
        tutte = ["cover.a", "cover.b", "cover.smart_garage_door_1_garage"]
        needs = {"action": "open_cover", "entity_ids": tutte, "l3_entity_ids": tutte[2:]}
        self.assertEqual(f("open_cover", tutte, "3 cover in Box, Camera, Sala (compresi: smart garage door 1 garage)"),
                         "apro 2 tapparelle")
        self.assertEqual(giro.anche_protetti(needs), ", e anche la porta del box")
        self.assertEqual(giro.anche_protetti({"entity_ids": tutte[2:], "l3_entity_ids": tutte[2:]}), "")
        lame = ["cover.lame_destra", "cover.lame_sinistra"]
        self.assertEqual(giro.anche_protetti({"entity_ids": lame, "l3_entity_ids": lame}), "")
        self.assertEqual(f("turn_on", ["script.lamelle_30"], "Lame Pergotenda - 30°"), "porto le lame Pergotenda a 30 gradi")
        self.assertEqual(f("turn_on", ["script.rientro_a_casa"], "lo scenario Rientro a casa"),
                         "avvio lo scenario Rientro a casa")
        self.assertEqual(f("alarm_arm_away", ["alarm_control_panel.x"], "l'antifurto"), "inserisco l'antifurto in totale")
        self.assertEqual(f("alarm_disarm", ["alarm_control_panel.x"], "l'antifurto"), "disinserisco l'antifurto")

    def test_interruttore(self):
        salvati = (config.GIRO_A_TURNI, config.GIRO_ESCLUSI)
        try:
            for valore, atteso in (("off", False), ("", False), ("all", True), (DEV.lower(), True), ("ALTRO", False)):
                config.GIRO_A_TURNI = valore
                self.assertEqual(giro.attivo(DEV), atteso, valore)
            config.GIRO_A_TURNI, config.GIRO_ESCLUSI = "all", {DEV}
            self.assertFalse(giro.attivo(DEV))
            self.assertTrue(giro.attivo(DEV, {"phrase"}))
        finally:
            config.GIRO_A_TURNI, config.GIRO_ESCLUSI = salvati


class Ascolto(unittest.TestCase):
    """I tempi dell'ascolto, con un VAD finto: 1 = voce, 0 = silenzio, un valore ogni 32 ms."""

    def ascolta(self, voce, limiti, coda=None):
        vecchio = wsh._new_vad_instance
        it = iter(voce)
        wsh._new_vad_instance = lambda: (lambda _chunk: next(it, 0.0))
        try:
            s = wsh.WsAudioSession(DEV, None, codec="pcm")
        finally:
            wsh._new_vad_instance = vecchio
        s.imponi(limiti, coda)
        for i in range(len(voce)):
            if s.process_audio(np.full(512, 0.1, dtype=np.float32)):
                return s, (i + 1) * 32
        return s, None

    def test_nessuno_parla(self):
        s, ms = self.ascolta([0] * 100, giro.Limiti(1000, 7000))
        self.assertEqual(s.fine, "silenzio")
        self.assertTrue(1000 <= ms <= 1040, ms)

    def test_chi_comincia_in_tempo_viene_ascoltato_fino_in_fondo(self):
        s, _ = self.ascolta([0] * 29 + [1] * 40 + [0] * 40, giro.Limiti(1000, 7000))
        self.assertEqual((s.fine, s.voce_dopo_ms), ("frase", 928))

    def test_un_colpo_non_e_una_voce(self):
        s, ms = self.ascolta([0] * 30 + [1] * 3 + [0] * 100, giro.Limiti(1000, 7000))
        self.assertEqual(s.fine, "silenzio")
        self.assertLess(ms, 1600)

    def test_la_tv_non_finisce_mai(self):
        s, ms = self.ascolta([1] * 400, giro.Limiti(1000, 7000))
        self.assertEqual(s.fine, "tetto")
        self.assertLess(ms, 7100)

    def test_se_la_rete_si_ferma_vale_l_orologio(self):
        def ferma(voce, secondi_fa, audio_fa=None):
            s, _ = self.ascolta(voce, giro.Limiti(2500, 7000))
            s._created_at -= secondi_fa
            s._last_audio_at = None if audio_fa is None else wsh.time.time() - audio_fa
            return s, s.rete_ferma(500, 2000, 3000)
        self.assertIsNone(ferma([], 2.8)[1])
        self.assertEqual(ferma([], 3.1)[1], "silenzio", "mai arrivato niente")
        self.assertEqual(ferma([0] * 20, 3.1, 0.6)[1], "silenzio", "arrivava e si e' fermato")
        self.assertIsNone(ferma([0] * 50, 3.1, 0.0)[1], "microfono partito tardi: l'audio scorre")
        self.assertEqual(ferma([0] * 50, 5.6, 0.0)[1], "silenzio", "a singhiozzo")
        self.assertIsNone(ferma([1] * 40, 9, 1.0)[1], "sta parlando")
        self.assertEqual(ferma([1] * 40, 9, 2.1)[1], "audio fermo")
        self.assertEqual(ferma([1] * 40, 10.1, 0.1)[1], "tetto", "a singhiozzo mentre parla")
        self.assertIsNone(ferma([1] * 40 + [0] * 80, 11, 9)[1], "la frase e' gia' finita")
        s, _ = ferma([], 9)
        s._closed = True
        self.assertIsNone(s.rete_ferma(500, 2000, 3000))

    def test_un_si_secco_si_sente_solo_nella_conferma(self):
        voce = [0] * 20 + [1] * 5 + [0] * 200
        self.assertEqual(self.ascolta(voce, giro.Limiti(6000, 6000, 120))[0].fine, "frase")
        self.assertEqual(self.ascolta(voce, giro.Limiti(6000))[0].fine, "silenzio")

    def test_la_prima_sillaba_viene_dal_preroll(self):
        coda = (np.ones(4800, dtype=np.int16) * 1000).tobytes()
        sentito = []

        async def prova(voce):
            s, _ = self.ascolta(voce, giro.Limiti(1000, 7000), coda)

            async def consegna(_d, pcm):
                sentito.append(len(pcm) // 2)
            s.on_speech_complete = consegna
            await s.deliver_speech()
        asyncio.run(prova([1] * 20 + [0] * 30))
        asyncio.run(prova([0] * 10 + [1] * 20 + [0] * 30))
        self.assertEqual(sentito[0] % 512, 4800 % 512)
        self.assertEqual(sentito[1] % 512, 0)


class _ConGiro(_Base):
    """Dal live_start (o dall'audio_start) alla fine, con i messaggi veri verso il device."""

    async def asyncSetUp(self):
        await super().asyncSetUp()
        self.detto, self.bip, self.testi, self.hermes = [], [], [], []
        self.chi = MARCO
        self._extra = [(o, n, getattr(o, n)) for o, n in (
            (main, "transcribe_audio"), (main, "normalize_stt_text"), (main, "build_speaker_context"),
            (main, "restore_speaker"), (main, "_handle_ai_agent_voice"), (main, "watch_scenario_run"),
            (internal_tts, "speak_to_device"), (internal_tts, "suona_bip"), (config, "GIRO_A_TURNI"),
            (config, "GIRO_ESCLUSI"), (main, "_hub_messaggio"), (config, "GIRO_ATTESA_VOCE_MS"),
            (config, "GIRO_MARGINE_RETE_MS"), (wsh, "_new_vad_instance"), (giro, "GIRO_FERMO_S"))]
        wsh._new_vad_instance = lambda: (lambda _c: 0.0)

        async def stt(_pcm):
            t = self.testi.pop(0)
            return integrations.SttResult(integrations.STT_OK if t else integrations.STT_NO_SPEECH, t or "")

        async def uguale(t):
            return t

        async def niente(*_a, **_k):
            return {"status": "none"}

        async def hermes(text, context, hint="", **_k):
            if context.get("_capture") is not None:
                context["_capture"]["not_handled"] = "ai_agent"
                return
            self.hermes.append(text)

        async def parla(text, dev):
            self.detto.append(text)
            return True, 0.0

        async def suona(dev, bluetooth=False):
            self.bip.append(bluetooth)
            return True

        self.hub = []

        async def hub(msg, dopo=None):
            if dopo is not None:
                await asyncio.wait({dopo})
            self.hub.append(msg)
        main._hub_messaggio = hub

        def voce(_audio, _tipo, **_k):
            u = main.get_user_by_id(self.chi) if self.chi else None
            return {"speaker_id": self.chi, "speaker_name": u.name if u else "Sconosciuto", "is_admin": False,
                    "speaker_identified": bool(u), "identification_method": "voice"}
        main.transcribe_audio, main.normalize_stt_text, main.build_speaker_context = stt, uguale, voce
        main.restore_speaker, main._handle_ai_agent_voice, main.watch_scenario_run = niente, hermes, niente
        internal_tts.speak_to_device, internal_tts.suona_bip = parla, suona
        config.GIRO_A_TURNI, config.GIRO_ESCLUSI = "all", set()
        self.cfg[DEV] = self.make_cfg(use_internal_speaker=True)
        giro._giri.clear()

    async def asyncTearDown(self):
        giro._giri.clear()
        for o, n, v in self._extra:
            setattr(o, n, v)
        await super().asyncTearDown()

    # -- il device --
    async def wake(self, caps=CAPS_WW, trigger="wake"):
        self.compito = asyncio.create_task(self.live_start(trigger=trigger, caps=list(caps)))
        for _ in range(200):
            if self.ws.of("live_listen") or self.compito.done():
                break
            await asyncio.sleep(0.005)

    async def dice(self, testo):
        """Fine della frase: come il loop WS, che chiama la callback e chiude la sessione audio."""
        self.testi.append(testo)
        conn = wsh._persistent_connections[DEV]
        wsh.open_turn(DEV)
        await main._process_ws_audio(DEV, b"\x01\x00" * 16000)
        conn.end_audio_session()
        await self.fermo()

    async def tace(self, motivo="silenzio"):
        conn = wsh._persistent_connections[DEV]
        conn.end_audio_session()
        prima = len(self.ws.of("speech_end"))
        davanti = giro.corrente(DEV).davanti
        await wsh._ascolto_vuoto(conn, motivo)
        await self.fermo()
        if not davanti:
            # Senza speech_end l'Atom resta in ascolto e ignora trigger_listen e tts_done
            self.assertEqual(len(self.ws.of("speech_end")), prima + 1)

    async def apre_il_microfono(self):
        """Il device risponde al trigger_listen (o al dito) con audio_start."""
        limiti = giro.su_audio_start(DEV)
        conn = wsh._persistent_connections[DEV]
        s = conn.start_audio_session("opus" if wsh._OPUS_AVAILABLE else "pcm")
        if limiti:
            s.imponi(limiti)
        return limiti

    async def fermo(self):
        for _ in range(600):
            if not [t for t in giro._task if not t.done() and "_scade" not in repr(t)
                    and "_sorveglia" not in repr(t)]:
                break
            await asyncio.sleep(0.005)
        if getattr(self, "compito", None) and giro.corrente(DEV) is None:
            await asyncio.wait({self.compito}, timeout=1)

    def tipi(self):
        """I messaggi al device senza la trascrizione per lo schermo."""
        return [t for t in self.ws.types() if t != "transcript"]

    def aperta(self):
        return self.ws.of("live_session_start")


class Giro(_ConGiro):
    # -- comandi --
    async def test_luce_bip_e_a_riposo(self):
        with Fakes(casa("turn_on")) as f:
            await self.wake()
            await self.dice("accendi la luce balcone")
        self.assertEqual(f.ha_calls, [("light", "turn_on", "light.balcone_esterno")])
        self.assertEqual((self.detto, self.bip), ([], [False]))
        self.assertEqual(self.tipi(), ["live_listen", "phrase_turn", "tts_done"])
        self.assertEqual(main._live_sessions, {})
        self.assertIsNone(giro.corrente(DEV))
        self.assertFalse(wsh.is_turn_open(DEV))

    async def test_il_peer_esce_dall_attesa_prima_dell_azione(self):
        ordine = []
        with Fakes(casa("turn_on")) as f:
            async def ha(_l, d, s, data):
                ordine.append(self.tipi()[-1])
                return True, None
            main.call_hass_service = ha
            await self.wake()
            await self.dice("accendi la luce balcone")
            del f
        self.assertEqual(ordine, ["phrase_turn"])

    async def test_tapparella_senza_conferma_ma_detta(self):
        with Fakes(casa("close_cover", "cover"), ["cover.tapparella_camera"]) as f:
            main._resolve_home_control_target = lambda *a, **k: {
                "mode": "single", "entity_ids": ["cover.tapparella_camera"], "description": "Tapparella Camera"}
            await self.wake()
            await self.dice("chiudi la tapparella camera")
        self.assertEqual(f.ha_calls, [("cover", "close_cover", "cover.tapparella_camera")])
        self.assertEqual((self.detto, self.bip), (["Ok, chiudo la tapparella Camera."], []))

    def cancello(self):
        f = Fakes(casa("press", "button"), [CARRABILE])
        f.__enter__()
        main._resolve_home_control_target = lambda *a, **k: {
            "mode": "single", "entity_ids": [CARRABILE], "description": "Carrabile"}
        self.addCleanup(f.__exit__)
        return f

    async def test_cancello_conferma_si_e_bip(self):
        f = self.cancello()
        await self.wake()
        await self.dice("apri il carrabile")
        self.assertEqual(f.ha_calls, [])
        self.assertEqual(self.detto, ["Apro il cancello Carrabile, confermi?"])
        self.assertEqual(self.tipi(), ["live_listen", "phrase_turn", "trigger_listen"])
        limiti = await self.apre_il_microfono()
        self.assertEqual((limiti.attesa_voce_ms, limiti.parlato_min_ms), (config.GIRO_ATTESA_RISPOSTA_MS, 120))
        await self.dice("sì")
        self.assertEqual(f.ha_calls, [("button", "press", CARRABILE)])
        self.assertEqual((len(self.detto), self.bip), (1, [False]))
        self.assertEqual(self.tipi()[-1], "tts_done")

    async def test_cancello_senza_risposta_un_sollecito_e_poi_a_riposo(self):
        f = self.cancello()
        await self.wake()
        await self.dice("apri il carrabile")
        await self.apre_il_microfono()
        await self.tace()
        self.assertEqual(self.detto[-1], "Sto aspettando la tua conferma.")
        self.assertEqual(self.tipi()[-1], "trigger_listen")
        await self.apre_il_microfono()
        await self.dice("ma guarda che bella giornata")
        self.assertEqual((f.ha_calls, len(self.detto), self.bip), ([], 2, []))
        self.assertEqual(self.tipi()[-1], "tts_done")
        self.assertEqual(self.aperta(), [], "mai a Gemini")
        self.assertIsNone(giro.corrente(DEV))

    async def test_cancello_no(self):
        f = self.cancello()
        await self.wake()
        await self.dice("apri il carrabile")
        await self.apre_il_microfono()
        await self.dice("no")
        self.assertEqual((f.ha_calls, self.detto[-1]), ([], "Ok, annullato."))

    async def test_il_si_di_un_altro_non_vale(self):
        f = self.cancello()
        await self.wake()
        await self.dice("apri il carrabile")
        await self.apre_il_microfono()
        self.chi = ADA
        await self.dice("sì")
        self.assertEqual(f.ha_calls, [])
        self.assertIn("Annullato", self.detto[-1])

    async def test_dopo_il_si_un_bersaglio_diverso_non_parte(self):
        f = self.cancello()
        await self.wake()
        await self.dice("apri il carrabile")
        main._resolve_home_control_target = lambda *a, **k: {
            "mode": "single", "entity_ids": ["light.balcone_esterno"], "description": "luce balcone"}
        await self.apre_il_microfono()
        await self.dice("sì")
        self.assertEqual((f.ha_calls, self.bip), ([], []))
        self.assertIn("ripeti il comando", self.detto[-1])

    async def test_la_luce_non_apre_mai_una_porta(self):
        """Il caso di Marco: "accendi la luce del box" capito come la porta del box."""
        f = self.cancello()
        await self.wake()
        await self.dice("accendi la luce del passo carrabile")
        self.assertEqual(f.ha_calls, [])
        self.assertEqual(self.detto, ["Non ho capito quale luce. Puoi ripetere?"])
        await self.apre_il_microfono()
        await self.dice("accendi la luce del passo carrabile")
        self.assertEqual(f.ha_calls, [])
        [apertura] = self.aperta()
        self.assertEqual(apertura["offer_extra"]["request"], {
            "testo": "accendi la luce del passo carrabile", "esito": "non_capito"})

    async def test_verso_contrario_scartato(self):
        with Fakes(casa("close_cover", "cover"), ["cover.tapparella_camera"]) as f:
            await self.wake()
            await self.dice("alza la tapparella camera")
        self.assertEqual(f.ha_calls, [])
        self.assertTrue(self.detto[0].endswith("?"))

    async def test_dal_telefono_senza_stanza_chiede_quale_luce(self):
        import router_model
        salvato = router_model.stanza_valida
        router_model.stanza_valida = lambda *_a: None
        try:
            with Fakes(casa("turn_on")) as f:
                await self.wake()
                await self.dice("accendi la luce")
            self.assertEqual(f.ha_calls, [])
            self.assertEqual(self.detto, ["Quale luce, e in che stanza?"])
            self.assertTrue(giro.corrente(DEV).da_chiarire, "la risposta 'in cucina' completa il comando")
        finally:
            router_model.stanza_valida = salvato

    # -- non capito, fallito --
    async def test_non_capito_una_volta_poi_riesce(self):
        with Fakes(casa("turn_on", conf=0.6)) as f:
            await self.wake()
            await self.dice("accendi la buce")
            self.assertEqual(self.detto, ["Non ho capito, puoi ripetere?"])
            f.router_data = casa("turn_on")
            await self.apre_il_microfono()
            await self.dice("accendi la luce balcone")
        self.assertEqual(len(f.ha_calls), 1)
        self.assertEqual(self.bip, [False])

    async def test_chi_non_ripete_torna_a_riposo(self):
        with Fakes(casa("turn_on", conf=0.6)):
            await self.wake()
            await self.dice("accendi la buce")
            await self.apre_il_microfono()
            await self.tace()
        self.assertEqual((self.aperta(), self.tipi()[-1]), ([], "tts_done"))

    async def test_la_risposta_a_quale_intendi_si_aggancia_al_comando(self):
        visti = []
        with Fakes(casa("turn_on")) as f:
            main._resolve_home_control_target = lambda *a, **k: {
                "mode": "clarify", "entity_ids": ["light.a", "light.b"], "entity_names": ["Box", "Sala"]}
            await self.wake()
            await self.dice("accendi la luce")
            self.assertIn("Quale intendi?", self.detto[0])

            def risolve(*_a, user_text="", **_k):
                visti.append(user_text)
                return {"mode": "single", "entity_ids": ["light.a"], "description": "luce box"}
            main._resolve_home_control_target = risolve
            await self.apre_il_microfono()
            await self.dice("quella del box")
        self.assertEqual(visti, ["accendi la luce quella del box"])
        self.assertEqual(f.ha_calls, [("light", "turn_on", "light.a")])

    async def test_fallito_lo_dice_riprova_da_solo_e_poi_gemini(self):
        with Fakes(casa("turn_on")) as f:
            async def ha(_l, d, s, data):
                f.ha_calls.append(s)
                return False, "boom"
            main.call_hass_service = ha
            await self.wake()
            await self.dice("accendi la luce balcone")
        self.assertEqual(f.ha_calls, ["turn_on", "turn_on"])
        self.assertEqual(len(self.detto), 1)
        self.assertTrue(self.detto[0].endswith("Riprovo."), self.detto)
        [apertura] = self.aperta()
        self.assertEqual(apertura["offer_extra"]["request"]["esito"], "fallito")
        self.assertNotIn("req_id", apertura, "il wakeword-server ha gia' chiuso quella richiesta")
        self.assertEqual(self.bip, [])

    async def test_una_porta_incerta_non_si_riprova(self):
        f = self.cancello()

        async def ha(_l, d, s, data):
            f.ha_calls.append(s)
            return False, "Timeout"
        main.call_hass_service = ha
        await self.wake()
        await self.dice("apri il carrabile")
        await self.apre_il_microfono()
        await self.dice("sì")
        self.assertEqual(f.ha_calls, ["press"])
        self.assertEqual((self.aperta(), self.bip, self.tipi()[-1]), ([], [], "tts_done"))

    # -- a Gemini --
    async def test_non_domotica_va_a_gemini_col_testo(self):
        with Fakes({"intent": "SIMPLE_CHAT", "confidence": 0.95, "payload": {}}):
            await self.wake()
            await self.dice("Ciao Jarvis, che tempo fa domani")
        self.assertEqual(self.tipi(), ["live_listen", "live_session_start"])
        [m] = self.aperta()
        self.assertEqual((m["req_id"], m["origin"], m["replay"]), ("r1", "wake", "none"))
        self.assertEqual(m["offer_extra"]["request"], {"testo": "che tempo fa domani", "esito": "non_domotica"})
        self.assertEqual((self.detto, self.bip, self.hermes), ([], [], []))

    async def test_il_prompt_di_qwen_non_contiene_il_giro(self):
        import ai_engines
        cap = {"responses": [], "giro": giro.Giro(DEV)}
        prompt = ai_engines._build_routing_prompt("che tempo fa", {"room": "Sala", "_capture": cap})
        self.assertIn("Sala", prompt)
        self.assertNotIn("_capture", prompt)

    async def test_buongiorno_e_un_saluto(self):
        with Fakes({"intent": "SIMPLE_CHAT", "confidence": 0.95, "payload": {}}) as f:
            await self.wake()
            await self.dice("Ciao Jarvis, buongiorno")
        self.assertEqual(f.ha_calls, [])
        self.assertEqual(len(self.aperta()), 1)

    async def test_nessuna_voce_apre_gemini_con_l_audio(self):
        await self.wake()
        await self.tace()
        [m] = self.aperta()
        self.assertEqual((m["req_id"], m["replay"]), ("r1", "all"))
        self.assertNotIn("request", m["offer_extra"])

    async def test_stt_vuota_apre_gemini_con_l_audio(self):
        await self.wake()
        await self.dice("")
        self.assertEqual(self.aperta()[0]["replay"], "all")

    async def test_annulla_torna_a_riposo_in_silenzio(self):
        await self.wake()
        await self.dice("a nulla")
        self.assertEqual(self.tipi(), ["live_listen", "live_declined"])
        self.assertEqual(self.ws.of("live_declined")[0]["reason"], "voice_gate")
        self.assertEqual((self.detto, self.bip), ([], []))

    # -- annullamenti --
    async def test_live_cancel_ferma_tutto(self):
        with Fakes(casa("turn_on")) as f:
            await self.wake()
            self.assertTrue(await main.handle_live_cancel(DEV, "r1"))
            await self.fermo()
            self.assertIsNone(giro.corrente(DEV))
            self.assertEqual(main._live_requests, {})
        self.assertEqual((f.ha_calls, self.tipi()), ([], ["live_listen"]))

    async def test_un_tap_mentre_decide_non_esegue(self):
        with Fakes(casa("turn_on")) as f:
            via = asyncio.Event()

            async def lento(_t, _c=None):
                await via.wait()
                return casa("turn_on")
            main.get_routing = lento
            await self.wake()
            self.testi.append("accendi la luce balcone")
            wsh.open_turn(DEV)
            await main._process_ws_audio(DEV, b"\x01\x00" * 16000)
            await asyncio.sleep(0.05)
            giro.annulla(DEV, "speaker_stop")
            via.set()
            await self.fermo()
            await asyncio.sleep(0.05)
        self.assertEqual((f.ha_calls, self.detto, self.bip), ([], [], []))

    # -- interruttore e altri device --
    async def test_spento_tutto_come_prima(self):
        config.GIRO_A_TURNI = "off"
        await self.live_start(caps=CAPS_WW)
        [m] = self.ws.sent
        self.assertEqual(m["type"], "live_session_start")
        self.assertNotIn("replay", m)
        self.assertNotIn("request", m["offer_extra"])
        self.assertIsNone(giro.su_audio_start(DEV))
        self.assertTrue(main.live_on_wake_enabled(DEV))

    async def test_un_wakeword_server_vecchio_apre_la_live(self):
        await self.live_start()
        self.assertEqual(self.tipi(), ["live_session_start"])

    async def test_telefono_turno_classico(self):
        self.cfg[DEV] = self.make_cfg(device_type="AndroidPhone", forced_user_id=MARCO, use_internal_speaker=True)
        self.assertFalse(main.live_on_wake_enabled(DEV))
        await self.live_start(trigger="tap")
        self.assertEqual(self.declined(), [("r1", "disabled")])
        with Fakes(casa("turn_on")) as f:
            self.assertEqual((await self.apre_il_microfono()).attesa_voce_ms, config.GIRO_ATTESA_VOCE_MS)
            await self.dice("accendi la luce balcone")
            self.assertEqual((len(f.ha_calls), self.bip), (1, [True]))
            f.router_data = {"intent": "SIMPLE_CHAT", "confidence": 0.95, "payload": {}}
            await self.apre_il_microfono()
            await self.dice("che tempo fa")
        [m] = self.aperta()
        self.assertEqual((m["origin"], m["identified"], m["name"]), ("phrase", True, "Marco"))

    async def test_telefono_in_silenzio(self):
        self.cfg[DEV] = self.make_cfg(device_type="AndroidPhone", forced_user_id=MARCO, use_internal_speaker=True)
        await self.apre_il_microfono()
        await self.tace()
        self.assertEqual(self.tipi(), ["speech_end", "live_session_start"])
        self.assertEqual(self.aperta()[0]["name"], "Marco")

    async def test_occhiali_phrase_done(self):
        self.cfg[DEV] = self.make_cfg(device_type="AndroidPhone", forced_user_id=MARCO, use_internal_speaker=True)
        with Fakes(casa("turn_on")):
            await self.wake(caps=["phrase"], trigger="tap")
            await self.dice("accendi la luce balcone")
        self.assertEqual(self.tipi(), ["live_listen", "phrase_turn", "phrase_done"])
        fatto = self.ws.of("phrase_done")[0]
        self.assertEqual((fatto["req_id"], fatto["ok"], self.bip), ("r1", True, []))

    async def test_hub_giu_risponde_hermes(self):
        self.cfg[DEV] = self.make_cfg(use_internal_speaker=True)
        config.VOICE_LIVE_HUB_PORT = 0
        with Fakes({"intent": "AI_AGENT", "confidence": 0.95, "payload": {}}):
            await self.apre_il_microfono()
            await self.dice("riassumi le email")
        self.assertEqual((self.hermes, self.aperta()), (["riassumi le email"], []))

    async def test_tutte_vuol_dire_della_stanza(self):
        import router_model
        visti = []
        salvato = router_model.stanza_valida
        router_model.stanza_valida = lambda _l, nome: nome and "Salotto"
        ctx = {"location": "wagmi", "room": "x"}
        try:
            g = giro.Giro(DEV)
            g.testo = "accendi la luce"
            m_extract = main._extract_target_from_user_text
            main._extract_target_from_user_text = lambda t, _l: visti.append(t) or "tutte"
            try:
                self.assertEqual(g._unisci("tutte e tre", ctx), "accendi la luce tutte e tre in Salotto")
                self.assertEqual(g._unisci("tutte", {"location": "wagmi"}), None)
                self.assertEqual(g._unisci("quella rossa", ctx), "accendi la luce quella rossa")
            finally:
                main._extract_target_from_user_text = m_extract
        finally:
            router_model.stanza_valida = salvato

    async def test_chiudi_il_cancello_non_lo_apre(self):
        f = self.cancello()
        await self.wake()
        await self.dice("chiudi il carrabile")
        self.assertEqual((f.ha_calls, self.detto),
                         ([], ["Non ho capito se devo aprire o chiudere. Puoi ripetere?"]))

    async def test_chiudi_tutto_sono_le_tapparelle(self):
        visti = []
        with Fakes(casa("close_cover", "cover"), ["cover.tapparella_camera"]) as f:
            def risolve(*_a, user_text="", **_k):
                visti.append(user_text)
                return {"mode": "single", "entity_ids": ["cover.tapparella_camera"], "description": "Tapparella Camera"}
            main._resolve_home_control_target = risolve
            await self.wake()
            await self.dice("Jarvis, chiudi tutto")
        self.assertEqual((visti, len(f.ha_calls)), (["chiudi tutte le tapparelle"], 1))

    async def test_stop_durante_la_domanda_non_riapre_il_microfono(self):
        self.cancello()
        parla = asyncio.Event()

        async def lento(text, dev):
            self.detto.append(text)
            parla.set()
            await asyncio.sleep(0.4)
            return True, 0.0
        internal_tts.speak_to_device = lento
        await self.wake()
        self.testi.append("apri il carrabile")
        wsh.open_turn(DEV)
        await main._process_ws_audio(DEV, b"\x01\x00" * 16000)
        await asyncio.wait_for(parla.wait(), 2)
        giro.annulla(DEV, "speaker_stop")
        await asyncio.sleep(0.8)
        self.assertNotIn("trigger_listen", self.tipi())
        self.assertNotIn("tts_done", self.tipi())

    # -- conferma dalla lente --
    async def occhiali(self, caps=("phrase", "confirm_tap")):
        self.cfg[DEV] = self.make_cfg(device_type="AndroidPhone", forced_user_id=MARCO, use_internal_speaker=True)
        f = self.cancello()
        await self.wake(caps=list(caps), trigger="tap")
        await self.dice("apri il carrabile")
        return f

    def tocco(self, answer="yes", **cambi):
        c = self.ws.of("phrase_confirm")[-1]
        giro.risposta_dal_tocco(DEV, {"req_id": "r1", "id": c["id"], "answer": answer, "source": "band", **cambi})

    async def test_tocco_si_a_microfono_aperto(self):
        f = await self.occhiali()
        self.assertEqual(self.tipi(), ["live_listen", "phrase_turn", "phrase_confirm", "trigger_listen"])
        c = self.ws.of("phrase_confirm")[0]
        self.assertEqual((c["req_id"], c["text"]), ("r1", "Apro il cancello Carrabile, confermi?"))
        await self.apre_il_microfono()
        self.tocco(id="altro")
        self.tocco(req_id="r0")
        self.tocco(answer="boh")
        await self.fermo()
        self.assertEqual(f.ha_calls, [])
        self.tocco()
        self.tocco()
        await self.fermo()
        self.assertEqual(f.ha_calls, [("button", "press", CARRABILE)])
        self.assertIsNone(wsh.sessione_audio(DEV))
        self.assertEqual(self.tipi()[-2:], ["phrase_confirm_done", "phrase_done"])
        self.assertEqual([d["outcome"] for d in self.ws.of("phrase_confirm_done")], ["yes"])

    async def test_la_lente_aspetta_di_piu(self):
        for caps, attesa in ((CAPS_WW, config.GIRO_ATTESA_VOCE_MS), (["phrase"], config.GIRO_ATTESA_VOCE_MS),
                             (["phrase", "confirm_tap"], config.GIRO_ATTESA_VOCE_LENTE_MS)):
            g = giro.Giro(DEV, davanti=True, tocco=giro.CAP_TOCCO in caps)
            self.assertEqual(g.limiti().attesa_voce_ms, attesa)

    async def test_tocco_no_e_senza_cap(self):
        f = await self.occhiali()
        self.tocco("no")
        await self.fermo()
        self.assertEqual((f.ha_calls, self.detto[-1]), ([], "Ok, annullato."))
        self.ws.sent.clear()
        giro._giri.clear()
        await self.occhiali(caps=("phrase",))
        self.assertEqual(self.ws.of("phrase_confirm"), [])

    async def test_tocco_mentre_la_domanda_suona(self):
        await self._tocco_nella_domanda("yes")
        self.assertEqual(self.f.ha_calls, [("button", "press", CARRABILE)])

    async def test_tocco_no_mentre_la_domanda_suona(self):
        await self._tocco_nella_domanda("no")
        self.assertEqual(self.f.ha_calls, [])
        self.assertEqual(self.detto, ["Apro il cancello Carrabile, confermi?", "Ok, annullato."])

    async def test_microfono_in_ritardo_dopo_il_no(self):
        await self.occhiali()
        parla = asyncio.Event()

        async def lento(text, dev):
            parla.set()
            await asyncio.sleep(0.2)
            return True, 0.0
        internal_tts.speak_to_device = lento
        self.tocco("no")
        await asyncio.wait_for(parla.wait(), 2)
        await self.apre_il_microfono()  # l'app rispondeva al trigger_listen di prima
        await self.fermo()
        self.assertEqual(self.tipi().count("phrase_done"), 1)
        self.assertEqual(self.aperta(), [])

    async def _tocco_nella_domanda(self, risposta):
        parla = asyncio.Event()

        async def lento(text, dev):
            self.detto.append(text)
            parla.set()
            await asyncio.sleep(0.4)
            return True, 0.0
        internal_tts.speak_to_device = lento
        self.cfg[DEV] = self.make_cfg(device_type="AndroidPhone", forced_user_id=MARCO, use_internal_speaker=True)
        self.f = self.cancello()
        await self.wake(caps=["phrase", "confirm_tap"], trigger="tap")
        self.testi.append("apri il carrabile")
        wsh.open_turn(DEV)
        await main._process_ws_audio(DEV, b"\x01\x00" * 16000)
        await asyncio.wait_for(parla.wait(), 2)
        self.tocco(risposta)
        await self.fermo()
        await asyncio.sleep(0.5)
        self.assertNotIn("trigger_listen", self.tipi())
        self.assertEqual(self.tipi().count("phrase_done"), 1)
        prima_di_chiudere = self.tipi()[: self.tipi().index("phrase_done")]
        self.assertEqual(prima_di_chiudere.count("tts_done"), 0 if risposta == "yes" else 1)

    async def test_tocco_con_la_frase_in_stt(self):
        f = await self.occhiali()
        await self.apre_il_microfono()
        via = asyncio.Event()

        async def stt(_pcm):
            await via.wait()
            return integrations.SttResult(integrations.STT_OK, "no")
        main.transcribe_audio = stt
        await main._process_ws_audio(DEV, b"\x01\x00" * 16000)
        await asyncio.sleep(0.05)
        self.tocco()
        via.set()
        await self.fermo()
        self.assertEqual(f.ha_calls, [("button", "press", CARRABILE)])
        self.assertNotIn("Ok, annullato.", self.detto)

    async def test_card_tolta_in_ogni_caso(self):
        for esito, fai in (("yes", lambda: self.dice("sì")), ("no", lambda: self.dice("no")),
                           ("cancelled", lambda: main.handle_live_cancel(DEV, "r1"))):
            self.ws.sent.clear()
            giro._giri.clear()
            await self.occhiali()
            await self.apre_il_microfono()
            await fai()
            await self.fermo()
            self.assertEqual([d["outcome"] for d in self.ws.of("phrase_confirm_done")], [esito])
        self.ws.sent.clear()
        await self.occhiali()
        for _ in range(2):
            await self.apre_il_microfono()
            await self.tace()
        self.assertEqual(len({c["id"] for c in self.ws.of("phrase_confirm")}), 1)
        self.assertEqual(len(self.ws.of("phrase_confirm")), 2)
        self.assertEqual([d["outcome"] for d in self.ws.of("phrase_confirm_done")], ["expired"])

    async def test_annuncio_perso_se_il_giro_va_a_gemini(self):
        with Fakes({"intent": "SIMPLE_CHAT", "confidence": 0.95, "payload": {}}):
            await self.wake()
            attesa = asyncio.create_task(giro.attendi_libero(DEV, 5))
            await asyncio.sleep(0)
            await self.dice("che tempo fa domani")
        self.assertFalse(await asyncio.wait_for(attesa, 1))

    async def test_un_annuncio_aspetta(self):
        f = self.cancello()
        await self.wake()
        await self.dice("apri il carrabile")
        attesa = asyncio.create_task(giro.attendi_libero(DEV, 5))
        await asyncio.sleep(0.05)
        self.assertFalse(attesa.done())
        await self.apre_il_microfono()
        await self.dice("no")
        await asyncio.wait_for(attesa, 1)
        self.assertEqual(f.ha_calls, [])

    async def test_microfono_muto_non_resta_appeso(self):
        giro.GIRO_FERMO_S = 1.0
        self.cancello()
        await self.wake()
        await self.dice("apri il carrabile")
        await asyncio.sleep(1.2)
        self.assertIsNone(giro.corrente(DEV))
        self.assertEqual(self.tipi()[-1], "tts_done")

    async def test_un_errore_chiude_il_turno(self):
        with Fakes(casa("turn_on")):
            main.normalize_stt_text = None
            await self.wake()
            await self.dice("accendi la luce")
        self.assertIsNone(giro.corrente(DEV))
        self.assertEqual(len(self.aperta()), 1)


class LivePronta(_ConGiro):
    """Gemini si apre mentre si ascolta: l'hub la prepara, un comando per la casa la butta via."""

    async def test_a_gemini_con_la_sessione_preparata(self):
        await self.wake()
        await self.settle()
        self.assertEqual([m["type"] for m in self.hub], ["prewarm"])
        p = self.hub[0]
        self.assertEqual((p["device_id"], p["profile"], p["name"]), (DEV, "hermes-marco", "Marco"))
        await self.tace()
        await self.settle()
        start = self.ws.of("live_session_start")[0]
        for k in ("call_id", "profile", "name", "location_id", "room", "offer_extra"):
            self.assertEqual(start[k], p[k], k)
        self.assertEqual(len(self.hub), 1, "la chiude chi la usa")

    async def test_annullata_dal_peer(self):
        await self.wake()
        for _ in range(200):  # annullare prima che il preavviso parta e' un altro caso: non si manda niente
            if self.hub:
                break
            await asyncio.sleep(0.01)
        await main.handle_live_cancel(DEV, "r1")
        await asyncio.wait({self.compito}, timeout=1)
        await self.settle()
        self.assertEqual([m["type"] for m in self.hub], ["prewarm", "prewarm_cancel"])
        self.assertEqual(self.hub[0]["call_id"], self.hub[1]["call_id"])

    async def test_il_peer_rinuncia_prima_di_presentarsi_all_hub(self):
        await self.wake()
        await self.tace()
        await main.handle_live_cancel(DEV, "r1")
        await self.settle()
        self.assertEqual([m["type"] for m in self.hub], ["prewarm", "prewarm_cancel"])
        self.assertEqual(self.hub[0]["call_id"], self.hub[1]["call_id"])

    async def test_un_comando_la_butta_via(self):
        await self.wake()
        await self.dice("annulla")
        await self.settle()
        self.assertEqual([m["type"] for m in self.hub], ["prewarm", "prewarm_cancel"])
        self.assertEqual(self.ws.of("live_session_start"), [])

    async def test_senza_audio_apre_lo_stesso(self):
        config.GIRO_ATTESA_VOCE_MS, config.GIRO_MARGINE_RETE_MS = 100, 100
        await self.wake()
        await asyncio.wait({self.compito}, timeout=2)
        start = self.ws.of("live_session_start")
        self.assertEqual([m["replay"] for m in start], ["all"])
        self.assertIsNone(wsh.sessione_audio(DEV))


class Bip(unittest.TestCase):
    def test_breve_e_diverso_dal_bip_dell_atom(self):
        pcm = np.frombuffer(internal_tts._onda_bip(20), dtype=np.int16)
        self.assertEqual(len(pcm) % internal_tts.OPUS_FRAME_SAMPLES, 0)
        self.assertLess(len(pcm) / 16000, 0.4)
        spettro = np.abs(np.fft.rfft(pcm.astype(float)))
        picco = np.fft.rfftfreq(len(pcm), 1 / 16000)[int(spettro.argmax())]
        self.assertGreater(abs(picco - 880), 60)
        self.assertGreater(len(internal_tts._onda_bip(180)), len(internal_tts._onda_bip(20)))


if __name__ == "__main__":
    unittest.main()
