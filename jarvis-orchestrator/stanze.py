"""Quale stanza, quando piu' stanze si chiamano quasi uguale.

A Napoli i bagni sono cinque: "la luce del bagno della cucina" accendeva anche tutta la cucina
(il testo contiene "cucina" e non "bagno cucina"), "la luce del bagno" ne prendeva uno a caso, e
"il bagno dei pannanzi" (depandance, sentita male) il bagno della piscina.

Le stanze con la stessa prima parola sono una FAMIGLIA (Bagno Cucina, Bagno Camera...). Quando il
testo nomina la famiglia si cerca la parola che le distingue, ma solo se e' attaccata alla famiglia
da parole di legame: "il bagno, quello della cucina" si', "il bagno mentre vado in cucina" no.
Scritta giusta, o la piu' somigliante FRA QUELLE POSSIBILI: il confronto e' solo dentro la famiglia,
quindi regge storpiature che contro tutto il vocabolario di casa sarebbero rumore. Se non c'e',
non si tira a indovinare: si chiede. Misure e casi in tests/test_stanze.py.
"""
import re
from dataclasses import dataclass, field, replace
from difflib import SequenceMatcher
from typing import Dict, List, Optional, Tuple

# Somiglianza minima e distacco dalla seconda. Misurati il 30/12/2026 su 606 trascrizioni: le
# storpiature di "depandance" stanno fra 0,50 e 0,90. I nomi corti somigliano a mezzo vocabolario
# ("trenta" a "cameretta", "doccia" a "cucina"): per loro ci vuole di piu'
SOGLIA_LUNGHI, SOGLIA_CORTI, DISTACCO = 0.5, 0.7, 0.15
SOGLIA_CAPO = 0.7  # "baglio della cucina": solo se poi c'e' la parola che distingue
_DI = {"di", "del", "della", "dello", "dell", "dei", "degli", "delle", "de"}
_QUELLO = {"quello", "quella", "quelli", "quelle"}
_LEGANO = _DI | _QUELLO | {"da", "dal", "dalla", "dai", "in", "nel", "nella", "nello", "nei", "al", "alla", "a", "la",
                           "il", "lo", "le", "l", "i", "the", "zona", "stanza", "per", "favore", "grazie", "jarvis",
                           "no", "intendo"}
# Stanno fra il bagno e il suo nome senza cambiare discorso: "il bagno al 30 per cento, quello della cucina"
_VALORE = re.compile(r"^(?:\d+|cento|percento|grad[oi]|met[aà]|tra|fra|minut[oi]|second[oi]|or[ae]|dieci|quindici|"
                     r"(?:vent|trent|quarant|cinquant|sessant|settant|ottant|novant)\w+|ross[ao]|blu|verde|"
                     r"giall[ao]|bianc[ao]|cald[ao]|fredd[ao])$")
_TUTTE = {"tutti", "tutte", "entrambi", "entrambe"}
_QUANTI = {"e", "quanti", "quante", "due", "tre", "quattro", "cinque"}
_COMANDO = re.compile(r"^(?:accend|spegn|apr[ie]|chiud|alz|abbass|avvi|ferm|mett|impost|attiv|disattiv|luc[ei]$|"
                      r"lampad|tapparell|clima|presa$|prese$|tv$)")
_ECCEZIONE = re.compile(r"\b(?:tranne|eccetto|salvo|fuorch[eé]|a\s+parte|ma\s+non|non\s+quell\w+|"
                        r"(?<!o\s)(?<!di\s)(?<!po\s)(?<!po'\s)(?<!a\s)meno\s+(?:quell\w+|il|la|le|i|gli)|lascia\w*\s+(?:acces|spent|apert|chius)\w*)\b", re.I)
_GENERI = [re.compile(r"\b(?:" + g + r")\b", re.I) for g in (
    r"luc[ei]|lampad\w+|farett\w+", r"tapparell\w+|serrand\w+", r"lam[ae]|tend[ae]|pergol\w+", r"tv|tele\w*",
    r"clima|condizionator\w+|riscaldament\w+|termostat\w+", r"pres[ae]", r"port[ae]|cancell\w+")]
_FINO_A = 8  # parole dopo la famiglia in cui la parola giusta puo' stare


@dataclass
class Lettura:
    testo: str                                          # con il nome vero della stanza al posto di quello detto
    stanza: Optional[str] = None                        # una sola, sicura
    tutte: List[str] = field(default_factory=list)      # "i bagni", "tutti i bagni"
    dubbie: List[str] = field(default_factory=list)     # nominata la famiglia, non quale
    capo: str = ""
    con: List[str] = field(default_factory=list)        # le altre dello stesso elenco: "della camera e del bagno"
    tranne: List[str] = field(default_factory=list)     # "tutte le luci tranne quella del bagno"
    eccezione: str = ""                                 # le parole dopo "tranne"; tolte da `testo` se c'e' `tranne`


def famiglie(stanze: List[str]) -> Dict[str, Dict[str, str]]:
    """{"bagno": {"cucina": "Bagno Cucina", ...}}: prima parola -> parola che distingue -> nome."""
    f: Dict[str, Dict[str, str]] = {}
    for s in stanze:
        capo, _, resto = s.lower().strip().partition(" ")
        if resto.strip():
            f.setdefault(capo, {})[resto.strip()] = s
    return f


def _parole(testo: str) -> List[re.Match]:
    return list(re.finditer(r"[^\W_]+", testo))


def _somiglia(a: str, b: str) -> float:
    return SequenceMatcher(None, a, b).ratio()


def _nominate(testo: str, luoghi) -> List[Tuple[int, int, str]]:
    """I luoghi scritti per intero nel testo, il nome piu' lungo prima."""
    nomi = {s.lower(): s for s in luoghi if s}
    if not nomi:
        return []
    scelta = "|".join(re.escape(n) for n in sorted(nomi, key=len, reverse=True))
    return [(m.start(), m.end(), nomi[m.group()]) for m in re.finditer(rf"\b(?:{scelta})\b", testo.lower())]


def _in_elenco(fra: str) -> bool:
    """" e della ", ", ", " e la luce della ": due stanze dello stesso comando."""
    p = [m.group().lower() for m in _parole(fra)]
    return ("e" in p or "," in fra) and all(w in _LEGANO or w in ("e", "ed", "anche", "poi", "luce", "luci") for w in p)


def _con(testo: str, inizio: int, fine: int, luoghi) -> List[str]:
    """Le stanze dette nello stesso elenco di quella che sta in testo[inizio:fine]."""
    if sum(bool(g.search(testo)) for g in _GENERI) > 1:
        return []  # "la tv in salotto e le luci in camera": due comandi, non un elenco
    trovate, con, p = _nominate(testo, luoghi), [], fine
    for a, b, nome in trovate:
        if a >= p:
            if not _in_elenco(testo[p:a]):
                break
            con, p = con + [nome], b
    p = inizio
    for a, b, nome in reversed(trovate):
        if b <= p:
            if not _in_elenco(testo[b:p]):
                break
            con, p = con + [nome], a
    return con


def _comandata(testo: str, pos: int) -> bool:
    """Il luogo che comincia a `pos` e' quello del comando: "accendi la luce in ...", non "sono in ..."."""
    for m in reversed(_parole(testo[:pos])):
        p = m.group().lower()
        if _COMANDO.match(p):
            return True
        if p not in _LEGANO and p not in _TUTTE and p not in ("tutto", "tutta", "anche"):
            return False
    return False


def _in_mezzo(fra: str) -> str:
    """Quello che sta fra la famiglia e il nome senza le parole di legame in coda:
    " al 30 per cento, quello della " -> " al 30 per cento"."""
    p = _parole(fra)
    while p and p[-1].group().lower() in _LEGANO | {"e"}:
        p.pop()
    if not p:
        return ""
    return fra[:p[-1].end()] + ("%" if fra[p[-1].end():].startswith("%") else "")


def _quale(testo: str, capo_fine: int, dopo: List[re.Match], fam: Dict[str, str], altre: set, luoghi,
           plurale: bool) -> Optional[tuple]:
    """(parola che distingue, primo token, ultimo token) fra le parole che seguono la famiglia."""
    lega, valore, virgola = "", False, False
    for i, m in enumerate(dopo[:_FINO_A]):
        parola = m.group().lower()
        virgola = virgola or "," in testo[(dopo[i - 1].end() if i else capo_fine):m.start()]
        if _COMANDO.match(parola):
            return None
        if parola == "e":
            # "del bagno e della cucina" e' un "della" sentito male; "in bagno e in cucina" sono due stanze
            if plurale or i + 1 >= len(dopo) or dopo[i + 1].group().lower() not in _DI:
                return None
            virgola = True
            continue
        for resto in sorted(fam, key=len, reverse=True):
            n = len(resto.split())
            if " ".join(x.group().lower() for x in dopo[i:i + n]) == resto:
                ultimo = dopo[i + n - 1]
                if valore and lega not in _DI | _QUELLO:
                    return None
                if virgola and (plurale or _con(testo, m.start(), ultimo.end(), luoghi)):
                    return None  # "del bagno, della cucina e della camera": un elenco
                return resto, m, ultimo
        if parola in altre:
            return None  # un'altra stanza vera: "il bagno del salotto" non esiste, non si storpia
        if parola in _LEGANO:
            lega = parola
            continue
        if _VALORE.match(parola):
            lega, valore = "", True
            continue
        # storpiata: solo attaccata ("bagno pannanzi") o retta da "di" ("bagno dei pannanzi")
        if len(parola) >= 4 and not valore and (i == 0 or lega in _DI):
            voti = sorted(((_somiglia(parola, r), r) for r in fam), reverse=True)
            seconda = voti[1][0] if len(voti) > 1 else 0
            soglia = SOGLIA_LUNGHI if len(voti[0][1]) >= 9 and not virgola else SOGLIA_CORTI
            if voti[0][0] >= soglia and voti[0][0] - seconda >= DISTACCO \
                    and all(_somiglia(parola, a) < voti[0][0] for a in altre):
                return voti[0][1], m, m
        return None  # un altro discorso: "non quella...", "mentre vado...", "di sopra"
    return None


def _famiglia(testo: str, stanze: List[str], qui: str, altrove, luoghi) -> Lettura:
    vuota = Lettura(testo)
    fam = famiglie(stanze)
    parole = _parole(testo)
    for i, m in enumerate(parole):
        p = m.group().lower()
        for capo, membri in fam.items():
            plurale = p != capo and p in (capo[:-1] + "i", capo[:-1] + "e")
            attaccate = next((r for r in membri if p == capo + r), None)  # "bagnocamera"
            vera = p == capo or plurale
            if not vera and not attaccate and not (len(capo) >= 5 and _somiglia(p, capo) >= SOGLIA_CAPO):
                continue
            altre = {w for s in [*stanze, *altrove] for w in [s.lower().split()[-1]]} - set(membri) - set(fam)
            trovata = (attaccate, m, m) if attaccate else \
                _quale(testo, m.end(), parole[i + 1:], membri, altre, luoghi, plurale)
            if not trovata and (not vera or len(membri) < 2):
                continue
            if not trovata and any(x.group().lower() == capo for x in parole[i + 1:]):
                continue  # "del bagno, il bagno della cucina": conta la seconda
            fine = trovata[2].end() if trovata else m.end()
            con = _con(testo, m.start(), fine, luoghi)
            if not _comandata(testo, m.start()):
                # "sono in bagno, accendi la luce in cucina": la stanza del comando e' l'altra
                altra = next((n for a, b, n in _nominate(testo, stanze) if (b <= m.start() or a >= fine)
                              and n not in con and _comandata(testo, a)), None)
                if altra:
                    return Lettura(testo, stanza=altra, capo=altra.lower())
            elif any(b <= m.start() and n not in con and _comandata(testo, a)
                     for a, b, n in _nominate(testo, luoghi)):
                return vuota  # "accendi la luce in salotto e spegni quella del bagno": il primo comando e' un altro
            if trovata:
                nome = membri[trovata[0]]
                suoi = [membri.get(n.lower()) for n in con]
                if plurale and con and all(suoi):  # "i bagni della camera e della cucina"
                    return Lettura(testo, tutte=[nome, *suoi], capo=capo)
                mezzo = "" if attaccate else _in_mezzo(testo[m.end():trovata[1].start()])
                davanti, coda = testo[:m.start()] + nome.lower() + mezzo, testo[fine:]
                altra = _famiglia(coda, stanze, "", altrove, luoghi)
                if altra.stanza not in (None, nome) and altra.capo == capo:
                    # "il bagno della cucina e il bagno della camera"
                    return Lettura(davanti + altra.testo, tutte=[nome, altra.stanza], capo=capo)
                return Lettura(davanti + coda, stanza=nome, capo=capo, con=con)
            seguono = {x.group().lower() for x in parole[i + 1:]}
            if plurale or (seguono & _TUTTE and seguono <= _TUTTE | _QUANTI):
                return Lettura(testo, tutte=sorted(membri.values()), capo=capo, con=con)
            # il microfono in Camera, nel Bagno Camera o in Sala Depandance: il bagno e' il suo
            nome = membri.get(qui) or membri.get(qui.split()[-1] if qui else "")
            if nome:
                return Lettura(testo[:m.start()] + nome.lower() + testo[m.end():], stanza=nome, capo=capo, con=con)
            return Lettura(testo, dubbie=sorted(membri.values()), capo=capo, con=con)
    return vuota


def _quelli(testo: str, stanze: List[str]) -> str:
    """"la luce del bagno della camera e di quello della cucina": quello = il bagno. Solo con "quello" e un
    apparecchio al femminile, altrimenti puo' essere l'apparecchio ("e quella della cucina" = la luce)."""
    if not re.search(r"\b(?:luc[ei]|lampad\w+|tapparell\w+|pres[ae])\b", testo, re.I):
        return testo
    for capo, membri in famiglie(stanze).items():
        if capo.endswith("a"):
            continue
        resti = "|".join(re.escape(r) for r in sorted(membri, key=len, reverse=True))
        di = r"(?:(?:di|del|della|dello)\s+)?"
        testo = re.sub(rf"(?i)(\b{capo}\s+{di}(?:{resti})\s*(?:,|\be\b)\s*(?:e\s+)?)(di|a|in|per)?\s*\bquello\s+{di}({resti})\b",
                       lambda m: f"{m[1]}{'del ' if m[2] == 'di' else ''}{capo} {m[3]}", testo)
    return testo


def leggi(testo: str, stanze: List[str], stanza_qui: Optional[str] = None, altrove=(), luoghi=()) -> Lettura:
    """Cosa dice il testo sulle stanze che si somigliano. `stanza_qui` = dov'e' il microfono,
    `altrove` = le stanze delle altre case ("il bagno della depandance" detto a Milano non e' il
    Bagno Grande sentito male), `luoghi` = anche zone e piani di questa casa."""
    if not testo or not stanze:
        return Lettura(testo or "")
    luoghi = list(dict.fromkeys([*stanze, *luoghi]))
    qui = (stanza_qui or "").lower().strip()
    testo = _quelli(testo, stanze)
    e = _ECCEZIONE.search(testo)
    if e and any(_COMANDO.match(m.group().lower()) for m in _parole(testo[:e.start()])):
        coda = testo[e.end():]
        if any(re.match(r"(?:accend|spegn|apr[ie]|chiud|alz|abbass)", m.group().lower()) for m in _parole(coda)):
            return Lettura(testo)  # due comandi: non e' roba da qui
        prima = re.sub(r"[\s,;.:]+(?:e|ma)?$", "", testo[:e.start()].rstrip())
        meglio = re.search(r"(?:,\s*(?:ma\s+)?|\bma\s+)(quell[oa]\s.*)$", coda)
        if meglio and "non" in e.group().lower():  # "non quello della camera, quello della cucina"
            prima, coda = f"{prima} {meglio.group(1)}", coda[:meglio.start()]
        l = _famiglia(coda, stanze, qui, altrove, luoghi)
        fuori = [l.stanza] if l.stanza else (l.tutte or l.dubbie)
        fuori = list(dict.fromkeys([*fuori, *l.con] if l.capo else [n for _a, _b, n in _nominate(coda, luoghi)]))
        if fuori:
            ultimo = max((coda.lower().rfind(w) + len(w) for n in [*fuori, l.capo] if n
                          for w in [n.lower().split()[-1]] if w in coda.lower()), default=len(coda))
            valore = coda[ultimo:]
            if any(_VALORE.match(m.group().lower()) for m in _parole(valore)):
                prima += valore  # "tutte le luci tranne la cucina al 30 per cento"
            testa = _una_o_piu(prima, stanze, qui, altrove, luoghi)
            # "i bagni tranne quello della cucina": non la cucina, il suo bagno
            fuori = [famiglie(stanze).get(testa.capo, {}).get(n.lower(), n) for n in fuori]
            return replace(testa, tranne=fuori, eccezione=coda, tutte=[n for n in testa.tutte if n not in fuori],
                           dubbie=[n for n in testa.dubbie if n not in fuori])
        return replace(_una_o_piu(testo, stanze, qui, altrove, luoghi), eccezione=coda)
    return _una_o_piu(testo, stanze, qui, altrove, luoghi)


def _una_o_piu(testo: str, stanze: List[str], qui: str, altrove, luoghi) -> Lettura:
    l = _famiglia(testo, stanze, qui, altrove, luoghi)
    if not l.capo:
        # nessuna famiglia, ma due stanze: "le luci della cucina e del salotto" ne faceva una sola
        for a, b, nome in _nominate(testo, luoghi):
            con = _con(testo, a, b, luoghi) if _comandata(testo, a) else []
            if con:
                return Lettura(testo, stanza=nome, capo=nome.lower(), con=con)
    return l


def completa(testo: str, capo: str, risposta: str) -> str:
    """La risposta a "Quale bagno?" al suo posto: "in bagno accendi la luce" + "cucina"."""
    r = re.sub(r"[\s,;.:!?]+$", "", risposta.strip())
    m = next((m for m in _parole(testo) if m.group().lower() == capo), None)
    if not m:
        return f"{testo} {r}"
    if {x.group().lower() for x in _parole(r)} & _TUTTE:
        e = _ECCEZIONE.search(r)
        return testo[:m.start()] + f"tutti i {capo[:-1]}i" + testo[m.end():] + (f" {r[e.start():]}" if e else "")
    # "il bagno della cucina", "cucina e camera": la famiglia c'e' gia', e vale per ogni parte
    parti = [re.sub(rf"(?i)^.*\b(?:{capo}|quell[oa])\b\s*(?=\w)", "", x) for x in re.split(r"(?i)\s+e\s+", r)]
    r = f" e {capo} ".join(x for x in parti if x)
    return f"{testo[:m.end()]} {r}{testo[m.end():]}"


def domanda(capo: str, stanze: List[str]) -> str:
    nomi = [s.lower().partition(" ")[2] for s in stanze]
    return f"Quale {capo}? " + (", ".join(nomi[:-1]) + " o " + nomi[-1]).capitalize() + "?"
