"""Etichette con caratteri vietati (guasto del 20-29/12/2026). Senza modello ne' GPU:
  python -m unittest gliner-router/tests/test_etichette.py   (serve fastapi)"""
import os, sys, unittest
sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import server as s


class Etichette(unittest.TestCase):
    def test_reserved_tokens_never_reach_the_model(self):
        e = ["Pergotenda programma orario (16:30-01:30, 07:00-10:00)", "[L] Luce", "(x)", "Cucina"]
        for p in s._sicure(e):
            for t in s._VIETATI + ("(", ")"):
                self.assertNotIn(t, p)

    def test_original_names_and_order_come_back(self):
        e = ["Cucina", "U1 Fan (riduce camera)", "Box"]
        self.assertEqual(list(s._sicure(e).values()), e)
        self.assertEqual(list(s._sicure(e))[1], "U1 Fan - riduce camera")

    def test_collisions_stay_distinct_and_empty_is_skipped(self):
        m = s._sicure(["Luce (A)", "Luce - A", "()"])
        self.assertEqual(list(m.values()), ["Luce (A)", "Luce - A"])
        self.assertEqual(len(m), 2)

    def test_clean_labels_are_untouched(self):
        e = ["Cucina", "Bagno Camera", "Lame Pergotenda - 90°", "L'albero"]
        self.assertEqual(list(s._sicure(e)), e)


if __name__ == "__main__":
    unittest.main()
