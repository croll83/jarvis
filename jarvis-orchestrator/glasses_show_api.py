"""POST /api/tools/show_on_device: mostra un contenuto sulla lente degli occhiali.

Per Hermes (skill glasses-display) e per gli altri strumenti dell'orchestrator. Stesso
token di notify_device (verify_ai_agent_token). La logica pura e le motivazioni sono in
glasses_show.py; qui solo l'I/O verso glasses-remote (127.0.0.1:5013, l'orchestrator
gira con la rete dell'host).

Risposte:
- 200 {"delivered":true,"result":"shown|deferred|done","device_id","lat_ms","nav"?}
- 200 {"delivered":false,"reason","device_id","nav"?}  (il ripiego su Telegram lo decide Hermes)
  `nav` c'è solo con `content.kind:"nav"` (ai-glasses/DESIGN-nav-voce.md 3.3): l'esito della
  navigazione con i risultati della ricerca fatta dal telefono, ripulito, mai coordinate.
- 400 contenuto non valido, 401/403 token (403 anche per un profilo Hermes diverso da hermes-marco), 404 device fuori elenco, 429 troppi invii,
  503 funzione non configurata (GLASSES_DEVICE_IDS o GLASSES_SHOW_TOKEN vuoti).
"""
import asyncio
import logging
from typing import Any, Dict, Optional, Tuple

import aiohttp
from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, Field

import config
import glasses_show as gs
from tools_api import verify_ai_agent_token

logger = logging.getLogger("JARVIS_GLASSES_SHOW")

router = APIRouter(prefix="/api/tools", tags=["AI Agent Tools"])

# glasses-remote aspetta l'ack del telefono 12 s (invio FCM compreso); Hermes aspetta 20 s
HTTP_TIMEOUT_S = 15.0

_rate = gs.RateLimiter()


class ShowOnDeviceRequest(BaseModel):
    content: Any = Field(..., description="LensContent v1: {v:1, kind: card|list|text, title, body, "
                                          "items, icon, image:{mime,b64}, ttl_s} oppure "
                                          "{v:1, kind: nav, nav:{op, ...}, ttl_s}")
    device_id: Optional[str] = Field(default=None, description="MAC del device (AABBCCDDEEFF); "
                                                               "senza, il primo di GLASSES_DEVICE_IDS")
    source: Optional[str] = Field(default=None, description="Chi chiama, per i log "
                                                            "(es. hermes-marco:glasses-display)")


class ShowOnDeviceResponse(BaseModel):
    delivered: bool
    result: Optional[str] = None          # shown, deferred, done (solo con delivered true)
    reason: Optional[str] = None
    device_id: str
    lat_ms: Optional[int] = None
    nav: Optional[Dict[str, Any]] = None  # esito della navigazione (gs.clean_nav)


async def _post_glasses_remote(url: str, token: str, payload: Dict[str, Any],
                               timeout_s: float) -> Tuple[Optional[int], Any]:
    """(status, json) di glasses-remote; status None per errore di rete o timeout."""
    timeout = aiohttp.ClientTimeout(total=timeout_s)
    async with aiohttp.ClientSession(timeout=timeout) as s:
        async with s.post(url, json=payload,
                          headers={"Authorization": f"Bearer {token}"}) as r:
            try:
                body = await r.json(content_type=None)
            except Exception:
                body = None
            return r.status, body


def _audit(message: str) -> None:
    try:
        from database import log_event
        log_event("SHOW", message)
    except Exception:
        pass


@router.post("/show_on_device", response_model=ShowOnDeviceResponse,
             response_model_exclude_none=True)
async def tool_show_on_device(req: ShowOnDeviceRequest,
                              _: None = Depends(verify_ai_agent_token)):
    """Mostra una scheda, un elenco o un testo sulla lente degli occhiali di Marco, anche a
    telefono bloccato e fuori da una live. Ritorna l'esito reale: con delivered=false il
    chiamante ripiega su un canale testuale."""
    allowed = gs.parse_device_ids(getattr(config, "GLASSES_DEVICE_IDS", ""))
    token = getattr(config, "GLASSES_SHOW_TOKEN", "")
    url = getattr(config, "GLASSES_SHOW_URL", "") or "http://127.0.0.1:5013/svc/show"
    try:
        if not token:
            raise gs.ShowError(503, "mostra sugli occhiali non configurato (GLASSES_SHOW_TOKEN vuoto)")
        device_id = gs.resolve_device(req.device_id, allowed)
        content = gs.validate_content(req.content)
    except gs.ShowError as e:
        raise HTTPException(status_code=e.status, detail=str(e))
    source = gs.clean_source(req.source)
    desc = gs.describe(content)
    if not gs.source_allowed(source):
        logger.warning(f"show_on_device {desc} da {source}: rifiutato, gli occhiali sono di {gs.OWNER_PROFILE}")
        raise HTTPException(status_code=403, detail=f"solo {gs.OWNER_PROFILE} mostra sugli occhiali")
    if not _rate.hit(device_id):
        logger.warning(f"show_on_device {desc} da {source} per {device_id}: troppi invii")
        raise HTTPException(status_code=429, detail=f"al più {gs.RATE_PER_MIN} contenuti al minuto")

    try:
        status, body = await _post_glasses_remote(url, token, {"content": content, "source": source},
                                                  HTTP_TIMEOUT_S)
    except asyncio.TimeoutError:
        logger.warning(f"show_on_device {desc}: glasses-remote non ha risposto in {HTTP_TIMEOUT_S:.0f} s")
        res = {"delivered": False, "reason": "phone_timeout", "device_id": device_id}
    except (aiohttp.ClientError, OSError) as e:
        logger.warning(f"show_on_device {desc}: glasses-remote non raggiungibile ({type(e).__name__})")
        res = {"delivered": False, "reason": "push_failed", "device_id": device_id}
    else:
        if status == 401:
            logger.error("show_on_device: glasses-remote rifiuta GLASSES_SHOW_TOKEN (diverso da SHOW_TOKEN?)")
        res = gs.translate(status, body, device_id)

    # nav: solo op, stato, fase, lente e numero di risultati, mai la query né i nomi
    nav_desc = gs.nav_log(res.get("nav"))
    nav_tail = f", {nav_desc}" if nav_desc else ""
    if res["delivered"]:
        logger.info(f"show_on_device {desc} da {source} per {device_id}: {res['result']}, "
                    f"lat_ms={res.get('lat_ms')}{nav_tail}")
        outcome = "mostrato" if res["result"] == "shown" else res["result"]
    else:
        logger.warning(f"show_on_device {desc} da {source} per {device_id}: NON mostrato, "
                       f"{res['reason']}{nav_tail}")
        outcome = f"non mostrato ({res['reason']})"
    _audit(f"{source} → occhiali {device_id}: {desc} {outcome}"
           + (f" [{nav_desc}]" if nav_desc else ""))
    return res
