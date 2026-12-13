"""Auto-registrazione dei device dell'app: watch e occhiali col device_id loro.

Caso reale del 13/12/2026: gli occhiali (app 0.6.2, controller col device_id gemello del
telefono) sono stati creati senza nome, senza utente forzato e con use_internal_speaker=0,
cosi' la risposta TTS e' finita sullo speaker di Home Assistant. Con l'hello che porta
parent_device_id e device_kind, il device nuovo prende i default del telefono.

DB SQLite temporaneo, niente rete. Gira anche fuori dal container:
  cd jarvis-orchestrator && REDIS_URL=redis://x MEM0_BASE_URL=http://x \\
    python3 -m unittest -v tests.test_device_registration
"""
import os
import tempfile
import unittest
from pathlib import Path

os.environ.setdefault("REDIS_URL", "redis://127.0.0.1:1/0")
os.environ.setdefault("MEM0_BASE_URL", "http://127.0.0.1:1")
os.environ.setdefault("JARVIS_MEMORY_URL", "http://127.0.0.1:1")
os.environ.setdefault("JARVIS_MEMORY_TOKEN", "test")
os.environ.setdefault("AI_AGENT_TOKEN", "test-token")

import database  # noqa: E402

PHONE = "E24D32F67CCC"
GLASSES = "E24D32F67CCE"   # JarvisConfig.siblingId(PHONE, 2)
WATCH = "E24D32F67CCD"


class DeviceRegistrationTest(unittest.TestCase):

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self._old = database.DB_PATH
        database.DB_PATH = Path(self._tmp.name) / "jarvis_state.db"
        database.init_db()
        self.marco_id = database.create_user("Marco")
        self.assertIsNotNone(self.marco_id)
        # Il telefono di Marco, configurato a mano dalla dashboard
        database.register_unknown_voice_device(PHONE, firmware_version="android-0.6.2", device_type="AndroidPhone")
        database.upsert_voice_device(PHONE, friendly_name="Telefono Marco", location_id="napoli",
                                     use_internal_speaker=True)
        database.set_device_forced_user(PHONE, self.marco_id)

    def tearDown(self):
        database.DB_PATH = self._old
        self._tmp.cleanup()

    def test_glasses_withParent_getPhoneDefaults(self):
        dev = database.register_unknown_voice_device(
            GLASSES, firmware_version="android-0.6.3", device_type="AndroidPhone",
            parent_device_id=PHONE, device_kind="glasses")
        self.assertIsNone(dev.friendly_name)              # resta tra i device da configurare
        self.assertTrue(dev.use_internal_speaker)
        self.assertEqual(self.marco_id, dev.forced_user_id)
        self.assertEqual("napoli", dev.location_id)
        self.assertIn("occhiali", dev.notes)
        self.assertIn(PHONE, dev.notes)
        self.assertFalse(dev.live_on_wake)

    def test_watch_withParent_getsPhoneDefaults(self):
        dev = database.register_unknown_voice_device(
            WATCH, device_type="AndroidWear", parent_device_id=PHONE.lower())
        self.assertTrue(dev.use_internal_speaker)
        self.assertEqual(self.marco_id, dev.forced_user_id)
        self.assertIn("watch", dev.notes)

    def test_androidWithoutParent_onlyInternalSpeaker(self):
        dev = database.register_unknown_voice_device(GLASSES, device_type="AndroidPhone")
        self.assertTrue(dev.use_internal_speaker)
        self.assertIsNone(dev.forced_user_id)
        self.assertIsNone(dev.notes)

    def test_parentNotSibling_ignored(self):
        # Un hello qualsiasi non copia l'utente forzato di un device che non e' il suo gemello
        dev = database.register_unknown_voice_device(
            "AABBCCDDEEF1", device_type="AndroidPhone", parent_device_id=PHONE, device_kind="glasses")
        self.assertIsNone(dev.forced_user_id)
        self.assertTrue(dev.use_internal_speaker)

    def test_unknownParent_ignored(self):
        dev = database.register_unknown_voice_device(
            "112233445566", device_type="AndroidPhone", parent_device_id="112233445564")
        self.assertIsNone(dev.forced_user_id)

    def test_atom_unchanged(self):
        dev = database.register_unknown_voice_device(
            "A1B2C3D4E5F7", firmware_version="1.2.3", device_type="AtomS3R",
            parent_device_id="A1B2C3D4E5F6")
        self.assertFalse(dev.use_internal_speaker)
        self.assertIsNone(dev.forced_user_id)
        self.assertIsNone(dev.notes)

    def test_existingDevice_notTouched(self):
        # Gia' registrato (configurato a mano): l'hello aggiorna solo last_seen/fw/tipo
        database.register_unknown_voice_device(GLASSES, device_type="AtomS3R")
        dev = database.register_unknown_voice_device(
            GLASSES, device_type="AndroidPhone", parent_device_id=PHONE, device_kind="glasses")
        self.assertFalse(dev.use_internal_speaker)
        self.assertIsNone(dev.forced_user_id)

    def test_isSiblingDeviceId(self):
        self.assertTrue(database.is_sibling_device_id(GLASSES, PHONE))
        self.assertTrue(database.is_sibling_device_id(GLASSES.lower(), PHONE))
        self.assertFalse(database.is_sibling_device_id(PHONE, PHONE))
        self.assertFalse(database.is_sibling_device_id("E24D32F67CC", PHONE))
        self.assertFalse(database.is_sibling_device_id("F24D32F67CCE", PHONE))
        self.assertFalse(database.is_sibling_device_id("", ""))


if __name__ == "__main__":
    unittest.main()
