"""Prove senza GPU: python -m unittest prova_scegli"""
import unittest

import numpy as np

from server import CHUNK, HOP, RATE, Voce, scegli


class Scegli(unittest.TestCase):
    def test_soglia_e_distacco(self):
        self.assertEqual(scegli({1: 0.5, 3: 0.1}, 1.0, None), 1)
        self.assertIsNone(scegli({1: 0.35, 3: 0.0}, 5.0, None), "sotto soglia")
        self.assertIsNone(scegli({1: 0.5, 3: 0.4}, 5.0, None), "troppo vicini")

    def test_un_momento_incerto_non_toglie_il_nome_una_frase_di_un_altro_si(self):
        self.assertEqual(scegli({1: 0.3, 3: 0.0}, 3.0, 1), 1)
        self.assertEqual(scegli({1: 0.1, 3: 0.0}, 1.0, 1), 1, "troppo breve per smentire")
        self.assertIsNone(scegli({1: 0.1, 3: 0.0}, 2.0, 1))
        self.assertEqual(scegli({1: 0.1, 3: 0.6}, 1.0, 1), 3)


class Frasi(unittest.TestCase):
    def test_ogni_frase_si_confronta_da_sola(self):
        v, x, frame, fatti = Voce(), np.ones(CHUNK * HOP, np.float32), 0, []
        for passo in range(30):
            if passo != 12 and not 12 < passo < 16:  # una pausa di 4 passi
                v.aggiungi(x, frame)
                a = v.da_confrontare()
                if a is not None:
                    fatti.append((passo, round(len(a) / RATE, 2)))
                    v.uid, v.secondi = 1, len(a) / RATE
            frame += CHUNK
        self.assertEqual(fatti[0], (4, 1.2))
        self.assertIn((20, 1.2), fatti, "dopo la pausa ricomincia")

    def test_pezzi_corti_messi_insieme(self):
        v, x = Voce(), np.ones(CHUNK * HOP * 2, np.float32)
        v.aggiungi(x, 0)
        self.assertIsNone(v.da_confrontare())
        v.aggiungi(x, 1000)
        self.assertIsNone(v.da_confrontare())
        v.aggiungi(x, 2000)
        self.assertEqual(len(v.da_confrontare()), 3 * CHUNK * HOP * 2)


if __name__ == "__main__":
    unittest.main()
