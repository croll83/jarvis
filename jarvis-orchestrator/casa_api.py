"""/api/casa: il menu Casa degli occhiali (ai-glasses/DESIGN-casa-occhiali.md, sezione 5).

- GET  /api/casa/vista     tutto il menu di una casa con gli stati già scritti (204 se uguale)
- POST /api/casa/azione    {gesto, casa, riga, op} -> fatto | conferma | incerto
- POST /api/casa/conferma  {id, risposta: si|no}   -> fatto | incerto | annullato

Errori: {"errore", "testo"}, tabella ERRORI di casa_lente.py; quelli di /vista portano anche
{"casa", "case", "qui"}, per passare a un'altra casa se questa non risponde. La logica e le regole
di sicurezza stanno in casa_lente.py; qui autenticazione, lettura dell'export e degli stati,
comando verso HA.

Verso HA solo tre cose: una WebSocket propria e breve per l'export, GET /api/states, e
POST /api/services fatto da un posto solo (_comanda, chiamata solo da _esegui).
Nei log di processo vanno id della riga, operazione, esito e tempi: mai titoli né entità.
"""
import asyncio
import hmac
import json
import logging
import time
from typing import Any, Awaitable, Callable, Dict, List, Optional, Tuple

import aiohttp
import websockets
from fastapi import APIRouter, Depends, Request, Response
from fastapi.responses import JSONResponse
from fastapi.routing import APIRoute

import casa_lente as cl
import config
from casa_lente import CasaErrore
from database import (
    get_all_locations, get_default_location_id, get_user_location, get_voice_device, log_event,
)
from glasses_show import normalize_device_id, parse_device_ids
from multi_ha import multi_ha

logger = logging.getLogger("JARVIS_CASA")

CHIAVE_EXPORT = "jarvis_lens"
EXPORT_TTL_S = 60.0
STATI_TTL_S = 1.0
TETTO_LETTURA_S = 2.5      # l'app aspetta 4 s: una casa spenta deve risultare "offline" prima
COMANDO_S = 7.0            # con TETTO_LETTURA_S sta nei 10 s che l'app aspetta una risposta
COMANDO_CONNESSIONE_S = 3.0


class _RottaCasa(APIRoute):
    """Traduce CasaErrore in {"errore", "testo"}, anche se viene dall'autenticazione."""

    def get_route_handler(self) -> Callable[[Request], Awaitable[Response]]:
        originale = super().get_route_handler()

        async def gestisci(request: Request) -> Response:
            try:
                return await originale(request)
            except CasaErrore as e:
                return JSONResponse(status_code=e.status, content=e.corpo())
        return gestisci


router = APIRouter(prefix="/api/casa", tags=["Casa sugli occhiali"], route_class=_RottaCasa)


# ---- chi chiama --------------------------------------------------------------------------
def _device(request: Request):
    """Il voice device che chiama: token dei device (solo nell'header), device in
    GLASSES_DEVICE_IDS e con utente fisso. Senza token sul server si risponde 503, al
    contrario del middleware di main.py: qui si comanda la casa."""
    atteso = config.DEVICE_API_TOKEN
    ammessi = parse_device_ids(config.GLASSES_DEVICE_IDS)
    if not atteso or not ammessi:
        raise CasaErrore("non_configurato")
    schema, _, token = request.headers.get("Authorization", "").partition(" ")
    if schema != "Bearer" or not hmac.compare_digest(token.encode(), atteso.encode()):
        raise CasaErrore("auth")
    device_id = normalize_device_id(request.headers.get("X-Device-Id", ""))
    dev = get_voice_device(device_id) if device_id in ammessi else None
    if dev is None or not dev.enabled or not dev.forced_user_id:
        raise CasaErrore("device")
    return dev


def _client(casa: str):
    client = multi_ha.get_client(casa)
    if client is None:
        raise CasaErrore("casa")
    return client


def _casa_qui(dev) -> Optional[str]:
    """La posizione di Marco (quella di /location), altrimenti la casa del device, altrimenti
    quella del server."""
    posizione = get_user_location(dev.forced_user_id)
    for casa in (posizione.location_id if posizione else None, dev.location_id,
                 get_default_location_id()):
        if casa and multi_ha.get_client(casa):
            return casa
    return None


# ---- export ------------------------------------------------------------------------------
class _CacheExport:
    def __init__(self):
        self.export: Optional[cl.Export] = None
        self.errore: Optional[str] = None
        self.letto = 0.0
        self.task: Optional["asyncio.Task[None]"] = None


_export: Dict[str, _CacheExport] = {}


async def _ws_export(client) -> Any:
    """frontend/get_system_data su una connessione propria. Non multi_ha.ws_command: quella è
    condivisa con la voce, e annullarne l'attesa lascerebbe una risposta orfana."""
    async with websockets.connect(client._ws_url) as ws:
        await ws.recv()                                             # auth_required
        await ws.send(json.dumps({"type": "auth", "access_token": client.hass_token}))
        if json.loads(await ws.recv()).get("type") != "auth_ok":
            raise ConnectionError("token rifiutato")
        await ws.send(json.dumps({"id": 1, "type": "frontend/get_system_data",
                                  "key": CHIAVE_EXPORT}))
        while True:
            msg = json.loads(await ws.recv())
            if msg.get("id") == 1 and msg.get("type") == "result":
                break
    if not msg.get("success"):
        raise ConnectionError("lettura rifiutata")
    return (msg.get("result") or {}).get("value")


async def _rileggi_export(client, c: _CacheExport) -> None:
    try:
        valore = await asyncio.wait_for(_ws_export(client), client.timeout)
    except Exception as e:                    # HA non risponde: si tiene la copia
        logger.warning(f"export non letto ({type(e).__name__})")
        c.errore = None
        return
    try:
        nuovo = cl.leggi_export(valore)
    except CasaErrore as e:                   # HA ha risposto: l'export non c'è o non si capisce
        logger.warning(f"export non valido ({e.errore})")
        c.export, c.errore = None, e.errore
        return
    if nuovo.scartate and (c.export is None or c.export.rev != nuovo.rev):
        logger.warning(f"export: {len(nuovo.scartate)} voci scartate "
                       f"({', '.join(sorted(set(nuovo.scartate)))})")
    c.export, c.errore, c.letto = nuovo, None, time.monotonic()


async def _leggi_export(casa: str, attendi: bool = False) -> cl.Export:
    """La copia in memoria. Scaduta (60 s) si rilegge dietro; si aspetta la rilettura, al più
    TETTO_LETTURA_S, solo se la copia non c'è o se sta per partire un comando (attendi)."""
    c = _export.setdefault(casa, _CacheExport())
    if c.export is None or time.monotonic() - c.letto >= EXPORT_TTL_S:
        if c.task is None or c.task.done():
            c.task = asyncio.create_task(_rileggi_export(_client(casa), c))
        if c.export is None or attendi:
            await asyncio.wait({c.task}, timeout=TETTO_LETTURA_S)
    if c.export is None:
        raise CasaErrore(c.errore or "ha_offline")
    return c.export


def _case(qui: Optional[str]) -> List[Dict[str, str]]:
    """Le case fra cui scegliere, prima la predefinita, col nome dell'export (quello dei titoli)
    se è già stato letto, altrimenti con quello della location."""
    out = []
    for loc in get_all_locations():
        if multi_ha.get_client(loc.id):
            c = _export.get(loc.id)
            out.append({"id": loc.id, "nome": c.export.nome if c and c.export else loc.name})
    return sorted(out, key=lambda c: c["id"] != qui)


# ---- stati -------------------------------------------------------------------------------
class _CacheStati:
    def __init__(self):
        self.valori: cl.Stati = {}
        self.letti: Optional[float] = None
        self.freschi = False
        self.task: Optional["asyncio.Task[cl.Stati]"] = None


_stati: Dict[str, _CacheStati] = {}


async def _rileggi_stati(client, c: _CacheStati) -> cl.Stati:
    valori = await client.get_states_bulk()     # {} in caso di errore
    if valori and c.task is asyncio.current_task():     # non superata da un comando
        c.valori, c.letti, c.freschi = valori, time.monotonic(), True
    return valori


async def _leggi_stati(casa: str) -> Tuple[cl.Stati, bool, int]:
    """(stati, online, età in secondi). Se HA non risponde entro il tetto: gli ultimi, offline."""
    c = _stati.setdefault(casa, _CacheStati())
    if c.freschi and time.monotonic() - c.letti < STATI_TTL_S:
        return c.valori, True, 0
    if c.task is None or c.task.done():
        c.task = asyncio.create_task(_rileggi_stati(_client(casa), c))
    task = c.task
    await asyncio.wait({task}, timeout=TETTO_LETTURA_S)
    if task.done() and task.exception() is None and task.result():
        return task.result(), True, 0
    return c.valori, False, 0 if c.letti is None else int(time.monotonic() - c.letti)


def _dimentica_stati(casa: str) -> None:
    """La prossima lettura riparte da HA; quella eventualmente in volo non va in cache."""
    c = _stati.setdefault(casa, _CacheStati())
    c.freschi, c.task = False, None


# ---- comandi -----------------------------------------------------------------------------
_gesti = cl.Gesti()
_conferme = cl.Conferme()
_pause = cl.Pause()


async def _comanda(client, dominio: str, servizio: str, entita: List[str], una_volta: bool) -> str:
    """POST /api/services: "fatto", "incerto" (può essere partito) o CasaErrore (di sicuro no).
    REST e non call_service: la WebSocket condivisa può essere occupata. Mai un secondo invio."""
    tempi = aiohttp.ClientTimeout(total=COMANDO_S, connect=COMANDO_CONNESSIONE_S)
    try:
        async with aiohttp.ClientSession(timeout=tempi) as s:
            async with s.post(f"{client.hass_url}/api/services/{dominio}/{servizio}",
                              json={"entity_id": entita}, allow_redirects=False,
                              headers={"Authorization": f"Bearer {client.hass_token}"}) as r:
                stato = r.status
    except (aiohttp.ClientConnectorError, aiohttp.ServerTimeoutError):
        raise CasaErrore("ha_offline") from None       # nemmeno connessi: non è partito
    except Exception as e:                             # tempo scaduto o linea caduta dopo l'invio
        logger.warning(f"comando dall'esito incerto ({type(e).__name__})")
        return "incerto"
    if stato == 200:
        return "fatto"
    if stato >= 500 and una_volta:
        return "incerto"
    raise CasaErrore("ha_errore")


def _registra(casa: str, riga: cl.Riga, op: str, esito: str) -> None:
    try:
        log_event("CASA", f"Occhiali [{casa}] {riga.titolo}: {op}, {esito}")
    except Exception as e:
        logger.warning(f"registro non scritto ({type(e).__name__})")


async def _esegui(casa: str, riga: cl.Riga, op: str, entita: List[str]) -> Dict[str, Any]:
    """Manda il comando. Ci si arriva solo da _azione, se non serve la conferma, o da _conferma."""
    dominio, servizio = cl.servizio(riga, op)
    una_volta = riga.k in ("run", "por")
    client = _client(casa)
    inizio, esito = time.monotonic(), "incerto"
    if una_volta:
        _pause.occupa(casa, riga)
    try:
        esito = await _comanda(client, dominio, servizio, entita, una_volta)
    except CasaErrore as e:
        esito = e.errore
        raise
    finally:
        if una_volta:
            _pause.libera(casa, riga, partito=esito in ("fatto", "incerto"))
        _dimentica_stati(casa)
        _registra(casa, riga, op, esito)
        logger.info(f"riga {riga.id} {op}: {esito}, {(time.monotonic() - inizio) * 1000:.0f} ms")
    return {"esito": esito}


async def _azione(device: str, casa: str, riga_id: str, op: str) -> Dict[str, Any]:
    _client(casa)
    export, (stati, online, _) = await asyncio.gather(
        _leggi_export(casa, attendi=True), _leggi_stati(casa))
    riga = export.righe.get(riga_id)
    if riga is None or op not in cl.OPERAZIONI[riga.k]:
        raise CasaErrore("riga")
    if riga.k in ("run", "por"):
        _pause.controlla(casa, riga)
    liv = cl.livello(riga, op)
    if not online:
        raise CasaErrore("ha_offline")
    entita = cl.bersagli(riga, op, stati)
    if cl.serve_conferma(riga, op, liv):
        logger.info(f"riga {riga.id} {op}: chiesta la conferma")
        return _conferme.nuova(device, casa, riga, op)
    return await _esegui(casa, riga, op, entita)


async def _conferma(attesa: cl.Attesa) -> Dict[str, Any]:
    """Esegue ciò che il server aveva salvato, dopo aver ricontrollato livello e stato."""
    cl.livello(attesa.riga, attesa.op)
    _dimentica_stati(attesa.casa)
    stati, online, _ = await _leggi_stati(attesa.casa)
    if not online:
        raise CasaErrore("ha_offline")
    entita = cl.bersagli(attesa.riga, attesa.op, stati)
    return await _esegui(attesa.casa, attesa.riga, attesa.op, entita)


async def _risposta(coro: Awaitable[Dict[str, Any]]) -> cl.Risposta:
    try:
        return 200, await coro
    except CasaErrore as e:
        return e.status, e.corpo()


async def _campi(request: Request, *nomi: str) -> Tuple[str, ...]:
    try:
        corpo = await request.json()
        valori = tuple(corpo[n] for n in nomi)
    except (ValueError, KeyError, TypeError):
        raise CasaErrore("richiesta") from None
    if not all(isinstance(v, str) and 0 < len(v) <= 80 for v in valori):
        raise CasaErrore("richiesta")
    return valori


# ---- endpoint ----------------------------------------------------------------------------
@router.get("/vista")
async def casa_vista(casa: Optional[str] = None, rev: Optional[str] = None, dev=Depends(_device)):
    """Il menu di una casa. Senza `casa` la predefinita; con `rev` uguale 204."""
    qui = _casa_qui(dev)
    casa = casa or qui or ""
    try:
        _client(casa)
        export, (stati, online, eta_s) = await asyncio.gather(_leggi_export(casa), _leggi_stati(casa))
    except CasaErrore as e:
        raise CasaErrore(e.errore, casa=casa, case=_case(qui), qui=qui or "") from None
    vista = cl.costruisci_vista(casa, export, stati, online, eta_s, _case(qui), qui)
    if rev == vista["rev"]:
        return Response(status_code=204)
    return JSONResponse(vista)


@router.post("/azione")
async def casa_azione(request: Request, dev=Depends(_device)):
    """Esegue subito, oppure risponde `conferma` e non fa partire niente."""
    gesto, casa, riga, op = await _campi(request, "gesto", "casa", "riga", "op")
    status, corpo = await _gesti.esegui(
        dev.device_id, gesto, (casa, riga, op),
        lambda: _risposta(_azione(dev.device_id, casa, riga, op)))
    return JSONResponse(corpo, status_code=status)


@router.post("/conferma")
async def casa_conferma(request: Request, dev=Depends(_device)):
    """Risposta a una conferma chiesta da /azione allo stesso device."""
    cid, risposta = await _campi(request, "id", "risposta")
    if risposta not in ("si", "no"):
        raise CasaErrore("richiesta")
    attesa = _conferme.prendi(dev.device_id, cid)
    if risposta == "no":
        logger.info(f"riga {attesa.riga.id} {attesa.op}: annullata")
        return JSONResponse({"esito": "annullato"})
    # al riparo da un telefono che perde la linea a metà: il comando arriva in fondo da solo
    status, corpo = await asyncio.shield(asyncio.ensure_future(_risposta(_conferma(attesa))))
    return JSONResponse(corpo, status_code=status)
