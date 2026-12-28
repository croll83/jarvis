"""Lettura degli stati di casa per una sessione vocale (POST /api/tools/casa_stato).

Gemini Live chiede una cosa per volta ("temperatura" in "Pergotenda", "luci" in tutta la casa,
"cisterna") e riceve righe già scritte in italiano. Niente modelli e niente comandi: una GET
/api/states, la mappa delle stanze dal DB e filtri a lista chiusa.

Chi parla decide che cosa si vede: una voce non riconosciuta legge solo clima, luci, tapparelle,
prese, consumi e apparecchi, da una lista chiusa di entità visibili. Allarme, serrature, porte,
movimento e telecamere soltanto una persona riconosciuta. La posizione delle persone non si legge
da qui per nessuno, nemmeno dai sensori che l'app di Home Assistant pubblica per ogni telefono.

Funzioni pure, tranne leggi_mappa: l'endpoint sta in main.py.
"""
import re
import unicodedata
from dataclasses import dataclass
from datetime import datetime
from difflib import SequenceMatcher
from functools import lru_cache
from statistics import median
from typing import Any, Dict, Iterable, List, Optional, Tuple
from zoneinfo import ZoneInfo

COSE = ("temperatura", "umidita", "clima", "luci", "tapparelle", "prese", "consumi", "musica_tv",
        "elettrodomestici", "sicurezza", "tutto")
MAX_RIGHE = 40

# Le sole entità leggibili. Restano fuori input_text (può contenere un PIN), person e
# device_tracker, camera e image (gli attributi hanno un token), script, automazioni, pulsanti.
_DOMINI = frozenset({"sensor", "binary_sensor", "light", "cover", "climate", "humidifier", "fan", "switch",
                     "media_player", "vacuum", "lock", "alarm_control_panel", "weather", "water_heater",
                     "input_boolean", "input_select", "input_number"})

# Mai, per nessuno: dove sono le persone e i dati dei loro telefoni, account e reti
_MAI = re.compile(r"geocod|\blocation\b|\bposizione gps\b|\bsteps?\b|\bpassi\b|android auto|\bactivity\b|\bb?ssid\b"
                  r"|gmail|archiviazione|indirizzo ip|\bip\b|\bpin\b|password|token")

_CLASSI_SICUREZZA = frozenset({"door", "window", "opening", "garage_door", "garage", "gate", "lock", "motion",
                               "moving", "occupancy", "presence", "safety", "tamper", "vibration", "sound"})
# Per il nome o l'id, qualunque sia la classe: "Zona Antifurto Casa" è un sensore senza classe,
# "Livello assenza" e "Fuori casa" dicono se in casa c'è qualcuno.
_NOME_SICUREZZA = re.compile(
    r"antifurto|allarm|alarm|siren|telecamer|\bcam\b|videocitofon|citofon|doorbell|serratur|lucchett"
    r"|cancell|carrabil|pedonal|porton|blindat|porta (del )?(box|garage)|garage door|garage (esterno|interno)"
    r"|movimento|motion|presenz|occupa|assenz|rientro|fuori casa|modalita casa|vacanz|riservatezza|privacy"
    r"|\bezviz\b|\bblink\b|\bnvr\b|\bksenia\b|bt 4200|volumetric|\bir\b|codice|stato pir|sospensione"
    r"|registrazione video|crittografia|canali supportati|infraross|luce di stato")
# Le porte di casa, per "la porta è chiusa?": alcune si chiamano solo "blindata" o "vetrata"
_PORTE = re.compile(r"\b(port[ae]|porton[ei]|portoncin[oi]|blindat[ae]|vetrat[ae]|finestr[ae]|infiss[oi]|ingress[oi])\b")
_ANTIFURTO = re.compile(r"\b(antifurt[oi]|allarm[ei])\b")
# Le stesse cose come le chiede una persona, per dire "riservato" e non "non trovo"
_RISERVATE_DETTE = re.compile(r"\b(port[ae]|finestr[ae]|infiss[oi]|vetrat[ae]|sensori|zone aperte|qualcuno)\b")
# Le sole classi dei sensori che può leggere una voce non riconosciuta
_CLASSI_PER_TUTTI = frozenset({"temperature", "humidity", "power", "energy", "volume_storage", "water"})
_ELETTRODOMESTICI = re.compile(
    r"lavatric|asciugatric|lavastovigl|forno|microonde|frigo|roomba|braava|robot|aspirapolver|boiler"
    r"|addolcitor|steriliz")
# Temperature di macchine, non di stanze: fuori da "che temperatura c'è", dentro se le si nomina
_TEMPERATURA_TECNICA = re.compile(
    r"setpoint|richiest|impostat|scostament|mandata|ritorno|uscita|batteria|interna|rugiada|cpu|moonraker"
    r"|driver|carter|cover|camera alta|camera bassa|media 7|attivo|manuale|meter|switch|forno|microonde"
    r"|minima stanze|massima stanze|sunlu|locale|phase|soc\b|\bmaxa\b|vaschetta|target|obiettivo")
_SWITCH_DI_SERVIZIO = re.compile(
    r"non disturbare|do not disturb|bluetooth|autoplay|child lock|overcharge|rilevamento|tracciamento"
    r"|altoparlant|crossfade|loudness|fan controller")
_CONTORNO = re.compile(      # contatori e impostazioni: solo se si nomina l'apparecchio
    r"mission|cicli|tempo medio|tempo totale|total time|delayed|avvio remoto|tank|cestino|energia|electricity"
    r"|current|voltage|corrente|tensione|temperat|fault|setpoint")
_ESTERNO = re.compile(r"\b(fuori|estern[aoie]|all aperto|aria aperta)\b")
_SOLO_FUORI = re.compile(r"^(in |il |nel |all |l )?(fuori|estern[aoie]|giardino|all aperto|aria aperta)( casa)?$")
_LUOGO_ESTERNO = re.compile(r"estern|giardin|balcon")
_TUTTA_LA_CASA = frozenset({"casa", "tutta la casa", "tutta casa", "ovunque", "tutte le stanze", "tutte", "tutto",
                            "in casa", "villa", "appartamento"})
_FASULLI = frozenset({"", "sconosciuto", "non classificato", "others", "impianti", "persone"})
# Come si chiama la stessa stanza nelle case: si prova solo se il nome detto non esiste
_SINONIMI = (
    frozenset({"salotto", "soggiorno", "salone", "sala", "living"}),
    frozenset({"camera", "camera da letto", "camera matrimoniale", "matrimoniale", "stanza da letto"}),
    frozenset({"cameretta", "camera di giorgio", "cameretta di giorgio", "stanza di giorgio", "camera dei bambini",
               "cameretta dei bambini", "stanza dei bambini"}),
    frozenset({"box", "garage"}),
    frozenset({"depandance", "dependance", "de profundis"}),
    frozenset({"sala depandance", "sala dependance", "sala de profundis", "sala della depandance"}),
    frozenset({"cabina armadio", "guardaroba"}),
    frozenset({"giardino", "esterno", "fuori"}),
    frozenset({"pergotenda", "pergola"}),
    frozenset({"piano notte", "zona notte"}),
    frozenset({"piano giorno", "zona giorno"}),
)
# Più stanze insieme
_PLURALI = {"camere": r"(camera|cameretta)\b", "camere da letto": r"(camera|cameretta)$", "bagni": r"bagno\b",
            "balconi": r"balcone\b"}
# Come si dice un apparecchio e come si chiama in Home Assistant: si prova nell'ordine
_NOMI = (
    (re.compile(r"\bpompa di calore\b(?!.*piscin)"), ("maxa", "pompa di calore")),
    (re.compile(r"\b(robot|aspirapolvere|aspirapolveri|lavapavimenti)\b"), ("vacuum",)),
    (re.compile(r"\bfrigorifer[oi]\b"), ("frigo",)),
    (re.compile(r"\b(television[ei]|televisor[ei]|tele)\b"), ("tv",)),
    (re.compile(r"\bpergol[ae]\b"), ("lame",)),
    (re.compile(r"\bscaldabagno\b"), ("boiler",)),
)
_CLIMA_GENERICO = re.compile(r"^(il |i |l )?(riscaldamento|raffrescamento|clima|climatizzazione|aria condizionata"
                             r"|termosifoni|termostat[oi]|condizionator[ei])( di casa)?$")
# Parole che dicono la grandezza, il totale o lo stato, non l'apparecchio
_TIPO_DETTO = {"temperatura": "temperatura", "temperature": "temperatura", "gradi": "temperatura",
               "umidita": "umidita", "consumo": "consumi", "consumi": "consumi", "luce": "luci", "luci": "luci",
               "tapparella": "tapparelle", "tapparelle": "tapparelle", "presa": "prese", "prese": "prese",
               "clima": "clima", "riscaldamento": "clima", "termostato": "clima", "elettrodomestici": "elettrodomestici",
               "musica": "musica_tv"}
_GENERICHE = frozenset(_TIPO_DETTO) | frozenset(
    "potenza watt totale totali complessivo complessiva generale istantaneo istantanea attuale adesso ora "
    "acceso accesa accesi accese spento spenta spenti spente aperto aperta aperti aperte chiuso chiusa chiusi chiuse "
    "inserito inserita disinserito disinserita attivo attiva".split())
_VUOTE = frozenset("il lo la le gli i un una uno di del della dello dei degli delle in nel nella nello nei negli "
                   "nelle nell dell all dall sull a al alla allo ai agli alle da dal dalla e per su sul sulla con c "
                   "wagmi albani casa stato livello sensore quanto quanta come che".split())

_STATI = {"unavailable": "non raggiungibile", "unknown": "dato non disponibile"}
_METEO = {"clear-night": "sereno", "sunny": "soleggiato", "partlycloudy": "poco nuvoloso", "cloudy": "nuvoloso",
          "fog": "nebbia", "hail": "grandine", "lightning": "temporale", "lightning-rainy": "temporale con pioggia",
          "pouring": "pioggia forte", "rainy": "pioggia", "snowy": "neve", "snowy-rainy": "neve mista a pioggia",
          "windy": "ventoso", "windy-variant": "ventoso", "exceptional": "condizioni eccezionali"}
_HVAC = {"heat": "in riscaldamento", "cool": "in raffrescamento", "off": "spento", "auto": "automatico",
         "heat_cool": "automatico", "dry": "in deumidificazione", "fan_only": "solo ventilazione"}
_AZIONE = {"heating": "sta scaldando", "cooling": "sta raffrescando", "idle": "fermo", "off": "fermo",
           "drying": "sta deumidificando", "fan": "sta ventilando"}
_ASPIRA = {"docked": "alla base", "cleaning": "sta pulendo", "returning": "sta tornando alla base",
           "paused": "in pausa", "idle": "fermo", "error": "in errore"}
_ALLARME = {"disarmed": "disinserito", "armed_away": "inserito", "armed_home": "inserito parziale",
            "armed_night": "inserito notte", "armed_vacation": "inserito vacanza", "arming": "in inserimento",
            "armed_custom_bypass": "inserito con zone escluse", "pending": "in attesa", "triggered": "in allarme"}
_MEDIA = {"off": "spento", "on": "acceso", "idle": "fermo", "standby": "spento", "playing": "in riproduzione",
          "paused": "in pausa", "buffering": "in caricamento"}
_PROGRAMMA = {"power_off": "spento", "idle": "fermo", "standby": "in attesa", "initial": "acceso, non avviato",
              "running": "in funzione", "spinning": "in centrifuga", "rinsing": "in risciacquo",
              "drying": "in asciugatura", "detecting": "in funzione", "dispensing": "in funzione",
              "refreshing": "in funzione", "steam_softening": "in funzione", "cooling": "in raffreddamento",
              "cool_down": "in raffreddamento", "wrinkle_care": "antipiega, ciclo finito", "end": "finito",
              "pause": "in pausa", "rinse_hold": "in pausa", "reserved": "avvio programmato", "sleep": "in riposo",
              "error": "in errore", "DISARMED": "disinserita", "ARMED": "inserita", "ARMED_IMMEDIATE": "inserita",
              "full": "carica", "charging": "in carica", "discharging": "non in carica"}
_BINARI = {"motion": ("movimento rilevato", "nessun movimento"), "moving": ("in movimento", "fermo"),
           "occupancy": ("presenza rilevata", "nessuna presenza"), "presence": ("presenza rilevata", "nessuna presenza"),
           "problem": ("problema", "tutto regolare"), "safety": ("allarme", "tutto regolare"),
           "vibration": ("vibrazione rilevata", "nessuna vibrazione"),
           "tamper": ("manomissione", "tutto regolare"), "smoke": ("fumo rilevato", "nessun fumo"),
           "gas": ("gas rilevato", "nessun gas"), "moisture": ("acqua rilevata", "asciutto"),
           "connectivity": ("connesso", "non connesso"), "battery": ("batteria scarica", "batteria a posto"),
           "battery_charging": ("in carica", "non in carica"), "running": ("in funzione", "fermo"),
           "lock": ("sbloccato", "bloccato"), "power": ("alimentato", "non alimentato")}


@dataclass(frozen=True)
class Voce:
    """Un'entità con il suo posto in casa."""
    eid: str
    dominio: str
    nome: str
    stanza: str      # "" se HA non le dà una stanza vera
    area: str
    zona: str
    visibile: bool
    stato: str
    attr: Dict[str, Any]

    @property
    def classe(self) -> str:
        return str(self.attr.get("device_class") or "")

    @property
    def unita(self) -> str:
        return str(self.attr.get("unit_of_measurement") or "")


def norm(s: Any) -> str:
    """Minuscole, senza accenti né punteggiatura."""
    return _norm(str(s or ""))


@lru_cache(maxsize=16384)      # gli stessi nomi e id a ogni lettura
def _norm(s: str) -> str:
    s = unicodedata.normalize("NFKD", s).encode("ascii", "ignore").decode().lower()
    return " ".join(re.sub(r"[^a-z0-9]+", " ", s).split())


def leggi_mappa(location_id: str) -> List[Dict[str, Any]]:
    from database import _get_conn
    conn = _get_conn()
    try:
        righe = conn.execute(
            "SELECT zone, area, room, entity_name, entity_id, COALESCE(visible, 1) AS visible "
            "FROM entity_maps WHERE location_id = ? AND entity_id IS NOT NULL", (location_id,)).fetchall()
        return [dict(r) for r in righe]
    finally:
        conn.close()


def _vero(s: Any) -> str:
    s = str(s or "").strip()
    return "" if norm(s) in _FASULLI else s


def voci(stati: Dict[str, dict], mappa: Iterable[dict]) -> List[Voce]:
    per_id = {r["entity_id"]: r for r in mappa}
    out = []
    for eid, s in stati.items():
        dominio = eid.split(".", 1)[0]
        if dominio not in _DOMINI:
            continue
        attr = s.get("attributes") or {}
        r = per_id.get(eid) or {}
        if any(_MAI.search(norm(x)) for x in (eid, r.get("entity_name"), attr.get("friendly_name"))):
            continue
        out.append(Voce(
            eid=eid, dominio=dominio, nome=str(r.get("entity_name") or attr.get("friendly_name") or eid),
            stanza=_vero(r.get("room")), area=_vero(r.get("area")), zona=_vero(r.get("zone")),
            # il meteo non entra nella mappa; il resto non mappato si trova solo per nome
            visibile=bool(r.get("visible")) or dominio == "weather",
            stato=str(s.get("state")), attr=attr))
    return out


# ---- chi può leggere che cosa ------------------------------------------------------------
def riservata(v: Voce) -> bool:
    """Dice qualcosa sulla sicurezza della casa o su chi c'è: solo per una persona riconosciuta."""
    if v.dominio in ("lock", "alarm_control_panel") or v.classe in _CLASSI_SICUREZZA:
        return True
    return any(_NOME_SICUREZZA.search(norm(x)) for x in (v.nome, v.attr.get("friendly_name"), v.eid))


def per_tutti(v: Voce) -> bool:
    """La lista chiusa di ciò che legge anche una voce non riconosciuta."""
    if not v.visibile or riservata(v):
        return False
    if v.dominio in ("sensor", "binary_sensor"):
        return v.classe in _CLASSI_PER_TUTTI or bool(_ELETTRODOMESTICI.search(norm(v.nome)))
    return v.dominio in ("light", "cover", "climate", "humidifier", "fan", "water_heater", "media_player",
                         "vacuum", "weather", "switch")


def altra_casa(testo: str, qui: Any, case: Iterable[Any]) -> Optional[Any]:
    """La casa nominata in `testo`, se non è quella in cui si sta leggendo."""
    def nomi(c: Any) -> set:
        chiavi = getattr(c, "keywords", None) or []
        if isinstance(chiavi, str):
            chiavi = re.split(r"[,;\[\]\"]+", chiavi)
        parti = [re.sub(r"\d+", "", norm(c.id)), re.sub(r"\d+", "", norm(c.name)).replace("villa", ""),
                 norm(getattr(c, "city", "")), *map(norm, chiavi)]
        return {" ".join(p.split()) for p in parti if len(p.strip()) > 3} - _TUTTA_LA_CASA
    detto = norm(testo)
    case = list(case)
    miei = next((nomi(c) for c in case if c.id == qui), set())
    for c in case:
        if c.id != qui and any(re.search(rf"\b{re.escape(n)}\b", detto) for n in nomi(c) - miei):
            return c
    return None


# ---- dove -------------------------------------------------------------------------------
def luoghi(tutte: Iterable[Voce]) -> Dict[str, List[str]]:
    """I nomi di stanza, piano e area. Il piano prima dell'area: a "Piano Notte" l'area con lo
    stesso nome ha dentro solo le scale."""
    out: Dict[str, List[str]] = {"stanza": [], "zona": [], "area": []}
    for v in tutte:
        for livello in out:
            nome = getattr(v, livello)
            if nome and nome not in out[livello]:
                out[livello].append(nome)
    return out


def _chiave(s: Any) -> str:
    """Il nome di un luogo senza articoli né preposizioni: "in cucina", "la cucina" = "cucina"."""
    return " ".join(_parole(s)) or norm(s)


def _nomi_luoghi(tutte: Iterable[Voce]) -> List[str]:
    return list(dict.fromkeys(n for nomi in luoghi(tutte).values() for n in nomi))


def _luogo_in_coda(parole: List[str], tutte: List[Voce]) -> int:
    """Da quale parola comincia la stanza detta in fondo ("tv | salotto"), o len(parole)."""
    noti = {_chiave(n) for n in _nomi_luoghi(tutte)} | {_chiave(x) for g in _SINONIMI for x in g} \
        | {_chiave(x) for x in _PLURALI}
    return next((i for i in range(len(parole)) if " ".join(parole[i:]) in noti), len(parole))


def trova_luoghi(detto: str, tutte: List[Voce]) -> List[Tuple[str, str]]:
    """I (livello, nome) del luogo detto, di solito uno. La stanza vince sull'area con lo stesso
    nome: "camera" non è la camera col suo bagno. "Bagno", se nessuna stanza si chiama così,
    sono tutti i bagni."""
    n = _chiave(detto)
    casa = luoghi(tutte)
    plurale = next((r for p, r in _PLURALI.items() if _chiave(p) == n), None)
    if plurale:
        return [("stanza", nome) for nome in casa["stanza"] if re.match(plurale, norm(nome))]
    gruppo = next((g for g in ({_chiave(x) for x in g} for g in _SINONIMI) if n in g), set())
    for prova in ({n}, gruppo - {n}):
        for livello, nomi in casa.items():
            for nome in nomi:
                if _chiave(nome) in prova:
                    return [(livello, nome)]
    simili = [("stanza", nome) for nome in casa["stanza"] if n and norm(nome).startswith(n + " ")]
    if simili:
        return simili
    migliore, punti = None, 0.0
    for livello, nomi in casa.items():
        for nome in nomi:
            p = SequenceMatcher(None, n, _chiave(nome)).ratio()
            if p > punti:
                migliore, punti = (livello, nome), p
    return [migliore] if migliore and punti >= 0.84 else []


def _nel_luogo(v: Voce, posti: List[Tuple[str, str]]) -> bool:
    if any(getattr(v, livello) == nome for livello, nome in posti):
        return True
    # senza stanza in HA ma col nome della stanza addosso
    return not v.stanza and any(re.search(rf"\b{re.escape(norm(nome))}\b", norm(v.nome)) for _, nome in posti)


# ---- che cosa ----------------------------------------------------------------------------
def _temperatura(v: Voce) -> bool:
    return v.dominio == "sensor" and v.classe == "temperature"


def _di_tipo(v: Voce, cosa: str) -> bool:
    nome = norm(v.nome)
    if cosa == "temperatura":
        return (_temperatura(v) and not _TEMPERATURA_TECNICA.search(nome)) or v.dominio == "climate"
    if cosa == "umidita":
        return v.dominio == "sensor" and v.classe == "humidity" and not re.search(r"locale|sunlu|controller", nome)
    if cosa == "clima":
        return v.dominio in ("climate", "humidifier", "fan", "water_heater")
    if cosa == "luci":
        return v.dominio == "light" and not re.search(r"\b(forno|microonde)\b", nome)
    if cosa == "tapparelle":
        return v.dominio == "cover" and v.classe not in _CLASSI_SICUREZZA
    if cosa == "prese":
        return v.dominio == "switch" and not _SWITCH_DI_SERVIZIO.search(nome)
    if cosa == "consumi":
        return v.dominio == "sensor" and v.classe == "power" and v.unita in ("W", "kW")
    if cosa == "musica_tv":
        return v.dominio == "media_player"
    if cosa == "elettrodomestici":
        return v.dominio == "vacuum" or (v.dominio in ("sensor", "binary_sensor", "switch", "climate")
                                         and bool(_ELETTRODOMESTICI.search(nome)))
    if cosa == "sicurezza":
        if _ELETTRODOMESTICI.search(nome):       # lo sportello del microonde non è una porta di casa
            return False
        return (v.dominio in ("lock", "alarm_control_panel")
                or v.dominio in ("binary_sensor", "cover") and v.classe in _CLASSI_SICUREZZA
                or v.dominio in ("sensor", "binary_sensor") and "antifurto" in nome)
    return cosa == "tutto" and v.dominio == "weather" or cosa == "tutto" and any(_di_tipo(v, c) for c in COSE if c != "tutto")


def _parole(s: str) -> List[str]:
    return [p for p in norm(s).split() if p not in _VUOTE and len(p) > 1]


def _simili(a: str, b: str) -> bool:
    """La stessa parola, anche al plurale o storpiata: presa/prese, umidita/umidità."""
    if a == b:
        return True
    if min(len(a), len(b)) < 4:
        return False
    return a[:-1] == b[:-1] or SequenceMatcher(None, a, b).ratio() >= 0.85


def _punti_nome(v: Voce, cercate: List[str]) -> float:
    """Quanta parte delle parole cercate c'è nel nome (o nella stanza) dell'entità."""
    nel_nome = set(norm(v.nome).split()) | set(norm(v.attr.get("friendly_name")).split())
    if v.dominio == "vacuum":
        nel_nome.add("vacuum")
    attorno = nel_nome | set(norm(v.stanza).split()) | set(norm(v.eid).split())
    if not any(_simili(c, p) for c in cercate for p in nel_nome):
        return 0.0
    trovate = sum(1.0 if c in attorno else 0.95 if any(_simili(c, p) for p in attorno) else 0.0 for c in cercate)
    return trovate / len(cercate)        # la parola esatta vince: "meteo" non è "meter"


# ---- come si dice -------------------------------------------------------------------------
def _numero(x: Any) -> Optional[str]:
    try:
        f = float(x)
    except (TypeError, ValueError):
        return None
    if f != f or f in (float("inf"), float("-inf")):
        return None
    testo = f"{f:.0f}" if abs(f) >= 100 or f == int(f) else f"{f:.1f}"
    return "0" if testo in ("-0", "-0.0") else testo.replace(".", ",")


def _gradi(x: Any) -> str:
    return f"{_numero(x)} °C"


def _quando(iso: str) -> str:
    """Una data di HA (UTC) nell'ora di casa: "oggi alle 22:40"."""
    try:
        t = datetime.fromisoformat(iso)
    except ValueError:
        return " ".join(iso.split())[:40]
    fuso = ZoneInfo("Europe/Rome")
    t = t.astimezone(fuso) if t.tzinfo else t.replace(tzinfo=fuso)
    giorni = (t.date() - datetime.now(fuso).date()).days
    giorno = {0: "oggi", 1: "domani", -1: "ieri"}.get(giorni, f"il {t.day}/{t.month}/{t.year}")
    return f"{giorno} alle {t:%H:%M}"


def _obiettivo(v: Voce, tutte: Iterable[Voce]) -> Optional[Any]:
    a = v.attr
    if _numero(a.get("temperature")):
        return a["temperature"]
    # Setecna: due soglie, vale quella del modo; se mancano, il sensore di setpoint della stanza
    soglia = a.get("target_temp_low") if v.stato == "cool" else a.get("target_temp_high")
    for s in tutte:
        if s.stanza and s.stanza == v.stanza and _temperatura(s) and re.search(r"\bsetpoint$", norm(s.nome)) \
                and _numero(s.stato):
            return s.stato
    return soglia if _numero(soglia) else None


def descrivi(v: Voce, tutte: Iterable[Voce] = ()) -> str:
    """Lo stato in italiano."""
    s, a = v.stato, v.attr
    if s in _STATI:
        return _STATI[s]
    if v.dominio == "climate":
        pezzi = [_HVAC.get(s, s)]
        if _numero(a.get("current_temperature")):
            pezzi.append(f"temperatura {_gradi(a['current_temperature'])}")
        obiettivo = _obiettivo(v, tutte)
        if s != "off" and obiettivo is not None:
            pezzi.append(f"obiettivo {_gradi(obiettivo)}")
        if s != "off" and a.get("hvac_action") in _AZIONE:
            pezzi.append(_AZIONE[a["hvac_action"]])
        return ", ".join(pezzi)
    if v.dominio == "weather":
        pezzi = [_METEO.get(s, s)]
        if _numero(a.get("temperature")):
            pezzi.append(_gradi(a["temperature"]))
        if _numero(a.get("humidity")):
            pezzi.append(f"umidità {_numero(a['humidity'])}%")
        return ", ".join(pezzi)
    if v.dominio == "cover":
        testo = {"open": "aperta", "closed": "chiusa", "opening": "in apertura", "closing": "in chiusura"}.get(s, s)
        pos = a.get("current_position")
        return f"{testo} al {_numero(pos)}%" if s == "open" and _numero(pos) and pos != 100 else testo
    if v.dominio == "light":
        lum = a.get("brightness")
        if s == "on" and isinstance(lum, (int, float)) and 0 < lum < 250:
            return f"accesa al {max(1, round(lum / 255 * 100))}%"
        return {"on": "accesa", "off": "spenta"}.get(s, s)
    if v.dominio == "media_player":
        testo = _MEDIA.get(s, s)
        titolo = " di ".join(" ".join(str(a[k]).split())[:80] for k in ("media_title", "media_artist") if a.get(k))
        if s in ("playing", "paused", "on") and titolo:
            testo += f": {titolo}"
        if s in ("playing", "on") and isinstance(a.get("volume_level"), (int, float)):
            testo += f", volume {round(a['volume_level'] * 100)}%"
        return testo
    if v.dominio == "vacuum":
        return _ASPIRA.get(s, s)
    if v.dominio == "alarm_control_panel":
        return _ALLARME.get(s, s)
    if v.dominio == "lock":
        return {"locked": "chiusa", "unlocked": "aperta", "jammed": "bloccata a metà"}.get(s, s)
    if v.dominio == "binary_sensor" and s in ("on", "off") and v.classe == "motion" \
            and re.search(r"blindat|vetrat|finestr|\bport[ae]\b|porton", norm(v.nome)):
        return "aperto" if s == "on" else "chiuso"       # contatti che l'integrazione chiama "motion"
    if v.classe == "timestamp":
        return _quando(s)
    if v.dominio == "binary_sensor":
        si, no = _BINARI.get(v.classe, ("aperto", "chiuso") if v.classe in _CLASSI_SICUREZZA else ("sì", "no"))
        return {"on": si, "off": no}.get(s, s)
    if s in ("on", "off"):
        return "acceso" if s == "on" else "spento"
    if s in _PROGRAMMA:
        return _PROGRAMMA[s]
    n = _numero(s)
    if n is not None:
        return f"{n}{'' if v.unita in ('', '%') else ' '}{v.unita}"
    return " ".join(s.split())[:80]


def _riga(v: Voce, tutte: List[Voce]) -> str:
    nome = " ".join(v.nome.split())[:80]
    if v.dominio in ("climate", "light") and norm(v.nome) == norm(v.stanza):
        nome = f"{'Clima' if v.dominio == 'climate' else 'Luce'} {nome}"
    dove = f" ({v.stanza})" if v.stanza and norm(v.stanza) not in norm(v.nome) else ""
    return f"{nome}{dove}: {descrivi(v, tutte)}"


_ATTIVI = frozenset({"on", "open", "opening", "closing", "playing", "paused", "heat", "cool", "auto", "dry",
                     "cleaning", "returning", "unlocked", "triggered"})


def _ordine(v: Voce) -> Tuple:
    """Prima ciò che è acceso o aperto, in fondo ciò che non risponde."""
    if v.stato in _STATI:
        return (2, 0.0, v.nome)
    if v.dominio == "alarm_control_panel":
        return (-1, 0.0, v.nome)
    if v.classe == "power" and _numero(v.stato):
        watt = float(v.stato) * (1000 if v.unita == "kW" else 1)
        totale = v.stanza == "" and re.search(r"\bcasa\b", norm(v.nome))
        return (0 if totale else 1, -watt, v.nome)
    return (0 if v.stato in _ATTIVI else 1, 0.0, v.nome)


def _senza_doppioni(scelte: List[Voce]) -> List[Voce]:
    """Temperatura e umidità di una stanza una volta sola: la "Sonda" messa apposta vince sul
    termostato di zona (che può stare in un'altra stanza), il clima serve solo dove non c'è altro."""
    vive = [v for v in scelte if v.dominio == "sensor" and v.stanza and v.stato not in _STATI]
    con_sonda = {(v.stanza, v.classe) for v in vive if norm(v.nome).startswith("sonda ")}
    con_sensore = {v.stanza for v in vive if _temperatura(v)}
    return [v for v in scelte
            if (v.dominio != "climate" or (v.stanza not in con_sensore and _numero(v.attr.get("current_temperature"))))
            and (v.dominio != "sensor" or (v.stanza, v.classe) not in con_sonda or norm(v.nome).startswith("sonda ")
                 or bool(_LUOGO_ESTERNO.search(norm(v.stanza))))]


def leggi(stati: Dict[str, dict], mappa: Iterable[dict], *, cosa: str = "tutto", stanza: str = "",
          nome: str = "", riconosciuto: bool = False) -> Dict[str, Any]:
    """{"righe": [...], ...} oppure {"errore": ..., "motivo": ...}. Sola lettura."""
    parole = _parole(str(nome or "")[:80])
    utili = [p for p in parole if p not in _GENERICHE]
    if parole and norm(cosa) in ("", "tutto"):
        cosa = next((_TIPO_DETTO[p] for p in parole if p in _TIPO_DETTO), "tutto")      # "luci accese"
    if len(utili) < len(parole):
        nome = " ".join(utili)
    ripiego = None
    if utili:
        # "luce cucina", "tv salotto": la stanza sta nel nome. Se così non si trova, resta un nome
        i = _luogo_in_coda(utili, voci(stati, mappa))
        if i < len(utili):
            out = _leggi(stati, mappa, cosa=cosa, stanza=stanza or " ".join(utili[i:]), nome=" ".join(utili[:i]),
                         riconosciuto=riconosciuto)
            if out.get("righe") and not out.get("nota") or out.get("motivo") == "riservato":
                return out
            ripiego = out if out.get("righe") else None
    out = _leggi(stati, mappa, cosa=cosa, stanza=stanza, nome=nome, riconosciuto=riconosciuto)
    return out if out.get("righe") or not ripiego else ripiego


def _leggi(stati: Dict[str, dict], mappa: Iterable[dict], *, cosa: str, stanza: str, nome: str,
           riconosciuto: bool) -> Dict[str, Any]:
    cosa = norm(cosa).replace(" ", "_") or "tutto"
    if cosa not in COSE:
        cosa = "tutto"
    stanza, nome = str(stanza or "").strip()[:80], str(nome or "").strip()[:80]
    if norm(stanza) in _TUTTA_LA_CASA:
        stanza = ""
    if _CLIMA_GENERICO.match(norm(nome)) and cosa in ("clima", "tutto", "temperatura"):
        cosa, nome = ("clima" if cosa == "tutto" else cosa), ""
    riservato = {"errore": "sicurezza e presenze si leggono solo per una persona riconosciuta", "motivo": "riservato"}
    if not riconosciuto and (cosa == "sicurezza" or _NOME_SICUREZZA.search(norm(f"{nome} {stanza}"))
                             or cosa == "tutto" and _RISERVATE_DETTE.search(norm(f"{nome} {stanza}"))):
        return riservato

    tutte = voci(stati, mappa)
    ammesse = tutte if riconosciuto else [v for v in tutte if per_tutti(v)]
    if cosa == "tutto" and not stanza and not _parole(nome):
        return {"errore": "dimmi che cosa leggere, oppure una stanza o un apparecchio", "motivo": "generico"}

    if not stanza and _SOLO_FUORI.match(norm(nome)) and cosa in ("temperatura", "umidita"):
        stanza, nome = "fuori", ""      # "temperatura esterna"
    fuori = bool(_ESTERNO.search(norm(stanza)) or not nome and _SOLO_FUORI.match(norm(stanza))) \
        and cosa in ("temperatura", "umidita")
    posti: List[Tuple[str, str]] = []
    if stanza and not fuori:
        posti = trova_luoghi(stanza, ammesse)
        if not posti and nome:
            return {"errore": f"non trovo la stanza {stanza}", "motivo": "stanza", "stanze": _nomi_luoghi(ammesse)}

    nota = ""
    if nome and _parole(nome):
        scelte, nota = _per_nome(ammesse, cosa, posti, nome)
    elif stanza and not fuori and not posti:
        # un apparecchio detto come luogo ("cisterna"): deve esserci tutto, e del tipo chiesto
        scelte = _di_nome(ammesse, cosa, _parole(stanza), 0.95)
    else:
        scelte = _per_tipo(ammesse, cosa, posti, fuori)
        if not scelte and posti:
            # "la temperatura della piscina": la pompa di calore sta fra gli impianti, senza stanza
            # e le "Luci Piscina" in giardino
            impianti = [v for v in ammesse if cosa not in ("temperatura", "umidita", "tutto")
                        or not v.stanza and not _TEMPERATURA_TECNICA.search(norm(v.nome))]
            scelte = _di_nome(impianti, cosa, _parole(stanza), 0.95)
            if not scelte:
                return {"errore": f"in {posti[0][1]} non c'è questa lettura", "motivo": "vuoto",
                        "stanze": _nomi_luoghi(ammesse)}
            posti = []
    if not scelte:
        return {"errore": "non trovo niente che corrisponda",
                "motivo": "stanza" if stanza and not posti and not fuori else "vuoto", "stanze": _nomi_luoghi(ammesse)}

    if fuori:
        gradi = {v.eid: float(x) for v in scelte if v.stato not in _STATI and _numero(
            x := v.attr.get("temperature" if cosa == "temperatura" else "humidity") if v.dominio == "weather" else v.stato)}
        meta = median(gradi.values()) if len(gradi) > 2 else None
        # una sonda riparata o al sole segna per conto suo: prima quella che va d'accordo con le altre
        scelte.sort(key=lambda v: (_ordine_fuori(v)[:2],
                                   abs(gradi.get(v.eid, 999.0) - meta) if meta is not None else 0.0,
                                   _ordine_fuori(v)))
    else:
        scelte.sort(key=_ordine)
    spente: List[Voce] = []
    if cosa == "luci" and not posti and not nome:
        spente = [v for v in scelte if v.stato == "off"]
        scelte = [v for v in scelte if v.stato != "off"]
    mostrate = scelte[:MAX_RIGHE]
    out: Dict[str, Any] = {"righe": [_riga(v, tutte) for v in mostrate]}
    if spente:
        out["righe"].append(f"Tutte le altre luci sono spente ({len(spente)}): "
                            + ", ".join(" ".join(v.nome.split())[:40] for v in spente[:MAX_RIGHE]))
    if posti and not nota.startswith(ALTROVE):
        out["dove"] = ", ".join(n for _, n in posti)
    if nota:
        out["nota"] = nota
    if fuori and len(scelte) > 1:
        out["consiglio"] = "la prima lettura è la più attendibile: di' solo quella"
    if len(scelte) > MAX_RIGHE:
        out["non_mostrate"] = len(scelte) - MAX_RIGHE
    if any(v.dominio == "media_player" and v.attr.get("media_title") for v in mostrate):
        out["testo_esterno"] = True      # titoli scritti da altri
    return out


def _ordine_fuori(v: Voce) -> Tuple:
    """La sonda esterna per prima, il meteo per ultimo."""
    return (v.stato in _STATI, v.dominio == "weather", not norm(v.nome).startswith("sonda estern"), v.nome)


def _per_tipo(ammesse: List[Voce], cosa: str, posti: List[Tuple[str, str]], fuori: bool) -> List[Voce]:
    scelte = [v for v in ammesse if v.visibile and _di_tipo(v, cosa) and (not posti or _nel_luogo(v, posti))]
    if cosa in ("elettrodomestici", "tutto"):
        scelte = [v for v in scelte if not (_ELETTRODOMESTICI.search(norm(v.nome)) and _CONTORNO.search(norm(v.nome)))]
    if fuori:
        scelte = [v for v in scelte if _LUOGO_ESTERNO.search(norm(f"{v.nome} {v.stanza}"))]
        scelte += [v for v in ammesse if v.dominio == "weather"]
    return _senza_doppioni(scelte) if cosa in ("temperatura", "umidita") else scelte


def _di_nome(base: List[Voce], cosa: str, cercate: List[str], soglia: float, altro_tipo: bool = False) -> List[Voce]:
    """Le entità che hanno le parole cercate, del tipo chiesto (di un altro solo con altro_tipo).
    Per nome si guardano anche le entità nascoste, se di visibili non ce ne sono."""
    if not cercate:
        return []
    punti = {v.eid: _punti_nome(v, cercate) for v in base}
    trovate = [v for v in base if punti[v.eid] >= soglia]
    if cosa == "temperatura":
        giuste = [v for v in trovate if _temperatura(v) or v.dominio in ("climate", "water_heater")]
        # la rugiada della camera non è la temperatura della camera, se non la si è nominata
        giuste = [v for v in giuste if not _TEMPERATURA_TECNICA.search(norm(v.nome))] or giuste
    else:
        giuste = [v for v in trovate if _di_tipo(v, cosa)]
    scelte = giuste or (trovate if altro_tipo or cosa == "tutto" else [])
    if not scelte:
        return []
    massimo = max(punti[v.eid] for v in scelte)
    scelte = [v for v in scelte if punti[v.eid] == massimo]
    scelte = [v for v in scelte if v.visibile] or scelte
    return (_senza_doppioni(scelte) or scelte) if cosa in ("temperatura", "umidita") else scelte


def _varianti(nome: str) -> List[List[str]]:
    """Le ricerche da provare, nell'ordine: "pompa di calore" prima come MAXA, poi com'è detta."""
    n = norm(nome)
    for regola, nomi in _NOMI:
        if regola.search(n):
            resto = _parole(regola.sub(" ", n))
            return [[*_parole(v), *resto] for v in nomi] + [_parole(n)]
    return [_parole(n)]


ALTROVE = "non c'è una lettura così in"


def _di_casa(base: List[Voce], n: str) -> List[Voce]:
    """"La porta è chiusa?", "l'allarme è inserito?": tutte le porte, tutte le centrali, comunque si
    chiamino. Vuoto se il nome dice qualcosa di più preciso."""
    di_sicurezza = [v for v in base if v.visibile and _di_tipo(v, "sicurezza")]
    if _ANTIFURTO.search(n) and not _parole(_ANTIFURTO.sub(" ", n)):
        return [v for v in di_sicurezza if v.dominio == "alarm_control_panel" or "antifurto" in norm(v.nome)]
    if _PORTE.search(n) and not _parole(_PORTE.sub(" ", n)):
        return [v for v in di_sicurezza if v.dominio == "lock"
                or v.classe in ("door", "window", "opening", "lock", "garage", "garage_door", "gate")
                # non i sensori delle tapparelle e di vibrazione dei vetri: non dicono se è aperto
                or v.dominio == "binary_sensor" and v.classe not in ("moving", "vibration")
                and _PORTE.search(norm(v.nome))]
    return []


def _per_nome(ammesse: List[Voce], cosa: str, posti: List[Tuple[str, str]], nome: str) -> Tuple[List[Voce], str]:
    base = [v for v in ammesse if not posti or _nel_luogo(v, posti)]
    if cosa in ("sicurezza", "tutto"):
        scelte = _di_casa(base, norm(nome))
        if scelte:
            return scelte, ""
        scelte = _di_casa(ammesse, norm(nome))
        if scelte:
            return scelte, f"{ALTROVE} {posti[0][1]}: queste sono quelle delle altre stanze"
    for cercate in _varianti(nome):
        scelte = _di_nome(base, cosa, cercate, 0.6)
        if scelte:
            return scelte, ""
        scelte = _di_nome(base, cosa, cercate, 0.95, altro_tipo=True)
        if scelte:
            return scelte, f"per questo apparecchio non c'è una lettura di tipo {cosa}: ecco quello che c'è"
    return [], ""
