"""Lettura degli stati di casa per una sessione vocale (POST /api/tools/casa_stato).

Gemini Live chiede una cosa per volta ("temperatura" in "Pergotenda", "luci" in tutta la casa,
"cisterna") e riceve righe già scritte in italiano. Niente modelli e niente comandi: una GET
/api/states, la mappa delle stanze dal DB e filtri a lista chiusa.

Chi parla decide che cosa si vede: una voce non riconosciuta legge solo clima, luci, tapparelle,
prese, consumi e apparecchi. Allarme, serrature, porte, movimento e telecamere soltanto una
persona riconosciuta. La posizione delle persone non si legge da qui per nessuno.

Funzioni pure, tranne leggi_mappa: l'endpoint sta in main.py.
"""
import re
import unicodedata
from dataclasses import dataclass
from difflib import SequenceMatcher
from typing import Any, Dict, Iterable, List, Optional, Tuple

COSE = ("temperatura", "umidita", "clima", "luci", "tapparelle", "prese", "consumi", "musica_tv",
        "elettrodomestici", "sicurezza", "tutto")
MAX_RIGHE = 40

# Le sole entità leggibili. Restano fuori input_text (può contenere un PIN), person e
# device_tracker, camera e image (gli attributi hanno un token), script, automazioni, pulsanti.
_DOMINI = frozenset({"sensor", "binary_sensor", "light", "cover", "climate", "humidifier", "fan", "switch",
                     "media_player", "vacuum", "lock", "alarm_control_panel", "weather", "water_heater",
                     "input_boolean", "input_select", "input_number"})

_CLASSI_SICUREZZA = frozenset({"door", "window", "opening", "garage_door", "garage", "gate", "lock", "motion",
                               "moving", "occupancy", "presence", "safety", "tamper", "vibration", "sound"})
# Per il nome o l'id, qualunque sia la classe: "Zona Antifurto Casa" è un sensore senza classe,
# "Livello assenza" e "Fuori casa" dicono se in casa c'è qualcuno.
_NOME_SICUREZZA = re.compile(
    r"antifurto|allarm|alarm|siren|telecamer|\bcam\b|camera_|videocitofon|citofon|doorbell|serratur|lucchett"
    r"|cancell|carrabil|pedonal|portone|blindat|garage|\bbox\b|movimento|motion|presenz|occupa|assenz|fuori casa"
    r"|modalita casa|vacanz|riservatezza|privacy|\bezviz\b|\bblink\b|\bnvr\b|\bksenia\b|bt 4200|volumetric|\bir\b"
    r"|finestr|\bpin\b|codice|password|token|indirizzo ip|\bip\b|spazio di archiviazione")
_ELETTRODOMESTICI = re.compile(
    r"lavatric|asciugatric|lavastovigl|forno|microonde|frigo|roomba|braava|robot|aspirapolver|boiler"
    r"|addolcitor|steriliz")
# Temperature di macchine, non di stanze: fuori da "che temperatura c'è", dentro se le si nomina
_TEMPERATURA_TECNICA = re.compile(
    r"setpoint|richiest|impostat|scostament|mandata|ritorno|uscita|batteria|interna|rugiada|cpu|moonraker"
    r"|driver|carter|cover|camera alta|camera bassa|media 7|attivo|manuale|meter|switch|forno|microonde"
    r"|minima stanze|massima stanze|sunlu|locale|phase|soc\b")
_SWITCH_DI_SERVIZIO = re.compile(
    r"non disturbare|do not disturb|bluetooth|autoplay|child lock|overcharge|rilevamento|tracciamento"
    r"|altoparlant|crossfade|loudness|fan controller")
_CONTORNO = re.compile(      # contatori e impostazioni: solo se si nomina l'apparecchio
    r"mission|cicli|tempo medio|tempo totale|total time|delayed|avvio remoto|tank|cestino|energia|electricity"
    r"|current|voltage|corrente|tensione|temperat|fault|setpoint")
_ESTERNO = re.compile(r"\b(fuori|estern[aoie]|all aperto|aria aperta)\b")
_LUOGO_ESTERNO = re.compile(r"estern|giardin|balcon")
_TUTTA_LA_CASA = frozenset({"casa", "tutta la casa", "tutta casa", "ovunque", "tutte le stanze", "tutte", "tutto",
                            "in casa", "villa", "appartamento"})
_FASULLI = frozenset({"", "sconosciuto", "non classificato", "others", "impianti", "persone"})
# Come si chiama la stessa stanza nelle case: si prova solo se il nome detto non esiste
_SINONIMI = (
    frozenset({"salotto", "soggiorno", "salone", "sala", "living"}),
    frozenset({"camera", "camera da letto", "camera matrimoniale", "matrimoniale", "stanza da letto"}),
    frozenset({"cameretta", "camera di giorgio", "cameretta di giorgio", "stanza di giorgio"}),
    frozenset({"box", "garage"}),
    frozenset({"depandance", "dependance", "de profundis"}),
    frozenset({"sala depandance", "sala dependance", "sala de profundis", "sala della depandance"}),
    frozenset({"cabina armadio", "guardaroba"}),
    frozenset({"giardino", "esterno", "fuori"}),
)
_VUOTE = frozenset("il lo la le gli i un una uno di del della dello dei degli delle in nel nella nello nei negli "
                   "nelle a al alla allo ai agli alle da dal dalla e per su sul sulla con wagmi albani casa stato "
                   "livello sensore quanto quanta come che".split())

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
_BINARI = {"motion": ("movimento rilevato", "nessun movimento"), "moving": ("in movimento", "fermo"),
           "occupancy": ("presenza rilevata", "nessuna presenza"), "presence": ("presenza rilevata", "nessuna presenza"),
           "problem": ("problema", "tutto regolare"), "safety": ("allarme", "tutto regolare"),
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
    s = unicodedata.normalize("NFKD", str(s or "")).encode("ascii", "ignore").decode().lower()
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
    return bool(_NOME_SICUREZZA.search(norm(v.nome)) or _NOME_SICUREZZA.search(norm(v.attr.get("friendly_name")))
                or _NOME_SICUREZZA.search(norm(v.eid)))


# ---- dove -------------------------------------------------------------------------------
def luoghi(tutte: Iterable[Voce]) -> Dict[str, List[str]]:
    """I nomi di stanza, area e piano della casa, dal più stretto al più largo."""
    out: Dict[str, List[str]] = {"stanza": [], "area": [], "zona": []}
    for v in tutte:
        for livello in out:
            nome = getattr(v, livello)
            if nome and nome not in out[livello]:
                out[livello].append(nome)
    return out


def trova_luoghi(detto: str, tutte: List[Voce]) -> List[Tuple[str, str]]:
    """I (livello, nome) del luogo detto, di solito uno. La stanza vince sull'area con lo stesso
    nome: "camera" non è la camera col suo bagno. "Bagno", se nessuna stanza si chiama così,
    sono tutti i bagni."""
    n = norm(detto)
    casa = luoghi(tutte)
    gruppo = next((g for g in _SINONIMI if n in g), frozenset())
    for prova in ([n], sorted(gruppo - {n})):
        for livello, nomi in casa.items():
            for nome in nomi:
                if norm(nome) in prova:
                    return [(livello, nome)]
    radice = {"bagni": "bagno", "balconi": "balcone", "camere": "camera"}.get(n, n)
    simili = [("stanza", nome) for nome in casa["stanza"] if radice and norm(nome).startswith(radice + " ")]
    if simili:
        return simili
    migliore, punti = None, 0.0
    for livello, nomi in casa.items():
        for nome in nomi:
            p = SequenceMatcher(None, n, norm(nome)).ratio()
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
        return (v.dominio in ("lock", "alarm_control_panel")
                or v.dominio in ("binary_sensor", "cover") and v.classe in _CLASSI_SICUREZZA
                or v.dominio in ("sensor", "binary_sensor") and "antifurto" in nome)
    return cosa == "tutto" and any(_di_tipo(v, c) for c in COSE if c != "tutto")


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
    attorno = nel_nome | set(norm(v.stanza).split()) | set(norm(v.eid).split())
    if not any(_simili(c, p) for c in cercate for p in nel_nome):
        return 0.0
    return sum(any(_simili(c, p) for p in attorno) for c in cercate) / len(cercate)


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
    if v.dominio == "binary_sensor":
        si, no = _BINARI.get(v.classe, ("aperto", "chiuso") if v.classe in _CLASSI_SICUREZZA else ("sì", "no"))
        return {"on": si, "off": no}.get(s, s)
    if s in ("on", "off"):
        return "acceso" if s == "on" else "spento"
    if s in ("power_off", "idle", "standby"):
        return {"power_off": "spento", "idle": "fermo"}.get(s, "in attesa")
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
    if v.classe == "power" and _numero(v.stato):
        watt = float(v.stato) * (1000 if v.unita == "kW" else 1)
        totale = v.stanza == "" and re.search(r"\bcasa\b", norm(v.nome))
        return (0 if totale else 1, -watt, v.nome)
    return (0 if v.stato in _ATTIVI else 1, 0.0, v.nome)


def _senza_doppioni(scelte: List[Voce]) -> List[Voce]:
    """Per la temperatura: il clima solo nelle stanze che non hanno un sensore loro."""
    con_sensore = {v.stanza for v in scelte if _temperatura(v) and v.stanza and v.stato not in _STATI}
    return [v for v in scelte if v.dominio != "climate"
            or (v.stanza not in con_sensore and _numero(v.attr.get("current_temperature")))]


def leggi(stati: Dict[str, dict], mappa: Iterable[dict], *, cosa: str = "tutto", stanza: str = "",
          nome: str = "", riconosciuto: bool = False) -> Dict[str, Any]:
    """{"righe": [...], ...} oppure {"errore": ..., "motivo": ...}. Sola lettura."""
    cosa = norm(cosa).replace(" ", "_") or "tutto"
    if cosa not in COSE:
        cosa = "tutto"
    stanza, nome = str(stanza or "").strip()[:80], str(nome or "").strip()[:80]
    if norm(stanza) in _TUTTA_LA_CASA:
        stanza = ""
    if cosa == "sicurezza" and not riconosciuto:
        return {"errore": "sicurezza e presenze si leggono solo per una persona riconosciuta", "motivo": "riservato"}

    tutte = voci(stati, mappa)
    ammesse = [v for v in tutte if riconosciuto or not riservata(v)]
    cercate = _parole(nome)
    if cosa == "tutto" and not stanza and not cercate:
        return {"errore": "dimmi che cosa leggere, oppure una stanza o un apparecchio", "motivo": "generico"}

    fuori = bool(_ESTERNO.search(norm(stanza))) and cosa in ("temperatura", "umidita")
    posti: List[Tuple[str, str]] = []
    if stanza and not fuori:
        posti = trova_luoghi(stanza, ammesse)
        if not posti:
            if cercate or not _parole(stanza):
                return {"errore": f"non trovo la stanza {stanza}", "motivo": "stanza",
                        "stanze": luoghi(ammesse)["stanza"]}
            cercate = _parole(stanza)     # un apparecchio detto come luogo: "cisterna"

    scelte = _scegli(ammesse, cosa, posti, cercate, fuori)
    if not scelte and posti and not cercate:
        # "la temperatura della piscina": la pompa di calore sta fra gli impianti
        scelte = _scegli(ammesse, cosa, [], _parole(stanza), False, solo_tipo=True)
        posti = []
    if not scelte:
        return {"errore": "non trovo niente che corrisponda", "motivo": "vuoto",
                "stanze": luoghi(ammesse)["stanza"]}
    scelte.sort(key=_ordine)
    spente: List[Voce] = []
    if cosa == "luci" and not posti and not cercate:
        spente = [v for v in scelte if v.stato == "off"]
        scelte = [v for v in scelte if v.stato != "off"]
    out: Dict[str, Any] = {"righe": [_riga(v, tutte) for v in scelte[:MAX_RIGHE]]}
    if spente:
        out["righe"].append(f"Tutte le altre luci sono spente ({len(spente)}): "
                            + ", ".join(" ".join(v.nome.split())[:40] for v in spente[:MAX_RIGHE]))
    if posti:
        out["dove"] = ", ".join(nome for _, nome in posti)
    if len(scelte) > MAX_RIGHE:
        out["non_mostrate"] = len(scelte) - MAX_RIGHE
    if any(v.dominio == "media_player" and v.attr.get("media_title") for v in scelte[:MAX_RIGHE]):
        out["testo_esterno"] = True      # titoli scritti da altri
    return out


def _scegli(ammesse: List[Voce], cosa: str, posti: List[Tuple[str, str]], cercate: List[str], fuori: bool,
            solo_tipo: bool = False) -> List[Voce]:
    base = [v for v in ammesse if not posti or _nel_luogo(v, posti)]
    if cercate:
        # Per nome si guardano anche le entità nascoste; prima quelle del tipo chiesto, se ce ne sono
        punti = {v.eid: _punti_nome(v, cercate) for v in base}
        massimo = max(punti.values(), default=0.0)
        trovate = [v for v in base if massimo >= 0.5 and punti[v.eid] == massimo]
        if cosa == "temperatura":
            scelte = [v for v in trovate if _temperatura(v) or v.dominio in ("climate", "water_heater")]
        else:
            scelte = [v for v in trovate if _di_tipo(v, cosa)]
        if not scelte and not solo_tipo:
            scelte = trovate
        return [v for v in scelte if v.visibile] or scelte
    scelte = [v for v in base if v.visibile and _di_tipo(v, cosa)]
    if cosa in ("elettrodomestici", "tutto"):
        scelte = [v for v in scelte if not (_ELETTRODOMESTICI.search(norm(v.nome)) and _CONTORNO.search(norm(v.nome)))]
    if fuori:
        scelte = [v for v in scelte if _LUOGO_ESTERNO.search(norm(f"{v.nome} {v.stanza}"))]
        scelte += [v for v in ammesse if v.dominio == "weather"]
    if cosa == "temperatura":
        scelte = _senza_doppioni(scelte)
    return scelte
