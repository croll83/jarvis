"""
JARVIS giro a turni: i comandi per la casa prima di Gemini Live.

Dopo la wake word (o il tap) si ascolta una frase. Se e' un comando per la casa si esegue qui, con
la stessa catena di sempre, e si chiude con un bip; tutto il resto apre la sessione Gemini, che
riceve il testo della frase (o l'audio, se non c'e' ancora una frase). Regole di Marco, 30/12/2026:

  a) wake word                      b) entro GIRO_ATTESA_VOCE_MS (1 s) deve cominciare la voce,
                                       altrimenti f)
  c) comando per la casa            senza conferma: esegue e bip. Tapparelle: esegue e dice "Ok,
                                       apro la tapparella Camera". Porte, cancelli, antifurto:
                                       "Apro il cancello Carrabile, confermi?"
  d) non capito                     un solo "puoi ripetere?", poi f)
     fallito                        lo dice, riprova da solo una volta, poi f)
     conferma non arrivata          un solo "Sto aspettando la tua conferma.", poi a riposo
  e) riuscito                       bip e subito a riposo
  f) Gemini Live

Due modi di entrare:
- davanti: il peer (wakeword-server, app degli occhiali) e' in attesa del suo live_start con
  `caps:["phrase"]`. Messaggi, tutti col req_id del live_start:
      orch -> peer  live_listen{req_id, max_ms}      mandami l'audio dalla wake in poi (PCM s16le)
                    speech_end                       la frase e' finita, basta frame
                    phrase_turn{req_id}              e' un comando: da qui e' un turno classico
                    phrase_done{req_id, ok, text}    esito, solo ai peer senza "relay" (l'app
                                                     suona da se'; al wakeword-server va il bip)
                    live_session_start{..., replay}  "all": all'hub l'audio gia' detto;
                                                     "none": la frase e' in offer_extra.request
                    live_declined{req_id, reason:"voice_gate"}   a riposo, in silenzio
  con `caps` "confirm_tap" (occhiali) la conferma si da' anche dalla lente, dopo phrase_turn:
      orch -> peer  phrase_confirm{req_id, id, text, ttl_s}      insieme alla domanda a voce
      peer -> orch  phrase_confirm_reply{req_id, id, answer: "yes"|"no", source}
      orch -> peer  phrase_confirm_done{req_id, id, outcome: "yes"|"no"|"expired"|"cancelled"}
                    (un trigger_listen non ancora servito a quel punto non vale piu')
- turno classico: audio_start normale (telefono, orologio, pulsante, microfono riaperto da noi).

La domotica gira con `_capture`, come /api/tools/voice_command: process_jarvis_logic non parla e
lascia l'esito in cap["esito"]. Qui si decide cosa dire. Interruttore: preferenza globale
`giro_a_turni` ("off", "all" o elenco di device_id), default dall'ambiente.
"""

import asyncio
import contextvars
import logging
import re
import time
import uuid
from dataclasses import dataclass, field
from typing import Any, Dict, Optional

import config

logger = logging.getLogger("JARVIS_GIRO")

CAP_FRASE = "phrase"
CAP_RELAY = "relay"
CAP_TOCCO = "confirm_tap"
TIPI_PERSONALI = ("AndroidPhone", "AndroidWear")
ESECUZIONE_MAX_S = 25.0
# Il microfono riaperto da noi non ha dato niente (device sparito, trigger_listen perso)
GIRO_FERMO_S = 60.0
# Fra speech_end e tts_done: prima l'Atom non ha ancora lasciato l'ascolto e lo perderebbe
CHIUDE_MIC_S = 0.3
CONFERMA_TTL_S = 20  # solo per la card sulla lente: la conferma la chiude phrase_confirm_done
# Frase tagliata in testa: chi parla subito dopo la wake comincia prima del rilevamento
CODA_PREROLL_S = 0.3

# ── Testo ────────────────────────────────────────────────────────────────────
_NOME = re.compile(r"^\W*(?:(?:ciao|ehi|hey|ok|okay)\W+)?\w*(?:vis|rbis)\b[\s,.!:]*", re.IGNORECASE)
_CHIUDI = re.compile(
    r"^(?:(?:no|ok|dai|va bene|grazie)\s+)*"
    r"(?:annulla(?:to|re)?(?: tutto)?|a nulla|nulla|anula|niente|non fa niente|lascia (?:stare|perdere)|"
    r"chiudi(?: (?:la )?(?:sessione|chiamata|live|qui))?|basta(?: cosi| così| tutto)?|falso allarme)"
    r"(?:\s+(?:grazie|jarvis))*$")
# Senza un tipo il bersaglio sarebbe ogni cosa della casa, apriporta compresi
_CHIUDI_TUTTO = re.compile(r"^(?:(?:no|ok|dai)\s+)*(?:chiudi|chiudere) tutto(?:\s+(?:grazie|per favore))*$")
_LUCE = re.compile(r"\b(luc[ei]|lampad\w*|farett\w*|plafonier\w*|lampadin\w*|led|strip)\b")
_VERSO_APRE = re.compile(r"\b(apri\w*|alza\w*|solleva\w*|tira su|sblocca\w*)\b")
_VERSO_CHIUDE = re.compile(r"\b(chiud\w*|abbass\w*|tira giu|tira giù|serra|blocca\w*)\b")
_VERBO = re.compile(r"\b(accend\w*|spegn\w*|apri\w*|chiud\w*|alza\w*|abbass\w*|avvi\w*|ferm\w*|metti\w*|"
                    r"imposta\w*|attiv\w*|disattiv\w*|inserisc\w*|disinserisc\w*|blocca\w*|sblocca\w*)\b")
_AZIONI_APRE = {"open_cover", "open", "unlock", "open_cover_tilt"}
_AZIONI_CHIUDE = {"close_cover", "close", "lock", "close_cover_tilt"}
_AZIONI_COPERTURE = _AZIONI_APRE | _AZIONI_CHIUDE | {
    "stop_cover", "stop", "set_cover_position", "set_cover_tilt_position", "toggle",
    "turn_on", "turn_off", "press"}

_SI = {"si", "sì", "sí", "confermo", "conferma", "confermato", "procedi", "certo", "certamente",
       "esatto", "assolutamente", "yes", "fallo", "vai", "ok", "okay"}
# Da soli non bastano per una porta: escono anche da un colpo di tosse o dalla TV
_SI_DEBOLI = {"ok", "okay"}
_NO = {"no", "annulla", "annullato", "lascia", "niente", "nulla", "stop", "fermo", "fermati",
       "aspetta", "nessuna", "nope", "anula"}
_CONTORNO = {"per", "favore", "piacere", "pure", "grazie", "perfetto", "bene", "va", "apri", "aprilo",
             "aprila", "chiudi", "chiudilo", "chiudila", "fai", "fallo", "allora", "dai", "jarvis"}


def senza_nome(testo: str) -> str:
    """La frase senza "ciao Jarvis" in testa (la coda del pre-roll puo' portarselo dietro)."""
    return _NOME.sub("", testo or "", count=1).strip()


def _norma(testo: str) -> str:
    return " ".join(re.sub(r"[^\wàèéìíòóùú]+", " ", (testo or "").lower()).split())


def vuole_chiudere(testo: str) -> bool:
    """"annulla", "niente", "chiudi": a riposo, prima del router (Qwen ne faceva script.esco)."""
    return bool(_CHIUDI.match(_norma(testo)))


def risposta_conferma(testo: str) -> Optional[str]:
    """"si", "no" o None (non e' una risposta netta: si richiede una volta).

    "si' ma anche la luce" non e' un si' netto; "ok" da solo non basta."""
    parole = [p for p in _norma(testo).split() if not p.endswith(("rvis", "rbis"))]
    if not parole or len(parole) > 6:
        return None
    if any(p in _NO for p in parole):
        return "no" if parole[0] in _NO else None
    if parole[:2] == ["va", "bene"]:
        parole = ["si"] + parole[2:]
    if parole[0] not in _SI or not all(p in _SI or p in _CONTORNO for p in parole):
        return None
    return None if set(parole) <= _SI_DEBOLI else "si"


# ── Frasi ────────────────────────────────────────────────────────────────────
_ARTICOLI = {
    "tapparella": "la", "tapparelle": "le", "porta": "la", "porte": "le", "tenda": "la", "tende": "le",
    "lame": "le", "lamelle": "le", "finestra": "la", "serranda": "la", "saracinesca": "la",
    "pergola": "la", "centrale": "la", "privacy": "la", "sicurezza": "la", "modalità": "la",
    "cancello": "il", "cancelletto": "il", "portone": "il", "box": "il", "garage": "il",
    "scenario": "lo", "antifurto": "l'",
}
_VERBI = {
    "open_cover": "apro", "open": "apro", "unlock": "apro", "open_cover_tilt": "apro",
    "close_cover": "chiudo", "close": "chiudo", "lock": "chiudo", "close_cover_tilt": "chiudo",
    "stop_cover": "fermo", "stop": "fermo", "set_cover_position": "regolo",
    "set_cover_tilt_position": "inclino", "turn_on": "attivo", "turn_off": "disattivo",
    "press": "attivo", "toggle": "cambio",
    "alarm_arm_away": "inserisco {d} in totale", "alarm_arm_home": "inserisco {d} in parziale",
    "alarm_arm_night": "inserisco {d} in modalità notte", "alarm_disarm": "disinserisco",
}


def nome_parlato(entity_ids: list, descrizione: str) -> str:
    """"Carrabile" -> "il cancello Carrabile", "Tapparella Camera" -> "la tapparella Camera",
    "1 cover in Box" -> "la porta del Box"."""
    d = " ".join(str(descrizione or "").split())
    primo = str(entity_ids[0]) if entity_ids else ""
    d = d.split(" (compresi:")[0]  # i nomi li dice _anche_protetti: qui sono id di Home Assistant
    m = re.match(r"^(\d+) cover in (.+)$", d)
    if m:
        dove = "" if m.group(2).count(",") > 1 else f" {m.group(2)}"
        if all("garage" in str(e) for e in entity_ids):
            return f"la porta{dove}"
        if all("lame" in str(e) for e in entity_ids):
            return f"le lame{dove}"
        n = sum(e.startswith("cover.") and not _PROTETTO.search(e) for e in map(str, entity_ids)) or int(m.group(1))
        return f"la tapparella{dove}" if n == 1 else f"{n} tapparelle{dove}"
    if len(entity_ids) > 1 and all("unlock_door" in str(e) for e in entity_ids):
        return "porte e cancelli"
    parola = d.split(" ", 1)[0].lower() if d else ""
    if parola in ("il", "lo", "la", "i", "gli", "le") or d.lower().startswith("l'"):
        return d
    articolo = _ARTICOLI.get(parola)
    if articolo:
        resto = d[0].lower() + d[1:]
        return f"l'{resto}" if articolo == "l'" else f"{articolo} {resto}"
    if "unlock_door" in primo:
        # Gli apriporta BTicino hanno solo il nome del posto: "Carrabile", "Via Roma"
        return f"il cancello {d}" if d.lower() in ("carrabile", "pedonale") else f"la porta {d}"
    if primo.startswith("cover."):
        return f"la tapparella {d}"
    return d


_PROTETTO = re.compile(r"garage|lame")


def anche_protetti(needs: dict) -> str:
    """", e anche la porta del box": un comando di massa deve dire gli accessi che si porta dietro."""
    ids, protetti = needs.get("entity_ids") or [], needs.get("l3_entity_ids") or []
    if len(ids) < 2:
        return ""
    nomi = []
    for e in protetti:
        nome = ("la porta del box" if "garage" in e else "le lame" if "lame" in e
                else "porte e cancelli" if "unlock_door" in e else "l'antifurto" if e.startswith("alarm_control_panel.")
                else "" if "livello_predefinito" in e else e.split(".", 1)[-1].replace("_", " "))
        if nome and nome not in nomi:
            nomi.append(nome)
    if not nomi or (len(nomi) == 1 and set(ids) == set(protetti)):
        return ""
    return ", e anche " + " e ".join(nomi)


def frase_azione(azione: str, entity_ids: list, descrizione: str) -> str:
    """Prima persona, senza punto: "apro il cancello Carrabile"."""
    from main import _map_action_for_domain
    primo = str(entity_ids[0]) if entity_ids else ""
    dominio = primo.split(".")[0] if "." in primo else ""
    mappata = _map_action_for_domain(azione, dominio) if dominio else azione
    lame = re.match(r"^(.+?)\s*[-—]\s*(\d+)\s*°$", str(descrizione or ""))
    if dominio == "script" and lame:
        return f"porto {nome_parlato([], lame.group(1))} a {lame.group(2)} gradi"
    nome = nome_parlato(entity_ids, descrizione)
    if "unlock_door" in primo:
        return f"apro {nome}"
    if dominio == "script" and nome.startswith("lo scenario"):
        return f"avvio {nome}"
    verbo = _VERBI.get(mappata, "eseguo il comando su")
    return verbo.format(d=nome) if "{d}" in verbo else f"{verbo} {nome}"


def gia_cosi(azione: str, stati: Dict[str, dict], descrizione: str) -> Optional[str]:
    """Cosa dire se OGNI apparecchio era gia' come chiesto ("la luce Bagno Piscina era già spenta"),
    altrimenti None. Il comando parte lo stesso: lo stato di Home Assistant puo' essere vecchio."""
    domini = {e.split(".")[0] for e in stati}
    if not stati or len(domini) != 1 or azione not in ("turn_on", "turn_off", "open_cover", "close_cover"):
        return None
    dominio = domini.pop()
    if dominio not in ("light", "switch", "cover"):
        return None
    for s in stati.values():
        stato, posizione = (s or {}).get("state"), ((s or {}).get("attributes") or {}).get("current_position")
        if stato != {"turn_on": "on", "turn_off": "off", "open_cover": "open", "close_cover": "closed"}[azione] \
                or (azione == "open_cover" and posizione is not None and posizione < 100):
            return None
    parola = {"turn_on": "acces", "turn_off": "spent", "open_cover": "apert", "close_cover": "chius"}[azione]
    molti = re.match(r"^\d+ \w+ in (.+)$", str(descrizione or ""))
    if len(stati) > 1:
        dove = f" in {molti.group(1)}" if molti and molti.group(1).count(",") < 2 else ""
        cosa = {"light": f"Le luci{dove} erano", "cover": f"Le tapparelle{dove} erano"}.get(dominio)
        return f"{cosa} già {parola}e." if cosa else f"Erano già {parola}i."
    nome = molti.group(1) if molti else str(descrizione or "")
    if dominio == "light":
        if nome.lower().startswith("luci "):
            return f"Le {nome[0].lower()}{nome[1:]} erano già {parola}e."
        return f"La luce {re.sub(r'(?i)^luce ', '', nome)} era già {parola}a."
    if dominio == "cover":
        return f"{_maiuscola(nome_parlato(list(stati), nome))} era già {parola}a."
    return f"{nome} era già {parola}o."


def _maiuscola(testo: str) -> str:
    return testo[:1].upper() + testo[1:]


# ── Interruttore ─────────────────────────────────────────────────────────────
def attivo(device_id: str, caps=()) -> bool:
    """Il giro e' acceso per questo device. Gli esclusi (gli occhiali con l'app vecchia) entrano
    solo se la loro app dichiara di saper mandare la frase."""
    try:
        from database import get_global_preference
        valore = str(get_global_preference("giro_a_turni", config.GIRO_A_TURNI) or "")
    except Exception:
        valore = config.GIRO_A_TURNI
    valore = valore.strip()
    if valore.lower() in ("", "off", "false", "0", "no"):
        return False
    dev = (device_id or "").upper().strip()
    if dev in config.GIRO_ESCLUSI and CAP_FRASE not in caps:
        return False
    if valore.lower() in ("all", "on", "true", "1", "tutti"):
        return True
    return dev in {d.strip().upper() for d in valore.split(",")}


@dataclass
class Limiti:
    """Regole di un ascolto (WsAudioSession). Tempi contati sull'audio ricevuto."""
    attesa_voce_ms: int
    frase_max_ms: int = 0            # 0 = nessun tetto
    parlato_min_ms: Optional[int] = None


@dataclass
class Passaggio:
    """Verdetto "a Gemini" per un giro davanti."""
    richiesta: Optional[dict] = None
    replay: str = "all"
    speaker: dict = field(default_factory=dict)


RIPOSO = "riposo"
TURNO = "turno"

_giri: Dict[str, "Giro"] = {}
_task: set = set()
_mio: contextvars.ContextVar = contextvars.ContextVar("giro_mio", default=None)


def _chiave(device_id: str) -> str:
    return (device_id or "").upper().strip()


def corrente(device_id: str) -> Optional["Giro"]:
    return _giri.get(_chiave(device_id))


def _in_background(coro) -> asyncio.Task:
    t = asyncio.create_task(coro)
    _task.add(t)
    t.add_done_callback(_task.discard)
    return t


class Giro:
    """Un giro: dalla wake al riposo o a Gemini. `fase`: "frase" (la prima), "ripeti" (dopo "puoi
    ripetere?"), "conferma" (dopo "confermi?"), "eseguo" (confermato: non si ascolta piu')."""

    def __init__(self, device_id: str, *, req_id: str = "", trigger: str = "", relay: bool = True,
                 davanti: bool = False, tocco: bool = False):
        self.device_id = _chiave(device_id)
        self.req_id = req_id
        self.trigger = trigger
        self.relay = relay
        self.tocco = tocco              # la conferma si puo' dare anche dalla lente
        self.conferma_id: Optional[str] = None  # conferma aperta sulla lente
        self.domanda = ""
        self.consegna: Optional[asyncio.Task] = None  # la risposta che sta uscendo
        self.a_gemini = False
        self.davanti = davanti          # il peer e' ancora nella sua attesa del live
        self.fase = "frase"
        self.riaperto = False           # abbiamo mandato noi trigger_listen
        self.occupato = False           # una frase e' in elaborazione
        self.finito = False
        self.annullato = False
        self.testo = ""
        self.da_chiarire = False
        self.capo = ""  # chiesto "Quale bagno?": la risposta va accanto a "bagno"
        self.non_capiti = 0
        self.riprovato = False
        self.solleciti = 0
        self.needs: Optional[dict] = None
        self.chi: dict = {}             # contesto di chi ha chiesto l'azione da confermare
        self.ctx: dict = {}
        self.cap: Optional[dict] = None
        self.speaker: dict = {}
        self.voce_dopo_ms: Optional[int] = None
        self.t0 = time.monotonic()
        self.t_frase: Optional[float] = None
        self.verdetto: asyncio.Future = asyncio.get_running_loop().create_future()
        self.fine = asyncio.Event()
        self._guardia: Optional[asyncio.Task] = None

    # ---- vita -----------------------------------------------------------------

    def _chiudi(self, come: str) -> None:
        if self.finito:
            return
        self.finito = True
        if self.conferma_id:
            _in_background(self._fine_conferma("cancelled"))
        if _giri.get(self.device_id) is self:
            _giri.pop(self.device_id, None)
        if self._guardia is not None and self._guardia is not asyncio.current_task():
            self._guardia.cancel()
        self.fine.set()
        ora = time.monotonic()
        dalla_frase = f", {ora - self.t_frase:.2f}s dalla fine della frase" if self.t_frase else ""
        logger.info(f"🎯 giro {self.device_id}: {come} (voce dopo "
                    f"{self.voce_dopo_ms if self.voce_dopo_ms is not None else '-'} ms, "
                    f"non capiti {self.non_capiti}, riprova {self.riprovato}, "
                    f"{ora - self.t0:.2f}s in tutto{dalla_frase})")
        try:
            import voice_corpus
            voice_corpus.note(giro=come, voce_dopo_ms=self.voce_dopo_ms)
        except Exception:
            pass

    def annulla(self, perche: str) -> None:
        """Il device e' andato oltre (tap, live_cancel, turno nuovo, disconnesso): niente parte piu'
        e non si parla piu'. Un comando gia' partito finisce da solo."""
        if self.finito:
            return
        self.annullato = True
        if self.cap is not None:
            self.cap["closed"] = True
        if not self.verdetto.done():
            self.verdetto.set_result(None)
        self._zitto()
        from ws_audio_handler import dimentica_turno
        dimentica_turno(self.device_id)
        self._chiudi(f"annullato ({perche})")

    def _zitto(self) -> None:
        """Ferma la risposta che sta uscendo, con quello che la segue (microfono, tts_done)."""
        if self.consegna is not None:
            self.consegna.cancel()
        from main import cancel_pending_tts_task
        cancel_pending_tts_task(self.device_id)

    def _arma_guardia(self) -> None:
        if self._guardia is not None:
            self._guardia.cancel()

        async def _scade():
            await asyncio.sleep(GIRO_FERMO_S)
            if not self.finito and not self.occupato:
                logger.warning(f"giro {self.device_id}: nessuna risposta dal microfono, chiudo")
                await self._riposo("microfono muto")
        self._guardia = _in_background(_scade())

    # ---- limiti dell'ascolto --------------------------------------------------

    def limiti(self) -> Limiti:
        if self.fase == "conferma":
            # Un "si'" secco dura 150-200 ms: con i 250 ms dei comandi il VAD non lo vedrebbe
            return Limiti(config.GIRO_ATTESA_RISPOSTA_MS, 6000, 120)
        if self.fase == "ripeti":
            return Limiti(config.GIRO_ATTESA_RISPOSTA_MS)
        if self.davanti:
            return Limiti(config.GIRO_ATTESA_VOCE_LENTE_MS if self.tocco else config.GIRO_ATTESA_VOCE_MS,
                          config.GIRO_FRASE_MAX_MS)
        return Limiti(config.GIRO_ATTESA_VOCE_MS)

    # ---- eventi dell'ascolto --------------------------------------------------

    async def ascolto_vuoto(self, motivo: str) -> None:
        """L'ascolto e' finito senza una frase: "silenzio" (nessuno ha parlato in tempo) o "tetto"
        (parlato che non finisce: la TV, o un discorso che non e' un comando)."""
        if self.finito or self.fase == "eseguo":
            return
        if not self.davanti:
            # Il device tiene il microfono aperto fino a speech_end: senza, ignora trigger_listen
            from ws_audio_handler import send_device_message
            await send_device_message(self.device_id, {"type": "speech_end"})
            if self.fase != "frase":
                await asyncio.sleep(CHIUDE_MIC_S)
                if self.finito or self.fase == "eseguo":
                    return
        if self.fase == "conferma":
            await self._sollecita()
        elif self.fase == "ripeti":
            await self._riposo("nessuna ripetizione")
        else:
            await self._a_gemini(None, motivo)

    async def frase(self, testo: str, ctx: dict) -> None:
        """La frase trascritta. Non solleva: qualunque errore chiude il giro."""
        if self.finito or self.fase == "eseguo":
            return
        self.ctx = ctx
        if ctx.get("speaker_identified"):
            self.speaker = {k: ctx.get(k) for k in ("speaker_id", "speaker_name")}
        try:
            await self._frase(testo, ctx)
        except asyncio.CancelledError:
            raise
        except Exception as e:
            logger.error(f"giro {self.device_id}: {e}", exc_info=True)
            if not self.finito:
                await self._di_e_chiudi("C'è stato un problema, riprova.", "errore")

    async def non_trascritta(self, stt: Any, ctx: dict) -> None:
        """Parlato senza testo (rumore, lingua sbagliata, STT giu')."""
        if self.finito or self.fase == "eseguo":
            return
        self.ctx = ctx
        if self.fase == "conferma":
            await self._sollecita()
        elif self.fase == "ripeti":
            await self._a_gemini(self._richiesta("non_capito"), "non capito due volte")
        else:
            await self._a_gemini(None, f"stt {getattr(stt, 'status', '?')}")

    async def _frase(self, testo: str, ctx: dict) -> None:
        import main as m
        testo = senza_nome(testo)
        if self.fase == "conferma":
            await self._risposta(testo, ctx)
            return
        if not testo:
            await self.non_trascritta(None, ctx)  # solo "ciao Jarvis"
            return
        if vuole_chiudere(testo):
            await self._riposo("chiuso a voce")
            return
        if m._is_live_session_activation(testo):
            await self._a_gemini(None, "live chiesta a voce", replay="none")
            return
        if m.is_dirty_audio(testo):
            await self.non_trascritta(None, ctx)
            return
        if self.da_chiarire and not _VERBO.search(_norma(testo)):
            # "Quale intendi?" "quella del box": da sola non e' un comando
            unito = self._unisci(testo, ctx)
            if unito is None:
                self.testo = f"{self.testo} {testo}"
                await self._a_gemini(self._richiesta("non_capito"), "tutte, ma non si sa dove")
                return
            testo = unito
        if _CHIUDI_TUTTO.match(_norma(testo)):
            testo = "chiudi tutte le tapparelle"
        self.testo = testo
        await self._valuta(await self._esegui(testo, ctx))

    def _unisci(self, risposta: str, ctx: dict) -> Optional[str]:
        """Il comando di prima con la risposta a "quale?". None = "tutte", senza sapere di dove."""
        import main as m
        import router_model as rm
        if self.capo:
            import stanze
            return stanze.completa(self.testo, self.capo, risposta)
        unito = f"{self.testo} {risposta}"
        if not re.search(r"\btutt[ei]\b", _norma(risposta)):
            return unito
        dove = m._extract_target_from_user_text(unito, ctx.get("location")) or ""
        if m._detect_scope_phrase(unito) or (dove and not re.match(r"tutt|ogni", dove.lower())):
            return unito
        # "tutte" vuol dire tutte quelle della stanza, non della casa
        stanza = rm.stanza_valida(ctx.get("location"), ctx.get("room"))
        return f"{unito} in {stanza}" if stanza else None

    # ---- domotica -------------------------------------------------------------

    async def _esegui(self, testo: str, ctx: dict, needs: Optional[dict] = None) -> dict:
        import main as m
        cap = {"responses": [], "closed": False, "giro": self}
        self.cap = cap
        compito = asyncio.create_task(m.process_jarvis_logic(testo[:500], {
            **ctx, "_capture": cap, "_confirmed": bool(needs), "_confirm_target": needs}))
        fatti, _ = await asyncio.wait({compito}, timeout=ESECUZIONE_MAX_S)
        cap["closed"] = True
        if compito not in fatti:
            if cap.get("executing"):
                _task.add(compito)
                compito.add_done_callback(_task.discard)
                cap["esito"], cap["responses"] = "incerto", [
                    {"text": "Ho mandato il comando, ma non ho ancora una risposta."}]
            else:
                compito.cancel()
                cap["esito"] = "non_domotica"
        elif compito.cancelled() or compito.exception() is not None:
            logger.error(f"giro {self.device_id}: comando fallito: "
                         f"{'annullato' if compito.cancelled() else repr(compito.exception())}")
            cap["esito"] = "incerto" if cap.get("executing") else "non_domotica"
            cap["responses"] = [{"text": "C'è stato un problema con il comando."}]
        logger.info(f"🎯 giro {self.device_id}: {testo[:60]!r} -> {cap.get('esito')} "
                    f"conferma={bool(cap.get('needs_confirmation'))} intent={cap.get('not_handled')}")
        return cap

    async def via_libera(self) -> bool:
        """Un istante prima di agire (chiamato da process_jarvis_logic). False = non agire."""
        if self.annullato:
            return False
        await self._entra()
        return not self.annullato

    def controlla(self, testo: str, azione: str, target: dict, stanza: Optional[str], *,
                  regola: bool, coreferenza: bool, l3_ids: list) -> Optional[str]:
        """Freni prima di chiedere o di agire: la frase detta e il bersaglio scelto devono andare
        d'accordo. Ritorna cosa dire se non ci vanno (vale come "non capito"), altrimenti None."""
        from security_levels import is_physical_access
        t = _norma(testo)
        ids = list(target.get("entity_ids") or [])
        accessi = [e for e in ids if is_physical_access(e.split(".")[0], e)]
        if self.needs is not None:
            # Dopo il si' il comando si instrada di nuovo: deve tornare lo stesso
            stessi = set(ids) <= set(self.needs.get("entity_ids") or []) and azione == self.needs.get("action")
            return None if stessi else "Non sono più sicuro di cosa confermare, ripeti il comando."
        if target.get("match_type") == "fallback":
            return "Non ho capito quale dispositivo. Puoi ripetere?"  # id inventato: non esiste
        if accessi and _LUCE.search(t):
            # "accendi la luce del box" non deve mai diventare una porta, nemmeno da confermare
            logger.warning(f"giro {self.device_id}: luce nella frase, accesso nel bersaglio {accessi}: scartato")
            return "Non ho capito quale luce. Puoi ripetere?"
        apre, chiude = bool(_VERSO_APRE.search(t)), bool(_VERSO_CHIUDE.search(t))
        if chiude and not apre and any("unlock_door" in e for e in ids):
            # Un apriporta sa solo aprire: "chiudi il cancello" lo aprirebbe
            return "Non ho capito se devo aprire o chiudere. Puoi ripetere?"
        if any(e.split(".")[0] in ("cover", "lock") for e in ids) and not regola:
            if azione not in _AZIONI_COPERTURE:
                return "Non ho capito, puoi ripetere?"
            if (apre and not chiude and azione in _AZIONI_CHIUDE) or (chiude and not apre and azione in _AZIONI_APRE):
                logger.warning(f"giro {self.device_id}: verso contrario, {azione} per {testo!r}: scartato")
                return "Non ho capito se devo aprire o chiudere. Puoi ripetere?"
        if not regola and not coreferenza and ids and not (accessi and stanza not in (None, "", "Unknown")) \
                and not self._detto(testo, target, stanza):
            # "accendi la luce" senza una stanza prendeva la prima della casa, "la tapparella della
            # vera" (veranda, sentita male) le lame della pergotenda
            return "Quale luce, e in che stanza?" if _LUCE.search(t) else "Non ho capito dove. Puoi ripetere?"
        return None

    def _detto(self, testo: str, target: dict, stanza: Optional[str]) -> bool:
        """Il bersaglio e' nominato nella frase (per nome, stanza, zona o piano), e' tutta la casa,
        o sta nella stanza del microfono."""
        import router_model as rm
        from database import get_entity_by_id
        from main import _detect_scope_phrase
        for storpiato, giusto in config.STT_TARGET_ALIASES.items():
            testo = re.sub(rf"\b{re.escape(storpiato)}\b", giusto, testo, flags=re.I)
        # "buongiorno" non e' il Piano Giorno, "chiudi piano" non e' un piano
        testo = re.sub(r"(?i)\bbuon\s?giorno\b|\bbuona\s?(?:notte|sera)\b|\bpiano(?=\s+(?:la|le|il|i|gli)\b)", " ", testo)
        # come si chiamano le stanze a voce: "in sala", "le luci esterne", "le luci di sopra"
        for parole in ({"salotto", "soggiorno", "sala", "salone"}, {"notte", "sopra"}, {"giorno", "terra", "sotto"},
                       {"giardino", "esterno", "esterni", "esterna", "esterne", "fuori", "vialetto"}, {"ufficio", "studio"},
                       {"veranda", "portico", "patio"}, {"disimpegno", "corridoio", "scale"}, {"box", "garage"},
                       {"boiler", "scaldabagno"}):
            if parole & set(re.findall(r"\w+", testo.lower())):
                testo += " " + " ".join(sorted(parole))
        descrizione, molti = str(target.get("description") or ""), len(target["entity_ids"]) > 1
        def nomina(nome) -> bool:
            if rm.parole_proprie(nome):
                return rm.bersaglio_nel_testo(testo, nome)
            # "Strip Led" detto intero si', "Tapparella" e basta non dice quale
            return " " in nome.strip() and nome.lower().strip() in testo.lower()

        if target.get("match_type") == "all" or nomina(descrizione) \
                or (re.search(r"\btutt[aeio]\b" if molti else r"\btutt[ei]\b", testo.lower()) and not _detect_scope_phrase(testo)) \
                or (molti and descrizione.endswith(" in ovunque") and rm.tipo_plurale(testo)):
            return True
        casa = self.ctx.get("location")
        for e in target["entity_ids"]:
            r = get_entity_by_id(casa, e) or {}
            luoghi = [str(r.get(k)) for k in ("room", "area", "zone") if r.get(k)]
            if stanza and stanza in luoghi:
                return True
            if any(nomina(n) for n in [r.get("entity_name") or r.get("name") or e] + luoghi):
                return True
        return False

    async def _valuta(self, cap: dict) -> None:
        if self.finito:
            return
        needs, esito = cap.get("needs_confirmation"), cap.get("esito")
        testo = " ".join(r["text"] for r in cap["responses"] if r.get("text")).strip()
        if cap.get("blocked"):
            await self._di_e_chiudi(testo or "Questo comando non lo posso eseguire.", "bloccato")
        elif needs and self.needs is not None:
            await self._di_e_chiudi("Non sono più sicuro di cosa confermare, ripeti il comando.", "conferma cambiata")
        elif needs:
            await self._chiedi_conferma(needs)
        elif esito == "riuscito":
            await self._riuscito(cap, testo)
        elif esito == "non_domotica" or (esito is None and cap.get("not_handled")):
            await self._a_gemini(self._richiesta("non_domotica"), "non è domotica")
        elif esito == "non_capito":
            if self.needs is not None:
                await self._di_e_chiudi(testo or "Non sono più sicuro di cosa confermare.", "conferma cambiata")
                return
            self.non_capiti += 1
            if self.non_capiti > 1:
                await self._a_gemini(self._richiesta("non_capito"), "non capito due volte")
                return
            self.fase, self.da_chiarire, self.capo = "ripeti", bool(cap.get("chiarimento")), cap.get("capo") or ""
            await self._di_e_ascolta(testo if testo.endswith("?") else "Non ho capito, puoi ripetere?")
        elif esito == "fallito":
            if self.riprovato:
                await self._a_gemini(self._richiesta("fallito", testo), "fallito due volte")
                return
            self.riprovato = True
            await self._di(f"{testo or 'Non ci sono riuscito.'} Riprovo.", aperto=True)
            if not self.finito:
                await self._valuta(await self._esegui(self.testo, self.ctx, self.needs))
        else:
            # "detto" (la risposta e' tutto: "la TV è spenta"), "incerto" (forse e' partito: non si
            # rifa'), o un ramo senza etichetta
            await self._di_e_chiudi(testo or "Non sono riuscito a completare il comando.", esito or "risposta")

    async def _riuscito(self, cap: dict, testo: str) -> None:
        agito = cap.get("azione") or {}
        ids = agito.get("entity_ids") or []
        if self.needs is None and cap.get("gia"):
            # Era gia' cosi': il bip direbbe "fatto" anche quando la stanza era un'altra
            await self._di_e_chiudi(cap["gia"], "riuscito")
        elif self.needs is None and cap.get("annuncio"):
            await self._di_e_chiudi(cap["annuncio"], "riuscito")
        elif self.needs is None and ids and all(str(e).startswith("cover.") for e in ids):
            frase = frase_azione(agito.get("action"), ids, agito.get("description"))
            await self._di_e_chiudi(f"Ok, {frase}.", "riuscito")
        else:
            await self._bip(testo)

    # ---- conferma -------------------------------------------------------------

    async def _chiedi_conferma(self, needs: dict) -> None:
        self.needs = needs
        self.chi = {k: self.ctx.get(k) for k in ("speaker_id", "speaker_name", "speaker_identified", "is_admin",
                                                 "identification_method", "location", "room")}
        self.fase, self.da_chiarire = "conferma", False
        frase = frase_azione(needs.get("action"), needs.get("entity_ids") or [], needs.get("description"))
        self.domanda = f"{_maiuscola(frase)}{anche_protetti(needs)}, confermi?"
        await self._di_e_ascolta(self.domanda)

    async def _sollecita(self) -> None:
        self.solleciti += 1
        if self.solleciti > 1:
            await self._fine_conferma("expired")
            await self._riposo("conferma non arrivata")
        else:
            await self._di_e_ascolta("Sto aspettando la tua conferma.")

    async def _fine_conferma(self, esito: str) -> None:
        """Toglie la card dalla lente (una volta sola)."""
        cid, self.conferma_id = self.conferma_id, None
        if cid:
            import main as m
            await m._send_live_message(self.device_id, {"type": "phrase_confirm_done", "req_id": self.req_id,
                                                        "id": cid, "outcome": esito})

    def tocca(self, cid: str, risposta: str) -> bool:
        """Conferma data dalla lente: vince la prima risposta, voce o tocco. Il device e' personale,
        quindi chi tocca e' chi ha chiesto."""
        if self.finito or self.fase != "conferma" or not cid or cid != self.conferma_id \
                or risposta not in ("yes", "no"):
            return False
        from ws_audio_handler import chiudi_ascolto, dimentica_turno
        self.fase, self.occupato = "eseguo", True
        self._zitto()
        chiudi_ascolto(self.device_id)
        dimentica_turno(self.device_id)  # il turno lo chiude il comando, non il turno della domanda
        lancia(self, self._risposta("sì" if risposta == "yes" else "no", {**self.ctx, **self.chi}, dal_tocco=True))
        return True

    async def _risposta(self, testo: str, ctx: dict, dal_tocco: bool = False) -> None:
        from main import log_event
        risposta = risposta_conferma(testo)
        chi, nome = ctx.get("speaker_id"), ctx.get("speaker_name")
        if risposta is None:
            await self._sollecita()
            return
        altro = self.chi.get("speaker_id") and ctx.get("speaker_identified") and chi != self.chi["speaker_id"]
        self.fase = "eseguo"
        await self._fine_conferma("no" if risposta == "no" else "cancelled" if altro else "yes")
        if risposta == "no":
            log_event("APPROVAL", f"giro {self.device_id}: conferma negata", chi, nome)
            await self._di_e_chiudi("Ok, annullato.", "conferma negata")
        elif altro:
            log_event("SECURITY", f"giro {self.device_id}: conferma da un'altra voce, annullata", chi, nome)
            await self._di_e_chiudi("La conferma deve darla chi ha chiesto il comando. Annullato.",
                                    "conferma di un altro")
        else:
            log_event("APPROVAL", f"giro {self.device_id}: conferma data {'col tocco ' if dal_tocco else ''}su "
                                  f"{self.needs.get('l3_entity_ids')}", chi, nome)
            # Il comando confermato gira con l'identita' di chi l'ha chiesto, non del "si'"
            self.ctx = {**ctx, **self.chi}
            await self._valuta(await self._esegui(self.testo, self.ctx, self.needs))

    # ---- uscite ---------------------------------------------------------------

    async def _entra(self) -> None:
        """Da "davanti" al turno classico: il peer lascia la sua attesa del live e puo' suonare."""
        if not self.davanti or self.finito:
            return
        self.davanti = False
        import main as m
        await m._send_live_message(self.device_id, {"type": "phrase_turn", "req_id": self.req_id})
        if not self.verdetto.done():
            self.verdetto.set_result(TURNO)

    async def _di(self, testo: str, *, ascolta: bool = False, aperto: bool = False) -> None:
        import main as m
        await self._entra()
        if self.finito:
            return
        if ascolta and self.tocco and self.fase == "conferma":
            self.conferma_id = self.conferma_id or uuid.uuid4().hex[:12]
            await m._send_live_message(self.device_id, {
                "type": "phrase_confirm", "req_id": self.req_id, "id": self.conferma_id, "text": self.domanda,
                "ttl_s": CONFERMA_TTL_S})
        if self.finito or (ascolta and self.fase == "eseguo"):
            return  # ha gia' risposto col tocco
        if self.fase != "eseguo":
            self.riaperto = False
        # In una variabile: un tocco puo' far partire un'altra risposta prima che questa si svegli
        consegna = self.consegna = asyncio.create_task(m.deliver_final_response(
            testo, {**self.ctx, "_capture": None, "_expect_reply": ascolta, "_turno_aperto": aperto}))
        await asyncio.wait({consegna})
        if not consegna.cancelled():
            consegna.result()

    async def _di_e_ascolta(self, testo: str) -> None:
        import main as m
        if m.get_global_preference("dnd_mode", "False") == "True":
            # Non disturbare: la domanda andrebbe su Telegram e il microfono non si riapre
            await self._di_e_chiudi(testo, "non disturbare")
            return
        self.occupato = False
        self._arma_guardia()
        await self._di(testo, ascolta=True)

    async def _di_e_chiudi(self, testo: str, come: str) -> None:
        await self._di(testo)
        if self.finito:
            return
        await self._esito_app(come == "riuscito", testo)
        self._chiudi(come)

    async def _bip(self, testo: str) -> None:
        """Riuscito: un suono e basta."""
        import main as m
        from ws_audio_handler import dimentica_turno, notify_tts_done
        await self._entra()
        if self.finito:
            return
        cfg = self.ctx.get("device_config") or {}
        if self.req_id and not self.relay:
            # L'app suona da se' e mostra l'esito sulla lente
            await self._esito_app(True, testo)
            dimentica_turno(self.device_id)
        elif cfg.get("use_internal_speaker"):
            from internal_tts import suona_bip
            await suona_bip(self.device_id, bluetooth=cfg.get("device_type") in TIPI_PERSONALI)
            if self.finito:
                return
            await notify_tts_done(self.device_id)
        else:
            casa = self.ctx.get("location")
            player = cfg.get("output_speaker") or config.DEFAULT_FALLBACK_SPEAKER
            await m.quick_feedback(True, player, None, casa)
            if self.finito:
                return
            await notify_tts_done(self.device_id)
        self._chiudi("riuscito")

    async def _esito_app(self, ok: bool, testo: str) -> None:
        if self.req_id and not self.relay:
            import main as m
            await m._send_live_message(self.device_id, {"type": "phrase_done", "req_id": self.req_id,
                                                        "ok": ok, "text": testo or None})

    async def _riposo(self, come: str) -> None:
        """A riposo senza dire niente."""
        if self.finito:
            return
        import main as m
        from ws_audio_handler import dimentica_turno, notify_tts_done
        if self.davanti:
            dimentica_turno(self.device_id)
            if not self.verdetto.done():
                self.verdetto.set_result(RIPOSO)
        else:
            if self.req_id and not self.relay:
                await m._send_live_message(self.device_id, {"type": "live_declined", "req_id": self.req_id,
                                                            "reason": "voice_gate"})
            await notify_tts_done(self.device_id)
        self._chiudi(come)

    def _richiesta(self, esito: str, motivo: str = "") -> dict:
        r = {"testo": self.testo[:500], "esito": esito}
        if motivo:
            r["motivo"] = motivo[:300]
        return r

    async def _a_gemini(self, richiesta: Optional[dict], perche: str, replay: Optional[str] = None) -> None:
        """f) la sessione live. Con una richiesta l'hub riceve il testo e non l'audio, che
        altrimenti Gemini ascolterebbe di nuovo."""
        if self.finito:
            return
        import main as m
        from ws_audio_handler import dimentica_turno
        if replay is None:
            replay = "none" if richiesta else "all"
        if richiesta and not richiesta.get("testo"):
            richiesta = None
        if self.davanti:
            self.davanti = False
            dimentica_turno(self.device_id)  # il turno si chiude col live_session_start
            if not self.verdetto.done():
                self.verdetto.set_result(Passaggio(richiesta, replay, self.speaker))
            self.a_gemini = True
            self._chiudi(f"a Gemini ({perche})")
            return
        ctx = self.ctx or m.contesto_device(self.device_id)
        if m.get_global_preference("dnd_mode", "False") != "True" and m._hub_available(self.device_id) \
                and m._hub_session_count() < config.VOICE_LIVE_HUB_MAX_SESSIONS:
            noto = bool(ctx.get("speaker_identified"))
            self.a_gemini = True
            self._chiudi(f"a Gemini ({perche})")
            await m.start_live_session(
                device_id=self.device_id, speaker_id=ctx.get("speaker_id") if noto else None,
                speaker_name=ctx.get("speaker_name", "") if noto else "Sconosciuto",
                location_id=ctx.get("location", ""), room=ctx.get("room", ""),
                req_id=self.req_id if not self.relay else None, richiesta=richiesta, replay="none")
            return
        if richiesta and richiesta["esito"] == "non_domotica":
            # Hub giu' o pieno: Hermes, come prima del giro
            self._chiudi(f"a Hermes ({perche}, hub non disponibile)")
            await m.process_jarvis_logic(self.testo, {k: v for k, v in ctx.items() if k != "_capture"})
        elif richiesta:
            await self._di_e_chiudi("Non ci sono riuscito, mi dispiace.", perche)
        else:
            await asyncio.sleep(CHIUDE_MIC_S)
            await self._riposo(f"{perche}, hub non disponibile")


# ── Agganci per ws_audio_handler e main ──────────────────────────────────────

async def apri_davanti(device_id: str, req_id: str, trigger: str, caps, preroll: Optional[bytes]) -> Optional[Giro]:
    """live_start con la frase: chiede l'audio al peer. None = il peer non c'e' piu'."""
    from ws_audio_handler import apri_ascolto, send_device_message
    vecchio = corrente(device_id)
    if vecchio:
        vecchio.annulla("live_start nuovo")
    g = Giro(device_id, req_id=req_id, trigger=trigger, relay=CAP_RELAY in caps, davanti=True,
             tocco=CAP_TOCCO in caps)
    _giri[g.device_id] = g
    coda = preroll[-int(CODA_PREROLL_S * 32000):] if preroll else None
    if not await apri_ascolto(g.device_id, g.limiti(), coda) or not await send_device_message(
            g.device_id, {"type": "live_listen", "req_id": req_id,
                          "max_ms": config.GIRO_FRASE_MAX_MS + 1000}):
        g.annulla("peer non raggiungibile")
        return None
    _in_background(_sorveglia(g))
    return g


async def _sorveglia(g: Giro) -> None:
    """La rete del peer si ferma: Gemini si apre lo stesso, con l'audio che il peer ha da parte."""
    from ws_audio_handler import chiudi_ascolto, sessione_audio
    s = sessione_audio(g.device_id)
    while s is not None and not s._closed and g.davanti and not g.finito and not g.occupato:
        motivo = s.rete_ferma(config.GIRO_MARGINE_RETE_MS, config.GIRO_AUDIO_FERMO_MS, config.GIRO_RETE_LENTA_MS)
        if motivo:
            logger.info(f"giro {g.device_id}: {motivo} con {s._ascolto_ms:.0f} ms di audio ricevuti")
            g.voce_dopo_ms = s.voce_dopo_ms
            chiudi_ascolto(g.device_id)
            await su_ascolto_vuoto(g.device_id, motivo)
            return
        await asyncio.sleep(0.1)


async def verdetto(g: Giro, attesa_s: float) -> Any:
    """Passaggio, TURNO, RIPOSO o None (annullato, o il peer ha smesso di mandare audio)."""
    try:
        return await asyncio.wait_for(asyncio.shield(g.verdetto), attesa_s)
    except asyncio.TimeoutError:
        g.annulla("nessun verdetto in tempo")
        return None


def su_audio_start(device_id: str) -> Optional[Limiti]:
    """Un turno classico comincia: risposta a una nostra domanda, o un giro nuovo. Ritorna le
    regole dell'ascolto, None se il giro non c'entra."""
    g = corrente(device_id)
    if g is not None and g.riaperto and g.fase in ("ripeti", "conferma"):
        g.riaperto = False
        g._arma_guardia()
        return g.limiti()
    if g is not None and g.riaperto and g.fase == "eseguo":
        g.riaperto = False  # microfono partito mentre arrivava il tocco: non e' un turno nuovo
        return g.limiti()
    if g is not None:
        g.annulla("turno nuovo")
    import main as m
    if not attivo(device_id) or m.turno_riservato(device_id):
        return None
    g = Giro(device_id, trigger="turno")
    _giri[g.device_id] = g
    return g.limiti()


def risposta_dal_tocco(device_id: str, msg: dict) -> None:
    """phrase_confirm_reply{req_id, id, answer}: vale solo per la conferma aperta in questo momento."""
    g = corrente(device_id)
    if g is None or g.req_id != msg.get("req_id") or not g.tocca(str(msg.get("id") or ""), msg.get("answer")):
        logger.info(f"giro {device_id}: phrase_confirm_reply fuori tempo, scartata")


def su_microfono_riaperto(device_id: str) -> None:
    g = corrente(device_id)
    if g is not None and not g.davanti:
        g.riaperto = True


def su_frase(device_id: str, sessione: Any) -> Optional[Giro]:
    """Fine della frase: il giro che la deve elaborare, None = turno di sempre."""
    g = corrente(device_id)
    if g is None or g.finito:
        return None
    g.occupato = True
    g.t_frase = time.monotonic()
    if g.voce_dopo_ms is None:
        g.voce_dopo_ms = getattr(sessione, "voce_dopo_ms", None)
    return g


async def su_ascolto_vuoto(device_id: str, motivo: str) -> bool:
    """L'ascolto e' finito senza frase. True = se ne occupa il giro."""
    g = corrente(device_id)
    if g is None:
        return False
    g.occupato = True
    _in_background(_dentro(g, g.ascolto_vuoto(motivo)))
    return True


async def _dentro(g: Giro, coro) -> None:
    _mio.set(g)
    try:
        await coro
    except Exception as e:
        logger.error(f"giro {g.device_id}: {e}", exc_info=True)
        if not g.finito:
            await (g._a_gemini(None, "errore") if g.davanti else g._riposo("errore"))


def lancia(g: Giro, coro) -> None:
    """Elabora la frase in un task: il loop WS deve restare libero di leggere tap e live_cancel."""
    _in_background(_dentro(g, coro))


def annulla(device_id: str, perche: str, req_id: Optional[str] = None) -> bool:
    g = corrente(device_id)
    if g is None or (req_id is not None and g.req_id != req_id):
        return False
    g.annulla(perche)
    return True


async def attendi_libero(device_id: str, massimo_s: float = 30.0) -> bool:
    """Un annuncio non parla sopra un giro in corso: aspetta che finisca. False = e' finito in una
    sessione Gemini, dove l'annuncio non si sentirebbe."""
    g = corrente(device_id)
    if g is None or _mio.get() is g:
        return True
    logger.info(f"annuncio per {device_id} in attesa della fine del giro")
    try:
        await asyncio.wait_for(g.fine.wait(), massimo_s)
    except asyncio.TimeoutError:
        pass
    return not g.a_gemini

