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
        self.assertTrue(stanze.leggi("accendi la luce del bagno", MARE, "Salotto").dubbie)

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
             ("switch", "Boiler Bagno", "Impianti", "Impianti", "Impianti")]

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
        l = stanze.leggi(testo, self.stanze)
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
