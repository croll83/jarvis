"""Quale stanza, quando piu' stanze si chiamano quasi uguale.

A Napoli i bagni sono cinque: "la luce del bagno della cucina" accendeva anche tutta la cucina
(il testo contiene "cucina" e non "bagno cucina"), "la luce del bagno" ne prendeva uno a caso, e
"il bagno dei pannanzi" (depandance, sentita male) il bagno della piscina.

Le stanze con la stessa prima parola sono una FAMIGLIA (Bagno Cucina, Bagno Camera...). Quando il
testo nomina la famiglia si cerca la parola che le distingue: scritta giusta, o la piu' somigliante
FRA QUELLE POSSIBILI. Il confronto e' solo dentro la famiglia, quindi regge storpiature che contro
tutto il vocabolario di casa sarebbero rumore. Se non c'e', non si tira a indovinare: si chiede.
Misure e casi in tests/test_stanze.py.
"""
import re
from dataclasses import dataclass, field
from difflib import SequenceMatcher
from typing import Dict, List, Optional

# Somiglianza minima e distacco dalla seconda. Misurati il 30/12/2026 su 606 trascrizioni: le
# storpiature di "depandance" stanno fra 0,50 e 0,90, la seconda stanza sotto 0,41
SOGLIA, DISTACCO = 0.5, 0.15
SOGLIA_CAPO = 0.7  # "baglio della cucina": solo se poi c'e' la parola che distingue
_LEGANO = {"di", "del", "della", "dello", "dell", "dei", "degli", "delle", "de", "da", "dal", "dalla", "dai",
           "in", "nel", "nella", "al", "alla", "a", "la", "il", "lo", "le", "l", "i", "e", "the", "quello",
           "quella", "quelli", "quelle", "zona", "stanza", "per", "favore", "grazie", "jarvis", "no", "intendo"}
_TUTTE = {"tutti", "tutte", "entrambi", "entrambe"}
_COMANDO = re.compile(r"^(?:accend|spegn|apr[ie]|chiud|alz|abbass|avvi|ferm|mett|impost|attiv|disattiv|luc[ei]$|"
                      r"lampad|tapparell|clima|presa$|prese$|tv$)")
_FINO_A = 7  # parole dopo la famiglia in cui la parola giusta puo' stare ("quello della cucina")


@dataclass
class Lettura:
    testo: str                                          # con il nome vero della stanza al posto di quello detto
    stanza: Optional[str] = None                        # una sola, sicura
    tutte: List[str] = field(default_factory=list)      # "i bagni", "tutti i bagni"
    dubbie: List[str] = field(default_factory=list)     # nominata la famiglia, non quale
    capo: str = ""


def famiglie(stanze: List[str]) -> Dict[str, Dict[str, str]]:
    """{"bagno": {"cucina": "Bagno Cucina", ...}}: prima parola -> parola che distingue -> nome."""
    f: Dict[str, Dict[str, str]] = {}
    for s in stanze:
        capo, _, resto = s.lower().strip().partition(" ")
        if resto.strip():
            f.setdefault(capo, {})[resto.strip()] = s
    return f


def _somiglia(a: str, b: str) -> float:
    return SequenceMatcher(None, a, b).ratio()


def _quale(dopo: List[re.Match], fam: Dict[str, str], altre: set) -> Optional[tuple]:
    """(parola che distingue, ultimo token usato) fra le parole che seguono la famiglia."""
    vicina = True  # solo la prima parola piena puo' essere storpiata: poi e' un altro discorso
    for i, m in enumerate(dopo[:_FINO_A]):
        parola = m.group().lower()
        if _COMANDO.match(parola):
            return None
        for resto in sorted(fam, key=len, reverse=True):
            n = len(resto.split())
            if " ".join(x.group().lower() for x in dopo[i:i + n]) == resto:
                return resto, dopo[i + n - 1]
        if parola in _LEGANO:
            continue
        if parola in altre:
            return None  # un'altra stanza vera: "il bagno del salotto" non esiste, non si storpia
        if vicina and len(parola) >= 4:
            voti = sorted(((_somiglia(parola, r), r) for r in fam), reverse=True)
            seconda = voti[1][0] if len(voti) > 1 else 0
            if voti[0][0] >= SOGLIA and voti[0][0] - seconda >= DISTACCO \
                    and all(_somiglia(parola, a) < voti[0][0] for a in altre):
                return voti[0][1], m
        vicina = False
    return None


def leggi(testo: str, stanze: List[str], stanza_qui: Optional[str] = None, altrove=()) -> Lettura:
    """Cosa dice il testo sulle stanze che si somigliano. `stanza_qui` = dov'e' il microfono,
    `altrove` = le stanze delle altre case: "il bagno della depandance" detto a Milano non e' il
    Bagno Grande sentito male."""
    vuota = Lettura(testo or "")
    fam = famiglie(stanze)
    if not testo or not fam:
        return vuota
    parole = list(re.finditer(r"[^\W_]+", testo))
    for i, m in enumerate(parole):
        p = m.group().lower()
        for capo, membri in fam.items():
            plurale = p != capo and p in (capo[:-1] + "i", capo[:-1] + "e")
            attaccate = next((r for r in membri if p == capo + r), None)  # "bagnocamera"
            vera = p == capo or plurale
            if not vera and not attaccate and not (len(capo) >= 5 and _somiglia(p, capo) >= SOGLIA_CAPO):
                continue
            altre = {w for s in [*stanze, *altrove] for w in [s.lower().split()[-1]]} - set(membri) - set(fam)
            trovata = (attaccate, m) if attaccate else _quale(parole[i + 1:], membri, altre)
            if trovata:
                nome, coda = membri[trovata[0]], testo[trovata[1].end():]
                altra = leggi(coda, stanze, altrove=altrove)
                if altra.stanza not in (None, nome) and altra.capo == capo:
                    # "il bagno della cucina e il bagno della camera"
                    return Lettura(testo[:m.start()] + nome.lower() + altra.testo, tutte=[nome, altra.stanza], capo=capo)
                return Lettura(testo[:m.start()] + nome.lower() + coda, stanza=nome, capo=capo)
            if not vera or len(membri) < 2:
                continue
            intorno = {x.group().lower() for x in parole[max(0, i - 2):i] + parole[i + 1:i + 3]}
            if plurale or intorno & _TUTTE:
                return Lettura(testo, tutte=sorted(membri.values()), capo=capo)
            qui = (stanza_qui or "").lower().strip()
            if qui in membri or qui in (s.lower() for s in membri.values()):
                nome = membri.get(qui) or next(s for s in membri.values() if s.lower() == qui)
                return Lettura(testo[:m.start()] + nome.lower() + testo[m.end():], stanza=nome, capo=capo)
            return Lettura(testo, dubbie=sorted(membri.values()), capo=capo)
    return vuota


def domanda(capo: str, stanze: List[str]) -> str:
    nomi = [s.lower().partition(" ")[2] for s in stanze]
    return f"Quale {capo}? " + (", ".join(nomi[:-1]) + " o " + nomi[-1]).capitalize() + "?"
