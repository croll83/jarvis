"""
JARVIS Security Levels (L1-L4)

Channel-based security model for home automation actions.
Prevents prompt injection attacks via untrusted channels (email, etc.)
while keeping voice commands fully trusted (certified by Resemblyzer).

All mappings are configurable via database (admin dashboard).
"""

import logging
from enum import IntEnum
from typing import Any, Dict, Optional, Tuple

logger = logging.getLogger("JARVIS_SECURITY")


class SecurityLevel(IntEnum):
    """Security levels for home automation actions."""

    L1_SAFE = 1  # lights, sensors, volume, input_boolean, reads
    L2_SENSITIVE = 2  # covers, climate, fan
    L3_PROTECTED = 3  # locks, alarm, cameras
    L4_BLOCKED = 4  # always blocked from non-trusted sources


# ═══════════════════════════════════════════════════════════════════════════════
# DEFAULT DOMAIN → SECURITY LEVEL MAPPING
# ═══════════════════════════════════════════════════════════════════════════════
# Overrideable via DB table `security_domain_levels`

DEFAULT_DOMAIN_LEVELS: Dict[str, SecurityLevel] = {
    # L1 — Safe: low-risk, reversible actions
    "light": SecurityLevel.L1_SAFE,
    "switch": SecurityLevel.L1_SAFE,
    "sensor": SecurityLevel.L1_SAFE,
    "binary_sensor": SecurityLevel.L1_SAFE,
    "media_player": SecurityLevel.L1_SAFE,
    "input_boolean": SecurityLevel.L1_SAFE,
    "input_number": SecurityLevel.L1_SAFE,
    "input_select": SecurityLevel.L1_SAFE,
    "input_text": SecurityLevel.L1_SAFE,
    "scene": SecurityLevel.L1_SAFE,
    "script": SecurityLevel.L1_SAFE,
    "automation": SecurityLevel.L1_SAFE,
    "button": SecurityLevel.L1_SAFE,
    "number": SecurityLevel.L1_SAFE,
    "select": SecurityLevel.L1_SAFE,
    # L2 — Sensitive: physical actuators, comfort systems
    "cover": SecurityLevel.L2_SENSITIVE,
    "climate": SecurityLevel.L2_SENSITIVE,
    "fan": SecurityLevel.L2_SENSITIVE,
    "humidifier": SecurityLevel.L2_SENSITIVE,
    "water_heater": SecurityLevel.L2_SENSITIVE,
    "valve": SecurityLevel.L2_SENSITIVE,
    # L3 — Protected: security-critical
    "lock": SecurityLevel.L3_PROTECTED,
    "alarm_control_panel": SecurityLevel.L3_PROTECTED,
    "camera": SecurityLevel.L3_PROTECTED,
    "siren": SecurityLevel.L3_PROTECTED,
    # L4 — Blocked: never auto-allowed
    # (no default domains — L4 is for channel-based blocking)
}

# ═══════════════════════════════════════════════════════════════════════════════
# ENTITY-LEVEL OVERRIDES (prefix match on entity_id)
# ═══════════════════════════════════════════════════════════════════════════════
# Alcune entità sono più critiche del loro dominio: gli apricancello BTicino sono
# `button` (L1) ma aprono gli accessi fisici di casa → livello da serratura (L3),
# così da hermes/agent (L2) serve l'approvazione sul bot, come per i lock.

ENTITY_LEVEL_OVERRIDES: Dict[str, SecurityLevel] = {
    # Accessi fisici, decisione di Marco del 14/12/2026: tutto cio' che apre porte, cancelli,
    # portoni e garage (e l'antifurto) e' L3 con conferma su ogni canale (vedi ACCESS_PREFIXES
    # e CHANNELS_WITHOUT_CONFIRMATION piu' sotto). Censimento fatto in sola lettura
    # sulle due case il 14/12/2026; le serrature (`lock`) e le centrali sono gia' L3 per dominio.
    # Apriporta del videocitofono BTicino: Wagmi door_1 Pedonale, door_2 Carrabile;
    # Albani door_1 Via Albani, door_2 Via Madruzzo, door_3 Scala B.
    "button.bticino_hometouch_unlock": SecurityLevel.L3_PROTECTED,
    # Porta Box di Albani (Meross MSG100, cover con device_class garage): il dominio cover e' L2.
    "cover.smart_garage_door_": SecurityLevel.L3_PROTECTED,
    # Nomi con cui nascerebbe un nuovo cancello, portone o garage motorizzato. Non toccano le
    # tapparelle: `cover.tapparella_porta_cucina` non comincia per `cover.porta`.
    "cover.cancello": SecurityLevel.L3_PROTECTED,
    "cover.portone": SecurityLevel.L3_PROTECTED,
    "cover.garage": SecurityLevel.L3_PROTECTED,
    # Scenario Rientro a casa di Wagmi: lo script fa automation.trigger sull'automazione omonima,
    # che come ultima azione preme l'apriporta del Carrabile (bticino_hometouch_unlock_door_2).
    "script.rientro_a_casa": SecurityLevel.L3_PROTECTED,
    "automation.rientro_a_casa": SecurityLevel.L3_PROTECTED,
    # Decisi da Marco il 12/11/2026: muovere per errore una tapparella o aprire le lame
    # mentre piove fa danni, quindi conferma anche se il dominio cover/button e' piu' basso.
    "cover.lame": SecurityLevel.L3_PROTECTED,  # lame Veranda e Pergotenda (cover.lame, lame_destro/sinistro)
    "script.lamelle_": SecurityLevel.L3_PROTECTED,  # script che inclinano le lame (Wagmi)
    # inserisce/disinserisce la centrale col PIN tenuto in HA (funzioni_casa)
    "script.jarvis_antifurto": SecurityLevel.L3_PROTECTED,
    "button.tapparella_": SecurityLevel.L3_PROTECTED,  # "livello predefinito" Cherubini (Wagmi)
    # Esclusione zone dell'antifurto: nascoste dal router, ma escluderne una apre un buco.
    "switch.impianti_antifurto_bticino_": SecurityLevel.L3_PROTECTED,  # Wagmi, 14 zone
    # Albani: bypass delle zone della Ksenia (Blindata, Finestre, IR sala/cucina/camere).
    "switch.bt_4200_16ip_": SecurityLevel.L3_PROTECTED,
    # Ventilazione di Wagmi: TUTTI gli script chiamano ventilazione_antifurto_sospendi (che puo'
    # disinserire la centrale) e poi _ripristina; apri preme anche i button.tapparella_* (L3).
    # Letti con script/config il 14/12/2026: antifurto_sospendi, antifurto_ripristina, apri,
    # chiudi, test_antifurto. Le automazioni di apertura e chiusura lanciano apri e chiudi
    # (anche chiusura_serale_di_sicurezza). I prefissi non seguono le chiamate tra script:
    # chi aggiunge uno script che ne chiama uno L3 deve aggiungerlo qui.
    "script.ventilazione_": SecurityLevel.L3_PROTECTED,
    "automation.ventilazione_apertura": SecurityLevel.L3_PROTECTED,
    "automation.ventilazione_chiusura": SecurityLevel.L3_PROTECTED,
    # Privacy telecamere: ad Albani disinserisce alarm_control_panel.blink_bridge, a Wagmi
    # spegne il rilevamento delle camera.wagmi_* (dominio camera, L3). Stesso entity_id nelle
    # due case, l'override vale per entrambe.
    "script.privacy_telecamere": SecurityLevel.L3_PROTECTED,
}

# Antifurto, zone, ventilazione (che sospende la centrale) e privacy telecamere: nel menu Casa
# degli occhiali (casa_lente.py) non esistono proprio, nemmeno con la conferma e nemmeno se
# qualcuno le scrive nell'export. Fanno parte anche di ACCESS_PREFIXES, qui sotto.
MAI_DALLA_LENTE: Tuple[str, ...] = (
    "script.jarvis_antifurto",
    "switch.impianti_antifurto_bticino_",
    "switch.bt_4200_16ip_",
    "script.ventilazione_",
    "automation.ventilazione_apertura",
    "automation.ventilazione_chiusura",
    "script.privacy_telecamere",
)

# Accessi fisici e antifurto (decisione di Marco del 14/12/2026): conferma su OGNI canale.
# Sottoinsieme degli override qui sopra, piu' i domini lock e alarm_control_panel. Le lame e
# le tapparelle (L3 dal 12/11) non ne fanno parte: restano come decise il 25/10.
ACCESS_PREFIXES: Tuple[str, ...] = (
    "button.bticino_hometouch_unlock",
    "cover.smart_garage_door_",
    "cover.cancello",
    "cover.portone",
    "cover.garage",
    "script.rientro_a_casa",
    "automation.rientro_a_casa",
) + MAI_DALLA_LENTE
ACCESS_DOMAINS = frozenset({"lock", "alarm_control_panel"})

# Canali con tetto L3 che non hanno una conferma propria: un'azione L3 li' partirebbe subito.
# La voce chiede "confermi?", voice_live manda needs_confirmation alla lente o alla chiamata;
# questi no. Per gli accessi fisici il loro tetto scende a L2, cosi' passano dall'approvazione
# sul bot JARVIS (lo stesso ramo di api_tools e cron).
CHANNELS_WITHOUT_CONFIRMATION = frozenset(
    {"telegram", "ai_agent_telegram", "ai_agent_whatsapp", "ai_agent_app"})


def is_physical_access(domain: Optional[str], entity_id: Optional[str]) -> bool:
    """True per porte, cancelli, garage, serrature e antifurto (conferma su ogni canale)."""
    if domain in ACCESS_DOMAINS:
        return True
    return bool(entity_id) and str(entity_id).startswith(ACCESS_PREFIXES)


def get_entity_level_override(entity_id: Optional[str]) -> Optional[SecurityLevel]:
    """Livello di sicurezza per entità specifica (match per prefisso), se definito."""
    if not entity_id:
        return None
    for prefix, level in ENTITY_LEVEL_OVERRIDES.items():
        if entity_id.startswith(prefix):
            return level
    return None


# ═══════════════════════════════════════════════════════════════════════════════
# CHANNEL → MAX SECURITY LEVEL MAPPING
# ═══════════════════════════════════════════════════════════════════════════════
# Each channel has a maximum security level it can execute.
# Voice (Resemblyzer-certified) is fully trusted.
# Email/unknown sources are always blocked.
#
# Channels of AI Agent (Hermes) requests are stamped by code, not chosen by the model: the
# hermes-jarvis plugin `orchestrator-channel` rewrites `source_channel` with the real origin of the
# turn (Telegram, WhatsApp, cron, voice-live-hub, or `untrusted` when the turn read web/email
# content). Table decided by Marco on 2026-10-25.

DEFAULT_CHANNEL_PERMISSIONS: Dict[str, SecurityLevel] = {
    "voice": SecurityLevel.L3_PROTECTED,  # Resemblyzer verified — fully trusted
    "telegram": SecurityLevel.L3_PROTECTED,  # Direct JARVIS bot — trusted (owner only)
    "ai_agent_telegram": SecurityLevel.L3_PROTECTED,  # Telegram via AI Agent (owner-only bots)
    "ai_agent_whatsapp": SecurityLevel.L3_PROTECTED,  # WhatsApp via AI Agent (allowlisted numbers)
    "ai_agent_app": SecurityLevel.L3_PROTECTED,  # Mac/desktop app — configurable as trusted
    "voice_live": SecurityLevel.L3_PROTECTED,  # voice-live-hub (Gemini Live): L3 only after a spoken yes
    "api_tools": SecurityLevel.L2_SENSITIVE,  # Direct API tool calls (default when no channel is given)
    "cron": SecurityLevel.L2_SENSITIVE,  # Scheduled jobs of the AI Agent: nobody is there to watch
    "untrusted": SecurityLevel.L4_BLOCKED,  # Turn that read external content (web, email): no access
    "email": SecurityLevel.L4_BLOCKED,  # Always blocked for home control
    "unknown": SecurityLevel.L4_BLOCKED,  # Unknown sources — blocked
}


def get_domain_level(
    domain: str, db_overrides: Optional[Dict[str, int]] = None
) -> SecurityLevel:
    """
    Get the security level for a Home Assistant domain.

    Args:
        domain: HA domain (e.g., "light", "lock", "cover")
        db_overrides: Optional dict of domain→level from database

    Returns:
        SecurityLevel for the domain
    """
    # Check DB overrides first
    if db_overrides and domain in db_overrides:
        try:
            return SecurityLevel(db_overrides[domain])
        except ValueError:
            logger.warning(
                f"Invalid security level {db_overrides[domain]} for domain {domain}"
            )

    # Fall back to defaults
    return DEFAULT_DOMAIN_LEVELS.get(domain, SecurityLevel.L2_SENSITIVE)


def get_channel_permission(
    channel: str, db_overrides: Optional[Dict[str, int]] = None
) -> SecurityLevel:
    """
    Get the maximum security level a channel can execute.

    Args:
        channel: Source channel (e.g., "voice", "ai_agent_telegram", "email")
        db_overrides: Optional dict of channel→level from database

    Returns:
        Maximum SecurityLevel the channel is allowed to execute
    """
    # Check DB overrides first
    if db_overrides and channel in db_overrides:
        try:
            return SecurityLevel(db_overrides[channel])
        except ValueError:
            logger.warning(
                f"Invalid channel permission {db_overrides[channel]} for channel {channel}"
            )

    # Fall back to defaults
    return DEFAULT_CHANNEL_PERMISSIONS.get(channel, SecurityLevel.L4_BLOCKED)


def check_security(
    domain: str,
    service: str,
    source_channel: str,
    entity_id: Optional[str] = None,
    db_domain_overrides: Optional[Dict[str, int]] = None,
    db_channel_overrides: Optional[Dict[str, int]] = None,
) -> Tuple[bool, str, SecurityLevel, SecurityLevel]:
    """
    Check if an action is allowed based on security levels.

    Args:
        domain: HA domain (e.g., "light", "lock")
        service: HA service (e.g., "turn_on", "lock", "unlock")
        source_channel: Channel the request came from
        entity_id: Optional specific entity for logging
        db_domain_overrides: Optional domain→level overrides from DB
        db_channel_overrides: Optional channel→level overrides from DB

    Returns:
        Tuple of (allowed, reason, domain_level, channel_max_level)
    """
    domain_level = get_domain_level(domain, db_domain_overrides)
    _entity_level = get_entity_level_override(entity_id)
    if _entity_level is not None and _entity_level > domain_level:
        domain_level = _entity_level
    channel_max = get_channel_permission(source_channel, db_channel_overrides)
    if (source_channel in CHANNELS_WITHOUT_CONFIRMATION
            and channel_max >= SecurityLevel.L3_PROTECTED
            and domain_level >= SecurityLevel.L3_PROTECTED
            and is_physical_access(domain, entity_id)):
        channel_max = SecurityLevel.L2_SENSITIVE

    entity_str = f" ({entity_id})" if entity_id else ""

    # L4 sources are always blocked
    if channel_max == SecurityLevel.L4_BLOCKED:
        reason = (
            f"BLOCKED: Channel '{source_channel}' is not authorized for home control. "
            f"Action {domain}.{service}{entity_str} denied."
        )
        logger.warning(f"L4 BLOCK: {reason}")
        return False, reason, domain_level, channel_max

    # Check if the action's security level exceeds the channel's permission
    if domain_level > channel_max:
        if domain_level == SecurityLevel.L3_PROTECTED:
            reason = (
                f"APPROVAL_REQUIRED: Action {domain}.{service}{entity_str} requires L3 approval. "
                f"Channel '{source_channel}' max level is L{channel_max.value}. "
                f"Confirmation will be sent via JARVIS approval bot."
            )
            logger.info(f"L3 approval needed: {reason}")
            return False, reason, domain_level, channel_max
        else:
            reason = (
                f"DENIED: Action {domain}.{service}{entity_str} requires L{domain_level.value} "
                f"but channel '{source_channel}' only allows up to L{channel_max.value}."
            )
            logger.warning(f"Security denied: {reason}")
            return False, reason, domain_level, channel_max

    # Action is allowed
    reason = (
        f"ALLOWED: {domain}.{service}{entity_str} (L{domain_level.value}) "
        f"via {source_channel} (max L{channel_max.value})"
    )
    logger.debug(reason)
    return True, reason, domain_level, channel_max


def needs_approval(
    domain: str,
    source_channel: str,
    db_domain_overrides: Optional[Dict[str, int]] = None,
    db_channel_overrides: Optional[Dict[str, int]] = None,
) -> bool:
    """
    Quick check: does this action need L3 approval?

    Returns True if the domain requires a higher security level than the channel provides.
    """
    domain_level = get_domain_level(domain, db_domain_overrides)
    channel_max = get_channel_permission(source_channel, db_channel_overrides)
    return domain_level > channel_max and domain_level == SecurityLevel.L3_PROTECTED


def get_security_summary() -> Dict[str, Any]:
    """
    Get a summary of the security configuration for the admin dashboard.
    """
    return {
        "levels": {
            "L1_SAFE": {
                "description": "Luci, sensori, volume, input, scene",
                "domains": [
                    d
                    for d, l in DEFAULT_DOMAIN_LEVELS.items()
                    if l == SecurityLevel.L1_SAFE
                ],
            },
            "L2_SENSITIVE": {
                "description": "Tapparelle, clima, ventilatori",
                "domains": [
                    d
                    for d, l in DEFAULT_DOMAIN_LEVELS.items()
                    if l == SecurityLevel.L2_SENSITIVE
                ],
            },
            "L3_PROTECTED": {
                "description": "Serrature, allarme, telecamere",
                "domains": [
                    d
                    for d, l in DEFAULT_DOMAIN_LEVELS.items()
                    if l == SecurityLevel.L3_PROTECTED
                ],
            },
            "L4_BLOCKED": {
                "description": "Sempre bloccato da fonti non trusted",
                "domains": [],
            },
        },
        "channels": {
            name: {
                "max_level": f"L{level.value}",
                "description": _channel_description(name),
            }
            for name, level in DEFAULT_CHANNEL_PERMISSIONS.items()
        },
    }


def _channel_description(channel: str) -> str:
    """Human-readable channel descriptions."""
    descriptions = {
        "voice": "Comandi vocali (certificati da Resemblyzer) — completamente trusted",
        "telegram": "Bot JARVIS diretto — L1-L3, porte e antifurto con approvazione sul bot",
        "ai_agent_telegram": "Telegram via AI Agent — L1-L3, porte e antifurto con approvazione (canale timbrato dal plugin Hermes)",
        "ai_agent_whatsapp": "WhatsApp via AI Agent — L1-L3, porte e antifurto con approvazione (canale timbrato dal plugin Hermes)",
        "ai_agent_app": "App Mac/desktop AI Agent — L1-L3, porte e antifurto con approvazione",
        "voice_live": "Chiamate vocali live (voice-live-hub) — L3 solo dopo conferma vocale",
        "api_tools": "Chiamate API dirette da AI Agent — L1-L2",
        "cron": "Job pianificati dell'AI Agent — L1-L2",
        "untrusted": "Turno che ha letto contenuto esterno (web, email) — bloccato",
        "email": "Email — sempre bloccato per controllo domotica",
        "unknown": "Fonte sconosciuta — sempre bloccato",
    }
    return descriptions.get(channel, "Canale non riconosciuto")
