"""Accessi fisici a L3 su ogni canale (decisione di Marco del 14/12/2026).

Porte, cancelli, portoni, garage e antifurto chiedono conferma: le entita' censite nelle due
case hanno un override per prefisso in security_levels.ENTITY_LEVEL_OVERRIDES. Le tapparelle
restano al livello del dominio cover (L2).

  cd jarvis-orchestrator && python -m unittest -v tests.test_security_accessi
"""
import unittest

import security_levels as sl

L2, L3 = sl.SecurityLevel.L2_SENSITIVE, sl.SecurityLevel.L3_PROTECTED

# entity_id reali (censimento del 14/12/2026) e futuri nomi coperti dai prefissi
ACCESSI = [
    ("cover", "open_cover", "cover.smart_garage_door_1909128599406790801148e1e9517e70_garage"),  # Porta Box, Albani
    ("button", "press", "button.bticino_hometouch_unlock_door_1"),  # Via Albani / Pedonale
    ("button", "press", "button.bticino_hometouch_unlock_door_2"),  # Via Madruzzo / Carrabile
    ("button", "press", "button.bticino_hometouch_unlock_door_3"),  # Scala B, Albani
    ("script", "turn_on", "script.rientro_a_casa"),  # Wagmi: apre il Carrabile
    ("automation", "trigger", "automation.rientro_a_casa"),
    ("script", "turn_on", "script.ventilazione_antifurto_sospendi"),
    ("script", "turn_on", "script.ventilazione_antifurto_ripristina"),
    ("cover", "open_cover", "cover.cancello_carrabile"),
    ("cover", "open_cover", "cover.portone"),
    ("cover", "open_cover", "cover.garage"),
]


class AccessiL3(unittest.TestCase):
    def test_every_access_is_l3(self):
        for dom, svc, eid in ACCESSI:
            with self.subTest(eid=eid):
                self.assertEqual(sl.get_entity_level_override(eid), L3)
                _, _, level, _ = sl.check_security(dom, svc, "voice", entity_id=eid)
                self.assertEqual(level, L3)

    def test_access_from_l2_channel_needs_approval(self):
        for dom, svc, eid in ACCESSI:
            with self.subTest(eid=eid):
                ok, reason, level, chmax = sl.check_security(dom, svc, "api_tools", entity_id=eid)
                self.assertFalse(ok)
                self.assertTrue(reason.startswith("APPROVAL_REQUIRED"), reason)
                self.assertEqual((level, chmax), (L3, L2))

    def test_untrusted_channel_stays_blocked(self):
        ok, reason, *_ = sl.check_security(
            "button", "press", "untrusted", entity_id="button.bticino_hometouch_unlock_door_2")
        self.assertFalse(ok)
        self.assertTrue(reason.startswith("BLOCKED"))

    def test_ordinary_cover_stays_l2(self):
        for eid in ("cover.tapparella_camera", "cover.tapparella_porta_cucina"):
            with self.subTest(eid=eid):
                self.assertIsNone(sl.get_entity_level_override(eid))
                ok, _, level, _ = sl.check_security("cover", "open_cover", "api_tools", entity_id=eid)
                self.assertTrue(ok)
                self.assertEqual(level, L2)

    def test_garage_side_entities_are_not_openers(self):
        # Luce, refresh/riavvio del Meross e buzzer della Porta Box non aprono niente
        for eid in ("light.luce_box",
                    "button.smart_garage_door_1909128599406790801148e1e9517e70_reload",
                    "switch.porta_box_buzzerenable",
                    "script.esco"):
            with self.subTest(eid=eid):
                self.assertIsNone(sl.get_entity_level_override(eid))


if __name__ == "__main__":
    unittest.main()
