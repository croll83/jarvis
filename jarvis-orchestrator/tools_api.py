"""
JARVIS Tools API — AI Agent Skill Endpoints

REST API endpoints that AI Agent calls as a skill.
All endpoints are behind bearer token authentication (AI_AGENT_TOKEN).

12 tool endpoints:
- jarvis_home_control:   Control HA entities with L1-L4 security
- jarvis_speaker_id:     Identify speaker from audio
- jarvis_get_user_context: Get user info + location + preferences
- jarvis_security:       Set privacy mode, security actions
- jarvis_entity_resolve: Resolve friendly name → entity_id
- jarvis_tts:            Text-to-speech passthrough
- jarvis_get_locations:  List all locations with health status
- jarvis_audit_log:      Log an event to the audit trail
- media_cast:            Cast media (URL) to Samsung TV
- media_cast/upload:     Cast uploaded file to Samsung TV
- media_cast/stop:       Stop active cast on a TV
- notify_device:         Speak an async notice (timer/alarm/monitor) on a voice device
- voice_devices:         List configured voice devices with audio path + connection
- show_on_device:        Show a card/list/text on the glasses lens (glasses_show_api.py)
"""

import asyncio
import logging
import time
from typing import Optional, List, Dict, Any

from fastapi import APIRouter, HTTPException, Header, Depends, UploadFile, File, Form
from pydantic import BaseModel, Field

import config
from security_levels import check_security, needs_approval, SecurityLevel

logger = logging.getLogger("JARVIS_TOOLS_API")

router = APIRouter(prefix="/api/tools", tags=["AI Agent Tools"])


# ═══════════════════════════════════════════════════════════════════════════════
# LOCATION RESOLUTION
# ═══════════════════════════════════════════════════════════════════════════════

def _get_admin_location() -> str:
    """Recupera la last known location dell'admin, fallback a default."""
    try:
        from database import _get_conn
        conn = _get_conn()
        c = conn.cursor()
        c.execute("""
            SELECT ul.location_id FROM user_locations ul
            JOIN users u ON u.id = ul.user_id
            WHERE u.role = 'admin'
            ORDER BY ul.updated_at DESC LIMIT 1
        """)
        row = c.fetchone()
        conn.close()
        if row and row['location_id']:
            return row['location_id']
    except Exception:
        pass
    return config.DEFAULT_LOCATION_ID


# ═══════════════════════════════════════════════════════════════════════════════
# AUTH
# ═══════════════════════════════════════════════════════════════════════════════

async def verify_ai_agent_token(authorization: Optional[str] = Header(None)):
    """Verify the AI Agent bearer token."""
    if not config.AI_AGENT_TOKEN:
        raise HTTPException(status_code=503, detail="AI Agent token not configured")

    if not authorization:
        raise HTTPException(status_code=401, detail="Authorization header required")

    if not authorization.startswith("Bearer "):
        raise HTTPException(status_code=401, detail="Bearer token required")

    token = authorization[7:]
    if token != config.AI_AGENT_TOKEN:
        raise HTTPException(status_code=403, detail="Invalid AI Agent token")


# ═══════════════════════════════════════════════════════════════════════════════
# REQUEST / RESPONSE MODELS
# ═══════════════════════════════════════════════════════════════════════════════

class HomeControlRequest(BaseModel):
    """Request to control a Home Assistant entity."""
    entity_name: str = Field(..., description="Friendly name or entity_id (e.g., 'luce soggiorno' or 'light.soggiorno')")
    action: str = Field(..., description="Action to perform (e.g., 'turn_on', 'turn_off', 'toggle', 'set_temperature')")
    parameters: Optional[Dict[str, Any]] = Field(default=None, description="Additional parameters (e.g., {'brightness': 128, 'temperature': 22})")
    location_id: Optional[str] = Field(default=None, description="Target location (e.g., 'wagmi', 'napoli'). Auto-resolved if not provided.")
    source_channel: str = Field(default="api_tools", description="Source channel for security check")


class HomeControlResponse(BaseModel):
    success: bool
    message: str
    entity_id: Optional[str] = None
    security_level: Optional[str] = None
    approval_required: bool = False


class SpeakerIdRequest(BaseModel):
    """Request to identify a speaker from audio data."""
    audio_base64: str = Field(..., description="Base64-encoded audio data")
    sample_rate: int = Field(default=16000)


class SpeakerIdResponse(BaseModel):
    identified: bool
    user_id: Optional[str] = None
    user_name: Optional[str] = None
    confidence: float = 0.0


class UserContextRequest(BaseModel):
    user_id: str


class UserContextResponse(BaseModel):
    user_id: str
    user_name: Optional[str] = None
    location_id: Optional[str] = None
    location_name: Optional[str] = None
    preferences: Dict[str, Any] = {}
    role: Optional[str] = None
    # Da dove viene location_id: 'last_voice_location' (ultima casa in cui l'utente ha
    # parlato a un device), 'last_known_location' (ultima casa scelta da Telegram),
    # 'default' (nessuna casa nota, config.DEFAULT_LOCATION_ID).
    source: Optional[str] = None
    set_via: Optional[str] = None      # user_locations.source grezzo: voice, telegram_sticky, ...
    updated_at: Optional[str] = None   # ISO 8601 Europe/Rome dell'ultimo aggiornamento
    note: Optional[str] = None


class SecurityActionRequest(BaseModel):
    action: str = Field(..., description="Security action (e.g., 'set_privacy_mode', 'arm_alarm', 'disarm_alarm')")
    parameters: Optional[Dict[str, Any]] = None
    source_channel: str = Field(default="api_tools")


class SecurityActionResponse(BaseModel):
    success: bool
    message: str


class EntityResolveRequest(BaseModel):
    friendly_name: str = Field(..., description="Friendly name to resolve (e.g., 'luce soggiorno')")
    location_id: Optional[str] = None
    domain_filter: Optional[str] = Field(default=None, description="Filter by domain (e.g., 'light', 'switch')")
    include_hidden: bool = Field(default=False, description="Include hidden entities (visible=0). Default: only visible.")


class EntityResolveResponse(BaseModel):
    found: bool
    entity_id: Optional[str] = None
    domain: Optional[str] = None
    friendly_name: Optional[str] = None
    area: Optional[str] = None
    location_id: Optional[str] = None
    state: Optional[str] = None
    available_services: Optional[List[str]] = None
    service_params: Optional[Dict[str, Any]] = None
    device_class: Optional[str] = None
    alternatives: List[Dict[str, str]] = []


# ═══════════════════════════════════════════════════════════════════════════════
# DOMAIN CAPABILITIES — Servizi disponibili per ogni tipo di dispositivo
# ═══════════════════════════════════════════════════════════════════════════════

DOMAIN_SERVICES: Dict[str, Dict[str, Any]] = {
    "light": {
        "services": ["turn_on", "turn_off", "toggle"],
        "params": {
            "turn_on": {
                "brightness": "0-255 (luminosità)",
                "color_temp_kelvin": "2000-6500 (temperatura colore)",
                "rgb_color": "[R, G, B] (colore RGB)",
                "transition": "secondi di transizione",
            }
        }
    },
    "switch": {
        "services": ["turn_on", "turn_off", "toggle"],
        "params": {}
    },
    "cover": {
        "services": ["open_cover", "close_cover", "stop_cover", "set_cover_position", "toggle"],
        "params": {
            "set_cover_position": {"position": "0-100 (0=chiuso, 100=aperto)"}
        }
    },
    "climate": {
        "services": ["set_temperature", "set_hvac_mode", "turn_on", "turn_off"],
        "params": {
            "set_temperature": {"temperature": "gradi Celsius"},
            "set_hvac_mode": {"hvac_mode": "heat | cool | auto | off | fan_only | dry"}
        }
    },
    "media_player": {
        "services": ["turn_on", "turn_off", "toggle", "volume_up", "volume_down",
                      "volume_set", "volume_mute", "media_play", "media_pause",
                      "media_stop", "media_next_track", "media_previous_track",
                      "play_media", "select_source"],
        "params": {
            "volume_set": {"volume_level": "0.0-1.0"},
            "volume_mute": {"is_volume_muted": "true/false"},
            "play_media": {"media_content_id": "URL o ID media", "media_content_type": "music | video | playlist"},
            "select_source": {"source": "nome input/sorgente"}
        }
    },
    "fan": {
        "services": ["turn_on", "turn_off", "toggle", "set_percentage", "set_preset_mode"],
        "params": {
            "set_percentage": {"percentage": "0-100"},
            "set_preset_mode": {"preset_mode": "dipende dal dispositivo"}
        }
    },
    "lock": {
        "services": ["lock", "unlock", "open"],
        "params": {}
    },
    "vacuum": {
        "services": ["start", "stop", "pause", "return_to_base", "locate",
                      "set_fan_speed", "send_command"],
        "params": {
            "set_fan_speed": {"fan_speed": "silent | standard | medium | turbo"}
        }
    },
    "alarm_control_panel": {
        "services": ["alarm_arm_away", "alarm_arm_home", "alarm_arm_night",
                      "alarm_disarm", "alarm_trigger"],
        "params": {
            "alarm_disarm": {"code": "codice di disarmo (se richiesto)"}
        }
    },
    "camera": {
        "services": ["turn_on", "turn_off"],
        "params": {}
    },
    "scene": {
        "services": ["turn_on"],
        "params": {}
    },
    "script": {
        "services": ["turn_on", "turn_off", "toggle"],
        "params": {}
    },
    "automation": {
        "services": ["turn_on", "turn_off", "toggle", "trigger"],
        "params": {}
    },
    "input_boolean": {
        "services": ["turn_on", "turn_off", "toggle"],
        "params": {}
    },
    "input_number": {
        "services": ["set_value"],
        "params": {
            "set_value": {"value": "numero (dipende da min/max configurato)"}
        }
    },
    "input_select": {
        "services": ["select_option"],
        "params": {
            "select_option": {"option": "valore dall'elenco opzioni"}
        }
    },
    "sensor": {
        "services": [],
        "params": {},
        "note": "I sensori sono read-only, puoi solo leggere lo stato"
    },
    "binary_sensor": {
        "services": [],
        "params": {},
        "note": "I sensori binari sono read-only (on/off)"
    },
}


class EntityDiscoveryRequest(BaseModel):
    """Search entities by area, domain, or text pattern."""
    location_id: Optional[str] = None
    room: Optional[str] = Field(default=None, description="Filter by room/area name (e.g., 'soggiorno', 'cucina')")
    zone: Optional[str] = Field(default=None, description="Filter by zone (e.g., 'Zona Giorno', 'Zona Notte')")
    floor: Optional[str] = Field(default=None, description="Filter by floor/piano (e.g., 'Piano 1')")
    domain: Optional[str] = Field(default=None, description="Filter by entity domain (e.g., 'camera', 'light', 'media_player')")
    device_class: Optional[str] = Field(default=None, description="Filter by sensor device_class (e.g., 'temperature', 'humidity', 'power'). Disambiguates among many sensors in a room.")
    search: Optional[str] = Field(default=None, description="Free text / natural-language query (e.g., 'temperatura salotto', 'mandata pompa'). Matched semantically, so language and synonyms are handled.")
    limit: int = Field(default=50, description="Max results")
    include_hidden: bool = Field(default=False, description="Include hidden entities (visible=0). Default: only visible.")


class EntityDiscoveryItem(BaseModel):
    entity_id: str
    friendly_name: str
    domain: str
    room: Optional[str] = None
    device_name: Optional[str] = None
    area: Optional[str] = None
    zone: Optional[str] = None
    state: Optional[str] = None
    device_class: Optional[str] = None
    score: Optional[float] = None
    available_services: Optional[List[str]] = None


class EntityDiscoveryResponse(BaseModel):
    location_id: str
    count: int
    entities: List[EntityDiscoveryItem] = []
    rooms_found: List[str] = []
    domains_found: List[str] = []


class TtsRequest(BaseModel):
    text: str = Field(..., description="Text to speak")
    speaker_entity: Optional[str] = Field(default=None, description="Target speaker entity_id")
    location_id: Optional[str] = None
    sound: Optional[str] = Field(default=None, description="Sound effect to play (e.g., 'positive', 'negative')")


class TtsResponse(BaseModel):
    success: bool
    message: str


class LocationInfo(BaseModel):
    location_id: str
    name: str
    hass_url: Optional[str] = None
    healthy: bool = False
    has_security: bool = False


class AuditLogRequest(BaseModel):
    event_type: str
    details: str
    user_id: Optional[str] = None
    source: str = Field(default="ai_agent")
    severity: str = Field(default="info", description="'info', 'warning', 'error', 'critical'")


class AuditLogResponse(BaseModel):
    success: bool
    log_id: Optional[int] = None


class EntityBulkRequest(BaseModel):
    """Bulk query or action on multiple entities with group filtering."""
    mode: str = Field(..., description="'query' (get live states) or 'action' (execute command)")
    # Filters — all optional, combinable
    location_id: Optional[str] = None
    domain: Optional[str] = Field(default=None, description="Entity domain filter (e.g., 'light', 'cover', 'sensor')")
    room: Optional[str] = Field(default=None, description="Room/area name filter")
    zone: Optional[str] = Field(default=None, description="Zone name filter")
    floor: Optional[str] = Field(default=None, description="Floor/piano filter")
    search: Optional[str] = Field(default=None, description="Free text search in entity names")
    entity_ids: Optional[List[str]] = Field(default=None, description="Explicit entity_id list (bypasses discovery)")
    # Action-mode fields
    action: Optional[str] = Field(default=None, description="Service to call (e.g., 'turn_on', 'turn_off')")
    parameters: Optional[Dict[str, Any]] = Field(default=None, description="Service parameters (e.g., {'brightness': 128})")
    source_channel: str = Field(default="api_tools", description="Source channel for security check")
    include_hidden: bool = Field(default=False, description="Include hidden entities (visible=0). Default: only visible.")


class EntityBulkItem(BaseModel):
    entity_id: str
    friendly_name: str
    domain: str
    room: Optional[str] = None
    state: Optional[str] = None
    attributes: Optional[Dict[str, Any]] = None
    action_result: Optional[str] = None


class EntityBulkResponse(BaseModel):
    location_id: str
    mode: str
    count: int
    entities: List[EntityBulkItem] = []
    summary: str = ""
    errors: List[str] = []


# ═══════════════════════════════════════════════════════════════════════════════
# TOOL ENDPOINTS
# ═══════════════════════════════════════════════════════════════════════════════

@router.post("/home_control", response_model=HomeControlResponse)
async def tool_home_control(
    req: HomeControlRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Control a Home Assistant entity with L1-L4 security check.

    Resolves friendly names to entity_ids, checks security level
    based on domain and source channel, then executes the action.
    """
    try:
        from database import get_entity_map, get_user_location
        from integrations import call_hass_service_by_name

        # Resolve location
        location_id = req.location_id or _get_admin_location()

        # Resolve entity
        entity_id = req.entity_name
        domain = None

        # If it's already an entity_id format (domain.name)
        if "." in req.entity_name:
            domain = req.entity_name.split(".")[0]
            entity_id = req.entity_name
        else:
            # Try to resolve friendly name
            entity_map = get_entity_map(location_id, include_entity_ids=True)
            if entity_map:
                resolved = _resolve_from_entity_map(req.entity_name, entity_map)
                if resolved:
                    entity_id = resolved["entity_id"]
                    domain = resolved.get("domain", entity_id.split(".")[0] if "." in entity_id else None)

        if not domain and "." in entity_id:
            domain = entity_id.split(".")[0]

        if not domain:
            return HomeControlResponse(
                success=False,
                message=f"Impossibile risolvere l'entita: {req.entity_name}",
                approval_required=False
            )

        # Security check
        allowed, reason, domain_level, channel_max = check_security(
            domain=domain,
            service=req.action,
            source_channel=req.source_channel,
            entity_id=entity_id,
        )

        if not allowed:
            if domain_level == SecurityLevel.L3_PROTECTED:
                # Send approval request via JARVIS approval bot
                await _send_approval_request(entity_id, req.action, req.source_channel, service_data=req.parameters)
                return HomeControlResponse(
                    success=False,
                    message=reason,
                    entity_id=entity_id,
                    security_level=f"L{domain_level.value}",
                    approval_required=True,
                )
            return HomeControlResponse(
                success=False,
                message=reason,
                entity_id=entity_id,
                security_level=f"L{domain_level.value}",
                approval_required=False,
            )

        # Execute the action
        result = await _execute_ha_action(entity_id, domain, req.action, req.parameters, location_id)

        return HomeControlResponse(
            success=result.get("success", False),
            message=result.get("message", "Azione eseguita"),
            entity_id=entity_id,
            security_level=f"L{domain_level.value}",
            approval_required=False,
        )

    except Exception as e:
        logger.error(f"home_control error: {e}")
        return HomeControlResponse(
            success=False,
            message=f"Errore: {str(e)}",
            approval_required=False,
        )


@router.post("/speaker_id", response_model=SpeakerIdResponse)
async def tool_speaker_id(
    req: SpeakerIdRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """Identify a speaker from audio data using Resemblyzer.

    audio_base64: PCM s16le mono at 16 kHz. Read-only: no session, location or enrollment
    is touched (to switch a live session's identity the hub uses /api/live/{call_id}/identify).
    """
    try:
        import base64
        from voice_recognition import voice_recognizer

        if req.sample_rate != 16000:
            logger.warning(f"speaker_id: sample_rate {req.sample_rate} non supportato (serve 16000)")
            return SpeakerIdResponse(identified=False)
        audio_bytes = base64.b64decode(req.audio_base64)
        audio_bytes = audio_bytes[: len(audio_bytes) - (len(audio_bytes) % 2)]
        if not audio_bytes:
            return SpeakerIdResponse(identified=False)
        audio_bytes = audio_bytes[-16000 * 2 * 15:]  # al massimo gli ultimi 15 s

        # Resemblyzer is CPU-bound: off the event loop
        loop = asyncio.get_running_loop()
        match = await loop.run_in_executor(None, voice_recognizer.identify_speaker, audio_bytes, 16000)

        if match.is_known and match.user_id is not None:
            return SpeakerIdResponse(
                identified=True,
                user_id=str(match.user_id),
                user_name=match.user_name,
                confidence=float(match.confidence),
            )
        return SpeakerIdResponse(identified=False, confidence=float(match.confidence or 0.0))

    except Exception as e:
        logger.error(f"speaker_id error: {e}")
        return SpeakerIdResponse(identified=False)


_USER_CONTEXT_NOTE = (
    "location_id e' l'ultima casa nota dell'utente, non la sua posizione GPS: "
    "dice dove ha usato Jarvis l'ultima volta, non dove si trova adesso."
)


def _resolve_user_ref(user_ref: str):
    """user_id numerico ('1') o nome utente ('marco', 'Marco'): l'utente o None."""
    from database import get_user_by_id, get_user_by_name

    ref = (user_ref or "").strip()
    if not ref:
        return None
    # isdecimal e non isdigit: "²".isdigit() e' vero ma int("²") solleva (revisione 14/12)
    if ref.isascii() and ref.isdecimal():
        return get_user_by_id(int(ref))
    return get_user_by_name(ref)


def _iso_rome(ts: Optional[float]) -> Optional[str]:
    if not ts:
        return None
    try:
        import zoneinfo
        from datetime import datetime
        return datetime.fromtimestamp(float(ts), zoneinfo.ZoneInfo("Europe/Rome")).isoformat(timespec="seconds")
    except Exception:
        return None


@router.get("/user_context", response_model=UserContextResponse)
async def tool_get_user_context(
    user_id: str,
    _: None = Depends(verify_ai_agent_token)
):
    """Get user context: info, last known home, preferences.

    user_id: numeric id ('1') or user name ('marco', case-insensitive). Unknown user -> 404
    (before 14/12/2026 a name silently fell back to DEFAULT_LOCATION_ID, see tests).
    location_id is the last known home (source/updated_at say where it comes from), not GPS.
    """
    try:
        user = _resolve_user_ref(user_id)
    except Exception as e:
        # DB non leggibile: errore esplicito, non una risposta vuota che sembra "nessun utente"
        logger.error(f"user_context: risoluzione di '{user_id}' fallita: {e}")
        raise HTTPException(status_code=503, detail="Database utenti non disponibile, riprova.")
    if user is None:
        raise HTTPException(
            status_code=404,
            detail=f"Utente sconosciuto: '{user_id}'. Passa l'id numerico o il nome di un utente registrato.",
        )

    uid = str(user.id)
    role = getattr(user.role, "value", user.role)
    try:
        from database import get_user_location, get_location, _get_conn

        user_loc = get_user_location(user.id)
        if user_loc and user_loc.location_id:
            loc_id = user_loc.location_id
            set_via = user_loc.source
            source = "last_voice_location" if set_via == "voice" else "last_known_location"
            updated_at = _iso_rome(user_loc.updated_at)
        else:
            loc_id, set_via, source, updated_at = config.DEFAULT_LOCATION_ID, None, "default", None

        # Recupera nome location
        loc = get_location(loc_id)
        loc_name = loc.name if loc else None

        # Recupera tutte le global preferences come dict
        conn = _get_conn()
        c = conn.cursor()
        c.execute("SELECT pref_key, pref_value FROM global_preferences")
        prefs = {row["pref_key"]: row["pref_value"] for row in c.fetchall()}
        conn.close()

        return UserContextResponse(
            user_id=uid,
            user_name=user.name,
            location_id=loc_id,
            location_name=loc_name,
            preferences=prefs or {},
            role=role,
            source=source,
            set_via=set_via,
            updated_at=updated_at,
            note=_USER_CONTEXT_NOTE,
        )

    except Exception as e:
        logger.error(f"user_context error: {e}")
        return UserContextResponse(user_id=uid, user_name=user.name, role=role)


@router.post("/security", response_model=SecurityActionResponse)
async def tool_security_action(
    req: SecurityActionRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """Execute a security action (privacy mode, alarm control, etc.)."""
    try:
        from security import SecurityManager

        if req.action == "set_privacy_mode":
            enabled = req.parameters.get("enabled", True) if req.parameters else True
            SecurityManager.set_privacy_mode(enabled)
            return SecurityActionResponse(
                success=True,
                message=f"Privacy mode {'attivata' if enabled else 'disattivata'}"
            )

        elif req.action == "get_status":
            status = SecurityManager.get_status()
            return SecurityActionResponse(
                success=True,
                message=str(status)
            )

        return SecurityActionResponse(
            success=False,
            message=f"Azione security non riconosciuta: {req.action}"
        )

    except Exception as e:
        logger.error(f"security action error: {e}")
        return SecurityActionResponse(success=False, message=str(e))


@router.post("/entity_resolve", response_model=EntityResolveResponse)
async def tool_entity_resolve(
    req: EntityResolveRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """Resolve a friendly name to an entity_id, with capabilities and live state."""
    try:
        from database import get_entity_map

        location_id = req.location_id or _get_admin_location()
        entity_map = get_entity_map(location_id, include_entity_ids=True, only_visible=not req.include_hidden)

        if not entity_map:
            return EntityResolveResponse(
                found=False,
                alternatives=[],
            )

        resolved = _resolve_from_entity_map(req.friendly_name, entity_map, req.domain_filter)

        if resolved:
            domain = resolved.get("domain", "")
            entity_id = resolved["entity_id"]

            # Capabilities per questo dominio
            caps = DOMAIN_SERVICES.get(domain, {})
            available_services = caps.get("services", [])
            service_params = caps.get("params", {})

            # Stato live da HA (best effort, singola entity)
            state = None
            device_class = None
            try:
                from database import get_location as _get_loc
                import aiohttp
                loc = _get_loc(location_id)
                if loc and loc.hass_url and loc.hass_token:
                    url = f"{loc.hass_url.rstrip('/')}/api/states/{entity_id}"
                    headers = {"Authorization": f"Bearer {loc.hass_token}"}
                    async with aiohttp.ClientSession() as session:
                        async with session.get(url, headers=headers, timeout=aiohttp.ClientTimeout(total=5)) as resp:
                            if resp.status == 200:
                                s = await resp.json()
                                state = s.get("state")
                                device_class = s.get("attributes", {}).get("device_class")
            except Exception:
                pass  # Non bloccare se HA non risponde

            return EntityResolveResponse(
                found=True,
                entity_id=entity_id,
                domain=domain,
                friendly_name=resolved.get("friendly_name"),
                area=resolved.get("area"),
                location_id=location_id,
                state=state,
                available_services=available_services if available_services else None,
                service_params=service_params if service_params else None,
                device_class=device_class,
            )

        # Try to find alternatives
        alternatives = _find_alternatives(req.friendly_name, entity_map, limit=5)
        return EntityResolveResponse(
            found=False,
            location_id=location_id,
            alternatives=alternatives,
        )

    except Exception as e:
        logger.error(f"entity_resolve error: {e}")
        return EntityResolveResponse(found=False)


@router.post("/entity_discover", response_model=EntityDiscoveryResponse)
async def tool_entity_discover(
    req: EntityDiscoveryRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Discover entities by room, domain, floor, zone, or text search.

    Use this when you need to:
    - List all devices in a room ("cosa c'è in soggiorno?")
    - Find all cameras/lights/etc. ("quali telecamere ci sono?")
    - Search by partial name ("tutto quello che contiene 'cam'")
    - Browse a floor or zone ("dispositivi al Piano 1")
    """
    try:
        from database import _get_conn

        location_id = req.location_id or _get_admin_location()

        # --- Semantic path: free-text search -> embedding top-k (handles language,
        #     synonyms, non-mnemonic names). Falls back to SQL on miss/failure. ---
        if req.search:
            try:
                import semantic_discovery
                dc = req.device_class or semantic_discovery.device_class_hint(req.search)
                hits = await semantic_discovery.search(
                    location_id, req.search,
                    room=req.room, domain=req.domain, device_class=dc,
                    top_k=min(req.limit, 12),
                )
            except Exception as e:
                logger.warning(f"semantic discovery failed, fallback to SQL: {e}")
                hits = []
            if hits:
                entities = []
                rooms_set, domains_set = set(), set()
                for h in hits:
                    dom = h.get("entity_type")
                    caps = DOMAIN_SERVICES.get(dom, {})
                    entities.append(EntityDiscoveryItem(
                        entity_id=h.get("entity_id") or "",
                        friendly_name=h.get("entity_name") or "",
                        domain=dom,
                        room=h.get("room"),
                        device_name=h.get("device_name"),
                        area=h.get("area"),
                        zone=h.get("zone"),
                        device_class=h.get("device_class") or None,
                        score=round(h.get("score", 0.0), 4),
                        available_services=caps.get("services") if caps.get("services") else None,
                    ))
                    if h.get("room"):
                        rooms_set.add(h["room"])
                    if dom:
                        domains_set.add(dom)
                return EntityDiscoveryResponse(
                    location_id=location_id,
                    count=len(entities),
                    entities=entities,
                    rooms_found=sorted(rooms_set),
                    domains_found=sorted(domains_set),
                )

        conn = _get_conn()
        c = conn.cursor()

        # Costruisci query con filtri
        _vis_filter = "" if req.include_hidden else " AND COALESCE(visible, 1) = 1"
        query = f"""
            SELECT entity_id, entity_name, entity_type, room, device_name, area, zone
            FROM entity_maps
            WHERE location_id = ?{_vis_filter}
        """
        params: list = [location_id]

        if req.room:
            query += " AND LOWER(room) LIKE LOWER(?)"
            params.append(f"%{req.room}%")

        if req.zone:
            query += " AND LOWER(area) LIKE LOWER(?)"
            params.append(f"%{req.zone}%")

        if req.floor:
            query += " AND LOWER(zone) LIKE LOWER(?)"
            params.append(f"%{req.floor}%")

        if req.domain:
            query += " AND entity_type = ?"
            params.append(req.domain)

        if req.search:
            query += " AND (LOWER(entity_name) LIKE LOWER(?) OR LOWER(entity_id) LIKE LOWER(?))"
            params.append(f"%{req.search}%")
            params.append(f"%{req.search}%")

        query += " ORDER BY room, device_name, entity_type LIMIT ?"
        params.append(req.limit)

        c.execute(query, params)
        rows = c.fetchall()
        conn.close()

        # Costruisci risultati
        entities = []
        rooms_set = set()
        domains_set = set()

        for row in rows:
            domain = row["entity_type"]
            caps = DOMAIN_SERVICES.get(domain, {})

            entities.append(EntityDiscoveryItem(
                entity_id=row["entity_id"] or "",
                friendly_name=row["entity_name"],
                domain=domain,
                room=row["room"],
                device_name=row["device_name"],
                area=row["area"],
                zone=row["zone"],
                available_services=caps.get("services") if caps.get("services") else None,
            ))

            if row["room"]:
                rooms_set.add(row["room"])
            domains_set.add(domain)

        return EntityDiscoveryResponse(
            location_id=location_id,
            count=len(entities),
            entities=entities,
            rooms_found=sorted(rooms_set),
            domains_found=sorted(domains_set),
        )

    except Exception as e:
        logger.error(f"entity_discover error: {e}")
        return EntityDiscoveryResponse(location_id=req.location_id or "", count=0)


# ── Key attributes to extract per domain (keeps response compact) ──────────
DOMAIN_KEY_ATTRIBUTES: Dict[str, List[str]] = {
    "light": ["brightness", "color_temp_kelvin", "rgb_color", "color_mode"],
    "climate": ["current_temperature", "temperature", "hvac_action", "hvac_modes"],
    "cover": ["current_position"],
    "media_player": ["media_title", "source", "volume_level", "app_name"],
    "sensor": ["unit_of_measurement", "device_class"],
    "binary_sensor": ["device_class"],
    "fan": ["percentage", "preset_mode"],
    "vacuum": ["status", "battery_level"],
}


@router.post("/entity_bulk", response_model=EntityBulkResponse)
async def tool_entity_bulk(
    req: EntityBulkRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Bulk query or action on multiple entities.

    **Query mode**: Returns live states for all matching entities in a single HA call.
    Use for: "quali luci sono accese?", "temperatura di tutte le stanze", "stato tapparelle".

    **Action mode**: Executes a service on all matching entities in a single HA call.
    Use for: "spegni tutte le luci del soggiorno", "chiudi le tapparelle zona notte".

    Filters (room, zone, floor, domain, search) are all optional and combinable.
    """
    try:
        from database import _get_conn
        from multi_ha import multi_ha

        location_id = req.location_id or _get_admin_location()
        errors: List[str] = []

        # ── 1. DISCOVERY: find matching entities ─────────────────────────
        _vis_bulk = "" if req.include_hidden else " AND COALESCE(visible, 1) = 1"
        if req.entity_ids:
            # Explicit entity_ids — fetch their info from DB
            conn = _get_conn()
            c = conn.cursor()
            placeholders = ",".join("?" for _ in req.entity_ids)
            c.execute(f"""
                SELECT entity_id, entity_name, entity_type, room, device_name, area, zone
                FROM entity_maps
                WHERE location_id = ? AND entity_id IN ({placeholders})
                  {_vis_bulk}
            """, [location_id] + req.entity_ids)
            rows = c.fetchall()
            conn.close()
        else:
            # Filter-based discovery
            conn = _get_conn()
            c = conn.cursor()
            query = f"""
                SELECT entity_id, entity_name, entity_type, room, device_name, area, zone
                FROM entity_maps
                WHERE location_id = ? AND entity_id IS NOT NULL
                  {_vis_bulk}
            """
            params: list = [location_id]

            if req.domain:
                query += " AND entity_type = ?"
                params.append(req.domain)

            if req.room:
                query += " AND LOWER(room) LIKE LOWER(?)"
                params.append(f"%{req.room}%")

            if req.zone:
                query += " AND LOWER(area) LIKE LOWER(?)"
                params.append(f"%{req.zone}%")

            if req.floor:
                query += " AND LOWER(zone) LIKE LOWER(?)"
                params.append(f"%{req.floor}%")

            if req.search:
                query += " AND (LOWER(entity_name) LIKE LOWER(?) OR LOWER(entity_id) LIKE LOWER(?))"
                params.append(f"%{req.search}%")
                params.append(f"%{req.search}%")

            query += " ORDER BY room, entity_type, entity_name LIMIT 200"
            c.execute(query, params)
            rows = c.fetchall()
            conn.close()

        if not rows:
            return EntityBulkResponse(
                location_id=location_id,
                mode=req.mode,
                count=0,
                summary="Nessuna entity trovata con i filtri specificati.",
            )

        # Build entity list with entity_ids
        discovered = []
        for row in rows:
            discovered.append({
                "entity_id": row["entity_id"],
                "friendly_name": row["entity_name"],
                "domain": row["entity_type"],
                "room": row["room"],
            })

        entity_ids = [e["entity_id"] for e in discovered]

        # ── 2. QUERY MODE: fetch live states ─────────────────────────────
        if req.mode == "query":
            states = await multi_ha.get_states_bulk(location_id, entity_ids)

            items = []
            for ent in discovered:
                eid = ent["entity_id"]
                live = states.get(eid, {})
                domain = ent["domain"]

                # Extract key attributes for this domain
                key_attrs = DOMAIN_KEY_ATTRIBUTES.get(domain, [])
                raw_attrs = live.get("attributes", {})
                filtered_attrs = {k: raw_attrs[k] for k in key_attrs if k in raw_attrs}

                items.append(EntityBulkItem(
                    entity_id=eid,
                    friendly_name=ent["friendly_name"],
                    domain=domain,
                    room=ent["room"],
                    state=live.get("state"),
                    attributes=filtered_attrs if filtered_attrs else None,
                ))

            # Generate summary
            summary = _build_query_summary(items, req)
            return EntityBulkResponse(
                location_id=location_id,
                mode="query",
                count=len(items),
                entities=items,
                summary=summary,
                errors=errors,
            )

        # ── 3. ACTION MODE: execute bulk service ─────────────────────────
        elif req.mode == "action":
            if not req.action:
                return EntityBulkResponse(
                    location_id=location_id,
                    mode="action",
                    count=0,
                    summary="Errore: campo 'action' obbligatorio in modalita action.",
                    errors=["Missing 'action' field"],
                )

            # Security check per domain — group by domain
            domains_in_batch = {}
            for ent in discovered:
                d = ent["domain"]
                if d not in domains_in_batch:
                    domains_in_batch[d] = []
                domains_in_batch[d].append(ent)

            allowed_entities = []
            for domain, ents in domains_in_batch.items():
                # Per entita', non per dominio: gli override (apricancello, lame, lo script
                # dell'antifurto col PIN) sono piu' alti del loro dominio. Col controllo per
                # dominio script.jarvis_antifurto passava come "script" L1 da un canale L2.
                for ent in ents:
                    allowed, reason, domain_level, channel_max = check_security(
                        domain=domain,
                        service=req.action,
                        source_channel=req.source_channel,
                        entity_id=ent["entity_id"],
                    )
                    if not allowed:
                        errors.append(f"{ent['entity_id']}: {reason}")
                        logger.warning(f"Bulk action blocked for {ent['entity_id']}: {reason}")
                        continue
                    allowed_entities.append(ent)

            if not allowed_entities:
                return EntityBulkResponse(
                    location_id=location_id,
                    mode="action",
                    count=0,
                    summary="Nessuna entity autorizzata per questa azione.",
                    errors=errors,
                )

            # Group by domain for execution (HA call_service needs same domain)
            exec_groups: Dict[str, List[str]] = {}
            for ent in allowed_entities:
                d = ent["domain"]
                if d not in exec_groups:
                    exec_groups[d] = []
                exec_groups[d].append(ent["entity_id"])

            total_ok = 0
            total_fail = 0
            items = []
            for domain, eids in exec_groups.items():
                success, message = await multi_ha.call_service_bulk(
                    location_id, domain, req.action, eids, req.parameters
                )

                for eid in eids:
                    ent_info = next((e for e in allowed_entities if e["entity_id"] == eid), {})
                    items.append(EntityBulkItem(
                        entity_id=eid,
                        friendly_name=ent_info.get("friendly_name", ""),
                        domain=domain,
                        room=ent_info.get("room"),
                        action_result="ok" if success else message,
                    ))
                    if success:
                        total_ok += 1
                    else:
                        total_fail += 1

            summary = _build_action_summary(
                total_ok, total_fail, req.action, allowed_entities, req
            )

            return EntityBulkResponse(
                location_id=location_id,
                mode="action",
                count=len(items),
                entities=items,
                summary=summary,
                errors=errors,
            )

        else:
            return EntityBulkResponse(
                location_id=location_id,
                mode=req.mode,
                count=0,
                summary=f"Modalita '{req.mode}' non valida. Usa 'query' o 'action'.",
                errors=[f"Invalid mode: {req.mode}"],
            )

    except Exception as e:
        logger.error(f"entity_bulk error: {e}", exc_info=True)
        return EntityBulkResponse(
            location_id=req.location_id or "",
            mode=req.mode,
            count=0,
            summary=f"Errore: {str(e)}",
            errors=[str(e)],
        )


@router.post("/tts", response_model=TtsResponse)
async def tool_tts(
    req: TtsRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """Text-to-speech passthrough — speak via Alexa/speaker."""
    try:
        from integrations import speak_with_sound

        # Resolve speaker
        speaker_entity = req.speaker_entity
        if not speaker_entity:
            # Use default speaker for location
            speaker_entity = config.DEFAULT_FALLBACK_SPEAKER

        sound = None
        if req.sound == "positive":
            sound = config.SOUND_POSITIVE_DEFAULT
        elif req.sound == "negative":
            sound = config.SOUND_NEGATIVE_DEFAULT
        elif req.sound == "neutral":
            sound = config.SOUND_NEUTRAL_DEFAULT
        elif req.sound:
            sound = req.sound

        await speak_with_sound(
            text=req.text,
            media_player_id=speaker_entity,
            sound_type=sound,
            location_id=req.location_id,
            announce=True,  # con lo speaker mutato da una sessione hub lo legge Gemini (19.12 D6)
        )

        return TtsResponse(success=True, message="TTS inviato")

    except Exception as e:
        logger.error(f"tts error: {e}")
        return TtsResponse(success=False, message=str(e))


@router.get("/locations", response_model=List[LocationInfo])
async def tool_get_locations(
    _: None = Depends(verify_ai_agent_token)
):
    """List all configured locations with health status."""
    try:
        from database import get_all_locations
        from multi_ha import multi_ha

        locations = get_all_locations()
        result = []

        for loc in locations:
            health = False
            if loc.hass_url:
                try:
                    healthy, _ = await multi_ha.health_check(loc.id)
                    health = healthy
                except Exception:
                    health = False

            result.append(LocationInfo(
                location_id=loc.id,
                name=loc.name or loc.id,
                hass_url=loc.hass_url,
                healthy=health,
                has_security=loc.has_security,
            ))

        return result

    except Exception as e:
        logger.error(f"locations error: {e}")
        return []


@router.post("/audit_log", response_model=AuditLogResponse)
async def tool_audit_log(
    req: AuditLogRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """Log an event to the audit trail."""
    try:
        from database import log_event

        log_id = log_event(
            event_type=req.event_type,
            details=req.details,
            user_id=req.user_id,
            source=req.source,
        )

        return AuditLogResponse(success=True, log_id=log_id)

    except Exception as e:
        logger.error(f"audit_log error: {e}")
        return AuditLogResponse(success=False)


# ═══════════════════════════════════════════════════════════════════════════════
# INTERNAL HELPERS
# ═══════════════════════════════════════════════════════════════════════════════

def _collect_entities_from_map(entity_map: Dict, path: str = "") -> List[Dict[str, str]]:
    """
    Raccoglie ricorsivamente tutte le entity dalla entity_map gerarchica.

    Supporta qualsiasi profondità:
    - Zone → Area → Room → EntityType → [entities]
    - Zone → Area → Room → Device → EntityType → [entities]

    Ritorna una lista flat di dict con: entity_id, name, domain, path.
    """
    results = []
    for key, value in entity_map.items():
        current_path = f"{path} > {key}" if path else key
        if isinstance(value, dict):
            # Livello intermedio — ricorsione
            results.extend(_collect_entities_from_map(value, current_path))
        elif isinstance(value, list):
            # Foglia — lista di entity (strings o dicts)
            # 'key' è il domain/entity_type (es. "light", "sensor")
            domain = key
            for entity in value:
                if isinstance(entity, dict):
                    results.append({
                        "entity_id": entity.get("entity_id", ""),
                        "name": entity.get("name", entity.get("friendly_name", "")),
                        "domain": domain,
                        "path": current_path,
                    })
                elif isinstance(entity, str):
                    results.append({
                        "entity_id": "",
                        "name": entity,
                        "domain": domain,
                        "path": current_path,
                    })
    return results


def _resolve_from_entity_map(
    friendly_name: str,
    entity_map: Dict,
    domain_filter: Optional[str] = None
) -> Optional[Dict[str, str]]:
    """
    Resolve a friendly name from the entity map.
    Supporta strutture gerarchiche di qualsiasi profondità.
    """
    friendly_lower = friendly_name.lower().strip()
    all_entities = _collect_entities_from_map(entity_map)

    for ent in all_entities:
        if domain_filter and ent["domain"] != domain_filter:
            continue

        ent_name_lower = ent["name"].lower().strip()
        if friendly_lower == ent_name_lower or friendly_lower in ent_name_lower or ent_name_lower in friendly_lower:
            return {
                "entity_id": ent["entity_id"],
                "domain": ent["domain"],
                "friendly_name": ent["name"],
                "area": ent["path"],
            }

    return None


def _find_alternatives(
    friendly_name: str,
    entity_map: Dict,
    limit: int = 5
) -> List[Dict[str, str]]:
    """Find similar entity names for suggestions."""
    friendly_lower = friendly_name.lower().strip()
    words = set(friendly_lower.split())
    candidates = []

    all_entities = _collect_entities_from_map(entity_map)

    for ent in all_entities:
        if not ent["name"]:
            continue
        entity_words = set(ent["name"].lower().split())
        overlap = len(words & entity_words)
        if overlap > 0:
            candidates.append({
                "entity_id": ent["entity_id"],
                "friendly_name": ent["name"],
                "area": ent["path"],
                "score": overlap,
            })

    candidates.sort(key=lambda x: x.get("score", 0), reverse=True)
    return [{"entity_id": c["entity_id"], "friendly_name": c["friendly_name"], "area": c["area"]}
            for c in candidates[:limit]]


async def _execute_ha_action(
    entity_id: str,
    domain: str,
    action: str,
    parameters: Optional[Dict[str, Any]],
    location_id: str
) -> Dict[str, Any]:
    """Execute a Home Assistant action."""
    try:
        from integrations import call_hass_service

        service_data = {"entity_id": entity_id}
        if parameters:
            service_data.update(parameters)

        success, message = await call_hass_service(
            location_id=location_id,
            domain=domain,
            service=action,
            service_data=service_data,
        )

        return {"success": success, "message": message if not success else f"Eseguito {domain}.{action} su {entity_id}"}

    except Exception as e:
        return {"success": False, "message": str(e)}


def _build_query_summary(items: List[EntityBulkItem], req) -> str:
    """Build Italian human-readable summary for query results."""
    if not items:
        return "Nessuna entity trovata."

    # Group by state
    on_items = [i for i in items if i.state and i.state.lower() in ("on", "heat", "cool", "auto", "open", "playing")]
    off_items = [i for i in items if i.state and i.state.lower() in ("off", "closed", "idle", "standby", "paused")]
    other_items = [i for i in items if i not in on_items and i not in off_items]

    domain = req.domain or "entity"
    domain_label = {
        "light": "luci", "cover": "tapparelle", "climate": "termostati",
        "media_player": "media player", "sensor": "sensori",
        "binary_sensor": "sensori binari", "switch": "switch",
        "fan": "ventilatori", "vacuum": "aspirapolvere",
    }.get(domain, domain)

    scope = req.room or req.zone or req.floor or "tutta la casa"

    if domain in ("sensor", "binary_sensor"):
        # For sensors, list values
        parts = []
        for i in items:
            unit = (i.attributes or {}).get("unit_of_measurement", "")
            val = f"{i.friendly_name}: {i.state}{' ' + unit if unit else ''}"
            parts.append(val)
        return f"{len(items)} {domain_label} in {scope}: " + ", ".join(parts[:20])

    on_names = [i.friendly_name for i in on_items]
    total = len(items)
    on_count = len(on_items)

    if on_count == 0:
        return f"Tutte le {total} {domain_label} in {scope} sono spente/chiuse."
    elif on_count == total:
        return f"Tutte le {total} {domain_label} in {scope} sono accese/aperte: {', '.join(on_names[:15])}."
    else:
        return (f"{on_count} {domain_label} accese/aperte su {total} in {scope}: "
                f"{', '.join(on_names[:15])}.")


def _build_action_summary(
    total_ok: int, total_fail: int, action: str,
    entities: list, req
) -> str:
    """Build Italian human-readable summary for action results."""
    action_labels = {
        "turn_on": "Accese", "turn_off": "Spente", "toggle": "Commutate",
        "open_cover": "Aperte", "close_cover": "Chiuse", "stop_cover": "Fermate",
        "lock": "Bloccate", "unlock": "Sbloccate",
    }
    action_label = action_labels.get(action, f"Eseguito {action} su")

    scope = req.room or req.zone or req.floor or "tutta la casa"

    if total_fail == 0:
        return f"{action_label} {total_ok} entity in {scope}."
    else:
        return f"{action_label} {total_ok} entity in {scope}. {total_fail} errori."


async def _send_approval_request(entity_id: str, action: str, source_channel: str, service_data: dict = None):
    """Send L3 approval request via JARVIS approval bot (separate from AI Agent)."""
    try:
        import uuid
        from integrations import send_telegram_approval
        from database import save_action

        action_id = str(uuid.uuid4())[:8]

        # Save pending action so it can be executed after approval
        save_action(action_id, {
            "domain": entity_id.split(".")[0] if "." in entity_id else "unknown",
            "action": action,
            "entity_id": entity_id,
            "data": service_data or {},
            "source_channel": source_channel,
        })

        message = (
            f"Azione: {action}\n"
            f"Entita: {entity_id}\n"
            f"Canale: {source_channel}\n"
            f"Timestamp: {time.strftime('%H:%M:%S')}"
        )

        await send_telegram_approval(message, action_id)
        logger.info(f"L3 approval request sent for {entity_id} (action_id={action_id})")

    except Exception as e:
        logger.error(f"Failed to send approval request: {e}")


# ==========================================================================
# MEDIA CAST — Cast media to Samsung TVs
# ==========================================================================

class MediaCastUrlRequest(BaseModel):
    """Cast media da URL a una Samsung TV."""
    url: str = Field(..., description="URL HTTP(S) del media o pagina web da castare")
    tv_entity: Optional[str] = Field(default=None, description="Entity ID della TV (es: media_player.tv_soggiorno)")
    room: Optional[str] = Field(default=None, description="Nome stanza per auto-risolvere TV (es: soggiorno)")
    location_id: Optional[str] = Field(default=None, description="Location HA (auto-risolto se omesso)")
    duration: int = Field(default=30, description="Durata display in secondi per browser/immagini (0=indefinito, ignorato per video)")
    media_type: Optional[str] = Field(default=None, description="'video' o 'image' (auto-detect se omesso)")
    force_browser: bool = Field(default=False, description="Forza apertura nel browser Tizen (per pagine web, dashboard, webcam). Bypassa DLNA.")


class MediaCastResponse(BaseModel):
    success: bool
    message: str
    media_content_id: Optional[str] = None
    tv_entity: Optional[str] = None
    media_type: Optional[str] = None
    duration: Optional[int] = None


class MediaCastStopRequest(BaseModel):
    """Ferma cast attivo su una TV."""
    tv_entity: Optional[str] = Field(default=None, description="Entity ID della TV")
    room: Optional[str] = Field(default=None, description="Nome stanza per auto-risolvere TV")
    location_id: Optional[str] = Field(default=None, description="Location HA")


class MediaCastStopResponse(BaseModel):
    success: bool
    message: str


async def _execute_media_cast(
    file_bytes: bytes,
    filename: str,
    media_type_hint: Optional[str],
    tv_entity_input: Optional[str],
    room: Optional[str],
    location_id: Optional[str],
    duration: int,
) -> MediaCastResponse:
    """
    Logica comune di cast per entrambi gli endpoint (URL e upload).

    Flusso:
    1. Risolve TV target (DLNA-first)
    2. Upload file su HA via media_source API
    3. Chiama play_media con media-source:// URI
    """
    from media_cast import upload_to_ha, resolve_tv_entity, cast_to_tv, detect_media_type

    loc_id = location_id or _get_admin_location()

    # Risolvi TV entity (ritorna CastTarget con entity_id + provider)
    target = resolve_tv_entity(tv_entity_input, room, loc_id)
    if not target:
        return MediaCastResponse(
            success=False,
            message="Nessuna TV trovata. Specifica tv_entity o room."
        )

    # Auto-detect tipo media se non fornito
    media_type = media_type_hint
    if not media_type:
        media_type = detect_media_type(filename)
    if not media_type:
        return MediaCastResponse(
            success=False,
            message="Impossibile determinare il tipo di media. Specifica media_type."
        )

    # Upload su HA via media_source API
    up_ok, media_content_id, up_msg = await upload_to_ha(file_bytes, filename, loc_id)
    if not up_ok:
        return MediaCastResponse(success=False, message=up_msg)

    # Durata effettiva (solo per immagini)
    effective_duration = duration if media_type == "image" else 0

    # Cast sulla TV
    success, message = await cast_to_tv(
        media_content_id=media_content_id,
        target=target,
        media_type=media_type,
        duration=effective_duration,
        location_id=loc_id,
    )

    if success:
        type_label = "Video" if media_type == "video" else "Immagine"
        tv_label = target.entity_id.replace("media_player.", "").replace("_", " ").title()
        msg = f"{type_label} in riproduzione su {tv_label} (via {target.provider})"
        if media_type == "image" and effective_duration > 0:
            msg += f" (durata: {effective_duration}s)"
    else:
        msg = message

    return MediaCastResponse(
        success=success,
        message=msg,
        media_content_id=media_content_id,
        tv_entity=target.entity_id,
        media_type=media_type,
        duration=effective_duration if media_type == "image" else None,
    )


@router.post("/media_cast", response_model=MediaCastResponse)
async def tool_media_cast_url(
    req: MediaCastUrlRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Cast media o pagina web da URL a una Samsung TV.

    L'URL viene passato direttamente a play_media — la TV lo fetcha da internet.
    Con force_browser=true, apre l'URL nel browser Tizen (per pagine web, dashboard, ecc.)
    """
    try:
        from media_cast import resolve_tv_entity, cast_url_to_tv, detect_media_type_url

        loc_id = req.location_id or _get_admin_location()

        # Risolvi TV target — se force_browser, forza SamsungTV Smart (no DLNA)
        target = resolve_tv_entity(req.tv_entity, req.room, loc_id)
        if not target:
            return MediaCastResponse(
                success=False,
                message="Nessuna TV trovata. Specifica tv_entity o room."
            )

        # force_browser → forza provider samsungtv (DLNA non supporta browser)
        if req.force_browser:
            from media_cast import CastTarget
            target = CastTarget(
                entity_id=target.entity_id.replace("_dlna", ""),
                provider="samsungtv",
                room=target.room,
            )

        # Tipo media: force_browser → "image" (usa browser), altrimenti auto-detect
        if req.force_browser:
            media_type = "browser"
        else:
            media_type = req.media_type or detect_media_type_url(req.url)

        # Durata: per browser e immagini, usa duration; per video ignora
        effective_duration = req.duration if media_type in ("image", "browser") else 0

        # Cast URL diretto sulla TV
        success, message = await cast_url_to_tv(
            url=req.url,
            target=target,
            media_type=media_type,
            duration=effective_duration,
            location_id=loc_id,
            force_browser=req.force_browser,
        )

        if success:
            if media_type == "browser":
                type_label = "Pagina web"
            elif media_type == "video":
                type_label = "Video"
            else:
                type_label = "Immagine"
            tv_label = target.entity_id.replace("media_player.", "").replace("_", " ").title()
            msg = f"{type_label} aperta su {tv_label}"
            if effective_duration > 0:
                msg += f" (durata: {effective_duration}s)"
        else:
            msg = message

        return MediaCastResponse(
            success=success,
            message=msg,
            media_content_id=req.url,
            tv_entity=target.entity_id,
            media_type=media_type,
            duration=effective_duration if effective_duration > 0 else None,
        )

    except Exception as e:
        logger.error(f"media_cast URL error: {e}")
        return MediaCastResponse(success=False, message=f"Errore: {str(e)}")


@router.post("/media_cast/upload", response_model=MediaCastResponse)
async def tool_media_cast_upload(
    file: UploadFile = File(..., description="File media (mp4, png, jpg, jpeg)"),
    tv_entity: Optional[str] = Form(default=None),
    room: Optional[str] = Form(default=None),
    location_id: Optional[str] = Form(default=None),
    duration: int = Form(default=30),
    media_type: Optional[str] = Form(default=None),
    authorization: Optional[str] = Header(None),
):
    """
    Cast file uploadato su una Samsung TV.

    Accetta multipart/form-data con file media e metadati.
    Per immagini, il browser si chiude automaticamente dopo `duration` secondi.
    """
    # Auth manuale (Form + Depends non combinabili direttamente)
    await verify_ai_agent_token(authorization)

    try:
        file_bytes = await file.read()
        filename = file.filename or "upload.mp4"

        return await _execute_media_cast(
            file_bytes=file_bytes,
            filename=filename,
            media_type_hint=media_type,
            tv_entity_input=tv_entity,
            room=room,
            location_id=location_id,
            duration=duration,
        )

    except Exception as e:
        logger.error(f"media_cast upload error: {e}")
        return MediaCastResponse(success=False, message=f"Errore: {str(e)}")


@router.post("/media_cast/stop", response_model=MediaCastStopResponse)
async def tool_media_cast_stop(
    req: MediaCastStopRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Ferma cast attivo su una TV. Invia KEY_EXIT e cancella il timer.
    """
    try:
        from media_cast import resolve_tv_entity, stop_cast

        loc_id = req.location_id or _get_admin_location()

        target = resolve_tv_entity(req.tv_entity, req.room, loc_id)
        if not target:
            return MediaCastStopResponse(
                success=False,
                message="Nessuna TV trovata. Specifica tv_entity o room."
            )

        success, message = await stop_cast(target.entity_id, loc_id)
        return MediaCastStopResponse(success=success, message=message)

    except Exception as e:
        logger.error(f"media_cast stop error: {e}")
        return MediaCastStopResponse(success=False, message=f"Errore: {str(e)}")


# ═══════════════════════════════════════════════════════════════════════════════
# TEMPORAL DATA TOOLS (Fase 1 "occhi sul passato" — per hermes/AI agent)
# ═══════════════════════════════════════════════════════════════════════════════

class StatisticsRequest(BaseModel):
    entity_ids: List[str]
    start: str                    # ISO datetime (es. "2026-07-06T00:00:00+02:00")
    end: Optional[str] = None     # default: adesso
    period: str = "hour"          # 5minute|hour|day|week|month
    location_id: Optional[str] = None


class HistoryRequest(BaseModel):
    entity_ids: List[str]
    start: str
    end: Optional[str] = None
    max_points: int = 200         # downsampling per entità
    location_id: Optional[str] = None


class EnergyReportRequest(BaseModel):
    days: int = 2                 # quanti giorni indietro (default oggi+ieri)
    location_id: Optional[str] = None


# Catalogo energia per il report (modello "netto" della dashboard: i canali
# prese sono al netto di frigo/TV misurati a parte — niente doppi conteggi).
_ENERGY_REPORT_SENSORS = {
    "wagmi": {
        "meter_totale": "sensor.impianti_meter_principale_casa_energia",
        "tensioni_fase": {
            "A": "sensor.impianti_meter_principale_casa_phase_a_tensione",
            "B": "sensor.impianti_meter_principale_casa_phase_b_tensione",
            "C": "sensor.impianti_meter_principale_casa_phase_c_tensione",
        },
        "dispositivi": {
            "Pompa di calore MAXA": "sensor.maxa_energia_elettrica",      # quella che toglie il netto depandance
            "Prese zona giorno/notte (netto)": "sensor.prese_zona_giorno_notte_netto_energia",
            "Frigorifero": "sensor.cucina_family_hub_energia",
            "Deumidificatori Bampi": "sensor.impianti_deumidificatori_bampi_energia",
            "Induzione depandance": "sensor.impianti_piano_induzione_depandance_energia",
            "Prese comandate depandance (netto)": "sensor.prese_comandate_depandance_netto_energia",
            "Induzione cucina": "sensor.cucina_meter_piano_induzione_cucina_invernale_energia",
            "Prese comandate cucina": "sensor.cucina_meter_prese_comandate_cucina_invernale_energia",
            "Boiler casa": "sensor.boiler_wagmi_energia_boiler",
            "Boiler bagno piscina": "sensor.shellyplus1pm_78ee4cca178c_energia",
            # Shelly Plus 1PM del 28/12/2026: linee senza sotto-contatore, nessun doppio conteggio
            "Presa giardino passo carrabile": "sensor.shellyplus1pm_78ee4cca5914_energia",
            "Presa barbeque": "sensor.shellyplus1pm_78ee4cc68934_energia",
            "Presa lettino sala depandance": "sensor.shellyplus1pm_fce8c0fcb1e4_energia",
            "Lavatrice": "sensor.presa_lavatrice_energia_int",
            "Asciugatrice": "sensor.presa_asciugatrice_energia_int",
            "Autoclave": "sensor.shellyplus1pm_78ee4cc4009c_energia",      # Shelly dal 29/12/2026
            # 22/12/2026: presa ex autoclave = addolcitore
            "Addolcitore": "sensor.impianti_addolcitore_wagmi_electricity",
            "Sterilizzatore UV": "sensor.sterilizzatore_wagmi_energia",
        },
    }
}


@router.post("/get_statistics")
async def tool_get_statistics(
    req: StatisticsRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Long-term statistics from the HA recorder (mean/min/max/change per bucket).

    THE tool for temporal/behavioral questions: climate trends ("com'era la
    temperatura in camera questa settimana?"), consumption per day, voltage
    dips, humidity cycles. `change` on energy sensors (kWh cumulative) = the
    consumption in that bucket. Statistics exist for sensors with a
    state_class and are kept long-term (5-minute granularity for ~10 days,
    hourly forever).
    """
    from multi_ha import multi_ha
    location_id = req.location_id or _get_admin_location()
    stats = await multi_ha.get_statistics(
        location_id, req.entity_ids, req.start, req.end, req.period
    )
    return {"location_id": location_id, "period": req.period, "statistics": stats}


@router.post("/get_history")
async def tool_get_history(
    req: HistoryRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Raw state history for entities (downsampled). Use for non-numeric states
    (media_player: what played yesterday evening; binary sensors: door/motion
    events; alarm states) or when you need actual state transitions rather
    than aggregates. For numeric trends prefer get_statistics.
    """
    from multi_ha import multi_ha
    location_id = req.location_id or _get_admin_location()
    out = {}
    for eid in req.entity_ids[:10]:
        pts = await multi_ha.get_history(location_id, eid, req.start, req.end)
        if len(pts) > req.max_points:
            step = len(pts) / req.max_points
            pts = [pts[int(i * step)] for i in range(req.max_points)]
        out[eid] = pts
    return {"location_id": location_id, "history": out}


@router.post("/energy_report")
async def tool_energy_report(
    req: EnergyReportRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Structured energy report: total kWh per day (main meter), per-device
    consumption per day (net model, no double counting), and per-phase
    voltage quality (min/mean; phase A has a known undervoltage issue).
    Use for "perché ieri abbiamo consumato tanto?", "chi consuma di più?",
    "com'è la tensione oggi?". Data only — you do the interpretation.
    """
    from multi_ha import multi_ha
    from datetime import datetime, timedelta
    import zoneinfo
    location_id = req.location_id or _get_admin_location()
    cat = _ENERGY_REPORT_SENSORS.get(location_id)
    if not cat:
        return {"error": f"nessun catalogo energia per location '{location_id}'"}
    tz = zoneinfo.ZoneInfo("Europe/Rome")
    now = datetime.now(tz)
    start = (now - timedelta(days=max(0, req.days - 1))).replace(
        hour=0, minute=0, second=0, microsecond=0)
    all_ids = ([cat["meter_totale"]] + list(cat["tensioni_fase"].values())
               + list(cat["dispositivi"].values()))
    stats = await multi_ha.get_statistics(
        location_id, all_ids, start.isoformat(), now.isoformat(), "day")

    def _day_label(start):
        # i bucket 'day' partono a mezzanotte LOCALE ma il WS li ritorna in
        # UTC (22:00 del giorno prima): senza conversione l'etichetta slitta
        # di un giorno e "ieri" diventa il parziale di oggi.
        if isinstance(start, str):
            try:
                return datetime.fromisoformat(start).astimezone(tz).strftime("%Y-%m-%d")
            except ValueError:
                return start[:10]
        return start

    def _days(eid, key):
        return [
            {"day": _day_label(b.get("start")),
             key: round(b[key], 2) if b.get(key) is not None else None}
            for b in stats.get(eid, [])
        ]

    report = {
        "location_id": location_id,
        "totale_kwh_per_giorno": _days(cat["meter_totale"], "change"),
        "dispositivi_kwh_per_giorno": {
            name: _days(eid, "change") for name, eid in cat["dispositivi"].items()
        },
        "tensioni_fase": {
            ph: [
                {"day": _day_label(b.get("start")),
                 "min": b.get("min"), "mean": round(b["mean"], 1) if b.get("mean") else None}
                for b in stats.get(eid, [])
            ]
            for ph, eid in cat["tensioni_fase"].items()
        },
        "note": ("kWh per giorno = 'change' dei contatori cumulativi; soglia legale "
                 f"tensione = 207 V; il giorno {now.strftime('%Y-%m-%d')} è PARZIALE (oggi)"),
    }
    return report


# ---------------------------------------------------------------------------
# MUSIC TOOLS (Fase 2 "musica intelligente" — per hermes/AI agent)
# Ricerca/libreria/coda via servizi Music Assistant con return_response;
# play sul player della stanza (stessa mappa del fast-path voce).
# ---------------------------------------------------------------------------

from music import MUSIC_PLAYERS, resolve_music_player

_MASS_ENTRY_CACHE: Dict[str, str] = {}


async def _get_mass_entry(location_id: str) -> Optional[str]:
    """config_entry_id dell'integrazione Music Assistant (cache per location)."""
    if location_id in _MASS_ENTRY_CACHE:
        return _MASS_ENTRY_CACHE[location_id]
    from multi_ha import multi_ha
    ok, res = await multi_ha.ws_command(
        location_id, {"type": "config_entries/get", "domain": "music_assistant"})
    if ok and isinstance(res, list):
        for e in res:
            if e.get("state") == "loaded":
                _MASS_ENTRY_CACHE[location_id] = e["entry_id"]
                return e["entry_id"]
    logger.error(f"music: config entry MASS non trovata per {location_id}: {res}")
    return None


def _compact_media_items(items) -> List[dict]:
    """Riduce gli item MASS all'essenziale (nome, uri, tipo, artista, album):
    il payload pieno satura il contesto dell'agent senza aggiungere nulla."""
    out = []
    for it in items or []:
        if not isinstance(it, dict):
            continue
        entry = {"name": it.get("name"), "uri": it.get("uri"),
                 "media_type": it.get("media_type")}
        artists = it.get("artists") or []
        if artists:
            entry["artist"] = ", ".join(
                a.get("name", "") for a in artists if isinstance(a, dict))
        album = it.get("album")
        if isinstance(album, dict) and album.get("name"):
            entry["album"] = album["name"]
        if it.get("version"):
            entry["version"] = it["version"]
        out.append(entry)
    return out


class MusicSearchRequest(BaseModel):
    query: str
    media_type: Optional[List[str]] = None  # artist|album|track|playlist|radio
    limit: int = 8
    location_id: Optional[str] = None


class MusicLibraryRequest(BaseModel):
    media_type: str = "playlist"  # una sola per chiamata
    search: Optional[str] = None
    favorite: Optional[bool] = None
    limit: int = 25
    location_id: Optional[str] = None


class MusicQueueRequest(BaseModel):
    room: Optional[str] = None
    location_id: Optional[str] = None


class MusicPlayRequest(BaseModel):
    media_id: str  # uri MASS (da music_search) o testo libero
    room: Optional[str] = None
    media_type: Optional[str] = None
    enqueue: Optional[str] = None  # play|replace|next|replace_next|add
    radio_mode: Optional[bool] = None
    location_id: Optional[str] = None


@router.post("/music_search")
async def tool_music_search(
    req: MusicSearchRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Search the Music Assistant catalog (all providers). Returns compact
    matches per category with `uri` — pass that uri to music_play for an
    exact, ambiguity-free playback. Filter with media_type when the user
    is explicit ("l'album X", "la playlist Y").
    """
    from multi_ha import multi_ha
    location_id = req.location_id or _get_admin_location()
    entry = await _get_mass_entry(location_id)
    if not entry:
        return {"error": "integrazione Music Assistant non trovata"}
    service_data = {"config_entry_id": entry, "name": req.query,
                    "limit": max(1, min(req.limit, 25))}
    if req.media_type:
        service_data["media_type"] = req.media_type
    ok, res = await multi_ha.ws_command(location_id, {
        "type": "call_service", "domain": "music_assistant", "service": "search",
        "service_data": service_data, "return_response": True,
    }, timeout=30)
    if not ok:
        return {"error": f"search fallita: {res}"}
    resp = (res or {}).get("response") or {}
    return {k: _compact_media_items(v) for k, v in resp.items() if v}


@router.post("/music_library")
async def tool_music_library(
    req: MusicLibraryRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Browse the user's Music Assistant library (saved playlists, favorite
    artists/albums/tracks/radio). media_type: one of artist|album|track|
    playlist|radio. Use for "che playlist ho?", "metti una delle mie radio".
    """
    from multi_ha import multi_ha
    location_id = req.location_id or _get_admin_location()
    entry = await _get_mass_entry(location_id)
    if not entry:
        return {"error": "integrazione Music Assistant non trovata"}
    service_data = {"config_entry_id": entry, "media_type": req.media_type,
                    "limit": max(1, min(req.limit, 50))}
    if req.search:
        service_data["search"] = req.search
    if req.favorite is not None:
        service_data["favorite"] = req.favorite
    ok, res = await multi_ha.ws_command(location_id, {
        "type": "call_service", "domain": "music_assistant", "service": "get_library",
        "service_data": service_data, "return_response": True,
    }, timeout=30)
    if not ok:
        return {"error": f"get_library fallita: {res}"}
    resp = (res or {}).get("response") or {}
    return {"items": _compact_media_items(resp.get("items")),
            "media_type": req.media_type}


@router.post("/music_queue")
async def tool_music_queue(
    req: MusicQueueRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Current queue of the room's player: what's playing now, what's next,
    shuffle/repeat, queue length. Room omitted = salotto (soundbar).
    """
    from multi_ha import multi_ha
    location_id = req.location_id or _get_admin_location()
    player, room_label = resolve_music_player(location_id, req.room)
    if not player:
        return {"error": "nessun player musicale configurato"}
    ok, res = await multi_ha.ws_command(location_id, {
        "type": "call_service", "domain": "music_assistant", "service": "get_queue",
        "service_data": {"entity_id": player}, "return_response": True,
    })
    if not ok:
        return {"error": f"get_queue fallita: {res}"}
    resp = ((res or {}).get("response") or {}).get(player) or {}

    def _item(qi):
        if not isinstance(qi, dict):
            return None
        mi = qi.get("media_item") or qi
        return {"name": mi.get("name"),
                "artist": ", ".join(a.get("name", "") for a in (mi.get("artists") or [])
                                    if isinstance(a, dict)) or None,
                "uri": mi.get("uri")}

    return {
        "room": room_label, "player": player,
        "active": resp.get("active"),
        "current_item": _item(resp.get("current_item")),
        "next_item": _item(resp.get("next_item")),
        "shuffle": resp.get("shuffle_enabled"),
        "repeat": resp.get("repeat_mode"),
        "queue_items": resp.get("items"),
        "elapsed_time": resp.get("elapsed_time"),
    }


@router.post("/music_play")
async def tool_music_play(
    req: MusicPlayRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Play something on the room's player via Music Assistant. media_id: an
    exact uri from music_search (preferred) or free text (MASS resolves it).
    enqueue=add appends to queue; radio_mode=true keeps playing similar
    tracks after the item. Synchronous: waits for MASS (a few seconds with
    Echo attach) so you SEE failures — e.g. "No playable items found" on an
    empty library playlist. Tell the user and offer an alternative.
    """
    from multi_ha import multi_ha
    location_id = req.location_id or _get_admin_location()
    player, room_label = resolve_music_player(location_id, req.room)
    if not player:
        return {"error": "nessun player musicale configurato"}
    service_data: Dict[str, Any] = {"entity_id": player, "media_id": req.media_id}
    if req.media_type:
        service_data["media_type"] = req.media_type
    if req.enqueue:
        service_data["enqueue"] = req.enqueue
    if req.radio_mode is not None:
        service_data["radio_mode"] = req.radio_mode
    ok, res = await multi_ha.ws_command(location_id, {
        "type": "call_service", "domain": "music_assistant",
        "service": "play_media", "service_data": service_data,
    }, timeout=30)
    if not ok:
        _err = res.get("message") if isinstance(res, dict) else res
        logger.warning(f"tools music_play fallito su {player}: {_err}")
        return {"error": f"riproduzione fallita: {_err}", "room": room_label}
    logger.info(f"tools music_play OK su {player}: {req.media_id}")
    return {"status": "playing", "room": room_label, "player": player,
            "media_id": req.media_id}


@router.get("/music_players")
async def tool_music_players(
    location_id: Optional[str] = None,
    _: None = Depends(verify_ai_agent_token)
):
    """
    Room→player map with live state: what's playing where, volume. Use to
    answer "dove sta suonando musica?" or to pick the right room.
    """
    from multi_ha import multi_ha
    loc = location_id or _get_admin_location()
    rooms = MUSIC_PLAYERS.get(loc, {})
    seen: Dict[str, dict] = {}
    for key, eid in rooms.items():
        if key is None or eid in seen:
            continue
        st = await multi_ha.get_state(loc, eid)
        attrs = (st or {}).get("attributes", {}) or {}
        seen[eid] = {
            "player": eid,
            "rooms": [k for k, v in rooms.items() if v == eid and k],
            "state": (st or {}).get("state"),
            "media_title": attrs.get("media_title"),
            "media_artist": attrs.get("media_artist"),
            "volume": attrs.get("volume_level"),
        }
    return {"location_id": loc, "players": list(seen.values())}


# ═══════════════════════════════════════════════════════════════════════════════
# NOTIFY DEVICE — avvisi asincroni di Hermes (timer, sveglie, monitor)
# ═══════════════════════════════════════════════════════════════════════════════
# Logica pura e motivazioni in hermes_notify.py. Qui solo l'I/O: DB, websocket,
# Home Assistant. L'endpoint ritorna SEMPRE l'esito reale (delivered + motivo):
# il fallback testuale lo decide Hermes, che conosce il canale dell'utente.

class NotifyDeviceRequest(BaseModel):
    text: str = Field(..., description="Testo da pronunciare (max 400 caratteri, una riga)")
    device_id: Optional[str] = Field(default=None, description="MAC del device (AABBCCDDEEFF)")
    name: Optional[str] = Field(default=None, description="In alternativa: friendly_name del device")
    location_id: Optional[str] = Field(default=None, description="Disambigua name tra le location")
    urgent: bool = Field(default=False, description="Timer/sveglia chiesti dall'utente: ignora DND e ore silenziose")
    sound: Optional[str] = Field(default=None, description="Suono prima del testo, solo media_player: positive|neutral|negative")
    source: Optional[str] = Field(default=None, description="Chi chiama, per i log (es. hermes-marco:timer)")


class NotifyDeviceResponse(BaseModel):
    delivered: bool
    audio_path: Optional[str] = None          # internal | media_player | none
    reason: Optional[str] = None              # motivo se delivered=false
    device: Optional[Dict[str, Any]] = None
    duration_s: Optional[float] = None


_notify_locks: Dict[str, asyncio.Lock] = {}


def _notify_lock(device_id: str) -> asyncio.Lock:
    # Due avvisi sullo stesso device nello stesso istante (due timer scaduti
    # insieme) mescolerebbero i frame Opus: si parlano uno dopo l'altro.
    lock = _notify_locks.get(device_id)
    if lock is None:
        lock = _notify_locks[device_id] = asyncio.Lock()
    return lock


@router.post("/notify_device", response_model=NotifyDeviceResponse)
async def tool_notify_device(
    req: NotifyDeviceRequest,
    _: None = Depends(verify_ai_agent_token)
):
    """Pronuncia un avviso sul device indicato, con la sua uscita audio reale:
    speaker integrato (Atom con speaker, telefono, orologio) oppure l'Echo o la
    soundbar associati. Non riapre il microfono e non ripiega su altri canali:
    se l'audio non parte ritorna delivered=false e il motivo."""
    import hermes_notify as hn
    from database import get_voice_device, get_all_voice_devices, get_global_preference, log_event
    from ws_audio_handler import get_connected_devices

    try:
        text = hn.clean_text(req.text)
        sound = hn.clean_sound(req.sound)
        target = hn.resolve_target(
            device_id=req.device_id, name=req.name, location_id=req.location_id,
            get_device=get_voice_device, all_devices=get_all_voice_devices,
            connected_ids=await get_connected_devices())
    except hn.NotifyError as e:
        raise HTTPException(status_code=e.status, detail=str(e))

    source = (req.source or "hermes")[:60]
    label = f"{target.friendly_name} ({target.location_id}, {target.device_id})"

    def _fail(reason: str) -> NotifyDeviceResponse:
        logger.warning(f"notify_device {label} da {source}: NON consegnato — {reason}")
        return NotifyDeviceResponse(delivered=False, audio_path=target.audio_path,
                                    reason=reason, device=target.as_dict())

    try:
        dnd = get_global_preference("dnd_mode", "False") == "True"
        s_start = int(get_global_preference("silent_hour_start", str(config.SILENT_START)))
        s_end = int(get_global_preference("silent_hour_end", str(config.SILENT_END)))
    except Exception:
        dnd, s_start, s_end = False, config.SILENT_START, config.SILENT_END
    from datetime import datetime
    quiet = hn.quiet_reason(dnd=dnd, urgent=req.urgent,
                            silent_hours=hn.in_silent_hours(datetime.now().hour, s_start, s_end))
    if quiet:
        return _fail(quiet)
    blocked = hn.precheck(target, can_link=True)
    if blocked:
        return _fail(blocked)

    from main import has_hub_live_session, active_hub_session_for, announce_to_live_session
    # Device, o stanza, con una sessione hub attiva (19.12 D6): l'avviso lo legge Gemini,
    # il peer della sessione lo inoltra all'hub. Gli speaker della stanza sono mutati.
    live = active_hub_session_for(device_id=target.device_id, location_id=target.location_id,
                                  room=target.friendly_name,
                                  media_player_id=None if target.use_internal_speaker else target.output_speaker)
    if live is not None:
        if await announce_to_live_session(live, text, urgent=req.urgent):
            logger.info(f"notify_device {label} da {source}: consegnato alla sessione live {live.hub_call_id}")
            try:
                log_event("NOTIFY", f"{source} → sessione live {live.hub_call_id}: {text[:80]}")
            except Exception:
                pass
            return NotifyDeviceResponse(delivered=True, audio_path="live_session",
                                        device=target.as_dict())
        return _fail("sessione live in corso, annuncio non inoltrato")
    if has_hub_live_session(target.device_id):
        # Il device e' in full-duplex con Gemini via hub ma il suo peer non conosce gli
        # annunci (niente live_session_active): niente TTS sopra la sessione, Hermes
        # ripiega sul testo.
        return _fail("sessione live in corso sul device")

    async with _notify_lock(target.device_id):
        if target.use_internal_speaker:
            from internal_tts import speak_to_device
            from ws_audio_handler import notify_tts_done, ensure_device_link
            linked, why = await ensure_device_link(target.device_id)
            if not linked:
                return _fail(why)
            try:
                ok, duration = await speak_to_device(text, target.device_id)
            finally:
                # speak_to_device non chiude il turno (nei turni vocali lo fa
                # deliver_final_response): senza tts_done il device resta in
                # "sto parlando" e non torna in ascolto della wake word.
                try:
                    await asyncio.sleep(0.15)   # flush del buffer DMA, come nella catena vocale
                    await notify_tts_done(target.device_id)
                except Exception as e:
                    logger.warning(f"notify_device: tts_done fallito per {target.device_id}: {e}")
            if not ok:
                return _fail("TTS sul device fallito")
        else:
            from integrations import speak, speak_with_sound
            try:
                if sound:
                    ok, detail = await speak_with_sound(text, target.output_speaker, sound, target.location_id)
                else:
                    ok, detail = await speak(text, target.output_speaker, target.location_id)
            except Exception as e:
                ok, detail = False, str(e)
            if not ok:
                return _fail(f"TTS su {target.output_speaker} fallito: {str(detail)[:120]}")
            duration = None

    logger.info(f"notify_device {label} da {source}: consegnato via {target.audio_path}")
    try:
        log_event("NOTIFY", f"{source} → {target.friendly_name}: {text[:80]}")
    except Exception:
        pass
    return NotifyDeviceResponse(delivered=True, audio_path=target.audio_path,
                                device=target.as_dict(),
                                duration_s=round(duration, 1) if duration else None)


@router.get("/voice_devices")
async def tool_voice_devices(
    location_id: Optional[str] = None,
    _: None = Depends(verify_ai_agent_token)
):
    """Elenco dei device vocali configurati, con uscita audio e stato di
    connessione: serve a Hermes per risolvere "l'Atom di casa", "la cameretta"."""
    import hermes_notify as hn
    from database import get_all_voice_devices
    from ws_audio_handler import get_connected_devices

    connected = {str(c).upper().strip() for c in await get_connected_devices()}
    out = []
    for dev in get_all_voice_devices():
        if not dev.friendly_name or not dev.enabled:
            continue
        if location_id and (dev.location_id or "").lower() != location_id.strip().lower():
            continue
        out.append(hn._target(dev, connected).as_dict())
    return {"devices": out}
