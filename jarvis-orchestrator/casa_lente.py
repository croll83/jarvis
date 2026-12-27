"""Menu Casa sugli occhiali: logica pura (ai-glasses/DESIGN-casa-occhiali.md, sezione 5).

La dashboard custom salva dentro HA (frontend/set_system_data, chiave jarvis_lens) una versione
ridotta di sé: pagine, righe ed entità. Qui si legge quell'export, lo si unisce agli stati e si
ottiene la "vista" per il telefono, che non contiene mai entity_id. Il telefono rimanda solo id
della riga e operazione: servizio, livello di sicurezza e conferma si decidono qui.

Tre regole che non dipendono né dall'export né dall'app:
- una riga con un dominio non ammesso o con un'entità di MAI_DALLA_LENTE si scarta alla lettura;
- `run`, `por` e tutto ciò che è L3 partono solo dopo la conferma (serve_conferma);
- un comando dall'esito incerto non si ritenta mai.

Niente rete: HTTP e WebSocket stanno in casa_api.py.
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import math
import re
import secrets
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable, Dict, List, Optional, Set, Tuple

from security_levels import MAI_DALLA_LENTE, SecurityLevel, check_security

# Canale per check_security. Il permesso L3 si passa a ogni controllo e NON sta in
# DEFAULT_CHANNEL_PERMISSIONS: gli endpoint /api/tools accettano il nome del canale da chi
# chiama e non chiedono la conferma, quindi per loro questo canale deve restare bloccato.
CANALE = "lente_casa"
PERMESSI_CANALE = {CANALE: SecurityLevel.L3_PROTECTED}

EXPORT_V = 1
EXPORT_BYTE_MAX = 64 * 1024
PAGINE_MAX = 120
RIGHE_MAX = 300
ENTITA_MAX = 20
TITOLO_MAX = 22
DOMANDA_MAX = 60

CONFERMA_TTL_S = 30
PAUSA_S = 5.0        # dopo un run o un por: button.press non è idempotente
GESTO_TTL_S = 120.0

# Tipo di riga -> domini ammessi. `val` si legge soltanto.
DOMINI: Dict[str, Tuple[str, ...]] = {
    "tog": ("light", "climate"),
    "run": ("script", "button"),
    "por": ("cover",),
    "val": ("sensor", "climate", "alarm_control_panel"),
}
OPERAZIONI: Dict[str, Tuple[str, ...]] = {
    "tog": ("on", "off"),
    "run": ("avvia",),
    "por": ("apri", "chiudi"),
    "val": (),
}
RE_RIGA = re.compile(r"[0-9a-f]{12}")
RE_ENTITA = re.compile(r"[a-z0-9_]+\.[a-z0-9_]+")
RE_ATTRIBUTO = re.compile(r"[a-z0-9_]{1,40}")
RE_ICONA = re.compile(r"[a-z0-9-]{1,40}")      # nome mdi senza "mdi:"; la traduce l'app

NON_DISPONIBILE = "n.d."
TESTI_PORTA = {"open": "aperta", "closed": "chiusa", "opening": "si apre", "closing": "si chiude"}
TESTI_ANTIFURTO = {
    "disarmed": "disinserito", "armed_away": "inserito", "armed_vacation": "inserito",
    "armed_home": "parziale", "armed_night": "parziale", "armed_custom_bypass": "parziale",
    "arming": "si attiva", "disarming": "si spegne", "pending": "preallarme",
    "triggered": "ALLARME",
}
VERBI = {"on": "Accendere", "off": "Spegnere", "avvia": "Avviare", "apri": "Aprire",
         "chiudi": "Chiudere"}

# errore -> (HTTP, testo già pronto per la lente)
ERRORI: Dict[str, Tuple[int, str]] = {
    "richiesta": (400, "Richiesta non valida"),
    "auth": (401, "Non autorizzato"),
    "device": (403, "Non autorizzato"),
    "non_permesso": (403, "Non autorizzato"),
    "riga": (404, "Menu cambiato"),
    "casa": (404, "Menu cambiato"),
    "non_disponibile": (409, "Non risponde"),
    "stato_cambiato": (409, "Stato cambiato"),
    "pausa": (409, "Aspetta un attimo"),
    "scaduta": (410, "Conferma scaduta"),
    "ha_errore": (502, "La casa ha rifiutato"),
    "ha_offline": (503, "Casa non raggiungibile"),
    "export_assente": (503, "Apri una volta la dashboard"),
    "export_versione": (503, "Aggiorna Jarvis"),
    "non_configurato": (503, "Non configurato"),
}

Stati = Dict[str, Dict[str, Any]]


class CasaErrore(Exception):
    """Errore dell'endpoint: il codice decide HTTP e testo (tabella ERRORI). `altro` sono campi
    in più per il telefono."""

    def __init__(self, errore: str, **altro: Any):
        super().__init__(errore)
        self.errore = errore
        self.status, self.testo = ERRORI[errore]
        self.altro = altro

    def corpo(self) -> Dict[str, Any]:
        return {"errore": self.errore, "testo": self.testo, **self.altro}


# ---- export ------------------------------------------------------------------------------
@dataclass(frozen=True)
class Riga:
    id: str
    titolo: str
    k: str
    entita: Tuple[str, ...]
    domanda: str = ""
    stanza: str = ""
    attributo: Optional[str] = None
    unita: str = ""
    decimali: Optional[int] = None
    icona: str = ""

    @property
    def dominio(self) -> str:
        return self.entita[0].split(".", 1)[0]


@dataclass
class Pagina:
    titolo: str
    su: Optional[str]
    pagine: List[str]
    righe: List[str]
    testa: List[str]
    icona: str = ""


@dataclass
class Export:
    nome: str
    rev: str
    home: List[str]
    pagine: Dict[str, Pagina]
    righe: Dict[str, Riga]
    scartate: List[str] = field(default_factory=list)   # motivi, per i log: mai titoli né entità


def _testo(v: Any, massimo: int) -> str:
    """Testo su una riga, senza caratteri di controllo, tagliato con i puntini."""
    if not isinstance(v, str):
        return ""
    s = " ".join("".join(ch if ch.isprintable() else " " for ch in v).split())
    return s if len(s) <= massimo else s[:massimo - 1].rstrip() + "…"


def _icona(v: Any) -> str:
    return v if isinstance(v, str) and RE_ICONA.fullmatch(v) else ""


def _elenco(v: Any) -> List[str]:
    return list(dict.fromkeys(x for x in v if isinstance(x, str))) if isinstance(v, list) else []


def _leggi_riga(rid: Any, r: Any) -> Tuple[Optional[Riga], str]:
    """(riga, "") oppure (None, motivo dello scarto)."""
    if not isinstance(rid, str) or not RE_RIGA.fullmatch(rid) or not isinstance(r, dict):
        return None, "illeggibile"
    k = r.get("k")
    if not isinstance(k, str) or k not in DOMINI:
        return None, "tipo sconosciuto"
    titolo = _testo(r.get("t"), TITOLO_MAX)
    entita = r.get("e")
    if not titolo or not isinstance(entita, list) or not 1 <= len(entita) <= ENTITA_MAX:
        return None, "illeggibile"
    if len(entita) > 1 and k != "tog":
        return None, "gruppo non ammesso"
    # il formato si controlla su ogni voce: HA accetta anche "a.b, c.d" come elenco
    if not all(isinstance(e, str) and RE_ENTITA.fullmatch(e) for e in entita):
        return None, "entità illeggibile"
    if any(e.startswith(MAI_DALLA_LENTE) for e in entita):
        return None, "mai dalla lente"
    domini = {e.split(".", 1)[0] for e in entita}
    if len(domini) != 1 or not domini <= set(DOMINI[k]):
        return None, "dominio non ammesso"
    a, d = r.get("a"), r.get("d")
    return Riga(
        id=rid, titolo=titolo, k=k, entita=tuple(dict.fromkeys(entita)),
        domanda=_testo(r.get("c"), DOMANDA_MAX), stanza=_testo(r.get("z"), TITOLO_MAX),
        attributo=a if isinstance(a, str) and RE_ATTRIBUTO.fullmatch(a) else None,
        unita=_testo(r.get("u"), 6),
        decimali=d if isinstance(d, int) and not isinstance(d, bool) and 0 <= d <= 3 else None,
        icona=_icona(r.get("ic")),
    ), ""


def leggi_export(v: Any) -> Export:
    """Export v1 ripulito, oppure CasaErrore. Ciò che non si capisce si scarta."""
    if not isinstance(v, dict):
        raise CasaErrore("export_assente")
    if v.get("v") != EXPORT_V or isinstance(v.get("v"), bool):
        raise CasaErrore("export_versione")
    pagine, righe = v.get("pagine"), v.get("righe")
    if (not isinstance(pagine, dict) or not isinstance(righe, dict)
            or len(pagine) > PAGINE_MAX or len(righe) > RIGHE_MAX
            or len(json.dumps(v, ensure_ascii=False, separators=(",", ":")).encode()) > EXPORT_BYTE_MAX):
        raise CasaErrore("export_assente")

    scartate: List[str] = []
    buone: Dict[str, Riga] = {}
    for rid, r in righe.items():
        riga, motivo = _leggi_riga(rid, r)
        if riga is None:
            scartate.append(motivo)
        else:
            buone[riga.id] = riga

    lette: Dict[str, Pagina] = {}
    for pid, p in pagine.items():
        titolo = _testo(p.get("t"), TITOLO_MAX) if isinstance(p, dict) else ""
        if not titolo or len(pid) > 64:
            scartate.append("pagina illeggibile")
            continue
        lette[pid] = Pagina(
            titolo=titolo, su=p.get("su") if isinstance(p.get("su"), str) else None,
            pagine=_elenco(p.get("p")), righe=[r for r in _elenco(p.get("r")) if r in buone],
            testa=[r for r in _elenco(p.get("testa")) if r in buone and buone[r].k == "val"],
            icona=_icona(p.get("ic")))

    # una pagina rimasta senza niente (per esempio solo righe di tipi futuri) sparisce, e così
    # quella che conteneva soltanto lei
    while True:
        for p in lette.values():
            p.pagine = [x for x in p.pagine if x in lette]
        vuote = [pid for pid, p in lette.items() if not p.pagine and not p.righe]
        if not vuote:
            break
        for pid in vuote:
            del lette[pid]
    for p in lette.values():
        if p.su not in lette:
            p.su = None

    return Export(nome=_testo(v.get("nome"), TITOLO_MAX) or "Casa", rev=_testo(v.get("rev"), 40),
                  home=[h for h in _elenco(v.get("home")) if h == "accese" or h in lette],
                  pagine=lette, righe=buone, scartate=scartate)


# ---- stati -------------------------------------------------------------------------------
def disponibili(riga: Riga, stati: Stati) -> List[str]:
    """Le entità della riga che rispondono. Per script e button `unknown` è normale."""
    morti = ("unavailable",) if riga.k == "run" else ("unavailable", "unknown")
    return [e for e in riga.entita if (stati.get(e) or {}).get("state") not in (None,) + morti]


def _numero(v: Any, decimali: Optional[int]) -> Optional[str]:
    if isinstance(v, bool):
        return None
    try:
        x = float(v)
    except (TypeError, ValueError, OverflowError):
        return None
    if not math.isfinite(x):
        return None
    if decimali is None:
        return str(v).strip().replace(".", ",")
    s = f"{x:.{decimali}f}"
    if float(s) == 0:
        s = s.lstrip("-")
    return s.replace(".", ",")


def _lettura(riga: Riga, stato: Dict[str, Any]) -> str:
    v = (stato.get("attributes") or {}).get(riga.attributo) if riga.attributo else stato.get("state")
    if riga.dominio == "alarm_control_panel" and not riga.attributo:
        return TESTI_ANTIFURTO.get(v, NON_DISPONIBILE)
    n = _numero(v, riga.decimali)
    if n is None:          # con `d` ci si aspettava un numero
        return (_testo(v, TITOLO_MAX) if riga.decimali is None else "") or NON_DISPONIBILE
    return n + ("" if riga.unita in ("", "°", "%") else " ") + riga.unita


def stato_riga(riga: Riga, stati: Stati) -> Dict[str, Any]:
    """Campi `s`, `ok` e, per tog, `on` di una riga."""
    vive = disponibili(riga, stati)
    if not vive:
        out: Dict[str, Any] = {"s": NON_DISPONIBILE, "ok": False}
        if riga.k == "tog":
            out["on"] = False
        return out
    stato = stati[vive[0]]
    if riga.k == "tog":
        accese = sum(1 for e in vive if stati[e]["state"] != "off")
        if len(riga.entita) == 1:
            s = "accesa" if accese else "spenta"
        else:
            s = _accese(accese) or "spente"
        return {"s": s, "ok": True, "on": accese > 0}
    if riga.k == "por":
        s = TESTI_PORTA.get(stato["state"], NON_DISPONIBILE)
    elif riga.k == "val":
        s = _lettura(riga, stato)
    else:
        s = ""
    return {"s": s, "ok": s != NON_DISPONIBILE}


def _accese(n: int) -> str:
    return "" if n == 0 else "1 accesa" if n == 1 else f"{n} accese"


def costruisci_vista(casa: str, export: Export, stati: Stati, online: bool, eta_s: int,
                     case: List[Dict[str, str]], qui: Optional[str] = None) -> Dict[str, Any]:
    """La risposta di GET /api/casa/vista: tutto il menu con gli stati già scritti. `qui` è la
    casa predefinita, che può non essere quella della vista."""
    righe: Dict[str, Dict[str, Any]] = {}
    for rid in dict.fromkeys(r for p in export.pagine.values() for r in p.righe):
        riga = export.righe[rid]
        out: Dict[str, Any] = {"t": riga.titolo, "k": riga.k}
        if riga.stanza:
            out["z"] = riga.stanza
        # senza icona l'app sceglie dal tipo di riga, e per lei una stufa è come una luce
        icona = riga.icona or ("fire" if riga.k == "tog" and riga.dominio == "climate" else "")
        if icona:
            out["ic"] = icona
        out.update(stato_riga(riga, stati))
        if not online:
            out["ok"] = False
        righe[rid] = out

    def accese(pid: str, viste: Set[str]) -> Set[str]:
        if pid in viste:
            return set()
        viste.add(pid)
        p = export.pagine[pid]
        trovate = {r for r in p.righe if righe[r].get("on")}
        for figlia in p.pagine:
            trovate |= accese(figlia, viste)
        return trovate

    pagine: Dict[str, Dict[str, Any]] = {}
    for pid, p in export.pagine.items():
        out = {"t": p.titolo}
        if p.icona:
            out["ic"] = p.icona
        if p.su:
            out["su"] = p.su
            s = _accese(len(accese(pid, set())))
            if s:
                out["s"] = s
        letture = [stato_riga(export.righe[r], stati) for r in p.testa]
        m = " · ".join(x["s"] for x in letture if x["ok"])
        if m:
            out["m"] = m
        if p.pagine:
            out["p"] = p.pagine
        if p.righe:
            out["r"] = p.righe
        pagine[pid] = out

    vista = {"v": 1, "casa": casa, "nome": export.nome, "online": online, "case": case,
             "home": export.home, "pagine": pagine, "righe": righe}
    if qui:
        vista["qui"] = qui
    impronta = json.dumps(vista, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    vista["rev"] = hashlib.sha256(impronta.encode()).hexdigest()[:12]
    vista["eta_s"] = eta_s       # fuori dall'impronta: cambia da sola
    return vista


# ---- comandi -----------------------------------------------------------------------------
def servizio(riga: Riga, op: str) -> Tuple[str, str]:
    """Dominio e servizio di HA per un'operazione già controllata."""
    if riga.k == "tog":
        return riga.dominio, "turn_on" if op == "on" else "turn_off"
    if riga.k == "por":
        return "cover", "open_cover" if op == "apri" else "close_cover"
    return riga.dominio, "press" if riga.dominio == "button" else "turn_on"


def livello(riga: Riga, op: str) -> SecurityLevel:
    """Il livello più alto fra le entità della riga; una sola non permessa ferma tutto."""
    dominio, serv = servizio(riga, op)
    massimo = SecurityLevel.L1_SAFE
    for e in riga.entita:
        permesso, _, liv, _ = check_security(dominio, serv, CANALE, entity_id=e,
                                             db_channel_overrides=PERMESSI_CANALE)
        if not permesso:
            raise CasaErrore("non_permesso")
        massimo = max(massimo, liv)
    return massimo


def serve_conferma(riga: Riga, op: str, liv: SecurityLevel) -> bool:
    if liv >= SecurityLevel.L3_PROTECTED:
        return True
    if riga.k in ("run", "por"):
        return True
    return riga.k == "tog" and op == "on" and bool(riga.domanda)


def testo_conferma(riga: Riga, op: str) -> str:
    """La domanda dell'export vale solo per ciò che descrive: l'avvio o l'accensione. Per una
    porta, o per spegnere, la scrive il server secondo l'operazione vera."""
    if riga.domanda and op in ("avvia", "on"):
        return riga.domanda
    return f"{VERBI[op]} {riga.titolo}?"


def bersagli(riga: Riga, op: str, stati: Stati) -> List[str]:
    """Le entità a cui mandare il comando adesso, oppure CasaErrore."""
    vive = disponibili(riga, stati)
    if not vive:
        raise CasaErrore("non_disponibile")
    if riga.k == "por" and stati[vive[0]]["state"] != ("closed" if op == "apri" else "open"):
        raise CasaErrore("stato_cambiato")
    return vive


@dataclass(frozen=True)
class Attesa:
    id: str
    casa: str
    riga: Riga
    op: str
    scade: float


class Conferme:
    """Conferme in sospeso: monouso, 30 s, una sola per device (la nuova annulla la vecchia)."""

    def __init__(self, clock: Callable[[], float] = time.monotonic):
        self.clock = clock
        self._attese: Dict[str, Attesa] = {}

    def nuova(self, device: str, casa: str, riga: Riga, op: str) -> Dict[str, Any]:
        a = Attesa(secrets.token_hex(8), casa, riga, op, self.clock() + CONFERMA_TTL_S)
        self._attese[device] = a
        return {"esito": "conferma", "id": a.id, "testo": testo_conferma(riga, op),
                "ttl_s": CONFERMA_TTL_S}

    def prendi(self, device: str, cid: str) -> Attesa:
        a = self._attese.get(device)
        if a is None or a.id != cid:
            raise CasaErrore("scaduta")
        del self._attese[device]
        if self.clock() >= a.scade:
            raise CasaErrore("scaduta")
        return a


class Pause:
    """Una riga run o por per volta, e PAUSA_S di stacco dopo che è (forse) partita."""

    def __init__(self, clock: Callable[[], float] = time.monotonic):
        self.clock = clock
        self._fino: Dict[Tuple[str, str], float] = {}

    def controlla(self, casa: str, riga: Riga) -> None:
        if self._fino.get((casa, riga.id), 0.0) > self.clock():
            raise CasaErrore("pausa")

    def occupa(self, casa: str, riga: Riga) -> None:
        self.controlla(casa, riga)
        self._fino[(casa, riga.id)] = math.inf

    def libera(self, casa: str, riga: Riga, partito: bool) -> None:
        if partito:
            self._fino[(casa, riga.id)] = self.clock() + PAUSA_S
        else:
            self._fino.pop((casa, riga.id), None)


Risposta = Tuple[int, Dict[str, Any]]


class Gesti:
    """Idempotenza: stesso gesto dello stesso device entro 120 s = stessa risposta, senza
    rieseguire, anche se la prima è ancora in corso o se chi l'ha chiesta se n'è andato."""

    def __init__(self, clock: Callable[[], float] = time.monotonic):
        self.clock = clock
        self._visti: Dict[Tuple[str, str], Tuple[float, Tuple[str, ...], "asyncio.Task[Risposta]"]] = {}

    async def esegui(self, device: str, gesto: str, richiesta: Tuple[str, ...],
                     azione: Callable[[], Awaitable[Risposta]]) -> Risposta:
        ora = self.clock()
        for chiave in [c for c, (t, _, task) in self._visti.items()
                       if ora - t >= GESTO_TTL_S and task.done()]:
            del self._visti[chiave]
        visto = self._visti.get((device, gesto))
        if visto is None:
            task = asyncio.ensure_future(azione())
            self._visti[(device, gesto)] = (ora, richiesta, task)
        else:
            if visto[1] != richiesta:      # stesso gesto per un'altra cosa: errore dell'app
                raise CasaErrore("richiesta")
            task = visto[2]
        return await asyncio.shield(task)
