"""
JARVIS Home Assistant Entity Sync
- Sincronizza entity da Home Assistant al database JARVIS
- Fetch via HA REST API (states) + WebSocket API (registries)
- Parse friendly_name, entity_id, area, device_class
- Import nel database con mapping automatico
"""

import logging
import re
import json
from typing import Dict, List, Optional, Tuple
from dataclasses import dataclass

import aiohttp

logger = logging.getLogger("JARVIS_HA_SYNC")


@dataclass
class HAEntity:
    """Rappresenta un'entity Home Assistant."""
    entity_id: str
    friendly_name: str
    domain: str  # light, switch, media_player, etc.
    area_id: Optional[str] = None
    area_name: Optional[str] = None
    device_class: Optional[str] = None
    device_name: Optional[str] = None
    state: Optional[str] = None
    entity_category: Optional[str] = None  # "config"/"diagnostic" = impostazioni del device
    platform: Optional[str] = None  # integrazione HA (smartthings, samsungtv, dlna_dmr...)
    hidden_default: bool = False  # entra nascosta (es. doppione DLNA tenuto solo per le proiezioni)

    def to_dict(self) -> dict:
        return {
            "entity_id": self.entity_id,
            "friendly_name": self.friendly_name,
            "domain": self.domain,
            "area_id": self.area_id,
            "area_name": self.area_name,
            "device_class": self.device_class,
            "device_name": self.device_name,
            "state": self.state
        }


# Entity types che ci interessano per JARVIS
SUPPORTED_DOMAINS = [
    "light",
    "button",
    "switch",
    "cover",
    "climate",
    "media_player",
    "camera",
    "lock",
    "fan",
    "vacuum",
    "humidifier",
    "remote",
    "sensor",
    "binary_sensor",
    "alarm_control_panel",
    "scene",
    "script",
    "automation",
    "input_boolean",
    "input_number",
    "input_select",
]


async def fetch_ha_states(hass_url: str, hass_token: str) -> List[dict]:
    """
    Fetch tutti gli states da Home Assistant.

    Returns:
        Lista di state objects da HA API
    """
    url = f"{hass_url.rstrip('/')}/api/states"
    headers = {
        "Authorization": f"Bearer {hass_token}",
        "Content-Type": "application/json"
    }

    try:
        async with aiohttp.ClientSession() as session:
            async with session.get(url, headers=headers, timeout=30) as resp:
                if resp.status == 200:
                    return await resp.json()
                else:
                    error = await resp.text()
                    logger.error(f"HA API error: {resp.status} - {error}")
                    return []
    except Exception as e:
        logger.error(f"Failed to fetch HA states: {e}")
        return []


async def _ha_ws_command(ws, msg_id: int, msg_type: str) -> Optional[list]:
    """
    Invia un comando WebSocket a HA e ritorna il risultato.

    Args:
        ws: WebSocket connection aiohttp
        msg_id: ID messaggio incrementale
        msg_type: Tipo comando (es. "config/area_registry/list")

    Returns:
        Lista risultati o None in caso di errore
    """
    await ws.send_json({"id": msg_id, "type": msg_type})
    resp = await ws.receive_json()
    if resp.get("success"):
        return resp.get("result", [])
    else:
        logger.warning(f"WS command '{msg_type}' failed: {resp.get('error', {}).get('message', 'unknown')}")
        return None


async def fetch_ha_registries(
    hass_url: str, hass_token: str
) -> Tuple[Dict[str, str], Dict[str, dict], Dict[str, dict]]:
    """
    Fetch area, entity e device registry da HA via WebSocket API.

    Le registry REST API (/api/config/*/list) non esistono nella maggior
    parte delle versioni HA. L'unico modo per accedere a queste info è
    il WebSocket API.

    Returns:
        Tuple di (areas, entity_registry, device_registry):
        - areas: Dict area_id → area_name
        - entity_registry: Dict entity_id → {area_id, device_id, ...}
        - device_registry: Dict device_id → {area_id, name, ...}
    """
    areas: Dict[str, str] = {}
    entity_registry: Dict[str, dict] = {}
    device_registry: Dict[str, dict] = {}

    # Costruisci URL WebSocket da URL HTTP
    ws_url = hass_url.rstrip("/")
    ws_url = ws_url.replace("https://", "wss://").replace("http://", "ws://")
    ws_url += "/api/websocket"

    try:
        async with aiohttp.ClientSession() as session:
            async with session.ws_connect(ws_url, timeout=30) as ws:
                # Step 1: Ricevi auth_required
                auth_req = await ws.receive_json()
                if auth_req.get("type") != "auth_required":
                    logger.error(f"Unexpected WS message: {auth_req}")
                    return areas, entity_registry, device_registry

                # Step 2: Autenticazione
                await ws.send_json({
                    "type": "auth",
                    "access_token": hass_token
                })

                auth_resp = await ws.receive_json()
                if auth_resp.get("type") != "auth_ok":
                    logger.error(f"WS auth failed: {auth_resp}")
                    return areas, entity_registry, device_registry

                logger.info(f"WS connected to HA v{auth_resp.get('ha_version', '?')}")

                # Step 3: Fetch area registry
                area_list = await _ha_ws_command(ws, 1, "config/area_registry/list")
                if area_list:
                    areas = {a["area_id"]: a["name"] for a in area_list}
                    logger.info(f"WS: fetched {len(areas)} areas")

                # Step 4: Fetch entity registry
                entity_list = await _ha_ws_command(ws, 2, "config/entity_registry/list")
                if entity_list:
                    entity_registry = {e["entity_id"]: e for e in entity_list}
                    logger.info(f"WS: fetched {len(entity_registry)} entity registry entries")

                # Step 5: Fetch device registry
                device_list = await _ha_ws_command(ws, 3, "config/device_registry/list")
                if device_list:
                    device_registry = {d["id"]: d for d in device_list}
                    logger.info(f"WS: fetched {len(device_registry)} device registry entries")

    except aiohttp.WSServerHandshakeError as e:
        logger.error(f"WS handshake failed (check SSL/URL): {e}")
    except Exception as e:
        logger.error(f"Failed to fetch HA registries via WebSocket: {e}")

    return areas, entity_registry, device_registry


async def sync_entities_from_ha(
    location_id: str,
    hass_url: str,
    hass_token: str,
    entity_types: List[str] = None,
    overwrite_existing: bool = False,
    replace_all: bool = False,
    min_ratio: float = 0.8,
) -> Tuple[int, int, List[str]]:
    """
    Sincronizza le entity da Home Assistant al database JARVIS.

    Args:
        location_id: ID della location JARVIS
        hass_url: URL Home Assistant
        hass_token: Token HA
        entity_types: Lista domini da sincronizzare (default: tutti supportati)
        overwrite_existing: Se True, sovrascrive entity_id esistenti
        replace_all: Se True, sostituisce la mappa dei domini sincronizzati nella
            STESSA transazione degli insert: chi legge vede la mappa vecchia fino al
            commit, e se HA risponde a meta' non si cancella niente.
        min_ratio: con replace_all, se HA restituisce meno di questa frazione delle
            entity gia' in mappa la sync si ferma: e' HA che sta ripartendo (le
            integrazioni caricano una alla volta), non entity davvero sparite.

    Returns:
        Tuple[added, updated, errors]
    """
    from database import (
        _get_conn, resolve_entity_id, update_entity_id,
        get_hierarchy_mapping
    )

    domains = entity_types or SUPPORTED_DOMAINS
    added = 0
    updated = 0
    skipped = 0
    errors = []

    # Carica gerarchia personalizzata (se importata)
    hierarchy = get_hierarchy_mapping(location_id)
    has_hierarchy = bool(hierarchy)
    # Indice normalizzato: accetta sia gli area_id slug che i nomi visualizzati.
    hierarchy_norm = {_norm_area_key(k): v for k, v in hierarchy.items()}
    unmatched_areas = set()
    if has_hierarchy:
        logger.info(f"Using custom hierarchy with {len(hierarchy)} area mappings")

    # Fetch dati da HA
    logger.info(f"Syncing entities from HA for location {location_id}")

    states = await fetch_ha_states(hass_url, hass_token)
    if not states:
        return 0, 0, ["Failed to fetch states from Home Assistant"]

    # Fetch registries via WebSocket (REST API non disponibile)
    areas, entity_registry, device_registry = await fetch_ha_registries(hass_url, hass_token)

    logger.info(f"Fetched {len(states)} states, {len(areas)} areas, "
                f"{len(entity_registry)} entity registry entries, "
                f"{len(device_registry)} device registry entries")

    # Parse entities
    ha_entities = []
    disabled_count = 0
    for state in states:
        entity_id = state.get("entity_id", "")
        domain = entity_id.split(".")[0] if "." in entity_id else ""

        if domain not in domains:
            continue

        attributes = state.get("attributes", {})
        friendly_name = attributes.get("friendly_name", entity_id)

        # Trova area_id e device_name
        area_id = None
        area_name = None
        device_name = None
        entity_category = None
        platform = None

        # Prima prova dall'entity registry
        if entity_id in entity_registry:
            reg_entry = entity_registry[entity_id]

            # Salta entity disabilitate o nascoste (es. switch rimpiazzati da switch_as_x)
            if reg_entry.get("disabled_by") or reg_entry.get("hidden_by"):
                disabled_count += 1
                continue

            area_id = reg_entry.get("area_id")
            entity_category = reg_entry.get("entity_category")
            platform = reg_entry.get("platform")
            device_id_ref = reg_entry.get("device_id")

            # Se ha un device, recupera device_name e area_id (se mancante)
            if device_id_ref and device_id_ref in device_registry:
                device = device_registry[device_id_ref]
                device_name = device.get("name_by_user") or device.get("name")
                if not area_id:
                    area_id = device.get("area_id")

        # Converti area_id in area_name
        if area_id and area_id in areas:
            area_name = areas[area_id]

        ha_entities.append(HAEntity(
            entity_id=entity_id,
            friendly_name=friendly_name,
            domain=domain,
            area_id=area_id,
            area_name=area_name,
            device_class=attributes.get("device_class"),
            device_name=device_name,
            state=state.get("state"),
            entity_category=entity_category,
            platform=platform,
        ))

    logger.info(f"Parsed {len(ha_entities)} relevant entities ({disabled_count} disabled skipped)")

    # Import nel database
    conn = _get_conn()
    c = conn.cursor()

    if replace_all:
        dom_list = list(domains)
        ph = ",".join("?" for _ in dom_list)
        c.execute(f"SELECT COUNT(*) FROM entity_maps WHERE location_id = ? AND entity_type IN ({ph})",
                  [location_id] + dom_list)
        before = c.fetchone()[0]
        if before and len(ha_entities) < before * min_ratio:
            conn.close()
            msg = (f"HA ha restituito {len(ha_entities)} entity contro le {before} in mappa: "
                   f"sembra in avvio, sync annullata (mappa invariata)")
            logger.warning(f"[{location_id}] {msg}")
            return 0, 0, [msg]
        if before and not areas:
            conn.close()
            msg = "HA non ha restituito le aree: sync annullata (mappa invariata)"
            logger.warning(f"[{location_id}] {msg}")
            return 0, 0, [msg]
        c.execute(f"DELETE FROM entity_maps WHERE location_id = ? AND entity_type IN ({ph})",
                  [location_id] + dom_list)
        ha_entities = _dedupe_same_name(ha_entities)

    for entity in ha_entities:
        try:
            # Determina room = area HA (area_name)
            ha_area_key = entity.area_id or ""
            room = entity.area_name or "Sconosciuto"

            if has_hierarchy:
                # Match sull'area_id, poi normalizzato, poi sul nome visualizzato:
                # la gerarchia puo' essere stata scritta in entrambe le forme.
                hier = hierarchy.get(ha_area_key) if ha_area_key else None
                if not hier:
                    for candidate in (ha_area_key, entity.area_name):
                        key = _norm_area_key(candidate)
                        if key and key in hierarchy_norm:
                            hier = hierarchy_norm[key]
                            break

                if hier:
                    zone = hier["zone"]    # floor_name (Piano 1, etc.)
                    area = hier["area"]    # zone_name (Zona Giorno, etc.)
                else:
                    # Entity in un'area HA non presente nella gerarchia
                    zone = "Non classificato"
                    area = "Non classificato"
                    if ha_area_key or entity.area_name:
                        unmatched_areas.add(entity.area_name or ha_area_key)
            else:
                # Nessuna gerarchia → usa inferenza automatica
                zone = _infer_zone(entity)
                area = room

            # Controlla se esiste già — usa entity_id come chiave primaria
            existing = None
            if entity.entity_id:
                c.execute("""
                    SELECT id, entity_id FROM entity_maps
                    WHERE location_id = ? AND entity_id = ?
                """, (location_id, entity.entity_id))
                existing = c.fetchone()

            # Fallback: cerca per friendly_name (per entity senza entity_id).
            # Non con replace_all: la mappa e' appena stata svuotata, il match
            # troverebbe solo un'omonima di questa sync e le sovrascriverebbe l'entity_id.
            if not existing and not replace_all:
                c.execute("""
                    SELECT id, entity_id FROM entity_maps
                    WHERE location_id = ? AND LOWER(entity_name) = LOWER(?)
                    AND entity_type = ?
                """, (location_id, entity.friendly_name, entity.domain))
                existing = c.fetchone()

            if existing:
                # Entity esiste già — aggiorna sempre (room, zone, area, device_name, friendly_name)
                c.execute("""
                    UPDATE entity_maps
                    SET entity_id = ?, entity_name = ?, room = ?, zone = ?, area = ?, device_name = ?
                    WHERE id = ?
                """, (entity.entity_id,
                      _clean_friendly_name(entity.friendly_name, entity.device_name),
                      room, zone, area, entity.device_name, existing['id']))
                updated += 1
            else:
                # Nuova entity. I button entrano visibili solo se sono aperture
                # (apriporta/cancelli): gli altri (riavvii, firmware, preset...)
                # restano fuori dal prompt/resolver ma indicizzati dal semantico.
                _visible = 1 if _default_visible(entity) else 0
                c.execute("""
                    INSERT INTO entity_maps
                    (location_id, zone, area, room, device_name,
                     entity_type, entity_name, entity_id, visible)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, (
                    location_id,
                    zone,
                    area,
                    room,
                    entity.device_name,
                    entity.domain,
                    _clean_friendly_name(entity.friendly_name, entity.device_name),
                    entity.entity_id,
                    _visible
                ))
                added += 1

        except Exception as e:
            errors.append(f"Error importing {entity.entity_id}: {e}")
            logger.warning(f"Error importing {entity.entity_id}: {e}")

    conn.commit()
    conn.close()

    logger.info(f"Sync complete: {added} added, {updated} updated, {len(errors)} errors")
    if unmatched_areas:
        # Senza questo avviso il mismatch e' muto: le entity finiscono in
        # "Non classificato" e sembra un problema di Home Assistant.
        logger.warning(
            f"Hierarchy: {len(unmatched_areas)} aree HA non presenti nella gerarchia "
            f"importata, le loro entity sono finite in 'Non classificato': "
            f"{sorted(unmatched_areas)}"
        )
    return added, updated, errors


# Fra entity omonime dello stesso tipo nella stessa stanza ne resta una sola (la tabella
# ha UNIQUE su stanza+tipo+nome). Prima vinceva l'ultima letta: a Wagmi i TV SmartThings,
# gli unici che accendono il TV da spento, venivano sovrascritti dai samsungtv locali.
_PLATFORM_RANK = {
    "smartthings": 0,
    "samsungtv_smart": 1, "bose": 1, "sonos": 1,
    "alexa_media": 2,
    "samsungtv": 3,
    "cast": 4,
    "music_assistant": 5,
    "dlna_dmr": 6,
}


_CAST_SUFFIX = {"dlna_dmr": "DLNA", "cast": "Chromecast"}
_CAST_RE = re.compile(r"dlna|chromecast")


def _dedupe_same_name(entities: List[HAEntity]) -> List[HAEntity]:
    best: Dict[tuple, HAEntity] = {}
    order: List[tuple] = []
    for e in entities:
        key = (e.domain, (e.area_name or "").lower(),
               _clean_friendly_name(e.friendly_name, e.device_name).lower())
        cur = best.get(key)
        if cur is None:
            best[key] = e
            order.append(key)
            continue
        rank = lambda x: (_PLATFORM_RANK.get(x.platform or "", 3), x.state == "unavailable")
        keep, drop = (e, cur) if rank(e) < rank(cur) else (cur, e)
        best[key] = keep
        suffix = _CAST_SUFFIX.get(drop.platform or "")
        if suffix:
            # Un player DLNA/Chromecast serve alle proiezioni (media_cast cerca "dlna" nel nome):
            # non si scarta, entra nascosto col suffisso, cosi' non e' piu' omonimo.
            renamed = HAEntity(**{**drop.__dict__, "friendly_name": f"{drop.friendly_name} {suffix}",
                                  "hidden_default": True})
            rkey = (key[0], key[1], _clean_friendly_name(renamed.friendly_name, renamed.device_name).lower())
            if rkey not in best:
                best[rkey] = renamed
                order.append(rkey)
                logger.info(f"Omonime '{key[2]}': tengo {keep.entity_id} [{keep.platform}], "
                            f"{drop.entity_id} resta per le proiezioni come '{renamed.friendly_name}' (nascosto)")
                continue
        logger.info(f"Omonime '{key[2]}' ({key[0]}, {key[1] or 'senza area'}): "
                    f"tengo {keep.entity_id} [{keep.platform}], scarto {drop.entity_id} [{drop.platform}]")
    return [best[k] for k in order]


_APERTURE_RE = re.compile(r"unlock|apripor|carrabile|pedonale|cancell")
_DND_RE = re.compile(r"non.disturbare|do.not.disturb|\bdnd\b")


def _default_visible(entity: HAEntity) -> bool:
    """Visibilita' di un'entity che entra in mappa per la prima volta.

    Vale solo per le nuove: per quelle gia' viste decide lo snapshot della sync
    precedente (scelte fatte a mano dal pannello comprese).
    - button: visibili solo le aperture (apriporta/cancelli); riavvii, firmware,
      preset restano fuori dal prompt ma indicizzati dal semantico.
    - impostazioni del device (entity_category config/diagnostic: luminosita'
      adattiva degli Echo, loudness dei Sonos, esclusione zone dell'antifurto...)
      nascoste, tranne il "non disturbare" che a voce serve.
    """
    blob = f"{entity.entity_id} {entity.friendly_name}".lower()
    if entity.hidden_default:
        return False
    if entity.domain == "remote" or entity.entity_id.startswith("script.jarvis_"):
        # telecomandi: li usa il comando "canale successivo" per stanza, non il vocabolario;
        # script.jarvis_*: servizi per l'orchestrator (es. antifurto col PIN), non comandi
        return False
    if entity.domain == "media_player" and entity.platform == "music_assistant":
        # Mirror di Music Assistant (echo_*_2, soundbar_salotto_2...): il device a voce e'
        # gia' l'entita' alexa/bose; la musica li usa per conto suo (music.MUSIC_PLAYERS).
        return False
    if entity.domain == "media_player" and (entity.platform in _CAST_SUFFIX or _CAST_RE.search(blob)):
        # DLNA/Chromecast: doppioni dello stesso TV o soundbar. A voce si comanda l'entita'
        # principale; le proiezioni li trovano lo stesso (media_cast legge anche le nascoste).
        return False
    if entity.domain == "button":
        return bool(_APERTURE_RE.search(blob))
    if entity.entity_category in ("config", "diagnostic"):
        return bool(_DND_RE.search(blob))
    return True


async def resync_location(location_id: str, entity_types: Optional[List[str]] = None,
                          min_ratio: float = 0.8) -> Dict:
    """Risincronizza la mappa di una casa da HA: usata dal pannello e dalla sync automatica.

    Sostituisce la mappa in una transazione sola (vedi replace_all) e conserva le
    visibilita' scelte prima, nascoste E mostrate: senza le seconde un button reso
    visibile a mano (es. le tapparelle "livello predefinito") tornava nascosto a ogni sync.
    """
    from database import (get_location, save_visibility_snapshot,
                          restore_visibility_snapshot)
    loc = get_location(location_id)
    if not loc or not loc.hass_url or not loc.hass_token:
        return {"success": False, "location_id": location_id, "added": 0, "updated": 0,
                "visibility_restored": 0, "errors": ["location senza credenziali HA"]}
    snapshot = save_visibility_snapshot(location_id)
    added, updated, errors = await sync_entities_from_ha(
        location_id=location_id, hass_url=loc.hass_url, hass_token=loc.hass_token,
        entity_types=entity_types, overwrite_existing=True, replace_all=True,
        min_ratio=min_ratio)
    restored = 0
    if added or updated:
        restored = restore_visibility_snapshot(location_id, snapshot)
        try:
            import ai_engines
            ai_engines.invalida_regole_cache(location_id)  # le regole Qwen nominano i bersagli
        except Exception as e:
            logger.warning(f"Invalidazione regole router fallita: {e}")
    return {"success": not errors, "location_id": location_id, "added": added,
            "updated": updated, "visibility_restored": restored,
            "errors": errors or None}


def _norm_area_key(s: Optional[str]) -> str:
    """
    Normalizza una chiave d'area per il match con la gerarchia importata.

    HA usa area_id slugificati ("bagno_grande"), ma una gerarchia scritta a
    mano dall'admin panel usa naturalmente i nomi visualizzati ("Bagno Grande"),
    perche' e' quello che il panel mostra. Senza normalizzare, le aree di una
    sola parola matchavano e tutte le altre finivano zitte in "Non classificato".
    """
    return re.sub(r"[\s_\-]+", "_", (s or "").strip().lower())


def _clean_friendly_name(friendly: str, device_name: Optional[str] = None) -> str:
    """Toglie la ridondanza dai friendly_name che arrivano da Home Assistant.

    HA compone <device> <entity> e quando i due coincidono esce un nome ripetuto:
    'Luce Box Luce Box' (light.luce_box), 'Echo Garage Echo Dot Garage'
    (media_player.echo_dot_garage). Il router se li ritrova nel prompt e nei
    payload. Si collassa SOLO la ripetizione vera: il prefisso device non viene
    tolto in generale, perche' 'Salotto Divano' -> 'Divano' creerebbe ambiguita'
    fra stanze.
    """
    if not friendly:
        return friendly
    parts = friendly.split()
    # 'X Y X Y' -> 'X Y'
    if len(parts) >= 2 and len(parts) % 2 == 0:
        meta = len(parts) // 2
        if [p.lower() for p in parts[:meta]] == [p.lower() for p in parts[meta:]]:
            return " ".join(parts[:meta])
    # '<device> <resto>' dove <resto> contiene gia' tutte le parole del device
    if device_name:
        dev = device_name.split()
        if len(parts) > len(dev) and [p.lower() for p in parts[:len(dev)]] == [d.lower() for d in dev]:
            resto = parts[len(dev):]
            if {d.lower() for d in dev} <= {r.lower() for r in resto}:
                return " ".join(resto)
    return friendly


def _infer_zone(entity: HAEntity) -> str:
    """
    Inferisce la zona basandosi su device_class e domain.
    """
    # Camere di sicurezza
    if entity.domain == "camera":
        if entity.device_class in ["doorbell"]:
            return "Perimetrale"
        return "Interno"

    # Sensori
    if entity.domain == "binary_sensor":
        if entity.device_class in ["door", "window", "motion", "occupancy"]:
            return "Sicurezza"
        return "Sensori"

    if entity.domain == "sensor":
        if entity.device_class in ["temperature", "humidity"]:
            return "Clima"
        return "Sensori"

    # Illuminazione
    if entity.domain == "light":
        return "Illuminazione"

    # Automazione casa
    if entity.domain in ["cover", "lock", "alarm_control_panel"]:
        return "Sicurezza"

    if entity.domain in ["climate", "fan"]:
        return "Clima"

    if entity.domain == "media_player":
        return "Media"

    if entity.domain in ["switch", "scene", "script", "automation"]:
        return "Automazione"

    return "Altro"


async def preview_ha_sync(
    hass_url: str,
    hass_token: str,
    entity_types: List[str] = None
) -> Dict[str, any]:
    """
    Preview di cosa verrebbe sincronizzato (dry-run).

    Returns:
        Dict con statistiche e lista entity
    """
    domains = entity_types or SUPPORTED_DOMAINS

    states = await fetch_ha_states(hass_url, hass_token)
    if not states:
        return {"error": "Failed to fetch states from Home Assistant", "entities": []}

    # Fetch registries via WebSocket (REST API non disponibile)
    areas, entity_registry, device_registry = await fetch_ha_registries(hass_url, hass_token)

    entities_by_domain = {}
    entities_by_area = {}
    entities_list = []
    disabled_count = 0

    for state in states:
        entity_id = state.get("entity_id", "")
        domain = entity_id.split(".")[0] if "." in entity_id else ""

        if domain not in domains:
            continue

        attributes = state.get("attributes", {})
        friendly_name = attributes.get("friendly_name", entity_id)

        # Trova area e device
        area_id = None
        area_name = "Sconosciuto"
        device_name = None

        if entity_id in entity_registry:
            reg_entry = entity_registry[entity_id]

            # Salta entity disabilitate o nascoste (es. switch rimpiazzati da switch_as_x)
            if reg_entry.get("disabled_by") or reg_entry.get("hidden_by"):
                disabled_count += 1
                continue

            area_id = reg_entry.get("area_id")
            device_id_ref = reg_entry.get("device_id")

            if device_id_ref and device_id_ref in device_registry:
                device = device_registry[device_id_ref]
                device_name = device.get("name_by_user") or device.get("name")
                if not area_id:
                    area_id = device.get("area_id")

        if area_id and area_id in areas:
            area_name = areas[area_id]

        # Conteggi
        entities_by_domain[domain] = entities_by_domain.get(domain, 0) + 1
        entities_by_area[area_name] = entities_by_area.get(area_name, 0) + 1

        entities_list.append({
            "entity_id": entity_id,
            "friendly_name": friendly_name,
            "domain": domain,
            "area": area_name,
            "device": device_name,
            "state": state.get("state")
        })

    return {
        "total": len(entities_list),
        "disabled_skipped": disabled_count,
        "by_domain": entities_by_domain,
        "by_area": entities_by_area,
        "areas_found": list(set(a for a in entities_by_area.keys() if a != "Sconosciuto")),
        "entities": entities_list
    }


async def get_ha_media_players(hass_url: str, hass_token: str) -> List[dict]:
    """
    Ritorna lista media_player per selezione speaker output.
    Utile per configurazione voice devices.
    """
    states = await fetch_ha_states(hass_url, hass_token)

    media_players = []
    for state in states:
        entity_id = state.get("entity_id", "")
        if not entity_id.startswith("media_player."):
            continue

        attributes = state.get("attributes", {})
        media_players.append({
            "entity_id": entity_id,
            "friendly_name": attributes.get("friendly_name", entity_id),
            "device_class": attributes.get("device_class"),
            "supported_features": attributes.get("supported_features", 0),
            "state": state.get("state")
        })

    return media_players
