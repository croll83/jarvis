"""Storpiature di "depandance" sentite dal vivo: devono arrivare al router gia' corrette."""
import unittest

from ai_engines import _apply_safe_stt_aliases


class AliasDepandance(unittest.TestCase):
    def test_storpiature_sentite(self):
        for detta in ("accendi le luci del bagno dei panns",
                      "spegni le luci del bagno dei pannanzi",
                      "spegni le luci del bagno dei pandanzi",
                      "spegni la luce del bagno di pannanzi"):
            with self.subTest(detta):
                self.assertTrue(_apply_safe_stt_aliases(detta).endswith("bagno depandance"), _apply_safe_stt_aliases(detta))

    def test_italiano_vero_resta(self):
        for detta in ("stendi i panni in bagno", "ho mal di pancia", "accendi il bagno dei panni"):
            with self.subTest(detta):
                self.assertEqual(_apply_safe_stt_aliases(detta), detta)


if __name__ == "__main__":
    unittest.main()
