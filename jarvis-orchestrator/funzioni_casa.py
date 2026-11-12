"""Funzioni di casa oltre l'acceso/spento (12/11/2026, richieste di Marco).

Clima (preset comfort/economy, ventola, umidita', setpoint delle zone Setecna),
deumidificatore, robot, inclinazione delle lame, antifurto, telecomando della TV.

Il router (GLiNER o Qwen) sceglie il bersaglio e un'azione generica; qui, a bersaglio
risolto, l'azione si precisa dal TESTO e dagli attributi REALI dell'entita' (i preset
che espone, le modalita' della ventola, se il setpoint e' singolo o a intervallo).
Niente modello: sono vocabolari chiusi, che una regola sbaglia meno di un 4B e che
non devono cambiare l'etichettatura di GLiNER (aggiungere etichette sposta le decisioni).

Due funzioni sole verso main.py:
  raffina(...)   prima del controllo di sicurezza: azione e parametri definitivi,
                 cosi' i livelli (antifurto L3, lame L3) e la conferma vocale
                 vedono l'azione vera;
  chiamate(...)  al momento dell'esecuzione: quando un'azione non e' una singola
                 chiamata di servizio sull'entita' (setpoint Setecna, lame a punti
                 fissi, centrale col PIN).
"""
import re
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple

DOMINI = {"climate", "humidifier", "vacuum", "cover", "alarm_control_panel"}

# ───────────────────────────────────────────────────────────── testo ──
def _t(testo: str) -> str:
    return " " + re.sub(r"\s+", " ", (testo or "").lower()) + " "


def _numero_percento(t: str) -> Optional[int]:
    m = re.search(r"(\d{1,3})\s*(?:%|percento|per\s*cento)", t) \
        or re.search(r"umidit\w*\s+(?:al|a|del|sul)?\s*(\d{1,3})\b", t)
    return int(m.group(1)) if m else None


def gradi_nel_testo(testo: str) -> Optional[int]:
    m = re.search(r"(\d{1,3})\s*(?:gradi|°|grado)", _t(testo))
    return int(m.group(1)) if m else None


_NUMERALI = {"un": 1, "uno": 1, "una": 1, "mezzo": 0.5, "due": 2, "tre": 3, "quattro": 4, "cinque": 5}
_RELATIVO_RE = re.compile(r"\b(alz\w*|aument\w*|abbass\w*|diminu\w*|ridu\w*|cala\w*|scend\w*)\b"
                          r".{0,40}?\bdi\s+(\d{1,2}(?:[.,]5)?|un|uno|una|mezzo|due|tre|quattro|cinque)"
                          r"(?:\s+(?:gradi|grado|°))?(\s+e\s+mezzo)?")


def delta_temperatura(testo: str) -> Optional[float]:
    """+N / -N se il testo chiede una variazione ("alza di 2 gradi", "di un grado e mezzo"),
    altrimenti None: "di 2 gradi" non e' un setpoint di 2 gradi."""
    m = _RELATIVO_RE.search(_t(testo))
    if not m:
        return None
    v = m.group(2)
    n = float(_NUMERALI[v]) if v in _NUMERALI else float(v.replace(",", "."))
    if m.group(3):
        n += 0.5
    return n if m.group(1).startswith(("alz", "aument")) else -n


# ───────────────────────────────────────────────────────────── clima ──
# Parola detta → preset candidati, nell'ordine in cui cercarli fra quelli che
# l'entita' espone (Setecna: "forced comfort"/"forced economy"/"none";
# Inverpac: Turbo/Smart/Silent).
_PRESET_PAROLE = [
    (re.compile(r"\bcomf?ort\b|\bconfort\b"), ("forced comfort", "comfort")),
    (re.compile(r"\beco\b|\beconom\w*|\brisparmi\w*|\bridott\w*"), ("forced economy", "economy", "eco")),
    (re.compile(r"\bturbo\b|\bpotenza massima\b"), ("turbo", "boost")),
    (re.compile(r"\bsilenzios\w*|\bsilent\b"), ("silent", "sleep")),
    (re.compile(r"\bsmart\b"), ("smart",)),
    (re.compile(r"\bautomatic\w*|\bprogramm\w*|\bcalendario\b|\bnormale\b|\btogli (?:la )?forzatura\b"),
     ("none", "smart", "auto")),
]
_VENTOLA = re.compile(r"\bventol\w*|\bventilazion\w*|\bvelocit\w*")
_FAN_PAROLE = [
    (re.compile(r"\bminim\w*|\bbass\w*|\blent\w*"), ("low", "min", "quiet")),
    (re.compile(r"\bmedi\w*|\bmezz\w*"), ("medium", "mid", "normal")),
    (re.compile(r"\bmassim\w*|\balt[ao]\b|\bforte\b|\bveloce\b"), ("high", "max", "max_plus")),
    (re.compile(r"\bautomatic\w*|\bauto\b"), ("auto", "automatic")),
]


def _scegli(parole, testo: str, disponibili) -> Optional[str]:
    disp = {str(x).lower(): x for x in (disponibili or [])}
    for rx, candidati in parole:
        if rx.search(testo):
            for c in candidati:
                if c in disp:
                    return disp[c]
    return None


def preset_dal_testo(testo: str, preset_modes) -> Optional[str]:
    return _scegli(_PRESET_PAROLE, _t(testo), preset_modes)


def fan_mode_dal_testo(testo: str, fan_modes) -> Optional[str]:
    t = _t(testo)
    return _scegli(_FAN_PAROLE, t, fan_modes) if _VENTOLA.search(t) else None


_F_TEMP, _F_RANGE, _F_HUM, _F_OFF, _F_ON = 1, 2, 4, 128, 256


def setpoint_attuale(attrs: dict) -> Optional[float]:
    """Il setpoint in uso: quello singolo, oppure comfort/economy secondo il preset."""
    if attrs.get("temperature") is not None:
        return float(attrs["temperature"])
    chiave = "target_temp_low" if "econom" in str(attrs.get("preset_mode") or "").lower() \
        else "target_temp_high"
    return float(attrs[chiave]) if attrs.get(chiave) is not None else None


def dati_temperatura(attrs: dict, gradi: float) -> dict:
    """Dati di climate.set_temperature per QUESTA entita'.

    Le zone Setecna non hanno un setpoint singolo ma comfort/economy della stagione
    (target_temp_high = comfort, target_temp_low = economy): mandare `temperature`
    fa rifiutare il comando a HA. Si cambia il setpoint in uso (economy se la zona e'
    forzata in economy, altrimenti comfort) e si tiene economy <= comfort."""
    feats = int(attrs.get("supported_features") or 0)
    lo_t, hi_t = attrs.get("min_temp"), attrs.get("max_temp")
    if lo_t is not None:
        gradi = max(float(lo_t), gradi)
    if hi_t is not None:
        gradi = min(float(hi_t), gradi)
    if feats & _F_TEMP or not feats & _F_RANGE:
        return {"temperature": gradi}
    low = float(attrs.get("target_temp_low") if attrs.get("target_temp_low") is not None else gradi)
    high = float(attrs.get("target_temp_high") if attrs.get("target_temp_high") is not None else gradi)
    if "econom" in str(attrs.get("preset_mode") or "").lower():
        low, high = gradi, max(high, gradi)
    else:
        high, low = gradi, min(low, gradi)
    return {"target_temp_low": low, "target_temp_high": high}


def _climate_on_off(attrs: dict, accendi: bool) -> Tuple[str, dict]:
    feats = int(attrs.get("supported_features") or 0)
    modi = [str(m) for m in (attrs.get("hvac_modes") or [])]
    if accendi:
        if feats & _F_ON:
            return "turn_on", {}
        for m in ("auto", "heat_cool", "heat", "cool"):
            if m in modi:
                return "set_hvac_mode", {"hvac_mode": m}
        return "turn_on", {}
    if feats & _F_OFF:
        return "turn_off", {}
    if "off" in modi:
        return "set_hvac_mode", {"hvac_mode": "off"}
    return "turn_off", {}


# ──────────────────────────────────────────────────── deumidificatore ──
_MODO_UMIDIFICATORE = [
    (re.compile(r"\basciug\w*.{0,20}\b(?:panni|vestiti|bucato|biancheria)\b|\bpanni\b|\bbucato\b"),
     ("clothes-dry", "dry")),
    (re.compile(r"\bscarpe\b"), ("shoes-dry",)),
    (re.compile(r"\bcontinu\w*"), ("continuous",)),
    (re.compile(r"\bautomatic\w*|\bauto\b"), ("auto",)),
    (re.compile(r"\bmanual\w*"), ("manual",)),
]


# ───────────────────────────────────────────────────────────── robot ──
def azione_robot(testo: str, azione: str) -> str:
    t = _t(testo)
    if re.search(r"\b(?:base|ricaric\w*|dock\w*|cuccia|torn\w*|rientr\w*|spegn\w*|spent\w*)\b|\ba casa\b", t):
        return "return_to_base"
    if re.search(r"\bpausa\b", t):
        return "pause"
    if re.search(r"\b(?:trova\w*|dove|cerca\w*|suona\w*|localizz\w*)\b", t):
        return "locate"
    if re.search(r"\b(?:ferm\w*|stop|basta|interromp\w*|blocca\w*)\b", t):
        return "stop"
    if re.search(r"\b(?:avvi\w*|accend\w*|part\w*|pulisc\w*|pulire|aspir\w*|lav\w*|inizi\w*|start|"
                 r"riprend\w*|vai)\b", t):
        return "start"
    return {"turn_on": "start", "toggle": "start", "press": "start", "open_cover": "start",
            "media_play": "start", "turn_off": "return_to_base", "close_cover": "return_to_base",
            "media_pause": "pause", "stop_cover": "stop", "media_stop": "stop"}.get(azione, azione)


# ──────────────────────────────────────────────────────────── lame ──
_LAME_RE = re.compile(r"\blam[ae]\b|\blamell\w*|\bfrangisol\w*")
_INCLINA_RE = re.compile(r"\binclin\w*|\borient\w*|\bgradi\b|°")
GRADI_LAME = (0, 30, 45, 90, 135)   # punti fissi dei motori Daisy (validati il 06/11/2026)

# Wagmi. Pergotenda: due motori, gli script li comandano sfalsati di 3 s (la DaisyBox
# non regge raffiche) e il 30° e' temporizzato. Veranda: preset nativi 45/90/135 come
# tilt 33/66/100, 30° = script temporizzato.
LAME_PERGOTENDA = ("cover.lame_destro", "cover.lame_sinistro")
SCRIPT_PERGOTENDA = {0: "script.lamelle_chiusura_totale", 30: "script.lamelle_30",
                     45: "script.lamelle_45", 90: "script.lamelle_90", 135: "script.lamelle_135"}
LAME_VERANDA = "cover.lame"
TILT_VERANDA = {45: 33, 90: 66, 135: 100}


def gradi_lame(testo: str) -> Optional[int]:
    """Gradi chiesti per le lame, portati al punto fisso piu' vicino; None se il testo
    non chiede un'inclinazione."""
    t = _t(testo)
    if not (_LAME_RE.search(t) and _INCLINA_RE.search(t)):
        return None
    g = gradi_nel_testo(t)
    if g is None:
        return None
    return min(GRADI_LAME, key=lambda p: abs(p - g))


# ───────────────────────────────────────────────────────── antifurto ──
# Solo la frase-comando intera: "(Jarvis,) [puoi] inserisci/disinserisci l'antifurto
# [totale|parziale|perimetrale|notte]". Il verbo deve reggere "antifurto"/"allarme":
# cercato sulla frase intera, "inserisci l'antifurto e spegni le luci" diventava un
# DISINSERIMENTO (review del 12/11/2026), "attiva l'allarme delle 7" (una sveglia) e
# "l'antifurto e' inserito" (uno stato) diventavano comandi. Tutto il resto va al router,
# che la centrale non la tocca: frasi composte e negate passano dall'agent.
_INIZIO = r"(?:(?:ehi|ok|okay|allora|dai|per\s+favore|jarvis|\w*rvis)[\s,]+)*"
_CORTESIA = r"(?:(?:puoi|potresti|riesci\s+a|vorrei)\s+)?"
_V_DIS = (r"disinserisc[ie]|disinserire|disattiva(?:re)?|spegni|spegnere|togli|togliere|"
          r"disarma(?:re)?|stacca(?:re)?|disabilita(?:re)?")
_V_INS = r"inserisc[ie]|inserire|attiva(?:re)?|accendi|accendere|arma(?:re)?|abilita(?:re)?"
_OGGETTO = r"(?:l['’]\s*|l\s+|il\s+)?(?:antifurto|allarme)(?:\s+(?:di|della)\s+casa)?"
_MODO = (r"(?:\s+(?:in\s+)?(?:modalit[aà]\s+)?(?P<modo>totale|completo|parziale|perimetrale|notte|"
         r"notturn[ao])|\s+per\s+la\s+(?P<notte>notte))?")
_ANTIFURTO_CMD = re.compile(
    rf"^\s*{_INIZIO}{_CORTESIA}(?P<verbo>{_V_DIS}|{_V_INS})\s+{_OGGETTO}{_MODO}\s*[.!]*\s*$")
_V_DIS_RE = re.compile(rf"^(?:{_V_DIS})$")
SCRIPT_ANTIFURTO = "script.jarvis_antifurto"


def comando_antifurto(testo: str) -> Optional[str]:
    """alarm_arm_away / alarm_arm_home / alarm_arm_night / alarm_disarm, o None."""
    t = re.sub(r"\s+", " ", (testo or "").lower()).strip()
    m = _ANTIFURTO_CMD.match(t)
    if not m:
        return None
    if _V_DIS_RE.match(m.group("verbo")):
        return "alarm_disarm"
    modo = m.group("modo") or m.group("notte") or ""
    if modo.startswith("nott"):
        return "alarm_arm_night"
    if modo in ("parziale", "perimetrale"):
        return "alarm_arm_home"
    return "alarm_arm_away"


_ARM_FEATURE = {"alarm_arm_home": 1, "alarm_arm_away": 2, "alarm_arm_night": 4}


def _modo_supportato(azione: str, attrs: dict) -> str:
    feats = int(attrs.get("supported_features") or 0)
    if azione in _ARM_FEATURE and feats and not feats & _ARM_FEATURE[azione]:
        return "alarm_arm_home" if azione == "alarm_arm_night" and feats & 1 else "alarm_arm_away"
    return azione


# ──────────────────────────────────────────────────────── telecomando ──
_TV_RE = re.compile(r"\b(?:tv|tiv[uù]|tele|televisione|televisore|canale|canali|telecomando)\b")
# Fuori dal telecomando: le domande ("cosa danno sul canale 5?"), l'accensione e il volume
# (media_player), una sorgente con nome ("hdmi 2": select_source del router).
_DOMANDA_RE = re.compile(r"\?|^\W*(?:cosa|che|quale|quali|dimmi|quando|chi|come|perch\w*|c'[eè])\b")
_ALTRO_RE = re.compile(r"\b(?:accend\w*|spegn\w*|spent\w*|volume|mut[oa]|silenzi\w*|hdmi\s*\d|netflix|"
                       r"youtube|prime|disney|dazn|raiplay)\b")
_TASTI = [
    (re.compile(r"\bcanale\s+(?:successivo|dopo|avanti|su|pi[uù]|seguente|prossimo)\b|"
                r"\b(?:cambia|alza)\s+(?:il\s+)?canale\b|\bcanale\s*\+"), ["KEY_CHUP"]),
    (re.compile(r"\bcanale\s+(?:precedente|prima|indietro|gi[uù]|meno)\b|\babbassa\s+(?:il\s+)?canale\b"),
     ["KEY_CHDOWN"]),
    (re.compile(r"\b(?:tasto|premi)\s+home\b|\b(?:vai|torna)\s+(?:alla?\s+)?home\b|"
                r"\bschermata\s+(?:iniziale|principale)\b"), ["KEY_HOME"]),
    (re.compile(r"\b(?:tasto|premi|torna)\s+indietro\b"), ["KEY_RETURN"]),
    (re.compile(r"\b(?:tasto|premi)\s+esci\b|^\W*esci\b"), ["KEY_EXIT"]),
    (re.compile(r"\b(?:apri|mostra|premi|tasto)\s+(?:il\s+)?men[uù]\b"), ["KEY_MENU"]),
    (re.compile(r"\b(?:apri|mostra|premi|tasto)\s+(?:la\s+)?guida\b"), ["KEY_GUIDE"]),
    (re.compile(r"\b(?:cambia|apri|mostra|premi|tasto)\s+(?:la\s+)?(?:sorgente|source)\b"), ["KEY_SOURCE"]),
    (re.compile(r"\b(?:tasto|premi)\s+info\b"), ["KEY_INFO"]),
    (re.compile(r"\b(?:freccia|tasto)\s+(?:in\s+)?su\b"), ["KEY_UP"]),
    (re.compile(r"\b(?:freccia|tasto)\s+(?:in\s+)?gi[uù]\b"), ["KEY_DOWN"]),
    (re.compile(r"\b(?:freccia|tasto)\s+(?:a\s+)?destra\b"), ["KEY_RIGHT"]),
    (re.compile(r"\b(?:freccia|tasto)\s+(?:a\s+)?sinistra\b"), ["KEY_LEFT"]),
    (re.compile(r"\b(?:premi|tasto)\s+(?:ok|invio|conferma)\b"), ["KEY_ENTER"]),
]


def tasti_telecomando(testo: str) -> Optional[List[str]]:
    """Tasti del telecomando Samsung chiesti dal testo, o None.

    Solo con la TV nominata (tv, canale, telecomando) e solo per comandi da tasto:
    domande, accensione, volume e sorgenti con nome restano al router."""
    t = _t(testo)
    if not _TV_RE.search(t) or _DOMANDA_RE.search(t.strip()) or _ALTRO_RE.search(t):
        return None
    m = re.search(r"\bcanale\s+(?:numero\s+)?(\d{1,4})\b(?!\s*%)", t) \
        or re.search(r"\b(?:metti|vai|sintonizza\w*)\s+(?:la\s+tv\s+)?(?:su|sul|al)\s+(?:canale\s+)?(\d{1,4})\b(?!\s*%)", t)
    if m:
        return [f"KEY_{c}" for c in m.group(1)] + ["KEY_ENTER"]
    for rx, tasti in _TASTI:
        if rx.search(t):
            return list(tasti)
    return None


# ──────────────────────────────────────────────────────────── raffina ──
@dataclass
class Raffinamento:
    azione: str
    parametri: Dict = field(default_factory=dict)
    entity_ids: List[str] = field(default_factory=list)   # bersaglio ristretto ai domini giusti
    frase: Optional[str] = None                            # risposta parlata, se diversa dal default


def _dom(eid: str) -> str:
    return eid.split(".", 1)[0] if "." in eid else ""


_ROBOT_RE = re.compile(r"\brobot\w*|\broomba\b|\bbraava\b|\baspirapolver\w*|\blavapavimenti\b|\bfilippo\b")
_DEUM_RE = re.compile(r"\bdeumidific\w*|\bcomfee\b")
_CLIMA_RE = re.compile(r"\bclima\w*|\briscaldament\w*|\btermosifon\w*|\bcondizionat\w*|\btermostat\w*|"
                       r"\bcomf?ort\b|\bconfort\b|\beconom\w*|\beco\b|\btemperatur\w*|\bgradi\b|°|"
                       r"\bumidit\w*|\bventol\w*|\bpompa di calore\b|\bfan ?coil\b|\bstuf[ae]\b")


def _nominato(dominio: str, testo: str) -> bool:
    t = _t(testo)
    if dominio == "alarm_control_panel":
        return comando_antifurto(testo) is not None
    if dominio == "vacuum":
        return bool(_ROBOT_RE.search(t))
    if dominio == "humidifier":
        return bool(_DEUM_RE.search(t))
    if dominio == "cover":
        return gradi_lame(testo) is not None
    if dominio == "climate":
        return bool(_CLIMA_RE.search(t))
    return False


def dominio_nominato(testo: str) -> Optional[str]:
    """Il dominio che la frase-comando nomina senza ambiguita', per scegliere il bersaglio
    senza modello: lame con i gradi, deumidificatore, robot (per tipo o per nome),
    umidita' in percentuale. Sul campo (12/11/2026) il router mandava "fai partire Filippo"
    e "deumidificatore al 50%" in chat, che rispondeva "fatto" senza fare niente."""
    t = _t(testo)
    if gradi_lame(testo) is not None:
        return "cover"
    if _DEUM_RE.search(t):
        return "humidifier"
    if _ROBOT_RE.search(t) and azione_robot(testo, "") in ("start", "return_to_base", "pause", "stop", "locate"):
        return "vacuum"
    if re.search(r"\bumidit\w*", t) and _numero_percento(t) is not None:
        return "climate"
    # un preset del clima ("la piscina in modalita' silenziosa", "il salotto in comfort"),
    # purche' la frase non nomini un altro apparecchio ("la tv in modalita' silenziosa")
    if any(rx.search(t) for rx, _ in _PRESET_PAROLE[:5]) and not re.search(
            r"\b(?:tv|tele\w*|luc[ei]|lampad\w*|tapparell\w*|echo|alexa|musica|soundbar|telefono)\b", t):
        return "climate"
    return None


# nomi di zona delle lame (Wagmi): la pergotenda e' la depandance
_LAME_ZONE = {"pergotenda": LAME_PERGOTENDA, "depandance": LAME_PERGOTENDA, "dependance": LAME_PERGOTENDA,
              "veranda": (LAME_VERANDA,)}


def scegli_bersaglio(dominio: str, testo: str, righe: List[dict], stanza_mic: Optional[str]) -> dict:
    """Fra le entita' del dominio nella casa, quella che la frase indica: per nome
    ("Filippo", "Braava"), per stanza nominata, per stanza del microfono, o l'unica.
    Righe come database.get_entities_by_type (entity_id, name, room)."""
    t = _t(testo)
    if dominio == "cover":
        righe = [r for r in righe if (r.get("entity_id") or "").startswith(LAME_VERANDA)]
        for zona, ids in _LAME_ZONE.items():
            if re.search(rf"\b{zona}\b", t):
                scelte = [r for r in righe if r["entity_id"] in ids]
                if scelte:
                    return {"entity_ids": [r["entity_id"] for r in scelte], "description": f"le lame {zona}"}
    generiche = {"lame", "lamelle", "wagmi", "robot", "deumidificatore", "comfee", "jet", "tv"}
    def parole(nome):
        return {w for w in re.findall(r"[a-zà-ú]{4,}", (nome or "").lower()) if w not in generiche}
    per_stanza = [r for r in righe if r.get("room") and re.search(rf"\b{re.escape(r['room'].lower())}\b", t)]
    # nei nomi contano le parole proprie ("Filippo", "Piscina"), non quelle delle stanze:
    # "umidita' della camera" non deve prendere anche "Bagno Camera"
    stanze = {w for r in righe for w in re.findall(r"[a-zà-ú]{4,}", (r.get("room") or "").lower())}
    per_nome = [r for r in righe if (parole(r.get("name")) - stanze) & set(re.findall(r"[a-zà-ú]{4,}", t))]
    del_mic = [r for r in righe if stanza_mic and (r.get("room") or "").lower() == stanza_mic.lower()]
    for scelte in (per_stanza, per_nome, del_mic, righe if len(righe) == 1 else []):
        if scelte:
            return {"entity_ids": [r["entity_id"] for r in scelte],
                    "description": scelte[0].get("name") if len(scelte) == 1 else f"{len(scelte)} dispositivi"}
    if not righe:
        return {"entity_ids": [], "description": "il dispositivo"}
    nomi = ", ".join(sorted({r.get("name") or r["entity_id"] for r in righe}))
    return {"entity_ids": [], "clarify": f"Quale? {nomi}?"}


def escludi_non_nominati(testo: str, entity_ids: List[str]) -> List[str]:
    """Da un comando su piu' entita' ("spegni tutto in salotto") escono la centrale
    antifurto e i robot, se la frase non li nomina: "spegni tutto" non disinserisce
    l'antifurto e non rimanda il Roomba alla base."""
    if len(entity_ids) < 2:
        return entity_ids
    return [e for e in entity_ids
            if _dom(e) not in ("alarm_control_panel", "vacuum") or _nominato(_dom(e), testo)]


def raffina(testo: str, azione: str, entity_ids: List[str], stati: Dict[str, dict],
            parametri: Optional[dict] = None) -> Optional[Raffinamento]:
    """Azione e parametri definitivi per un bersaglio gia' risolto, o None se non c'e'
    niente da precisare (si resta su cio' che ha deciso il router).

    I parametri restituiti SOSTITUISCONO quelli del router: mescolati, una temperatura
    letta male ("di 1,5 gradi" → 5) vinceva sulla variazione, e chiavi di un altro
    servizio facevano rifiutare la chiamata a HA."""
    parametri = dict(parametri or {})
    t = _t(testo)
    attrs = {e: ((stati.get(e) or {}).get("attributes") or {}) for e in entity_ids}
    per_dom: Dict[str, List[str]] = {}
    for e in entity_ids:
        per_dom.setdefault(_dom(e), []).append(e)
    # Su un bersaglio misto ("tutto in salotto") si restringe a un dominio solo se la
    # frase nomina quel tipo: altrimenti si resta sull'azione del router per tutti.
    unico = len(per_dom) == 1

    def _ok(dominio: str) -> bool:
        return bool(per_dom.get(dominio)) and (unico or _nominato(dominio, testo))

    if _ok("alarm_control_panel"):
        a = comando_antifurto(testo) or {
            "turn_on": "alarm_arm_away", "press": "alarm_arm_away", "lock": "alarm_arm_away",
            "close_cover": "alarm_arm_away", "turn_off": "alarm_disarm", "unlock": "alarm_disarm",
            "open_cover": "alarm_disarm"}.get(azione)
        if a:
            ids = per_dom["alarm_control_panel"]
            a = _modo_supportato(a, attrs[ids[0]])
            frasi = {"alarm_arm_away": "Inserisco l'antifurto in totale.",
                     "alarm_arm_home": "Inserisco l'antifurto in parziale.",
                     "alarm_arm_night": "Inserisco l'antifurto in modalità notte.",
                     "alarm_disarm": "Disinserisco l'antifurto."}
            return Raffinamento(a, {}, ids, frasi.get(a))

    lame = [e for e in per_dom.get("cover", []) if e.startswith(LAME_VERANDA)]
    if lame:
        g = gradi_lame(testo)
        if g is not None:
            return Raffinamento("set_cover_tilt_position", {"gradi": g}, lame,
                                f"Porto le lame a {g} gradi." if g else "Chiudo le lame.")

    if _ok("vacuum"):
        ids = per_dom["vacuum"]
        a = azione_robot(testo, azione)
        frasi = {"start": "Avvio la pulizia.", "return_to_base": "Rimando il robot alla base.",
                 "pause": "Metto in pausa il robot.", "stop": "Fermo il robot.",
                 "locate": "Faccio suonare il robot."}
        return Raffinamento(a, {}, ids, frasi.get(a))

    if _ok("humidifier"):
        ids = per_dom["humidifier"]
        a0 = attrs[ids[0]]
        modo = _scegli(_MODO_UMIDIFICATORE, t, a0.get("available_modes"))
        if modo:
            return Raffinamento("set_mode", {"mode": modo}, ids, f"Deumidificatore in modalità {modo}.")
        u = _numero_percento(t)
        if u is not None:
            lo, hi = a0.get("min_humidity", 30), a0.get("max_humidity", 85)
            u = int(min(max(u, lo), hi))
            return Raffinamento("set_humidity", {"humidity": u}, ids, f"Umidità obiettivo al {u}%.")
        if azione in ("turn_on", "turn_off") and unico:
            return Raffinamento(azione, {}, ids)

    if _ok("climate"):
        ids = per_dom["climate"]
        a0 = attrs[ids[0]]
        nega = re.search(r"\bdisattiv\w*|\btogli\w*|\bannull\w*|\bbasta\b", t)
        # "disattiva il comfort" arriva dal router come turn_off: e' un preset negato, non
        # uno spegnimento; "spegni ..., risparmiamo" invece spegne
        spegni = re.search(r"\bspegn\w*|\bspent\w*", t) or (azione == "turn_off" and not nega)
        # solo se lo dice il testo: "metti la piscina in silenzioso" non la accende
        accendi = re.search(r"\baccend\w*", t)
        tutti_preset = sorted({str(p) for e in ids for p in (attrs[e].get("preset_modes") or [])})
        p = None if spegni else preset_dal_testo(testo, tutti_preset)
        if p and nega:
            # "disattiva il comfort": si torna al programma, non si forza il comfort
            p = next((x for x in tutti_preset if x.lower() in ("none", "smart", "auto")), None)
        if p:
            leggibile = {"forced comfort": "comfort", "forced economy": "economy",
                         "none": "programma automatico"}.get(str(p).lower(), str(p))
            return Raffinamento("set_preset_mode", {"preset_mode": p, "accendi": bool(accendi)}, ids,
                                f"Imposto {leggibile}.")
        tutti_fan = sorted({str(f) for e in ids for f in (attrs[e].get("fan_modes") or [])})
        f = None if spegni else fan_mode_dal_testo(testo, tutti_fan)
        if f:
            return Raffinamento("set_fan_mode", {"fan_mode": f}, ids, f"Ventola su {f}.")
        if re.search(r"\bumidit\w*", t):
            u = _numero_percento(t)
            if u is not None:
                return Raffinamento("set_humidity", {"humidity": u}, ids, f"Umidità obiettivo al {u}%.")
        d = delta_temperatura(testo)
        if d is not None:
            return Raffinamento("set_temperature", {"delta": d}, ids,
                                f"{'Alzo' if d > 0 else 'Abbasso'} di {abs(d):g} gradi.")
        g = gradi_nel_testo(t)
        if g is None:
            g = parametri.get("temperature")
        if g is not None and not spegni:
            return Raffinamento("set_temperature", {"temperature": float(g)}, ids,
                                f"Imposto {float(g):g} gradi.")
        if azione in ("turn_on", "turn_off") and not unico:
            return Raffinamento(azione, {}, ids)
    return None


# ─────────────────────────────────────────────────────────── chiamate ──
Chiamata = Tuple[str, str, dict]


def _equivalente(valore: str, disponibili, parole) -> Optional[str]:
    """Lo stesso concetto ("comfort", "massimo") nel nome che usa QUESTA entita'."""
    disp = {str(x).lower(): x for x in (disponibili or [])}
    v = str(valore or "").lower()
    if v in disp:
        return disp[v]
    for _rx, candidati in parole:
        if v in candidati:
            for c in candidati:
                if c in disp:
                    return disp[c]
    return None


def chiamate(dominio: str, azione: str, entity_id: str, attrs: dict,
             parametri: Optional[dict] = None) -> Optional[List[Chiamata]]:
    """Le chiamate HA per eseguire `azione` su `entity_id`.

    None = la chiamata ovvia `dominio.azione(entity_id, parametri)`;
    [] = questa entita' non lo sa fare (un fan coil senza preset in "comfort ovunque"):
    la si salta invece di far fallire tutto il gruppo."""
    parametri = parametri or {}
    attrs = attrs or {}
    if dominio == "climate":
        feats = int(attrs.get("supported_features") or 0)
        if azione == "set_temperature":
            gradi = None
            if parametri.get("delta") is not None:
                base = setpoint_attuale(attrs)
                if base is None:
                    return []
                gradi = base + float(parametri["delta"])
            elif parametri.get("temperature") is not None:
                gradi = float(parametri["temperature"])
            if gradi is None:
                return None
            if not feats & (_F_TEMP | _F_RANGE):
                return []
            return [("climate", "set_temperature", {"entity_id": entity_id, **dati_temperatura(attrs, gradi)})]
        if azione == "set_preset_mode":
            p = _equivalente(parametri.get("preset_mode"), attrs.get("preset_modes"), _PRESET_PAROLE)
            if not p:
                return []
            pre = []
            if parametri.get("accendi") and str(p).lower() not in ("forced off",):
                servizio, dati = _climate_on_off(attrs, True)
                if servizio == "turn_on":
                    pre = [("climate", "turn_on", {"entity_id": entity_id})]
            return pre + [("climate", "set_preset_mode", {"entity_id": entity_id, "preset_mode": p})]
        if azione == "set_fan_mode":
            f = _equivalente(parametri.get("fan_mode"), attrs.get("fan_modes"), _FAN_PAROLE)
            return [("climate", "set_fan_mode", {"entity_id": entity_id, "fan_mode": f})] if f else []
        if azione == "set_humidity":
            if not feats & _F_HUM or parametri.get("humidity") is None:
                return []
            return [("climate", "set_humidity", {"entity_id": entity_id, "humidity": parametri["humidity"]})]
        if azione in ("turn_on", "turn_off"):
            servizio, dati = _climate_on_off(attrs, azione == "turn_on")
            return [("climate", servizio, {"entity_id": entity_id, **dati})]
        return None
    if dominio == "cover" and azione == "set_cover_tilt_position" and "gradi" in parametri:
        g = int(parametri["gradi"])
        if entity_id in LAME_PERGOTENDA:
            return [("script", "turn_on", {"entity_id": SCRIPT_PERGOTENDA[g]})]
        if entity_id == LAME_VERANDA:
            if g == 0:
                return [("cover", "close_cover", {"entity_id": entity_id})]
            if g == 30:
                return [("script", "turn_on", {"entity_id": "script.lamelle_veranda_sole"})]
            return [("cover", "set_cover_tilt_position",
                     {"entity_id": entity_id, "tilt_position": TILT_VERANDA[g]})]
        return []
    if dominio == "alarm_control_panel" and azione.startswith("alarm_"):
        if attrs.get("code_arm_required") or attrs.get("code_format"):
            # il PIN resta in Home Assistant (secrets.yaml): lo passa lo script
            return [("script", "jarvis_antifurto", {"panel": entity_id, "servizio": azione})]
        return None
    return None


def deduplica(chiamate_: List[Chiamata]) -> List[Chiamata]:
    """Le lame della pergotenda sono due entita' ma UNO script: si chiama una volta."""
    visti, out = set(), []
    for c in chiamate_:
        k = (c[0], c[1], tuple(sorted((k, str(v)) for k, v in c[2].items())))
        if k not in visti:
            visti.add(k)
            out.append(c)
    return out
