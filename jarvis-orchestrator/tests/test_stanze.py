"""Stanze che si somigliano (stanze.py), stanza intera prima dei pezzi di nome, "era gia' spenta".

Le storpiature sono quelle uscite dal riconoscitore vero (30/12/2026: occhiali e voci sintetiche)."""
import os
import unittest

os.environ.setdefault("REDIS_URL", "redis://127.0.0.1:1/0")
os.environ.setdefault("MEM0_BASE_URL", "http://127.0.0.1:1")

import database  # noqa: E402
database.init_db()
import giro  # noqa: E402
import main  # noqa: E402
import router_model as rm  # noqa: E402
import stanze  # noqa: E402

CASA = "casa_prova"
MARE = ["Bagno Cucina", "Bagno Camera", "Bagno Cameretta", "Bagno Depandance", "Bagno Piscina", "Cucina", "Camera",
        "Cameretta", "Veranda", "Pergotenda", "Sala Depandance", "Disimpegno Depandance", "Salotto"]
CITTA = ["Bagno Grande", "Bagno Piccolo", "Balcone Interno", "Balcone Esterno", "Cucina", "Camera"]


class Lettura(unittest.TestCase):
    def test_nome_intero_e_storpiato(self):
        for detto, stanza in {
            "accendi la luce del bagno della cucina": "Bagno Cucina",
            "spegni la luce del bagno della camera": "Bagno Camera",
            "spegni le luci del bagno della cameretta": "Bagno Cameretta",
            "Spegni le luci del bagnocamera.": "Bagno Camera",
            "Accendi la luce del bagno e della cucina.": "Bagno Cucina",
            "spegni le luci del bagno dei pannanzi": "Bagno Depandance",
            "accendi le luci del bagno dei panns": "Bagno Depandance",
            "Spedi la luce del bagno della Tepandes.": "Bagno Depandance",
            "Spegni le luci della sala dei Pandans.": "Sala Depandance",
            "Aprì la tavarella del bagno della caveretta.": "Bagno Cameretta",
            "Accendi la luce del baglio della depandance": "Bagno Depandance",
            "spegni la luce del bagno. Quello della cucina": "Bagno Cucina",
            "Spegni le luci del bagno, Dependence.": "Bagno Depandance",
        }.items():
            with self.subTest(detto):
                self.assertEqual(stanze.leggi(detto, MARE).stanza, stanza)

    def test_il_testo_prende_il_nome_vero(self):
        self.assertEqual(stanze.leggi("Spegni la luce del bagno dei pannanzi, grazie", MARE).testo,
                         "Spegni la luce del bagno depandance, grazie")

    def test_nel_dubbio_non_si_indovina(self):
        for coda in ("", " degli ospiti", " di sopra", " del salotto", " adesso", " rosso", " di Giorgio",
                     " e alza il volume", " della palestra", " che è rimasta accesa", " tra dieci minuti"):
            with self.subTest(coda):
                r = stanze.leggi("accendi la luce del bagno" + coda, MARE)
                self.assertIsNone(r.stanza)
                self.assertEqual(len(r.dubbie), 5)

    def test_parole_comuni_non_sono_stanze(self):
        for t in ("metti la luce del bagno al trenta per cento", "accendi la luce in bagno che faccio la doccia",
                  "accendi la luce del bagno stasera", "accendi la luce del bagno, anche se è presto",
                  "spegni la luce del bagno quando esco", "accendi la luce del bagno, non quella della cucina",
                  "spegni la luce del bagno mentre vado in cucina"):
            for casa in (MARE, CITTA):
                with self.subTest(t):
                    r = stanze.leggi(t, casa)
                    self.assertIsNone(r.stanza)
                    self.assertTrue(r.dubbie)

    def test_quello_che_sta_in_mezzo_resta(self):
        for detto, scritto in {
            "metti la luce del bagno al 30 per cento, quello della cucina": "metti la luce del bagno cucina al 30 per cento",
            "imposta il riscaldamento del bagno a 23 gradi quello della camera":
                "imposta il riscaldamento del bagno camera a 23 gradi",
            "alza la tapparella del bagno al 50% quella della camera": "alza la tapparella del bagno camera al 50%",
            "spegni la luce del bagno tra dieci minuti, quella della cucina":
                "spegni la luce del bagno cucina tra dieci minuti",
        }.items():
            with self.subTest(detto):
                self.assertEqual(stanze.leggi(detto, MARE).testo, scritto)

    def test_due_stanze_nello_stesso_comando(self):
        r = stanze.leggi("spegni la luce in bagno e in cucina", MARE)
        self.assertEqual((r.stanza, len(r.dubbie), r.con), (None, 5, ["Cucina"]))
        for t in ("spegni le luci della camera e del bagno della camera", "spegni le luci del bagno della camera e della camera"):
            r = stanze.leggi(t, MARE)
            self.assertEqual((r.stanza, r.con), ("Bagno Camera", ["Camera"]), t)
        r = stanze.leggi("spegni le luci della camera e del bagno", MARE, "Camera")
        self.assertEqual((r.stanza, r.con), ("Bagno Camera", ["Camera"]))
        r = stanze.leggi("spegni le luci del bagno, della cucina e del salotto", MARE)
        self.assertEqual((len(r.dubbie), r.con), (5, ["Cucina", "Salotto"]))
        r = stanze.leggi("spegni le luci dei bagni e della cucina", MARE)
        self.assertEqual((len(r.tutte), r.con), (5, ["Cucina"]))

    def test_due_stanze_senza_famiglia(self):
        r = stanze.leggi("spegni le luci della cucina e del salotto", MARE)
        self.assertEqual((r.stanza, r.con), ("Cucina", ["Salotto"]))
        for t in ("accendi la luce in cucina e la tv in camera", "accendi la luce in cucina, vado in camera"):
            self.assertEqual(stanze.leggi(t, MARE), stanze.Lettura(t))

    def test_il_bagno_non_e_la_stanza_del_comando(self):
        for t, s in {"sono in bagno, accendi la luce in cucina": "Cucina",
                     "accendi la luce della camera, sto andando in bagno": "Camera",
                     "sono nel bagno della camera, accendi la luce in cucina": "Cucina"}.items():
            self.assertEqual(stanze.leggi(t, MARE).stanza, s, t)

    def test_tutte_di_un_altra_stanza(self):
        for t in ("spegni il bagno e tutte le luci della camera", "spegni il bagno e tutte le luci"):
            self.assertEqual(stanze.leggi(t, MARE).tutte, [], t)

    def test_le_eccezioni(self):
        r = stanze.leggi("spegni tutte le luci tranne quella del bagno della cucina", MARE)
        self.assertEqual((r.testo, r.stanza, r.tranne), ("spegni tutte le luci", None, ["Bagno Cucina"]))
        self.assertEqual(len(stanze.leggi("spegni tutte le luci tranne quella del bagno", MARE).tranne), 5)
        self.assertEqual(stanze.leggi("spegni tutte le luci tranne la cucina", MARE).tranne, ["Cucina"])
        r = stanze.leggi("spegni le luci dei bagni tranne quella della cucina", MARE)
        self.assertEqual((len(r.tutte), r.tranne), (4, ["Bagno Cucina"]))
        r = stanze.leggi("accendi la luce del bagno, non quella della cucina", MARE)
        self.assertEqual((len(r.dubbie), r.tranne), (4, ["Bagno Cucina"]))
        t = "spegni le luci tranne in bagno e chiudi le tapparelle"
        self.assertEqual(stanze.leggi(t, MARE), stanze.Lettura(t))
        self.assertEqual(stanze.leggi("spegni tutto tranne la tv", MARE).testo, "spegni tutto tranne la tv")

    def test_due_comandi_non_sono_un_elenco(self):
        for t in ("chiudi la tapparella della camera e accendi la luce del bagno della camera",
                  "accendi la luce in salotto e spegni quella del bagno della cucina",
                  "accendi la luce in salotto e spegni quella del bagno",
                  "spegni la tv in salotto e le luci in camera", "spegni la tv in salotto e in camera la luce"):
            self.assertEqual(stanze.leggi(t, MARE), stanze.Lettura(t))

    def test_due_bagni(self):
        for t in ("accendi la luce del bagno della camera e di quello della cucina",
                  "spegni le luci dei bagni della camera e della cucina"):
            self.assertEqual(stanze.leggi(t, MARE).tutte, ["Bagno Camera", "Bagno Cucina"], t)
        self.assertEqual(stanze.leggi("accendi la luce del bagno grande e di quello piccolo", CITTA).tutte,
                         ["Bagno Grande", "Bagno Piccolo"])
        # "quella" e' la luce, non il bagno
        r = stanze.leggi("accendi la luce del bagno della camera e quella della cucina", MARE)
        self.assertEqual((r.stanza, r.con), ("Bagno Camera", ["Cucina"]))

    def test_l_eccezione_non_si_porta_via_il_valore(self):
        self.assertEqual(stanze.leggi("metti tutte le luci tranne quella della cucina al 30 per cento", MARE).testo,
                         "metti tutte le luci al 30 per cento")
        for t in ("accendi la luce del bagno, non quello della camera, quello della cucina",
                  "accendi la luce del bagno non quello della camera ma quello della cucina"):
            self.assertEqual(stanze.leggi(t, MARE).stanza, "Bagno Cucina", t)
        for t in ("alza un po' meno la tapparella della camera", "metti più o meno la metà delle luci in cucina"):
            self.assertEqual(stanze.leggi(t, MARE), stanze.Lettura(t))

    def test_risposte_intere(self):
        for r, s in {"il bagno della cucina": "Bagno Cucina", "bagno cucina": "Bagno Cucina", "la cucina": "Bagno Cucina"}.items():
            self.assertEqual(stanze.leggi(stanze.completa("in bagno accendi la luce", "bagno", r), MARE).stanza, s, r)
        r = stanze.leggi(stanze.completa("in bagno accendi la luce", "bagno", "quello della cucina e quello della camera"), MARE)
        self.assertEqual(r.tutte, ["Bagno Cucina", "Bagno Camera"])
        r = stanze.leggi(stanze.completa("in bagno accendi la luce", "bagno", "tutti tranne quello della cucina"), MARE)
        self.assertEqual((len(r.tutte), r.tranne), (4, ["Bagno Cucina"]))

    def test_la_risposta_va_accanto_alla_famiglia(self):
        for t, r, s in (("in bagno accendi la luce", "Cucina.", "in bagno Cucina accendi la luce"),
                        ("metti la luce del bagno al 30 per cento", "quello della camera",
                         "metti la luce del bagno della camera al 30 per cento")):
            self.assertEqual(stanze.completa(t, "bagno", r), s)
            self.assertTrue(stanze.leggi(s, MARE).stanza)
        self.assertEqual(len(stanze.leggi(stanze.completa("in bagno accendi la luce", "bagno", "tutti"), MARE).tutte), 5)

    def test_la_stanza_di_un_altra_casa_non_e_una_storpiatura(self):
        r = stanze.leggi("accendi la luce del bagno della depandance", CITTA, altrove=MARE)
        self.assertEqual((r.stanza, r.dubbie), (None, ["Bagno Grande", "Bagno Piccolo"]))

    def test_tutti_e_due(self):
        self.assertEqual(len(stanze.leggi("spegni le luci dei bagni", MARE).tutte), 5)
        self.assertEqual(len(stanze.leggi("spegni la luce di tutti i bagni", MARE).tutte), 5)
        self.assertEqual(stanze.leggi("spegni la luce del bagno della cucina e del bagno della camera", MARE).tutte,
                         ["Bagno Cucina", "Bagno Camera"])

    def test_il_microfono_dice_quale(self):
        self.assertEqual(stanze.leggi("accendi la luce del bagno", MARE, "Depandance").stanza, "Bagno Depandance")
        self.assertEqual(stanze.leggi("accendi la luce del bagno", MARE, "Sala Depandance").stanza, "Bagno Depandance")
        self.assertTrue(stanze.leggi("accendi la luce del bagno", MARE, "Salotto").dubbie)

    def test_detto_due_volte(self):
        self.assertEqual(stanze.leggi("accendi la luce del bagno, il bagno della cucina", MARE).stanza, "Bagno Cucina")

    def test_le_altre_stanze_non_si_toccano(self):
        for detto in ("accendi la luce della cucina", "spegni le luci della camera", "apri la tapparella della veranda",
                      "accendi la luce della sala da pranzo", "che ore sono", ""):
            with self.subTest(detto):
                self.assertEqual(stanze.leggi(detto, MARE), stanze.Lettura(detto))


class Verbo(unittest.TestCase):
    def test_spegni_storpiato(self):
        for v in ("Stegni", "Svegni", "Spendi", "Pegni"):
            self.assertEqual(rm.raddrizza_spegni(f"{v} la luce"), "spegni la luce")
        for t in ("Spegni la luce", "Accendi la luce", "Scendi in cucina", "Spiegami i sogni", "Insegnami", "Svegliami", ""):
            self.assertEqual(rm.raddrizza_spegni(t), t)

    def test_una_frase_non_e_un_comando(self):
        for t in ("devo andare in bagno", "il bagno è occupato"):
            self.assertFalse(rm.sembra_comando(t), t)
        for t in ("accendi il bagno", "Stegni il bagno", "luce del bagno", "la tapparella del bagno"):
            self.assertTrue(rm.sembra_comando(t), t)


class Bersaglio(unittest.TestCase):
    RIGHE = [("light", "Bagno Cucina", "Zona Giorno", "Piano Giorno", "Bagno Cucina"),
             ("light", "Colonna", "Zona Giorno", "Piano Giorno", "Cucina"),
             ("light", "Bagno Camera", "Camera", "Piano Notte", "Bagno Camera"),
             ("cover", "Tapparella Bagno Camera", "Camera", "Piano Notte", "Bagno Camera"),
             ("light", "Lampada", "Camera", "Piano Notte", "Camera"),
             ("light", "Scale", "Piano Notte", "Piano Notte", "Scale"),
             ("light", "Specchio Bagno Camera", "Camera", "Piano Notte", "Bagno Camera"),
             ("switch", "Boiler Bagno", "Impianti", "Impianti", "Impianti"),
             ("switch", "Rilevamento movimento", "Zona Giorno", "Piano Giorno", "Bagno Cucina"),
             ("media_player", "Echo", "Zona Giorno", "Piano Giorno", "Bagno Cucina")]

    @classmethod
    def setUpClass(cls):
        c = database._get_conn()
        c.execute("DELETE FROM entity_maps WHERE location_id = ?", (CASA,))
        for i, (tipo, nome, area, zona, stanza) in enumerate(cls.RIGHE):
            c.execute("INSERT INTO entity_maps (location_id, zone, area, room, entity_type, entity_name, entity_id) "
                      "VALUES (?,?,?,?,?,?,?)", (CASA, zona, area, stanza, tipo, nome, f"{tipo}.e{i}"))
        c.commit()
        c.close()
        cls.stanze = rm.carica_bersagli(CASA).stanze

    @classmethod
    def tearDownClass(cls):
        c = database._get_conn()
        c.execute("DELETE FROM entity_maps WHERE location_id = ?", (CASA,))
        c.commit()
        c.close()

    def _trova(self, nome, dominio="light"):
        return sorted(e["entity_id"] for e in database.discover_entities_for_voice(CASA, nome, domain=dominio))

    def test_la_stanza_intera_vince(self):
        self.assertEqual(self._trova("cucina"), ["light.e1"])
        self.assertEqual(self._trova("Camera"), ["light.e4"])            # non il bagno, che sta nella zona Camera
        self.assertEqual(len(self._trova("Piano Notte")), 4)              # il piano, non la zona con le sole scale

    def _decidi(self, testo, ids, dominio="light", descrizione="x"):
        l = stanze.leggi(testo, self.stanze, luoghi=["Zona Giorno", "Piano Notte"])
        return main._bersaglio_fra_omonime({"mode": "single", "entity_ids": ids, "description": descrizione}, l, CASA,
                                           dominio, l.testo)

    def test_senza_dire_quale_si_chiede(self):
        t = self._decidi("accendi la luce del bagno", ["light.e0"])
        self.assertEqual((t["mode"], t["clarify_message"]), ("clarify", "Quale bagno? Camera o cucina?"))

    def test_se_puo_essere_uno_solo_non_si_chiede(self):
        self.assertEqual(self._decidi("chiudi la tapparella del bagno", ["cover.e3"], "cover")["entity_ids"], ["cover.e3"])
        self.assertEqual(self._decidi("accendi lo specchio del bagno", ["light.e0"])["entity_ids"], ["light.e6"])

    def test_il_nome_del_dispositivo_vale(self):
        t = self._decidi("accendi il boiler del bagno", ["switch.e7"], "switch", "Boiler Bagno")
        self.assertEqual(t["entity_ids"], ["switch.e7"])

    def test_il_router_non_porta_fuori_dalla_stanza_detta(self):
        t = self._decidi("spegni la luce del bagno della cucina", ["light.e0", "light.e1"])
        self.assertEqual(t["entity_ids"], ["light.e0"])

    def test_spegni_tutto_e_di_tutto(self):
        t = self._decidi("spegni tutto nel bagno della camera", ["cover.e3", "light.e2"], None)
        self.assertEqual(t["entity_ids"], ["cover.e3", "light.e2"])
        t = self._decidi("spegni tutto nel bagno della camera", ["cover.e3", "light.e4"], None)
        self.assertEqual(sorted(t["entity_ids"]), ["cover.e3", "light.e2", "light.e6"])

    def test_quello_che_non_c_e_non_si_sostituisce(self):
        manca = {"mode": "clarify", "entity_ids": [], "description": "Bagno Cucina", "match_type": "type_not_in_scope"}
        for t, d in (("accendi la presa del bagno della cucina", "switch"), ("accendi la tv del bagno della cucina", "media_player"),
                     ("accendi il ventilatore del bagno della cucina", "switch"), ("apri le lame del bagno della camera", "cover")):
            l = stanze.leggi(t, self.stanze)
            self.assertEqual(main._bersaglio_fra_omonime(dict(manca), l, CASA, d, l.testo), manca, t)

    def test_l_altra_stanza_del_discorso(self):
        t = self._decidi("accendi la luce della camera, sto andando in bagno", ["light.e2"], descrizione="1 light in Bagno Camera")
        self.assertEqual(t["entity_ids"], ["light.e4"])
        t = self._decidi("accendi la presa del bagno", ["switch.e8"], "switch", "Rilevamento movimento")
        self.assertEqual((t["mode"], t["clarify_message"]), ("clarify", "In bagno non trovo una presa."))

    def test_due_stanze(self):
        t = self._decidi("spegni le luci della camera e del bagno della camera", ["light.e4"])
        self.assertEqual(sorted(t["entity_ids"]), ["light.e2", "light.e4", "light.e6"])

    def test_tranne(self):
        t = self._decidi("spegni tutte le luci tranne quella del bagno della camera",
                         ["light.e0", "light.e1", "light.e2", "light.e4", "light.e5", "light.e6"], descrizione="6 light in ovunque")
        self.assertEqual((t["entity_ids"], t["description"]), (["light.e0", "light.e1", "light.e4", "light.e5"], "4 light in ovunque"))
        t = self._decidi("spegni tutte le luci tranne quella del bagno della camera", ["light.e2"])
        self.assertEqual(t["mode"], "clarify")
        t = self._decidi("chiudi le tapparelle e lascia accesa la luce del bagno della camera", ["cover.e3"], "cover")
        self.assertEqual(t["entity_ids"], ["cover.e3"])
        t = self._decidi("spegni tutte le luci tranne la lampada della camera", ["light.e1", "light.e4"])
        self.assertEqual(t["entity_ids"], ["light.e1"])
        t = self._decidi("spegni tutte le luci tranne la lampada", ["light.e1", "light.e4"])
        self.assertEqual(t["entity_ids"], ["light.e1"])

    def test_riaccendile_vale_per_quelle_di_prima(self):
        database.save_last_action(77, "Luce Bagno", "device", "light", "turn_off", CASA, ["light.e0", "light.e2"],
                                  descrizione="2 dispositivi in Bagno Camera, Bagno Cucina")
        p = main._risolvi_coreferenza("riaccendile", 77, CASA)["payload"]
        self.assertEqual((p["action"], p["_ids"]), ("turn_on", ["light.e0", "light.e2"]))
        self.assertNotIn("_ids", main._risolvi_coreferenza("riaccendile", 77, "altra")["payload"])

    def test_detto(self):
        g = giro.Giro.__new__(giro.Giro)
        g.ctx = {"location": CASA}
        def detto(testo, ids, descrizione, tipo="device"):
            return g._detto(testo, {"entity_ids": ids, "description": descrizione, "match_type": tipo}, "Unknown")
        self.assertTrue(detto("chiudi le tapparelle", ["cover.e3", "cover.x"], "2 dispositivi in ovunque", "type_in_scope"))
        self.assertTrue(detto("spegni le luci del piano notte", ["light.e5"], "Scale"))
        self.assertTrue(detto("spegni tutte le luci", ["light.e0", "light.e1"], "x"))
        self.assertTrue(detto("accendi le luci di sopra", ["light.e5"], "1 light in Scale"))
        self.assertTrue(detto("accendi strip led", ["light.e4"], "Strip Led"))
        self.assertFalse(detto("buona notte, chiudi la tapparella", ["cover.e3"], "Tapparella"))
        for t in ("chiudi tutta la tapparella", "buona notte, chiudi la tapparella", "chiudi piano la tapparella",
                  "buongiorno, chiudi la tapparella", "chiudi la tapparella"):
            self.assertFalse(detto(t, ["cover.e3"], "Tapparella Bagno Camera"), t)

    def test_tutti_i_bagni(self):
        self.assertEqual(sorted(self._decidi("spegni le luci dei bagni", ["light.e0"])["entity_ids"]),
                         ["light.e0", "light.e2", "light.e6"])


class GiaCosi(unittest.TestCase):
    def test_frasi(self):
        s = {"light.a": {"state": "off"}}
        self.assertEqual(giro.gia_cosi("turn_off", s, "Luce Bagno Piscina"), "La luce Bagno Piscina era già spenta.")
        self.assertEqual(giro.gia_cosi("turn_off", s, "1 light in Cucina"), "La luce Cucina era già spenta.")
        self.assertEqual(giro.gia_cosi("turn_off", s, "Luci Piscina"), "Le luci Piscina erano già spente.")
        self.assertEqual(giro.gia_cosi("turn_off", {**s, "light.b": {"state": "off"}}, "2 light in Cucina"),
                         "Le luci in Cucina erano già spente.")
        self.assertEqual(giro.gia_cosi("close_cover", {"cover.a": {"state": "closed"}}, "Tapparella Camera"),
                         "La tapparella Camera era già chiusa.")

    def test_quando_cambia_qualcosa_resta_il_bip(self):
        self.assertIsNone(giro.gia_cosi("turn_off", {"light.a": {"state": "off"}, "light.b": {"state": "on"}}, "x"))
        self.assertIsNone(giro.gia_cosi("turn_on", {"light.a": {"state": "off"}}, "x"))
        self.assertIsNone(giro.gia_cosi("open_cover", {"cover.a": {"state": "open", "attributes": {"current_position": 40}}}, "x"))
        self.assertIsNone(giro.gia_cosi("turn_on", {"script.a": {"state": "on"}}, "x"))


if __name__ == "__main__":
    unittest.main()
