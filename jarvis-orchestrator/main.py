"""
JARVIS Core Orchestrator
- Voice command processing con speaker identification
- Weighted memory context (differenziato per router vs reasoning)
- Intent routing con fallback a AI Agent per comandi avanzati
"""

from ai_agent_routing import RoutingError, select_target
import asyncio
import json
import os
import struct
import time
import re
import uuid
import logging
from datetime import datetime
import zoneinfo
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
from typing import Dict, Optional, List, Tuple

from fastapi import FastAPI, Request, UploadFile, File, Form, Query, WebSocket
from fastapi.responses import JSONResponse
import uvicorn

# Import moduli JARVIS
import config
from database import (
    init_db, smart_cache, log_event,
    save_chat_message, update_chat_meta, get_recent_turns, get_last_exchange, format_recent_turns_for_llm,
    save_last_action, get_last_action,
    save_action, get_action, delete_action, cleanup_old_actions,
    set_user_preference, get_user_preference, set_global_preference, get_global_preference,
    get_audit_summary, save_telegram_stream,
    get_telegram_stream, clear_telegram_stream,
    get_user_by_name, get_user_by_id, User,
    # Multi-location
    get_all_locations, get_location, get_user_location, set_user_location, clear_user_location,
    # Telegram auth
    get_user_by_telegram_id, is_telegram_authorized,
    # Default location (runtime from DB)
    get_default_location_id,
    # Routing continuity
    save_last_intent, get_last_intent,
)
from integrations import (
    call_hass_service, call_hass_service_bulk, speak, send_telegram, edit_telegram,
    send_telegram_approval, send_exec_approval, denoise_audio, transcribe_audio,
    quick_feedback, speak_with_sound, play_feedback_sound,
    SttResult, STT_NO_SPEECH, STT_WRONG_LANGUAGE, STT_UNAVAILABLE,
)
from ai_engines import (
    is_safe, get_routing, get_quick_response, pre_route,
    normalize_stt_text,
    is_ai_agent_intent,
    is_dirty_audio,
    is_image_generation_intent
)
from security import SecurityManager, should_require_approval, get_approval_priority
from security_levels import check_security, needs_approval as needs_l3_approval, SecurityLevel, get_security_summary
from tools_api import router as tools_router
from glasses_show_api import router as glasses_show_router
from casa_api import router as casa_router
from voice_recognition import voice_recognizer, get_speaker_context
import live_wake
from user_api import router as user_router, web_router
from admin_api import router as admin_router, metrics as admin_metrics
from stt_api import router as stt_router
import tiny_stt
from log_collector import router as log_router, init_log_db, haos_log_puller, log_prune_task
from auth_api import router as auth_router
from device_api import router as device_router, get_device_speaker_config
from speaker_suppress import suppress_speaker, restore_speaker, get_suppressed_speakers
from image_api import router as image_router
from service_status import service_status, ServiceState
from multi_ha import multi_ha
from memory_jobs import memory_scheduler
from location_memory import load_memory_services_from_db
# build_full_context/build_reasoning_context restano in context_builder.py
# per AI Agent reasoning e tools_api — qui non servono più per routing
from proactive import proactive_check_loop
from ws_audio_handler import (
    init_vad, get_active_session_count, get_persistent_connection_count,
    trigger_device_listen, get_connected_devices,
)

# Logging setup
logging.basicConfig(
    level=logging.INFO,
    format='%(asctime)s - %(name)s - %(levelname)s - %(message)s'
)
logger = logging.getLogger("JARVIS_MAIN")

# Filtro per nascondere le richieste frequenti dall'access log di uvicorn
# (device_status polling ogni 2s, heartbeat ogni 5min — inquinano il log)
class _QuietDevicePollingFilter(logging.Filter):
    _QUIET_PATHS = ("/device_status", "/heartbeat", "/room_temperature/", "/ws/audio", "/speaker/volume_change", "/api/admin/logs",
                    "/api/casa/vista")
    def filter(self, record: logging.LogRecord) -> bool:
        msg = record.getMessage()
        return not any(p in msg for p in self._QUIET_PATHS)

logging.getLogger("uvicorn.access").addFilter(_QuietDevicePollingFilter())

# Silenzia client HTTP verbosi (httpx logga ogni request a INFO — pull HAOS spamma)
logging.getLogger("httpx").setLevel(logging.WARNING)
logging.getLogger("httpcore").setLevel(logging.WARNING)

# Tracking stato "speaking" per room (per notificare voice devices)
# Struttura: {"salotto": {"speaking": True, "started_at": timestamp, "device_id": "..."}}
speaking_state: dict = {}
speaking_state_lock = asyncio.Lock()

# Pending exec approvals from AI Agent (approval_id -> full request data)
pending_exec_approvals: dict = {}

# Strong references to background tasks (prevents GC from destroying them)
_background_tasks: set = set()

# Virtual Microphone response store (request_id -> response data, auto-expires)
_vmic_responses: dict = {}


# ===========================================================================
# AI_AGENT GATEWAY OPERATOR (WebSocket client for exec approvals)
# ===========================================================================
# AI Agent gateway broadcasts exec.approval.requested events to connected
# operator clients. We connect as an operator, receive these events, forward
# them to Telegram with inline buttons, and resolve via exec.approval.resolve.
#
# Gateway WS protocol (JSON-RPC style):
#   Request:  {"type":"req", "id":"<uuid>", "method":"<method>", "params":{...}}
#   Response: {"type":"res", "id":"<uuid>", "ok":true, "payload":{...}}
#   Event:    {"type":"event", "event":"<name>", "payload":{...}}

# Reference WS connection that stays open for resolving approvals
_operator_ws = None

async def ai_agent_operator_loop():
    """
    Connects to AI Agent gateway as a WebSocket operator client.
    Listens for exec.approval.requested events and forwards them
    to Telegram with inline buttons via the JARVIS Approval Bot.
    """
    global _operator_ws
    import websockets
    import json as _json

    ws_url = config.AI_AGENT_WS_URL
    token = config.AI_AGENT_TOKEN

    if not ws_url or not token:
        logger.warning("AI_AGENT_WS_URL or AI_AGENT_TOKEN not set, exec approval operator disabled")
        return

    reconnect_delay = 5

    while True:
        try:
            logger.info(f"Connecting to AI Agent gateway WS: {ws_url}")
            async with websockets.connect(
                ws_url,
                ping_interval=30,
                ping_timeout=10,
                close_timeout=5
            ) as ws:
                # ── Step 1: Wait for connect.challenge from gateway ──
                challenge_raw = await asyncio.wait_for(ws.recv(), timeout=10)
                challenge = _json.loads(challenge_raw)
                challenge_nonce = ""
                challenge_ts = 0

                if challenge.get("type") == "event" and challenge.get("event") == "connect.challenge":
                    challenge_nonce = challenge.get("payload", {}).get("nonce", "")
                    challenge_ts = challenge.get("payload", {}).get("ts", 0)
                    logger.info(f"Received connect.challenge nonce={challenge_nonce[:12]}...")
                else:
                    logger.warning(f"Expected connect.challenge, got: {challenge}")

                # ── Step 2: Send connect request with full protocol v3 params ──
                # client.id MUST be one of the gateway whitelist enum values
                # device object is OPTIONAL — we rely on auth.token instead
                connect_id = str(uuid.uuid4())
                connect_msg = _json.dumps({
                    "type": "req",
                    "id": connect_id,
                    "method": "connect",
                    "params": {
                        "minProtocol": 3,
                        "maxProtocol": 3,
                        "client": {
                            "id": "gateway-client",
                            "version": "1.0.0",
                            "platform": "linux",
                            "mode": "backend"
                        },
                        "role": "operator",
                        "scopes": [
                            "operator.read",
                            "operator.write",
                            "operator.approvals"
                        ],
                        "auth": {
                            "token": token
                        },
                        "locale": "it-IT",
                        "userAgent": "jarvis-orchestrator/1.0.0"
                    }
                })
                await ws.send(connect_msg)
                logger.info("Sent connect request (protocol v3)")

                # ── Step 3: Wait for HelloOk response ──
                hello_raw = await asyncio.wait_for(ws.recv(), timeout=10)
                hello = _json.loads(hello_raw)
                if hello.get("type") == "res" and hello.get("ok"):
                    proto = hello.get("payload", {}).get("protocol", "?")
                    logger.info(f"✅ AI Agent operator WS connected (proto={proto})")
                else:
                    err = hello.get("error", hello)
                    logger.error(f"AI Agent WS handshake failed: {err}")
                    await asyncio.sleep(reconnect_delay)
                    continue

                _operator_ws = ws
                reconnect_delay = 5

                # Listen for events
                async for raw_msg in ws:
                    try:
                        msg = _json.loads(raw_msg)
                        msg_type = msg.get("type")

                        if msg_type == "event":
                            event_name = msg.get("event", "")
                            payload = msg.get("payload", {})

                            if event_name in ("exec.approval.requested", "exec.approval.request"):
                                await _handle_exec_approval_event(payload)
                            elif event_name == "exec.approval.resolved":
                                # Cleanup pending map
                                req_id = payload.get("id", "")
                                if req_id and req_id in pending_exec_approvals:
                                    del pending_exec_approvals[req_id]
                                    logger.info(f"Exec approval {req_id[:8]} resolved externally")
                            elif event_name == "tick":
                                pass  # Gateway heartbeat — ignore silently
                            else:
                                logger.debug(f"WS event: {event_name}")

                        elif msg_type == "req":
                            # Server-initiated request — gateway sends exec approvals as req!
                            method = msg.get("method", "")
                            req_id = msg.get("id", "")
                            params = msg.get("params", {})

                            if method in ("exec.approval.request", "exec.approval.requested"):
                                # Gateway sends approval as a req and expects a res with the decision.
                                # We store the WS req_id so we can respond later when the user presses a button.
                                logger.info(f"Exec approval req received: ws_req_id={req_id}, params keys={list(params.keys())}")
                                # Merge req_id into params so we can respond later
                                params["_ws_req_id"] = req_id
                                await _handle_exec_approval_event(params)
                            else:
                                # Other server requests (e.g. ping/tick) — respond ok
                                logger.debug(f"WS req: method={method} id={req_id}")
                                if req_id:
                                    await ws.send(_json.dumps({
                                        "type": "res",
                                        "id": req_id,
                                        "ok": True,
                                        "payload": {}
                                    }))

                        elif msg_type == "res":
                            # Response to a request we sent (e.g. resolve)
                            logger.debug(f"WS response: {msg}")

                    except Exception as e:
                        logger.error(f"Error processing AI Agent WS message: {e}")

        except asyncio.CancelledError:
            logger.info("AI Agent operator loop cancelled")
            return
        except Exception as e:
            logger.warning(f"AI Agent operator WS disconnected: {e}, reconnecting in {reconnect_delay}s")
            _operator_ws = None
            await asyncio.sleep(reconnect_delay)
            reconnect_delay = min(reconnect_delay * 2, 60)


async def _handle_exec_approval_event(payload: dict):
    """Handle an exec.approval.requested event from AI Agent gateway."""
    # Payload structure: {id, request: {command, cwd, agentId, ...}, createdAtMs, expiresAtMs}
    logger.debug(f"Exec approval payload keys: {list(payload.keys())}")

    approval_id = payload.get("id", "")
    ws_req_id = payload.pop("_ws_req_id", None)

    # The command details are nested inside the "request" object
    request = payload.get("request", {})
    command = request.get("command", payload.get("command", "unknown"))
    cwd = request.get("cwd", payload.get("cwd", ""))
    agent = request.get("agentId", request.get("agent", payload.get("agentId", "")))

    if not approval_id:
        logger.error(f"Exec approval event missing id, payload: {payload}")
        return

    # Store in pending map for callback resolution
    pending_exec_approvals[approval_id] = {
        "data": payload,
        "ws_req_id": ws_req_id,
        "timestamp": time.time()
    }
    logger.info(f"Exec approval requested: {approval_id[:8]} cmd={command[:80]}")

    # Send Telegram message with inline buttons
    await send_exec_approval(
        approval_id=approval_id,
        command=command,
        cwd=cwd,
        agent=agent
    )


async def resolve_exec_approval(approval_id: str, decision: str):
    """
    Resolve an exec approval via the AI Agent gateway WebSocket.
    decision: "allow-once" | "allow-always" | "deny"

    The gateway may send approvals either as:
      1. A "req" frame (expects a "res" response with the decision)
      2. An "event" frame (resolve via a new "exec.approval.resolve" req)

    We try method 1 first (respond to original req), then fall back to method 2.
    """
    import json as _json

    ws = _operator_ws
    if not ws or ws.closed:
        logger.error(f"Cannot resolve exec approval {approval_id[:8]}: WS not connected")
        return False

    pending = pending_exec_approvals.get(approval_id, {})
    ws_req_id = pending.get("ws_req_id")

    try:
        if ws_req_id:
            # Method 1: Respond to the gateway's original req frame
            resolve_msg = _json.dumps({
                "type": "res",
                "id": ws_req_id,
                "ok": True,
                "payload": {
                    "id": approval_id,
                    "decision": decision
                }
            })
            await ws.send(resolve_msg)
            logger.info(f"Exec approval {approval_id[:8]} resolved via res to req {ws_req_id[:8]}: {decision}")
        else:
            # Method 2: Send a new req to resolve
            req_id = str(uuid.uuid4())
            resolve_msg = _json.dumps({
                "type": "req",
                "id": req_id,
                "method": "exec.approval.resolve",
                "params": {
                    "id": approval_id,
                    "decision": decision
                }
            })
            await ws.send(resolve_msg)
            logger.info(f"Exec approval {approval_id[:8]} resolved via req: {decision}")

        # Cleanup pending
        if approval_id in pending_exec_approvals:
            del pending_exec_approvals[approval_id]

        return True
    except Exception as e:
        logger.error(f"Error resolving exec approval {approval_id[:8]}: {e}")
        return False

# ===========================================================================
# APPROVAL BOT: WEBHOOK (preferred) or POLLING (fallback)
# ===========================================================================
# If TELEGRAM_WEBHOOK_URL is set, the bot registers a webhook on startup and
# all updates are received via POST /telegram_webhook.
# If not set, falls back to getUpdates long-polling (legacy mode).

async def _tg_bot_api(method: str, payload: dict = None) -> dict:
    """Helper: call Telegram Bot API method."""
    import aiohttp
    bot_token = config.JARVIS_APPROVAL_BOT_TOKEN
    url = f"https://api.telegram.org/bot{bot_token}/{method}"
    try:
        async with aiohttp.ClientSession() as session:
            async with session.post(url, json=payload or {},
                                    timeout=aiohttp.ClientTimeout(total=10)) as resp:
                return await resp.json()
    except Exception as e:
        logger.warning(f"Telegram Bot API {method} error: {e}")
        return {"ok": False, "error": str(e)}


async def _process_telegram_text(text: str, context: dict):
    """Processa un messaggio di testo Telegram attraverso la pipeline JARVIS."""
    try:
        # ── AI_AGENT FOLLOW-UP BYPASS (Telegram) ──────────────────────
        _tg_chat_id = context.get("chat_id", "default")
        _tg_key = f"tg_{_tg_chat_id}"
        if _tg_key in _ai_agent_followup:
            followup = _ai_agent_followup[_tg_key]
            if time.time() - followup["timestamp"] < 300:  # 5 min per Telegram
                logger.info(f"🔄 Telegram AI Agent follow-up active — bypassing routing")
                _fu_session = followup["session_user"]
                response, _ = await forward_to_ai_agent(text, followup["context"], session_user=_fu_session)
                if response:
                    save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
                    await deliver_final_response(response, context, sound_type="neutral")
                    # Continua follow-up o termina
                    if _needs_followup(response):
                        followup["timestamp"] = time.time()
                        logger.info(f"🔄 Telegram follow-up continues for {_tg_key}")
                    else:
                        _ai_agent_followup.pop(_tg_key, None)
                        logger.info(f"🔄 Telegram follow-up ended for {_tg_key}")
                return
            else:
                logger.info(f"🔄 Telegram follow-up expired for {_tg_key}")
                _ai_agent_followup.pop(_tg_key, None)

        if config.SKIP_PRE_ROUTE or _l3_confirm_key(context) in _l3_confirm_pending:
            # Routing unificato: salta pre-route, vai diretto al routing completo
            await process_jarvis_logic(text, context)
        else:
            # Legacy: pre-route 3-way → dispatch
            pre_result = await pre_route(text)
            classification = pre_result.get("classification", "ALTRO")
            logger.info(f"Telegram pre-route: {classification} "
                        f"(conf={pre_result.get('confidence', 0):.2f})")

            if classification == "DOMOTICA_CERTA":
                await process_jarvis_logic(text, context)
            elif classification == "DOMOTICA_INCERTA":
                await _handle_ai_agent_voice(text, context, hint="domotics")
            else:
                await _handle_ai_agent_voice(text, context, hint="")
    except Exception as e:
        logger.error(f"Error processing Telegram text: {e}", exc_info=True)
        await _tg_bot_api("sendMessage", {
            "chat_id": context.get("chat_id"),
            "text": "❌ Errore durante l'elaborazione del messaggio."
        })


async def _handle_approval_update(update: dict):
    """Process a single Telegram update (message or callback_query).

    This is the unified handler used by both webhook and polling modes.
    """
    bot_token = config.JARVIS_APPROVAL_BOT_TOKEN

    # ── Handle text messages (/location) ──
    message = update.get("message")
    if message:
        text_msg = (message.get("text") or "").strip()
        msg_chat_id = message.get("chat", {}).get("id")
        from_user_msg = message.get("from", {})
        tg_id_msg = from_user_msg.get("id")
        logger.info(f"Approval bot message: '{text_msg}' from tg_id={tg_id_msg}")

        cmd = text_msg.lower().split("@")[0]

        # /location — show inline keyboard for location selection
        if cmd == "/location" and msg_chat_id:
            user_msg = get_user_by_telegram_id(tg_id_msg) if tg_id_msg else None
            if not user_msg:
                logger.warning(f"Approval bot /location: tg_id {tg_id_msg} not linked to any user")
                return

            locations = get_all_locations(enabled_only=True)
            user_loc = get_user_location(user_msg.id)
            current_loc = user_loc.location_id if user_loc else None

            buttons = []
            for loc in locations:
                prefix = "✅ " if loc.id == current_loc else "🏠 "
                buttons.append({"text": f"{prefix}{loc.name}", "callback_data": f"setloc_{loc.id}"})

            await _tg_bot_api("sendMessage", {
                "chat_id": msg_chat_id,
                "text": f"📍 Location attuale: *{current_loc or 'non impostata'}*\nSeleziona la tua posizione:",
                "parse_mode": "Markdown",
                "reply_markup": {"inline_keyboard": [buttons]}
            })

        # ── Messaggi di testo generici → pipeline JARVIS ──
        elif text_msg and not cmd.startswith("/") and msg_chat_id:
            user_msg = get_user_by_telegram_id(tg_id_msg) if tg_id_msg else None
            if not user_msg:
                await _tg_bot_api("sendMessage", {
                    "chat_id": msg_chat_id,
                    "text": "⚠️ Il tuo account Telegram non è collegato a nessun utente JARVIS."
                })
                return

            user_loc = get_user_location(user_msg.id)
            location = user_loc.location_id if user_loc else get_default_location_id()

            context = {
                "source": "Telegram",
                "chat_id": msg_chat_id,
                "location": location,
                "room": "Unknown",
                "speaker_id": user_msg.id,
                "speaker_name": user_msg.name,
                "is_admin": user_msg.is_admin,
                "telegram_id": tg_id_msg,
                # resolved from the authenticated Telegram sender id (not from a client-supplied name)
                "speaker_identified": True,
                "identification_method": "telegram",
            }

            asyncio.create_task(_process_telegram_text(text_msg, context))

        return

    # ── Handle callback queries (inline button presses) ──
    callback_query = update.get("callback_query")
    if not callback_query:
        return

    cb_data = callback_query.get("data", "") or ""
    cb_id = callback_query.get("id", "")
    logger.info(f"Approval bot callback: {cb_data!r}")

    # Approvazioni e posizione solo da un utente Telegram collegato a Jarvis: le
    # approvazioni eseguono azioni L3 (cancelli, antifurto).
    _tg_cb = (callback_query.get("from") or {}).get("id")
    if not (_tg_cb and get_user_by_telegram_id(_tg_cb)):
        logger.warning(f"Approval bot callback da tg_id={_tg_cb} non collegato: ignorato")
        return

    # Answer the callback to remove the loading spinner
    await _tg_bot_api("answerCallbackQuery", {"callback_query_id": cb_id})

    # ── setloc_ callback: set user location ──
    if cb_data.startswith("setloc_"):
        loc_id = cb_data[7:]
        from_user_cb = callback_query.get("from", {})
        tg_id_cb = from_user_cb.get("id")
        user_cb = get_user_by_telegram_id(tg_id_cb) if tg_id_cb else None

        if user_cb and loc_id:
            set_user_location(user_cb.id, loc_id, "telegram_command")
            loc = get_location(loc_id)
            loc_name = loc.name if loc else loc_id

            msg = callback_query.get("message", {})
            chat_id = msg.get("chat", {}).get("id")
            message_id = msg.get("message_id")
            if chat_id and message_id:
                await _tg_bot_api("editMessageText", {
                    "chat_id": chat_id, "message_id": message_id,
                    "text": f"📍 Location impostata: *{loc_name}*",
                    "parse_mode": "Markdown"
                })

            logger.info(f"User {user_cb.name} location set to {loc_id} via /location command")
        return

    # ── Exec approval callbacks: execonce_slug, execalways_slug, execdeny_slug ──
    # ── Action approval callbacks: confirm_id, reject_id ──
    # ── Location selection callbacks: loc_locid_actionid ──
    if "_" not in cb_data:
        return

    parts = cb_data.split("_", 1)
    action_type = parts[0]
    slug = parts[1] if len(parts) > 1 else ""

    # Exec approvals (AI Agent)
    exec_decision_map = {
        "execonce": "allow-once",
        "execalways": "allow-always",
        "execdeny": "deny"
    }

    if action_type in exec_decision_map and slug:
        full_id = _find_exec_approval_by_slug(slug)
        decision = exec_decision_map[action_type]

        if full_id:
            success = await resolve_exec_approval(full_id, decision)
            label = {"execonce": "✅ Once", "execalways": "🔓 Always", "execdeny": "❌ Deny"}[action_type]
            msg = callback_query.get("message", {})
            chat_id = msg.get("chat", {}).get("id")
            message_id = msg.get("message_id")
            if chat_id and message_id:
                original_text = msg.get("text", "")
                status = f"\n\n→ {label}" if success else "\n\n→ ⚠️ Error"
                await _tg_bot_api("editMessageText", {
                    "chat_id": chat_id, "message_id": message_id,
                    "text": original_text + status
                })

            logger.info(f"Exec approval {slug} resolved: {decision} (success={success})")
        else:
            logger.warning(f"Exec approval {slug} not found in pending (expired?)")
        return

    # L2/L3/L4 action approvals (confirm/reject)
    if action_type == "confirm" and slug:
        action_id = slug
        payload = get_action(action_id)
        if payload:
            delete_action(action_id)
            location = payload.get('location', get_default_location_id())
            # domain dal payload se c'è, altrimenti dal prefisso dell'entity risolta
            # (il router lo omette spesso → "None.press"); action normalizzata per dominio.
            _ap_dom = payload.get('domain')
            # Le richieste di tools_api (_send_approval_request) salvano entity_id fuori da data
            # e senza location: senza questa fusione l'approvazione chiamava il servizio senza
            # bersaglio. La casa e' quella che ha l'entita'; se ce l'hanno tutte e due (per es.
            # script.privacy_telecamere) non si tira a indovinare.
            _ap_data = dict(payload.get('data') or {})
            if not _ap_data.get('entity_id') and payload.get('entity_id'):
                _ap_data['entity_id'] = payload['entity_id']
            payload['data'] = _ap_data
            if not payload.get('location') and _ap_data.get('entity_id'):
                _ap_e = _ap_data['entity_id']
                _ap_e = _ap_e[0] if isinstance(_ap_e, list) else _ap_e
                _ap_case = []
                for _l in get_all_locations(enabled_only=True):
                    try:
                        if await multi_ha.get_state(_l.id, _ap_e):
                            _ap_case.append(_l.id)
                    except Exception:
                        pass
                if len(_ap_case) != 1:
                    await send_telegram(f"⚠️ Azione `{action_id}` non eseguita: casa non indicata e "
                                        f"{'nessuna' if not _ap_case else 'più di una'} casa ha l'entità.")
                    return
                payload['location'] = location = _ap_case[0]
            _ap_eids = (payload.get('data') or {}).get('entity_id')
            _ap_first = (_ap_eids[0] if isinstance(_ap_eids, list) else _ap_eids) or ""
            if (not _ap_dom or str(_ap_dom).lower() in ("none", "null")) and "." in _ap_first:
                _ap_dom = _ap_first.split(".")[0]
            _ap_act = _map_action_for_domain(payload['action'], _ap_dom)
            success, err = await call_hass_service(
                location, _ap_dom, _ap_act, payload['data']
            )
            msg = callback_query.get("message", {})
            chat_id = msg.get("chat", {}).get("id")
            message_id = msg.get("message_id")
            if success:
                if chat_id and message_id:
                    original_text = msg.get("text", "")
                    await _tg_bot_api("editMessageText", {
                        "chat_id": chat_id, "message_id": message_id,
                        "text": original_text + "\n\n→ ✅ Eseguita"
                    })
                log_event("APPROVAL", f"Azione {action_id} approvata ed eseguita")
            else:
                if chat_id and message_id:
                    original_text = msg.get("text", "")
                    await _tg_bot_api("editMessageText", {
                        "chat_id": chat_id, "message_id": message_id,
                        "text": original_text + f"\n\n→ ❌ Fallita: {err}"
                    })
        else:
            # l'id si ripete solo se ha la forma di un nostro id: mai testo altrui in chat
            _id_ok = bool(re.fullmatch(r"[0-9a-f]{8}", action_id or ""))
            await send_telegram(f"⚠️ Azione `{action_id}` scaduta o non trovata."
                                if _id_ok else "⚠️ Azione scaduta o non trovata.")
        return

    if action_type == "reject" and slug:
        action_id = slug
        delete_action(action_id)
        msg = callback_query.get("message", {})
        chat_id = msg.get("chat", {}).get("id")
        message_id = msg.get("message_id")
        if chat_id and message_id:
            original_text = msg.get("text", "")
            await _tg_bot_api("editMessageText", {
                "chat_id": chat_id, "message_id": message_id,
                "text": original_text + "\n\n→ 🚫 Rifiutata"
            })
        log_event("APPROVAL", f"Azione {action_id} rifiutata")
        return

    # Location selection callback from old /telegram_callback: loc_wagmi_abc123
    if action_type == "loc":
        sub_parts = cb_data.split("_")
        if len(sub_parts) >= 3:
            location_id = sub_parts[1]
            action_id_loc = sub_parts[2]
            from_user_cb = callback_query.get("from", {})
            tg_id_cb = from_user_cb.get("id")
            user_cb = get_user_by_telegram_id(tg_id_cb) if tg_id_cb else None

            saved_action = get_action(action_id_loc)
            if saved_action and saved_action.get("type") == "location_select":
                delete_action(action_id_loc)
                if user_cb and user_cb.id:
                    set_user_location(user_cb.id, location_id, "telegram_sticky")

                original_text = saved_action.get("original_text", "")
                action_context = saved_action.get("action_context", {})

                loc = get_location(location_id)
                loc_name = loc.name if loc else location_id
                await send_telegram(f"📍 Impostato: {loc_name}")

                context = {
                    "source": "Telegram",
                    "chat_id": config.JARVIS_APPROVAL_CHAT_ID,
                    "location": location_id,
                    **({"speaker_id": user_cb.id, "speaker_name": user_cb.name,
                        "is_admin": user_cb.is_admin, "telegram_id": tg_id_cb,
                        "speaker_identified": True, "identification_method": "telegram"} if user_cb else
                       build_speaker_context(None, "Telegram", ""))
                }
                asyncio.create_task(process_jarvis_logic(original_text, context))
            else:
                await send_telegram(f"⚠️ Selezione scaduta, riprova.")
        return

    logger.debug(f"Unhandled approval callback: {cb_data}")


async def approval_bot_setup():
    """Setup approval bot: register webhook or start polling loop."""
    bot_token = config.JARVIS_APPROVAL_BOT_TOKEN
    if not bot_token:
        logger.warning("JARVIS_APPROVAL_BOT_TOKEN not set, approval bot disabled")
        return

    webhook_url = config.TELEGRAM_WEBHOOK_URL
    if webhook_url:
        # ── WEBHOOK MODE ──
        # Register the webhook with Telegram so updates are POSTed to us.
        result = await _tg_bot_api("setWebhook", {
            "url": webhook_url,
            "allowed_updates": ["callback_query", "message"],
            "drop_pending_updates": False,
            # senza questo chiunque raggiunga l'URL pubblico manda update finti (23/11/2026)
            "secret_token": config.TELEGRAM_WEBHOOK_SECRET,
        })
        if result.get("ok"):
            logger.info(f"✅ Telegram webhook registered: {webhook_url}")
        else:
            logger.error(f"❌ Failed to register Telegram webhook: {result}")
            # Fall back to polling
            logger.info("Falling back to getUpdates polling...")
            await _approval_bot_polling_fallback()
    else:
        # ── POLLING MODE (legacy) ──
        logger.info("TELEGRAM_WEBHOOK_URL not set, using getUpdates polling")
        await _approval_bot_polling_fallback()


async def _approval_bot_polling_fallback():
    """Legacy polling mode using getUpdates."""
    import json as _json

    bot_token = config.JARVIS_APPROVAL_BOT_TOKEN
    if not bot_token:
        return

    # Delete any existing webhook so getUpdates works
    await _tg_bot_api("deleteWebhook")

    offset = 0
    poll_timeout = 30

    while True:
        try:
            import aiohttp
            url = f"https://api.telegram.org/bot{bot_token}/getUpdates"
            params = {
                "offset": offset,
                "timeout": poll_timeout,
                "allowed_updates": _json.dumps(["callback_query", "message"])
            }
            async with aiohttp.ClientSession() as session:
                async with session.get(
                    url, params=params,
                    timeout=aiohttp.ClientTimeout(total=poll_timeout + 10)
                ) as resp:
                    data = await resp.json()

            if not data.get("ok"):
                logger.warning(f"Approval bot poll error: {data}")
                await asyncio.sleep(5)
                continue

            for update in data.get("result", []):
                offset = update["update_id"] + 1
                try:
                    await _handle_approval_update(update)
                except Exception as e:
                    logger.error(f"Error handling approval update: {e}")

        except asyncio.CancelledError:
            logger.info("Approval bot polling cancelled")
            return
        except Exception as e:
            logger.warning(f"Approval bot polling error: {e}")
            await asyncio.sleep(5)


# Device DND status (per sapere quali device sono in DND)
device_dnd_status: dict = {}


# ===========================================================================
# LIFECYCLE
# ===========================================================================

@asynccontextmanager
async def lifespan(app: FastAPI):
    """Gestisce startup e shutdown dell'applicazione."""
    global security
    logger.info("🚀 JARVIS Core starting...")
    # Chi decide il routing, e in che ordine. Va nei log all'avvio: senza,
    # capire quale motore ha preso una decisione significa dedurlo dalla
    # latenza, e un motore caduto degrada in silenzio.
    logger.info("🧭 Catena di routing: " + " → ".join(config.ROUTING_CHAIN)
                + (f"   [GLiNER {config.GLINER_URL}]" if config.GLINER_ENABLED else "")
                + ("   [Jev cloud]" if config.JEV_ENABLED else ""))
    init_db()

    # Inizializza security manager (richiede DB pronto)
    security = SecurityManager()

    # Prima del controllo di salute, che altrimenti la darebbe per spenta
    if config.STT_ENGINE == "tinyasr":
        try:
            await asyncio.to_thread(tiny_stt.carica)
        except RuntimeError as e:
            logger.error(f"STT non disponibile: {e}")

    # Avvia task periodici (salva riferimenti forti per evitare GC)
    def _keep(t):
        _background_tasks.add(t)
        t.add_done_callback(_background_tasks.discard)

    _keep(asyncio.create_task(periodic_cleanup()))
    _keep(asyncio.create_task(warmup_models()))
    _keep(asyncio.create_task(periodic_health_check()))
    _keep(asyncio.create_task(_warm_semantic_indices()))
    _keep(asyncio.create_task(_semantic_refresh_loop()))

    # Carica memory services e avvia scheduler memoria
    load_memory_services_from_db()
    _keep(asyncio.create_task(memory_scheduler()))
    _keep(asyncio.create_task(proactive_check_loop()))

    # AI Agent gateway operator (exec approval buttons via WS)
    _keep(asyncio.create_task(ai_agent_operator_loop()))

    # Prewarm corsia voce AI agent (assorbe il bootstrap skill/tool ~50s)
    _keep(asyncio.create_task(_prewarm_voice_agent()))
    _keep(asyncio.create_task(_home_digest_loop()))
    _keep(asyncio.create_task(scenario_error_sweep_loop()))

    # Approval Bot: webhook (preferred) or polling fallback
    _keep(asyncio.create_task(approval_bot_setup()))

    # Pre-load Silero VAD model for WS audio reception
    try:
        init_vad()
    except Exception as e:
        logger.error(f"Silero VAD init failed (WS audio disabled): {e}")

    # Log collector
    init_log_db()
    _keep(asyncio.create_task(haos_log_puller()))
    _keep(asyncio.create_task(log_prune_task()))

    # Live session timeout monitor
    _keep(asyncio.create_task(live_session_monitor()))
    # Speaker rimasti muti da una sessione hub interrotta dal riavvio
    import live_room_mute
    _keep(asyncio.create_task(live_room_mute.restore_leftovers()))

    logger.info("✅ JARVIS Core ready!")
    yield
    logger.info("👋 JARVIS Core shutting down...")
    # Le sessioni live non sopravvivono al riavvio: si smutano le stanze adesso
    # (se HA non risponde, il file di stato le fa ripristinare al prossimo avvio).
    try:
        await asyncio.wait_for(live_room_mute.release_all("shutdown"), timeout=10)
    except Exception as e:
        logger.warning(f"Live mute: ripristino allo spegnimento incompleto: {e}")
    if config.JEV_ENABLED:
        try:
            from jev_engine import close as jev_close
            await jev_close()
        except Exception as e:
            logger.warning(f"Jev session close: {e}")
    if config.GLINER_ENABLED:
        try:
            from gliner_engine import close as gliner_close
            await gliner_close()
        except Exception as e:
            logger.warning(f"GLiNER session close: {e}")


app = FastAPI(title="Jarvis Core Orchestrator", lifespan=lifespan)

# ===========================================================================
# DEVICE AUTH MIDDLEWARE (Bearer token per voice devices e altri firmware)
# ===========================================================================
# Protegge gli endpoint usati dal firmware. Se DEVICE_API_TOKEN è vuoto,
# l'autenticazione è disabilitata (retrocompatibilità).
DEVICE_AUTH_PATHS = {
    "/voice_stream", "/device_config", "/device_status", "/heartbeat",
    "/device/config", "/device/heartbeat",
    "/room_temperature", "/speaker/suppress", "/speaker/restore", "/speaker/suppressed",
    "/speaker/volume_change",
    # Note: /ws/audio WebSocket auth is handled inside the endpoint (query params)
    # because FastAPI HTTP middleware does not intercept WebSocket connections.
}

@app.middleware("http")
async def device_auth_middleware(request: Request, call_next):
    # Controlla solo se il token è configurato
    if config.DEVICE_API_TOKEN:
        # Verifica se il path richiede autenticazione device
        path = request.url.path
        # Match esatto o path che inizia con un prefix noto (es. /room_temperature/salotto)
        needs_auth = any(
            path == p or path.startswith(p + "/")
            for p in DEVICE_AUTH_PATHS
        )
        if needs_auth:
            auth_header = request.headers.get("Authorization", "")
            if not auth_header.startswith("Bearer "):
                return JSONResponse(status_code=401, content={"error": "Missing Bearer token"})
            token = auth_header[7:]  # Rimuovi "Bearer "
            if token != config.DEVICE_API_TOKEN:
                logger.warning(f"Invalid device token from {request.client.host} on {path}")
                return JSONResponse(status_code=403, content={"error": "Invalid token"})
    return await call_next(request)

# Registra routers
app.include_router(user_router)
app.include_router(web_router)
app.include_router(admin_router)
app.include_router(auth_router)
app.include_router(device_router)
app.include_router(image_router)
app.include_router(tools_router)
app.include_router(glasses_show_router)
app.include_router(casa_router)
app.include_router(log_router)
app.include_router(stt_router)


# ===========================================================================
# RECENT TURNS API — Used by ontology-bridge plugin for context injection
# ===========================================================================

@app.get("/api/recent_turns")
async def api_recent_turns(
    max_turns: int = Query(default=3, ge=1, le=10),
    max_seconds: int = Query(default=900, ge=60, le=3600),
):
    """Returns recent conversation turns (for ontology-bridge plugin)."""
    turns = get_recent_turns(max_turns=max_turns, max_seconds=max_seconds)
    return turns


# ===========================================================================
# VIRTUAL MICROPHONE — Polling endpoint per risposta
# ===========================================================================

@app.get("/api/admin/vmic-response")
async def get_vmic_response(request_id: str = Query(...)):
    """Polling endpoint per il Virtual Microphone della dashboard."""
    data = _vmic_responses.get(request_id)
    if data:
        return data
    return JSONResponse(status_code=202, content={"response": None})


# ===========================================================================
# MIDDLEWARE — Access Logging per sicurezza
# ===========================================================================

# Path da escludere dal logging (troppo frequenti / non rilevanti)
_ACCESS_LOG_SKIP_PREFIXES = ("/assets/", "/health", "/favicon", "/api/admin/vmic-response")

@app.middleware("http")
async def access_logging_middleware(request: Request, call_next):
    """Logga tutte le richieste HTTP per monitoraggio sicurezza."""
    start_time = time.time()

    response = await call_next(request)

    # Skip path non rilevanti
    path = request.url.path
    if any(path.startswith(p) for p in _ACCESS_LOG_SKIP_PREFIXES):
        return response

    elapsed_ms = (time.time() - start_time) * 1000
    ip_address = request.client.host if request.client else None
    user_agent = request.headers.get("user-agent", "")

    # Tenta di recuperare user_id dalla sessione (non bloccante)
    user_id = None
    try:
        from auth_api import get_current_user
        user = get_current_user(request)
        if user:
            user_id = user.id
    except Exception:
        pass

    from database import log_access
    log_access(
        method=request.method,
        path=path,
        status_code=response.status_code,
        ip_address=ip_address,
        user_agent=user_agent,
        user_id=user_id,
        response_time_ms=elapsed_ms
    )

    return response


async def periodic_cleanup():
    """Task periodico per pulizia DB e immagini generate."""
    while True:
        await asyncio.sleep(config.INTERVALS["cleanup"])
        cleanup_old_actions(timeout=config.APPROVAL_TIMEOUT)

        # Cleanup immagini generate (se Gemini abilitato)
        if config.GEMINI_ENABLED:
            try:
                from image_generation import cleanup_old_images
                await cleanup_old_images(config.IMAGE_CLEANUP_HOURS)
            except Exception as e:
                logger.warning(f"Image cleanup failed: {e}")

        # Cleanup cast files
        try:
            from media_cast import cleanup_cast_files
            await cleanup_cast_files()
        except Exception as e:
            logger.warning(f"Cast cleanup failed: {e}")

        # Cleanup access log e auth attempts vecchi (>30 giorni)
        try:
            from database import cleanup_old_access_logs
            cleanup_old_access_logs(max_age_days=30)
        except Exception as e:
            logger.warning(f"Access log cleanup failed: {e}")

        logger.debug("Cleanup completed")


async def warmup_models():
    """Preload dei modelli all'avvio."""
    try:
        await asyncio.sleep(5)
        logger.info("Warming up models...")
        await get_routing("accendi la luce del soggiorno", {"source": "warmup"})
        logger.info("✅ Router model ready")
    except Exception as e:
        logger.warning(f"Model warmup failed: {e}")


async def _warm_semantic_indices():
    """Pre-build the semantic discovery index for every enabled location in the
    background, so the first user query never pays the cold embed cost."""
    try:
        await asyncio.sleep(8)  # let the embedder/DB settle after boot
        import semantic_discovery
        from database import get_all_locations
        for loc in get_all_locations(enabled_only=True):
            await semantic_discovery.warm(loc.id)
    except Exception as e:
        logger.warning(f"Semantic index warm failed: {e}")


async def _semantic_refresh_loop():
    """Hourly background refresh of the entity map and semantic index for every enabled location.

    First the entity map is re-synced from HA (config.HA_AUTO_SYNC; it aborts on its own if HA
    looks like it is restarting), then the semantic index is refreshed. Incremental: re-embeds
    only entities whose descriptor changed, so a run with no entity changes is ~free. Keeps the
    index in sync with HA without ever blocking a user query."""
    while True:
        try:
            await asyncio.sleep(3600)  # ogni ora
            import semantic_discovery
            from database import get_all_locations
            for loc in get_all_locations(enabled_only=True):
                if config.HA_AUTO_SYNC and loc.hass_url and loc.hass_token:
                    try:
                        from ha_sync import resync_location
                        res = await resync_location(loc.id)
                        logger.info(f"HA auto-sync {loc.id}: +{res['added']} ~{res['updated']} "
                                    f"vis={res['visibility_restored']} err={res['errors']}")
                    except Exception as e:
                        logger.warning(f"HA auto-sync {loc.id} failed: {e}")
                await semantic_discovery.warm(loc.id)
        except asyncio.CancelledError:
            raise
        except Exception as e:
            logger.warning(f"Semantic index periodic refresh failed: {e}")


async def periodic_health_check():
    """Task periodico per health check dei servizi esterni."""
    # Primo check dopo 10 secondi (permette warmup)
    await asyncio.sleep(10)
    logger.info("🏥 Starting periodic health checks...")

    while True:
        try:
            summary = await service_status.check_all()
            online_count = sum(1 for s in summary.values() if s == ServiceState.ONLINE)
            total = len(summary)
            logger.debug(f"Health check: {online_count}/{total} services online")

            # Log warning se servizi critici offline
            if not service_status.is_critical_online():
                logger.warning("⚠️ CRITICAL: Router model offline!")

            # Pubblica su SSE
            try:
                from event_bus import event_bus
                await event_bus.publish("health_update", {
                    "online_count": online_count,
                    "total": total,
                    "services": {k: v.value for k, v in summary.items()},
                    "critical_online": service_status.is_critical_online()
                })
            except Exception:
                pass

        except Exception as e:
            logger.error(f"Health check error: {e}")

        await asyncio.sleep(config.INTERVALS["health_check"])


# ===========================================================================
# INITIALIZATION
# ===========================================================================

security: SecurityManager = None  # type: ignore — inizializzato in lifespan dopo init_db()

# Mapping sinonimi preferenze
CANONICAL_KEYS = {
    "fine_orario_notturno": "silent_hour_end",
    "fine_notte": "silent_hour_end",
    "inizio_orario_notturno": "silent_hour_start",
    "inizio_notte": "silent_hour_start",
    "modalità_silenziosa": "dnd_mode",
    "non_disturbare": "dnd_mode",
}


def get_confidence_thresholds() -> tuple[float, float]:
    """
    Recupera le soglie di confidenza dal DB (global_preferences).
    Fallback ai valori di config.py se non presenti.
    """
    high = get_global_preference("confidence_threshold_high")
    low = get_global_preference("confidence_threshold_low")

    try:
        high_val = float(high) if high else config.CONFIDENCE_THRESHOLD_HIGH
    except (ValueError, TypeError):
        high_val = config.CONFIDENCE_THRESHOLD_HIGH

    try:
        low_val = float(low) if low else config.CONFIDENCE_THRESHOLD_LOW
    except (ValueError, TypeError):
        low_val = config.CONFIDENCE_THRESHOLD_LOW

    return high_val, low_val


# ===========================================================================
# HELPER: Speaking State (per voice devices)
# ===========================================================================

async def set_speaking_state(room: str, speaking: bool, device_id: str = None):
    """Imposta lo stato speaking per una room."""
    async with speaking_state_lock:
        if speaking:
            speaking_state[room] = {
                "speaking": True,
                "started_at": time.time(),
                "device_id": device_id
            }
            logger.info(f"🔊 Speaking state ON for room: {room}")
        else:
            if room in speaking_state:
                del speaking_state[room]
                logger.info(f"🔇 Speaking state OFF for room: {room}")


async def clear_speaking_state_after_delay(room: str, delay_seconds: float = None):
    """Pulisce lo stato speaking dopo un delay (tempo stimato TTS). Legacy fallback."""
    if delay_seconds is None:
        delay_seconds = config.INTERVALS["tts_clear_delay"]
    await asyncio.sleep(delay_seconds)
    async with speaking_state_lock:
        if room in speaking_state:
            if time.time() - speaking_state[room]["started_at"] >= delay_seconds - 0.5:
                del speaking_state[room]
                logger.info(f"🔇 Speaking state auto-cleared for room: {room}")


# ===========================================================================
# LIVE SESSION — full-duplex con Gemini Live sul Voice Live Hub
# ===========================================================================
# L'orchestrator apre e chiude la sessione, dice al device dove sta l'hub e tiene muti gli
# speaker della stanza; audio, turni e saluti vanno diretti fra device e hub. Senza hub non
# c'e' sessione live: i comandi restano sul turno classico (wake word, STT, routing).

@dataclass
class LiveSession:
    device_id: str
    user_id: Optional[str]         # speaker_id from initial recognition (None if unidentified)
    speaker_name: str              # speaker name locked at activation
    location_id: str
    room: str
    started_at: float = field(default_factory=time.time)
    max_duration_s: float = field(default_factory=lambda: config.VOICE_LIVE_HUB_MAX_S)  # tetto di sicurezza
    hub_call_id: Optional[str] = None
    # Fase 3 (sez. 19): da dove nasce la sessione hub. "phrase" = "avvia una sessione live"
    # (la stanza si muta al live_session_start, come in Fase 2); "wake" | "tap" = live_start
    # dal peer (la stanza si muta solo al live_session_active, un tentativo fallito non
    # lascia tracce).
    origin: str = "phrase"
    req_id: Optional[str] = None          # correlazione coniata dal peer (live_start)
    identified: bool = False              # speaker riconosciuto (o forzato) all'apertura
    command: bool = False                 # il peer ha gia' sentito una richiesta (19.12 D1)
    active: bool = False                  # live_session_active ricevuto (l'hub ha accettato)
    muted: bool = False                   # il mute della stanza e' partito per questa sessione
    identify_attempts: int = 0            # POST /api/live/{call_id}/identify gia' fatti
    requested_at: Optional[float] = None  # monotonic del live_start, per la latenza di apertura
    # Da dove l'utente ha avviato la live sul peer (DIAGNOSI-066, sez. 7): "hey_meta" |
    # "webapp" | "tap", solo diagnostico. Non cambia origin (che decide accept tardivo e mute).
    via: Optional[str] = None
    # Giro a turni (giro.py): la frase gia' detta e com'e' andata, per l'apertura di Gemini, e
    # quale audio il peer deve ridare all'hub ("all" | "none")
    richiesta: Optional[dict] = None
    replay: Optional[str] = None
    preparata: bool = False               # l'hub ha gia' aperto Gemini per questo call_id (_hub_prepara)


_live_sessions: Dict[str, LiveSession] = {}


# Lightweight multi-turn AI Agent tracker.
# Quando AI Agent chiede chiarimenti (?), il prossimo voice/telegram input bypassa routing.
# Key: device_id (voice) o "tg_{chat_id}" (Telegram)
_ai_agent_followup: Dict[str, dict] = {}
# Set di device_id per cui trigger_device_listen è stato chiamato per un follow-up.
# Distingue "mic riattivato automaticamente" da "utente ha premuto bottone".
_ai_agent_followup_triggered: set = set()

# Conferma vocale delle azioni L3 sui device voce (Atom, NabuVoice, telefono, watch, iPad,
# microfono virtuale), equivalente a quella del canale voice_live (decisione di Marco del
# 12/11/2026): Jarvis chiede "confermi di ...?", riapre il microfono, ed esegue solo se il
# si' arriva entro L3_CONFIRM_TTL_S dallo stesso device. Il comando viene instradato di nuovo
# e il si' vale solo per QUELLA azione su QUELLE entita' (come _confirm_target del voice_live).
# Key: device_id del device voce.
_l3_confirm_pending: Dict[str, dict] = {}
L3_CONFIRM_TTL_S = 30.0
_L3_SI = {"si", "sì", "sí", "confermo", "conferma", "confermato", "procedi", "vai", "ok", "okay",
          "certo", "esatto", "fallo", "certamente", "assolutamente", "yes"}
_L3_NO = {"no", "annulla", "annullato", "lascia", "niente", "stop", "fermo", "fermati", "aspetta",
          "nessuna", "nope"}
_L3_RIEMPITIVI = {"pure", "grazie", "perfetto", "si", "sì", "sí", "procedi", "confermo", "vai", "ok",
                  "stare", "perdere", "jarvis"}
_L3_VERBI = {
    "unlock": "sbloccare", "lock": "bloccare", "open": "aprire", "open_cover": "aprire",
    "close_cover": "chiudere", "stop_cover": "fermare", "set_cover_position": "muovere",
    "set_cover_tilt_position": "inclinare", "open_cover_tilt": "aprire", "close_cover_tilt": "chiudere",
    "press": "attivare", "turn_on": "attivare", "turn_off": "disattivare", "toggle": "commutare",
    "alarm_arm_away": "inserire {d} in totale", "alarm_arm_home": "inserire {d} in parziale",
    "alarm_arm_night": "inserire {d} in modalità notte",
    "alarm_disarm": "disinserire",
}


def _l3_confirm_key(context: dict) -> Optional[str]:
    """Device voce a cui legare la conferma L3, o None se il turno non viene da un device voce."""
    if context.get("_capture") is not None or context.get("source") not in config.VOICE_SOURCES:
        return None
    key = context.get("device_id") or context.get("mic_id")
    return key if key and key != "unknown" else None


def _risposta_conferma(text: str) -> Optional[str]:
    """'si' / 'no' se la frase e' solo una conferma o un rifiuto, altrimenti None.

    Solo frasi brevi: "si'", "si' procedi", "Jarvis, confermo", "no lascia stare". Una frase
    piu' lunga e' un comando nuovo e non deve diventare il si' di quello precedente."""
    toks = [t for t in re.sub(r"[^\wàèéìíòóùú]+", " ", (text or "").lower()).split()
            if not t.endswith("rvis")]
    if not toks or len(toks) > 4:
        return None
    if toks[0] in _L3_NO:
        return "no"
    if toks[0] in _L3_SI and not (set(toks) & _L3_NO) and all(
            t in _L3_SI or t in _L3_RIEMPITIVI for t in toks[1:]):
        return "si"
    return None


def _frase_conferma_l3(action: str, description: str) -> str:
    verbo = _L3_VERBI.get(str(action or ""), "eseguire il comando su")
    if "{d}" in verbo:
        return f"Per sicurezza: confermi di {verbo.format(d=description)}?"
    return f"Per sicurezza: confermi di {verbo} {description}?"


# Voice session instructions are now in AI Agent SOUL.md.
# The orchestrator sends a structured [VOICE_SESSION] block in the `instructions`
# field of /v1/responses, and SOUL.md defines per-hint behavior rules.

# Activation: keyword-based (all keywords must be present, order-independent)
# Handles: "avvia una sessione live", "avvia la live session", "inizia sessione live", etc.
_LIVE_SESSION_ACTIVATE_KEYWORDS = [
    {"sessione", "live"},  # "avvia una sessione live", "sessione live per favore"
    {"live", "session"},   # "avvia una live session", "start live session"
]
_LIVE_SESSION_ACTIVATE_VERBS = {
    "avvia", "avviare", "inizia", "iniziare", "apri", "aprire",
    "attiva", "attivare", "start", "parti", "partire",
}

# Deactivation: keyword-based (same approach)
_LIVE_SESSION_DEACTIVATE_KEYWORDS = [
    {"termina", "sessione"},
    {"fine", "sessione"},
    {"chiudi", "sessione"},
    {"stop", "sessione"},
    {"esci", "sessione"},
    {"end", "session"},
    {"stop", "session"},
]


def _normalize_words(text: str) -> set:
    """Estrae parole da testo strippando punteggiatura (Whisper aggiunge '....' ecc.)."""
    import re as _re
    return set(_re.sub(r"[^\w\s]", "", text.lower()).split())


def _is_live_session_activation(text: str) -> bool:
    """Check if transcribed text is a live session activation command.

    Matches when text contains an activation verb AND a keyword set.
    E.g.: 'avvia una sessione live' → verb 'avvia' + keywords {'sessione', 'live'} → True
    """
    words = _normalize_words(text)
    has_verb = bool(words & _LIVE_SESSION_ACTIVATE_VERBS)
    has_keywords = any(kw_set <= words for kw_set in _LIVE_SESSION_ACTIVATE_KEYWORDS)
    if has_keywords and not has_verb:
        # The STT mangles the verb on far-field devices ("Abbiamo una sessione live" for "Avviamo",
        # NabuVoice 2026-10-29): a short phrase that is little more than the keywords is a request
        # anyway, as long as it is not asking to close one
        return len(text.split()) <= 5 and not _is_live_session_deactivation(text)
    return has_verb and has_keywords


def _is_live_session_deactivation(text: str) -> bool:
    """Check if transcribed text is a live session deactivation command."""
    words = _normalize_words(text)
    return any(kw_set <= words for kw_set in _LIVE_SESSION_DEACTIVATE_KEYWORDS)


_VOICE_MSG_LIVE_UNAVAILABLE = "In questo momento la sessione live non è disponibile. Per i comandi ci sono."
_VOICE_MSG_LIVE_INTERRUPTED = "La sessione live si è interrotta. Per i comandi ci sono."


async def _activate_live_session(device_id: str, context: dict) -> None:
    """"Avvia una sessione live" detto in un turno classico: apre la sessione sull'hub.

    Chi non e' stato riconosciuto entra come "Famiglia", come dalla wake word: l'hub ha il
    tool per identificarlo a voce. Senza hub lo si dice, e il turno si chiude li'.
    """
    if not _hub_available(device_id):
        logger.warning(f"🎙️ Live session: hub non disponibile per {device_id}, lo dico")
        await deliver_final_response(_VOICE_MSG_LIVE_UNAVAILABLE, context, sound_type="negative")
        return
    known = bool(context.get("speaker_identified"))
    await start_live_session(
        device_id=device_id,
        speaker_id=context.get("speaker_id") if known else None,
        speaker_name=context.get("speaker_name", "") if known else "Sconosciuto",
        location_id=context.get("location", ""),
        room=context.get("room", ""),
    )


def _hub_available(device_id: str) -> bool:
    """La sessione live si puo' aprire adesso: device idoneo all'hub, e nessun ripiego
    appena fatto da una wake/tap fallita (per un minuto quel device non riprova, 19.7)."""
    return _hub_eligible(device_id) and not live_wake.fallback_blocked(device_id)


def _hub_eligible(device_id: str) -> bool:
    """Hub configurato (porta != 0) e device di un tipo abilitato e non escluso, a prescindere
    da use_internal_speaker: la sessione suona sempre sul device stesso (Atom+Echo Base,
    NabuVoice col suo DAC, telefono, orologio) e gli speaker della stanza restano muti."""
    if not config.VOICE_LIVE_HUB_PORT or not config.VOICE_LIVE_HUB_HOST:
        return False
    if (device_id or "").upper().strip() in config.VOICE_LIVE_HUB_EXCLUDE_DEVICES:
        return False
    device_cfg = get_device_speaker_config(device_id)
    device_type = device_cfg.get("device_type") if device_cfg else None
    return device_type in config.VOICE_LIVE_HUB_DEVICE_TYPES


# Nomi segnaposto di uno speaker non riconosciuto (build_speaker_context): con questi lo
# speaker e' ignoto anche se speaker_id e' valorizzato
# (es. device forzato su un utente cancellato).
_UNKNOWN_SPEAKER_NAMES = {"sconosciuto", "anonimo"}


def _speaker_known(speaker_id: Optional[str], speaker_name: str) -> bool:
    name = (speaker_name or "").strip()
    return speaker_id is not None and bool(name) and name.lower() not in _UNKNOWN_SPEAKER_NAMES


def _hub_identity(speaker_id: Optional[str], speaker_name: str) -> Tuple[str, str]:
    """(profilo Hermes, nome) per l'offer all'hub. L'hub non sceglie mai il profilo:
    speaker ignoto -> AI_AGENT_DEFAULT_PROFILE e nome "Famiglia"."""
    name = (speaker_name or "").strip()
    if _speaker_known(speaker_id, name):
        profile = config.AI_AGENT_SPEAKER_PROFILES.get(name.lower()) or config.AI_AGENT_DEFAULT_PROFILE
        return profile, name
    return config.AI_AGENT_DEFAULT_PROFILE, "Famiglia"


def _hub_live_session_payload(session: LiveSession) -> dict:
    """live_session_start arricchito per il backend hub (contratto Fase 2)."""
    profile, name = _hub_identity(session.user_id, session.speaker_name)
    payload = {
        "type": "live_session_start",
        "backend": "hub",
        "call_id": session.hub_call_id,
        "profile": profile,
        "name": name,
        "voice": "",  # vuoto = voce di default dell'hub
        "location_id": session.location_id or "",
        "room": session.room or "",
        "deliver": ["orchestrator"],  # come il default dell'hub per i peer di rete
        "hub": {"host": config.VOICE_LIVE_HUB_HOST, "port": config.VOICE_LIVE_HUB_PORT},
        # Fase 3 (19.2): origine e identita' anche al peer, e offer_extra che il peer copia
        # COSI' COM'E' nell'offer all'hub (oggi l'offer si costruisce campo per campo e
        # senza questo identified e origin non arriverebbero mai all'hub).
        "origin": session.origin,
        "identified": session.identified,
        "offer_extra": _hub_offer_extra(session),
    }
    if session.req_id:
        payload["req_id"] = session.req_id
    if session.replay:
        payload["replay"] = session.replay
    return payload


async def _hub_messaggio(msg: dict, dopo: Optional[asyncio.Task] = None) -> None:
    """Un messaggio all'hub fuori da ogni sessione (prewarm, prewarm_cancel). Facoltativo: se non
    arriva la sessione si apre come sempre. `dopo`: il messaggio che deve arrivare prima."""
    if dopo is not None:
        await asyncio.wait({dopo})
    try:
        async with asyncio.timeout(1.0):
            _, w = await asyncio.open_connection(config.VOICE_LIVE_HUB_HOST, config.VOICE_LIVE_HUB_PORT)
            try:
                dati = json.dumps(msg, separators=(",", ":")).encode()
                w.write(struct.pack(">BI", 1, len(dati)) + dati)  # 1 = messaggio JSON
                await w.drain()
            finally:
                w.close()
    except Exception as e:
        logger.warning(f"🎙️ {msg.get('type')} all'hub non arrivato: {type(e).__name__} {e}")


def _hub_prepara(session: LiveSession) -> asyncio.Task:
    """Mentre si ascolta la prima frase l'hub apre gia' Gemini per la sessione che puo' seguire: se la
    frase e' un comando per la casa si butta via (prewarm_cancel), altrimenti e' pronta."""
    p = _hub_live_session_payload(session)
    return _spawn_live_bg(_hub_messaggio({
        "type": "prewarm", "device_id": session.device_id,
        **{k: p[k] for k in ("call_id", "profile", "name", "location_id", "room", "offer_extra")}}))


def _hub_offer_extra(session: LiveSession) -> dict:
    """Campi opachi per l'offer all'hub.

    origin: phrase | wake | tap. identified: false = l'hub offre il tool identifica_chi_parla.
    command: il peer ha gia' sentito una richiesta dopo la wake (lo sovrascrive il peer col
    suo VAD sul buffer del comando, prima dell'offer). quick: l'hub puo' chiudere la
    sessione rapida (19.12 D3) se command e' vero; solo per wake e tap. via: come l'utente
    ha avviato la live sul peer, solo se il peer l'ha detto nel live_start (l'hub lo registra).
    """
    extra = {
        "origin": session.origin,
        "identified": session.identified,
        "command": session.command,
        "quick": bool(config.VOICE_LIVE_QUICK_SESSION and session.origin in _LIVE_REQUEST_TRIGGERS),
    }
    if session.via:
        extra["via"] = session.via
    if session.richiesta:
        # La frase la sa gia' l'orchestrator: l'hub ne riceve il testo, non l'audio
        extra["request"] = session.richiesta
        extra["quick"] = config.VOICE_LIVE_QUICK_SESSION
    return extra


async def start_live_session(
    device_id: str,
    speaker_id: Optional[str],
    speaker_name: str,
    location_id: str,
    room: str,
    origin: str = "phrase",
    req_id: Optional[str] = None,
    command: bool = False,
    requested_at: Optional[float] = None,
    via: Optional[str] = None,
    richiesta: Optional[dict] = None,
    replay: Optional[str] = None,
    call_id: Optional[str] = None,
) -> LiveSession:
    """Registra una sessione live e dice al device di aprire la connessione all'hub.

    origin "wake" | "tap" (live_start, Fase 3): la stanza NON si muta qui ma al
    live_session_active del peer, cosi' un tentativo fallito non muta e smuta niente.
    """
    session = LiveSession(
        device_id=device_id,
        user_id=speaker_id,
        speaker_name=speaker_name,
        location_id=location_id,
        room=room,
        hub_call_id=call_id or uuid.uuid4().hex[:8],
        origin=origin,
        req_id=req_id,
        identified=_speaker_known(speaker_id, speaker_name),
        command=bool(command),
        requested_at=requested_at,
        via=via,
        richiesta=richiesta,
        replay=replay,
        preparata=bool(call_id),
    )
    _prev = _live_sessions.get(device_id)
    _live_sessions[device_id] = session

    logger.info(f"🎙️ Live session STARTED: device={device_id}, room={room}, "
                f"speaker={speaker_name}, call_id={session.hub_call_id}")

    # Saluto, ascolto e turni li fa Gemini via hub: qui solo il comando al device
    # (o al suo wakeword-server), che apre la connessione all'hub.
    from ws_audio_handler import notify_live_session_start
    if not await notify_live_session_start(device_id, _hub_live_session_payload(session)):
        logger.warning(f"🎙️ Live session: {device_id} non raggiungibile, sessione annullata")
        _live_sessions.pop(device_id, None)
        if _prev is not None:
            # La sessione sostituita teneva la stanza muta: senza sessione si smuta
            await _end_room_mute(device_id, "session_replaced")
        return session
    if session.origin not in _LIVE_REQUEST_TRIGGERS:
        # Gli speaker della stanza restano muti per tutta la sessione (in background:
        # l'apertura non aspetta Home Assistant). Da wake o tap la stanza si muta solo
        # quando l'hub ha accettato (live_session_active).
        _start_room_mute(session)
    return session


async def end_live_session(device_id: str, reason: str = "unknown", close_turn: bool = True):
    """Chiude la sessione live e smuta la stanza. Nessun commiato: la voce e' Gemini.

    close_turn: True = dopo il live_session_end anche tts_done, cosi' ogni peer chiude il
    turno e torna IDLE (il wakeword-server torna in ascolto della wake word solo su
    tts_done). False solo se il chiamante prosegue sullo stesso turno (turno arrivato
    durante la sessione, avviso a voce subito dopo).
    """
    session = _live_sessions.pop(device_id, None)
    if not session:
        return

    # Il live_session_end fa chiudere al device (o al wakeword-server) la connessione all'hub
    from ws_audio_handler import notify_live_session_end, notify_tts_done
    await notify_live_session_end(device_id)
    if close_turn:
        await notify_tts_done(device_id)
    logger.info(f"🎙️ Live session ENDED: device={device_id}, reason={reason}, "
                f"call_id={session.hub_call_id}, duration={time.time() - session.started_at:.0f}s")
    await _end_room_mute(device_id, reason)


# Il device (o il wakeword-server) non e' riuscito ad aprire o tenere la sessione sull'hub
# (hub che rifiuta o non risponde, Atom che non entra in duplex, app senza microfono).
# Solo "button" (scelta dell'utente) e "hub_hangup" (chiusura da Gemini) sono chiusure volute.
_HUB_FAILURE_REASONS = {"hub_rejected", "hub_unreachable", "error"}


async def handle_device_live_session_end(device_id: str, call_id: Optional[str], reason: str,
                                         detail: Optional[str] = None):
    """live_session_end in ingresso dal device: chiude una sessione hub.

    reason: "button" | "hub_hangup" | "hub_rejected" | "hub_unreachable" | "error".
    detail: motivo del rifiuto dell'hub (provider_unavailable, too many calls, timeout).
    Un call_id diverso da quello della sessione in corso e' un residuo e si ignora.

    Sessione chiesta a voce ("avvia una sessione live") con hub_rejected, hub_unreachable o
    error: la sessione si chiude e l'orchestrator lo dice, i comandi restano sul turno classico.

    Origine wake o tap (Fase 3): il peer fa gia' il turno classico in locale, quindi qui si
    toglie la sessione, si smuta in background solo se si era mutato e non si manda NE'
    live_session_end NE' tts_done (il tts_done chiuderebbe il relay del turno classico che
    il peer sta aprendo).
    """
    session = _live_sessions.get(device_id)
    if not session:
        logger.info(f"🎙️ live_session_end da {device_id} ({reason}) senza sessione hub: ignorato")
        return
    if call_id and call_id != session.hub_call_id:
        logger.info(f"🎙️ live_session_end da {device_id} per call_id={call_id} "
                    f"(in corso {session.hub_call_id}): ignorato")
        return

    failed = reason in _HUB_FAILURE_REASONS
    if failed:
        live_wake.breaker.record_failure(reason, detail)
    if failed and session.origin in _LIVE_REQUEST_TRIGGERS:
        live_wake.block_after_fallback(device_id)
        _drop_hub_session_silently(device_id, session, f"fallback_{reason}"
                                   + (f"/{detail}" if detail else ""))
        return
    if not failed or device_id.upper().strip() not in await get_connected_devices():
        await end_live_session(device_id, reason=f"device_{reason or 'unknown'}")
        return

    # Prima si chiude e si smuta la stanza, poi si parla: la voce puo' uscire da quegli speaker
    await end_live_session(device_id, reason=f"device_{reason}", close_turn=False)
    await _say_live_failed(device_id, session)


async def _say_live_failed(device_id: str, session: LiveSession) -> None:
    """La sessione chiesta a voce non e' partita o e' caduta: lo dice e chiude il turno."""
    from ws_audio_handler import notify_tts_done
    device_config = get_device_speaker_config(device_id) or {}
    try:
        await deliver_final_response(
            _VOICE_MSG_LIVE_INTERRUPTED if session.active else _VOICE_MSG_LIVE_UNAVAILABLE,
            {"source": device_config.get("device_type", "AtomS3R"), "device_id": device_id,
             "room": session.room or "", "location": session.location_id,
             "device_config": device_config, **_live_session_speaker_ctx(session)},
            sound_type="negative")
    except Exception as e:
        logger.error(f"🎙️ Avviso di sessione live fallita non pronunciato su {device_id}: {e}")
        await notify_tts_done(device_id)


def has_hub_live_session(device_id: str) -> bool:
    """True se il device e' in una sessione live sull'hub (full-duplex con Gemini):
    gli annunci sullo speaker interno vanno rifiutati, il device non e' nostro."""
    session = _live_sessions.get(device_id) or _live_sessions.get((device_id or "").upper().strip())
    return session is not None


# ---------------------------------------------------------------------------
# Fase 3, punto 1 (design-voice-live-hub.md sez. 19): live dalla wake word o dal tap
# ---------------------------------------------------------------------------
# Il peer chiede, l'orchestrator decide. Messaggi (sulla WS del device o del relay):
#   peer -> orch  live_start{req_id, trigger:"wake"|"tap", preroll?{codec,rate,b64},
#                            postroll?{...}, command?, via?:"hey_meta"|"webapp"|"tap"}
#                 live_cancel{req_id}
#                 live_session_active{call_id}   (all'accept dell'hub: da qui la stanza si muta)
#                 wake_preroll{req_id?, preroll{...} | b64, score?, model?}   (shadow / cancello)
#   orch -> peer  live_session_start{..., req_id, origin, identified, offer_extra}
#                 live_declined{req_id, reason}
#                 wake_gate{req_id, action:"keep"|"drop", reason, best}
#                 announce{call_id, text, urgent}
_LIVE_REQUEST_TRIGGERS = ("wake", "tap")
# Motivi di live_declined. Con "duplicate" e "voice_gate" il peer torna a riposo senza turno
# classico; con gli altri parte il turno classico in locale.
LIVE_DECLINE_REASONS = ("disabled", "hub_off", "hub_down", "busy", "duplicate", "enrollment",
                        "voice_gate")
# Campo facoltativo `via` del live_start (DIAGNOSI-066, sez. 7): come l'utente ha avviato la
# live sul peer (app degli occhiali: "Hey Meta, apri l'app Jarvis", Web App Jarvis Live, tocco).
# Solo per i log e per l'hub; un valore sconosciuto si ignora.
LIVE_VIA_VALUES = ("hey_meta", "webapp", "tap")


def _live_via(raw) -> Optional[str]:
    if not isinstance(raw, str):
        return None
    via = raw.strip().lower()
    return via if via in LIVE_VIA_VALUES else None


@dataclass
class LiveRequest:
    """live_start in elaborazione (voice ID sul pre-roll): un live_cancel la scarta."""
    device_id: str
    req_id: str
    trigger: str
    started_at: float = field(default_factory=time.monotonic)
    cancelled: bool = False


_live_requests: Dict[str, LiveRequest] = {}
# live_cancel arrivato prima che il task del suo live_start partisse (o per un req_id mai
# visto): device_id -> (req_id, monotonic). Il live_start che arriva dopo si scarta, invece
# di aprire una sessione che il peer ignora e che terrebbe il device e un posto dell'hub
# occupati fino al monitor delle sessioni mai accettate.
_early_cancels: Dict[str, Tuple[str, float]] = {}
_EARLY_CANCEL_TTL_S = 10.0
# Task in background (smute dopo un tentativo fallito): riferimento forte
_live_bg_tasks: set = set()


def _spawn_live_bg(coro) -> asyncio.Task:
    task = asyncio.create_task(coro)
    _live_bg_tasks.add(task)
    task.add_done_callback(_live_bg_tasks.discard)
    return task


def live_on_wake_enabled(device_id: str) -> bool:
    """Flag per il welcome: il peer chiede il live alla wake/al tap solo se e' vero.
    Interruttore generale e idoneita' all'hub (tutti i device idonei sono abilitati).
    L'orchestrator ricontrolla comunque tutto a ogni live_start."""
    if not config.VOICE_LIVE_ON_WAKE:
        return False
    cfg = get_device_speaker_config(device_id)
    if not cfg:
        return False
    import giro
    if cfg.get("device_type") in giro.TIPI_PERSONALI and giro.attivo(device_id):
        # Telefono e orologio parlano all'orchestrator senza wakeword-server: col giro acceso
        # fanno il turno classico, e se non e' un comando la sessione si apre da li'
        return False
    return _hub_available(device_id)


def turno_riservato(device_id: str) -> bool:
    """Il prossimo turno del device e' gia' di qualcuno: enrollment dalla dashboard, risposta a
    Hermes, conferma L3 del percorso senza giro."""
    return bool(_active_enrollments() or device_id in _ai_agent_followup_triggered
                or device_id in _l3_confirm_pending)


def contesto_device(device_id: str) -> dict:
    """Contesto di un turno senza una frase (nessuno da riconoscere): solo l'utente fisso di
    telefono e orologio e' noto."""
    cfg = get_device_speaker_config(device_id) or {}
    location = _voice_device_location(cfg) if cfg else get_default_location_id()
    ctx = {"source": cfg.get("device_type", "AtomS3R"), "device_id": device_id, "mic_id": device_id,
           "room": _voice_device_room(cfg, location), "location": location, "device_config": cfg,
           "speaker_id": None, "speaker_name": "Sconosciuto", "is_admin": False, "speaker_identified": False}
    user = get_user_by_id(cfg["forced_user_id"]) if cfg.get("forced_user_id") else None
    if user:
        ctx.update(speaker_id=user.id, speaker_name=user.name, is_admin=user.is_admin,
                   speaker_identified=True, identification_method="forced_device")
    return ctx


def _hub_session_count() -> int:
    """Sessioni hub aperte piu' le richieste in volo: l'hub ne regge VOICE_LIVE_HUB_MAX_SESSIONS."""
    return len(_live_sessions) + len(_live_requests)


def _active_enrollments() -> list:
    try:
        return voice_recognizer.get_all_active_enrollments()
    except Exception:
        return []


async def _send_live_message(device_id: str, msg: dict) -> bool:
    from ws_audio_handler import send_device_message
    return await send_device_message(device_id, msg)


def _drop_hub_session_silently(device_id: str, session: "LiveSession", reason: str) -> None:
    """Toglie una sessione hub nata da wake/tap senza dire niente al peer (niente
    live_session_end, niente tts_done: il peer sta gia' facendo il classico o e' tornato
    a riposo) e smuta in background, solo se la stanza era stata mutata."""
    if _live_sessions.get(device_id) is session:
        _live_sessions.pop(device_id, None)
    logger.info(f"🎙️ Sessione hub {session.hub_call_id} ({session.origin}) di {device_id} tolta "
                f"in silenzio: {reason}")
    if session.preparata and not session.active:
        # Se il peer non si e' mai presentato l'hub la tiene ancora aperta; altrimenti non fa niente
        _spawn_live_bg(_hub_messaggio({"type": "prewarm_cancel", "call_id": session.hub_call_id}))
    if session.muted or device_id in _room_mute_tasks:
        _spawn_live_bg(_end_room_mute(device_id, reason))


async def end_hub_session_for_turn(device_id: str) -> None:
    """Turno audio (audio_start o parlato) durante una sessione hub: il device ne e' uscito.
    Origine phrase: come in Fase 2 (live_session_end senza chiudere il turno, smute atteso).
    Origine wake/tap: tolta in silenzio con lo smute in background, per non ritardare il
    ready del turno classico."""
    session = _live_sessions.get(device_id)
    if not session:
        return
    if session.origin in _LIVE_REQUEST_TRIGGERS:
        _drop_hub_session_silently(device_id, session, "turn_during_hub")
        return
    await end_live_session(device_id, reason="turn_during_hub", close_turn=False)


def find_hub_session_by_call_id(call_id: Optional[str]) -> Optional["LiveSession"]:
    if not call_id:
        return None
    for s in list(_live_sessions.values()):
        if s.hub_call_id == call_id:
            return s
    return None


def _voice_device_room(device_config: Optional[dict], location: str) -> str:
    """La stanza di un device per i comandi: il friendly_name, solo se e' davvero una
    stanza della casa (un telefono si chiama "Fold 7 Marco"), altrimenti "Unknown"."""
    if not device_config:
        return "Unknown"
    nome = device_config.get("friendly_name", "Unknown")
    try:
        import router_model as _rm
        return _rm.stanza_valida(location, nome) or "Unknown"
    except Exception:
        return nome or "Unknown"


async def handle_live_start(device_id: str, msg: dict) -> None:
    """live_start dal peer: apre subito la sessione hub, oppure live_declined.

    Rifiuta prima di qualunque calcolo (device non abilitato o non idoneo, doppione in
    casa, sessione o richiesta gia' in corso, hub pieno, enrollment attivo, hub giu').
    Poi l'identita': forzata (telefono, orologio) oppure voice ID sul pre-roll con tetto di
    600 ms e soglie per clip corte; senza identita' si parte come "Famiglia" (identified
    false: l'hub offre il tool di identificazione). Ogni risposta riporta il req_id.
    """
    t0 = time.monotonic()
    msg = msg if isinstance(msg, dict) else {}
    req_id = str(msg.get("req_id") or "").strip()[:64]
    trigger = str(msg.get("trigger") or "").strip().lower()
    via = _live_via(msg.get("via"))
    via_log = f", via={via}" if via else (", via=?" if "via" in msg else "")

    async def decline(reason: str) -> None:
        logger.info(f"🎙️ live_start {device_id} ({trigger or '?'}{via_log}, req={req_id}) rifiutato: {reason}")
        await _send_live_message(device_id, {"type": "live_declined", "req_id": req_id, "reason": reason})

    if not req_id or trigger not in _LIVE_REQUEST_TRIGGERS:
        logger.warning(f"🎙️ live_start {device_id} malformato (req_id={req_id!r}, trigger={trigger!r})")
        await decline("disabled")
        return
    early = _early_cancels.pop(device_id, None)
    if early and early[0] == req_id and t0 - early[1] < _EARLY_CANCEL_TTL_S:
        logger.info(f"🎙️ live_start {device_id} (req={req_id}) gia' annullato dal peer: scartato")
        return
    cfg = get_device_speaker_config(device_id)
    if not config.VOICE_LIVE_ON_WAKE or not cfg:
        await decline("disabled")
        return
    import giro
    caps = {str(c) for c in msg["caps"]} if isinstance(msg.get("caps"), list) else set()
    col_giro = giro.attivo(device_id, caps)
    if col_giro and giro.CAP_FRASE not in caps and cfg.get("device_type") in giro.TIPI_PERSONALI:
        await decline("disabled")  # flag vecchio in cache: fa il turno classico, dove c'e' il giro
        return
    if not _hub_eligible(device_id):
        await decline("hub_off")
        return
    location = _voice_device_location(cfg)
    # Il primo della casa vince anche se poi viene rifiutato per un altro motivo: cosi' una
    # wake sentita da due device produce un solo turno, live o classico.
    # Solo le wake: un tap e' un gesto voluto su UN device, non la stessa wake sentita due
    # volte. Con "duplicate" il peer torna a riposo senza classico, quindi un tap (o una wake
    # vera subito dopo il tap di qualcun altro) andrebbe perso in silenzio.
    if trigger == "wake" and not live_wake.claim_home(location, device_id):
        await decline("duplicate")
        return
    if device_id in _live_sessions or device_id in _live_requests:
        await decline("busy")
        return
    if _hub_session_count() >= config.VOICE_LIVE_HUB_MAX_SESSIONS:
        await decline("busy")
        return
    if _active_enrollments():
        await decline("enrollment")
        return
    if live_wake.fallback_blocked(device_id) or not live_wake.breaker.allow():
        await decline("hub_down")
        return

    req = LiveRequest(device_id=device_id, req_id=req_id, trigger=trigger, started_at=t0)
    _live_requests[device_id] = req
    g = pronta = preparo = None
    try:
        if col_giro and giro.CAP_FRASE in caps:
            # L'ascolto parte subito, il voice ID sul pre-roll gli gira accanto
            g = await giro.apri_davanti(device_id, req_id, trigger, caps, live_wake.decode_pcm(msg.get("preroll")))
            if g is None:
                return
        room = _voice_device_room(cfg, location)
        speaker_id, speaker_name, strong = None, "Sconosciuto", False
        forced = cfg.get("forced_user_id")
        if forced:
            user = get_user_by_id(forced)
            if user:
                speaker_id, speaker_name, strong = user.id, user.name, True
            logger.info(f"🎯 live_start {device_id}: identita' forzata {speaker_name} (uid={forced})")
        else:
            pre = live_wake.decode_pcm(msg.get("preroll"))
            post = live_wake.decode_pcm(msg.get("postroll"))
            clip = (pre or b"") + (post or b"")
            if len(clip) > int(live_wake.MAX_START_CLIP_S * live_wake.BYTES_PER_S):
                clip = clip[-int(live_wake.MAX_START_CLIP_S * live_wake.BYTES_PER_S):]
            verdict = await live_wake.score_clip(clip or None, config.LIVE_WAKE_ID_CAP_MS / 1000.0)
            logger.info(f"🎯 live_start {device_id} voice ID sul pre-roll: {verdict.summary()}")
            if clip:
                import voice_corpus
                voice_corpus.save_clip(device_id, "live_start", clip, {
                    "trigger": trigger, "req_id": req_id, "voice_id": verdict.summary()})
            if trigger == "wake":
                keep, why = live_wake.gate_decision(verdict)
                if not keep:
                    if _live_requests.get(device_id) is req and not req.cancelled:
                        await decline("voice_gate")
                    return
            uid = live_wake.decide(verdict, config.LIVE_WAKE_ID_THRESHOLD, config.LIVE_WAKE_ID_MARGIN)
            user = get_user_by_id(uid) if uid is not None else None
            if user:
                speaker_id, speaker_name, strong = user.id, user.name, True

        if _live_requests.get(device_id) is not req or req.cancelled:
            logger.info(f"🎙️ live_start {device_id} (req={req_id}) annullato dal peer durante il voice ID")
            return
        passaggio = None
        if g is not None:
            pronta = LiveSession(
                device_id=device_id, user_id=speaker_id, speaker_name=speaker_name, location_id=location, room=room,
                hub_call_id=uuid.uuid4().hex[:8], origin=trigger, req_id=req_id,
                identified=_speaker_known(speaker_id, speaker_name), via=via)
            preparo = _hub_prepara(pronta)
            passaggio = await giro.verdetto(g, (config.GIRO_FRASE_MAX_MS + 6000) / 1000)
            if _live_requests.get(device_id) is not req or req.cancelled:
                return
            if passaggio == giro.RIPOSO:
                await decline("voice_gate")
                return
            if not isinstance(passaggio, giro.Passaggio):
                return  # comando per la casa: il giro lo porta avanti da se'
            if passaggio.speaker and not forced:
                # La voce sulla frase vale piu' di quella sul pre-roll
                speaker_id, speaker_name = passaggio.speaker["speaker_id"], passaggio.speaker["speaker_name"]
        _live_requests.pop(device_id, None)
        if device_id in _live_sessions:
            await decline("busy")
            return
        if strong and speaker_id is not None and not forced:
            # Solo match con soglia e distacco: un match sbagliato sposterebbe in un'altra casa
            # i comandi del telefono di quella persona. Non un device personale (identita'
            # forzata: telefono, watch, occhiali): la sua casa E' quella dell'utente
            # (_voice_device_location), riscriverla rinfrescherebbe solo updated_at e
            # user_context la presenterebbe come appena confermata a voce (revisione 14/12).
            set_user_location(speaker_id, location, "voice")

        session = await start_live_session(
            device_id=device_id, speaker_id=speaker_id, speaker_name=speaker_name,
            location_id=location, room=room, origin=trigger, req_id=req_id,
            command=bool(msg.get("command")), requested_at=t0, via=via,
            richiesta=passaggio.richiesta if passaggio else None,
            replay=passaggio.replay if passaggio else None,
            call_id=pronta.hub_call_id if pronta else None)
        if _live_sessions.get(device_id) is session:
            pronta = None  # la prende l'offer del peer
            logger.info(f"🎙️ live_start {device_id} ({trigger}{via_log}, req={req_id}) -> live_session_start "
                        f"call_id={session.hub_call_id} speaker={speaker_name} "
                        f"identified={session.identified} in {int((time.monotonic() - t0) * 1000)}ms")
    except Exception as e:
        logger.error(f"🎙️ live_start {device_id} fallito: {e}", exc_info=True)
        if _live_requests.get(device_id) is req and not req.cancelled:
            await decline("hub_down")
    finally:
        if _live_requests.get(device_id) is req:
            _live_requests.pop(device_id, None)
        if g is not None and g.davanti:
            g.annulla("live_start chiuso")
        if pronta is not None:
            _spawn_live_bg(_hub_messaggio({"type": "prewarm_cancel", "call_id": pronta.hub_call_id}, preparo))


async def handle_live_cancel(device_id: str, req_id: Optional[str]) -> bool:
    """live_cancel dal peer (timeout di 2,5 s, tap, doppio tap, pressione lunga): scarta la
    richiesta in volo o toglie in silenzio la sessione nata da quel req_id. True se c'era un
    giro a turni su quella richiesta (l'ascolto va chiuso)."""
    req_id = str(req_id or "").strip()
    if not req_id:
        return False
    import giro
    nel_giro = giro.annulla(device_id, "live_cancel", req_id)
    await _scarta_live(device_id, req_id, nel_giro)
    return nel_giro


async def _scarta_live(device_id: str, req_id: str, nel_giro: bool) -> None:
    req = _live_requests.get(device_id)
    if req is not None and req.req_id == req_id:
        req.cancelled = True
        _live_requests.pop(device_id, None)
        logger.info(f"🎙️ live_cancel {device_id} (req={req_id}): richiesta scartata")
        return
    session = _live_sessions.get(device_id)
    if session is not None and session.req_id == req_id:
        _drop_hub_session_silently(device_id, session, "live_cancel")
        return
    if nel_giro:
        return
    _early_cancels[device_id] = (req_id[:64], time.monotonic())
    logger.info(f"🎙️ live_cancel {device_id} (req={req_id}) senza richiesta ne' sessione: ignorato")


async def handle_live_session_active(device_id: str, call_id: Optional[str]) -> None:
    """L'hub ha accettato (accept tardivo: contesto e Gemini pronti). Per le origini wake e
    tap la stanza si muta da qui; chiude anche il circuit breaker."""
    session = _live_sessions.get(device_id)
    if not session:
        logger.info(f"🎙️ live_session_active da {device_id} senza sessione hub: ignorato")
        return
    if call_id and call_id != session.hub_call_id:
        logger.info(f"🎙️ live_session_active da {device_id} per call_id={call_id} "
                    f"(in corso {session.hub_call_id}): ignorato")
        return
    if session.active:
        return
    session.active = True
    live_wake.breaker.record_success()
    took = (f", {time.monotonic() - session.requested_at:.2f}s dal live_start"
            if session.requested_at else "")
    logger.info(f"🎙️ live_session_active {device_id} call_id={session.hub_call_id} "
                f"origin={session.origin}{f' via={session.via}' if session.via else ''}{took}")
    if session.origin in _LIVE_REQUEST_TRIGGERS and not session.muted:
        _start_room_mute(session)


async def handle_wake_preroll(device_id: str, msg: dict) -> None:
    """wake_preroll dal wakeword-server: voice ID sul pre-roll di una wake.

    Shadow (WAKE_PREROLL_SHADOW): solo i punteggi nei log e il confronto col voice ID sulla
    frase che segue; l'audio non si salva (salvo VOICE_CORPUS_ENABLED). Cancello
    (WAKE_VOICE_GATE): risposta wake_gate keep/drop; spento, la risposta e' subito "keep".
    Con "gate": false il wakeword-server non aspetta un verdetto (solo shadow): nessuna
    risposta. Scartare richiede entrambi gli interruttori accesi.
    """
    msg = msg if isinstance(msg, dict) else {}
    req_id = msg.get("req_id")
    wants_answer = msg.get("gate", True) is not False
    raw = msg.get("preroll") or ({"b64": msg.get("b64"), "codec": msg.get("codec"),
                                  "rate": msg.get("rate")} if msg.get("b64") else None)
    pcm = live_wake.decode_pcm(raw)
    meta = {"score": msg.get("score"), "model": msg.get("model")}

    async def answer(keep: bool, reason: str, best: float = 0.0) -> None:
        if not wants_answer:
            return
        await _send_live_message(device_id, {"type": "wake_gate", "req_id": req_id,
                                             "action": "keep" if keep else "drop",
                                             "reason": reason, "best": round(best, 3)})

    gate_on = config.WAKE_VOICE_GATE and wants_answer
    if not gate_on:
        await answer(True, "gate_off")
        if not config.WAKE_PREROLL_SHADOW:
            return
    cap_s = config.WAKE_VOICE_GATE_CAP_MS / 1000.0 if gate_on else 2.0
    verdict = await live_wake.score_clip(pcm, cap_s)
    keep, why = live_wake.gate_decision(verdict)
    logger.info(f"🎯 Wake pre-roll {device_id} (score wake={meta['score']}, {meta['model'] or '-'}): "
                f"{verdict.summary()} -> {'tenuta' if keep else 'SCARTATA'} ({why}"
                f"{', cancello acceso' if gate_on else ', shadow'})")
    if config.WAKE_PREROLL_SHADOW:
        live_wake.remember_shadow(device_id, verdict, meta)
        if pcm:
            import voice_corpus
            voice_corpus.save_clip(device_id, "wake_preroll", pcm, {
                **meta, "voice_id": verdict.summary(), "gate": why})
    if gate_on:
        await answer(keep, why, verdict.best)


# Annunci durante una sessione hub (19.12 D6): un annuncio o un allarme per un device, o
# per una stanza, con una sessione hub attiva non va sugli speaker (mutati) ma al peer, che
# lo inoltra all'hub: lo legge Gemini. Solo sessioni "active": il live_session_active lo
# mandano solo i peer che conoscono anche il messaggio announce; con gli altri resta il
# comportamento di oggi (annuncio rifiutato, il chiamante ripiega sul testo).

def active_hub_session_for(device_id: Optional[str] = None, location_id: Optional[str] = None,
                           room: Optional[str] = None,
                           media_player_id: Optional[str] = None) -> Optional["LiveSession"]:
    sessions = [s for s in list(_live_sessions.values()) if s.active]
    if not sessions:
        return None
    norm = lambda d: (d or "").upper().strip()  # noqa: E731
    if device_id:
        for s in sessions:
            if norm(s.device_id) == norm(device_id):
                return s
    loc = (location_id or "").lower()
    if media_player_id and loc:
        try:
            import live_room_mute
            holders = {norm(h) for h in live_room_mute.holders(location_id, media_player_id)}
        except Exception:
            holders = set()
        for s in sessions:
            if norm(s.device_id) in holders:
                return s
    if room and loc and room.strip().lower() not in ("unknown", "sconosciuto", ""):
        for s in sessions:
            if (s.location_id or "").lower() == loc and (s.room or "").lower() == room.lower():
                return s
    return None


async def announce_to_live_session(session: "LiveSession", text: str, urgent: bool = False) -> bool:
    ok = await _send_live_message(session.device_id, {
        "type": "announce", "call_id": session.hub_call_id, "text": text, "urgent": bool(urgent)})
    logger.info(f"📣 Annuncio {'urgente ' if urgent else ''}alla sessione hub {session.hub_call_id} "
                f"({session.device_id}): {'inoltrato' if ok else 'NON inoltrato'} - {text[:80]!r}")
    return ok


async def redirect_speak_to_live_session(text: str, media_player_id: Optional[str],
                                         location_id: Optional[str], urgent: bool = False) -> bool:
    """Chiamata da integrations.speak: True se il media_player e' mutato da una sessione hub
    attiva e il testo e' andato al peer della sessione invece che all'Echo muto."""
    if not text or not media_player_id:
        return False
    session = active_hub_session_for(location_id=location_id, media_player_id=media_player_id)
    if session is None:
        return False
    return await announce_to_live_session(session, text, urgent)


# Stanza muta durante la sessione hub (live_room_mute): il mute parte in background
# all'apertura; ogni chiusura aspetta il mute in volo e poi ripristina.
_room_mute_tasks: Dict[str, asyncio.Task] = {}


def _start_room_mute(session: "LiveSession") -> None:
    import live_room_mute
    device_id = session.device_id
    session.muted = True

    async def _run():
        try:
            await live_room_mute.mute_room(device_id, session.location_id, session.room)
        except Exception as e:
            logger.error(f"🔇 Live mute {device_id} fallito: {e}")
        # Sessione finita mentre si mutava (la chiusura puo' essere passata prima che
        # il mute partisse): niente stanza muta senza sessione.
        if not has_hub_live_session(device_id):
            try:
                await live_room_mute.unmute_room(device_id, "ended_while_muting")
            except Exception as e:
                logger.error(f"🔊 Live unmute {device_id} fallito: {e}")

    _room_mute_tasks[device_id] = asyncio.create_task(_run())


async def _end_room_mute(device_id: str, reason: str) -> None:
    """Ripristina la stanza del device. Non solleva mai: la chiusura non deve fallire per HA."""
    import live_room_mute
    task = _room_mute_tasks.pop(device_id, None)
    if task is not None and not task.done():
        try:
            await task
        except Exception:
            pass
    try:
        await live_room_mute.unmute_room(device_id, reason)
    except Exception as e:
        logger.error(f"🔊 Live unmute {device_id} ({reason}) fallito: {e}")


async def handle_hub_device_disconnect(device_id: str, call_id: Optional[str]) -> None:
    """Il device (o il suo wakeword-server) si e' disconnesso durante una sessione hub.
    Se torna entro la grazia l'hello chiude la sessione (device_reconnect); se non torna,
    la si chiude qui, cosi' la stanza non resta muta fino al tetto di sicurezza."""
    await asyncio.sleep(config.VOICE_LIVE_HUB_DISCONNECT_GRACE_S)
    session = _live_sessions.get(device_id)
    if not session or session.hub_call_id != call_id:
        return
    if device_id.upper().strip() in await get_connected_devices():
        return
    logger.warning(f"🎙️ {device_id} disconnesso da {config.VOICE_LIVE_HUB_DISCONNECT_GRACE_S:.0f}s "
                   f"durante la sessione hub {call_id}: la chiudo")
    await end_live_session(device_id, reason="device_disconnect")


async def live_session_monitor():
    """Ogni 10 s: silenzio e durata li gestisce l'hub, qui solo le sessioni wake/tap mai
    accettate e il tetto di sicurezza."""
    while True:
        await asyncio.sleep(10)
        now = time.time()
        for device_id, session in list(_live_sessions.items()):
            if (session.origin in _LIVE_REQUEST_TRIGGERS and not session.active
                    and now - session.started_at > config.LIVE_ACTIVE_TIMEOUT_S):
                logger.warning(f"🎙️ Sessione hub {session.hub_call_id} ({session.origin}) di "
                               f"{device_id} mai accettata dopo {now - session.started_at:.0f}s")
                _drop_hub_session_silently(device_id, session, "never_active")
            elif now - session.started_at > session.max_duration_s:
                logger.info(f"🎙️ Live session hub timeout (tetto di sicurezza): {device_id}")
                await end_live_session(device_id, reason="max_duration")


def get_live_session(device_id: str) -> Optional[LiveSession]:
    """Get live session for a device, or None."""
    return _live_sessions.get(device_id)


# ===========================================================================
# HELPER: TTS Completion Polling (replaces duration estimates)
# ===========================================================================

# Pending post-TTS tasks per device (for cancellation on speaker_stop)
_pending_tts_tasks: Dict[str, asyncio.Task] = {}


async def wait_for_tts_completion(
    media_player_id: str,
    location_id: str,
    text_length: int = 0,
    max_wait: float = 90.0,
    poll_interval: float = 0.2,
) -> float:
    """
    Wait for Alexa TTS playback to finish.

    Hybrid approach:
    - First tries polling the media_player entity state (future-proof: works if
      alexa_media_player integration is patched to report TTS as "playing")
    - If no "playing" state is detected within 3s, falls back to a text-length
      estimate calibrated empirically (TTS Calibration 2026-02-25, R²=0.9977)

    Returns actual time waited (seconds).
    """
    # Calibrated coefficients (tts-calibration 2026-02-25, echo_dot_garage, 78 phrases)
    # duration_s = A * chars + B  (R²=0.9977, P95 error=1.27s)
    TTS_COEFF_A = 0.063051        # seconds per character (~15.9 chars/s)
    TTS_COEFF_B = -0.071          # intercept
    TTS_SAFETY_MARGIN = 1.10      # +10% buffer
    TTS_NOTIFY_LATENCY = 1.982    # notify → speech start (measured)
    MIN_WAIT = 3.0
    TTS_CAP_FACTOR = 1.5          # cap on polling when the player never stops "playing"
    TTS_CAP_SLACK_S = 3.0
    if text_length > 0:
        speech_est = (TTS_COEFF_A * text_length + TTS_COEFF_B) * TTS_SAFETY_MARGIN
        estimated = max(MIN_WAIT, speech_est + TTS_NOTIFY_LATENCY)
    else:
        estimated = MIN_WAIT
    # A player that reports "playing" for something else (the Bose soundbar playing the TV over
    # ARC) never goes back to idle: every reply waited the full 90 s and the voice device stayed
    # "thinking", deaf to the wake word (2026-10-29: 11/11 replies on the Bose at ~90 s). With a
    # known text length the wait is capped well above the calibrated estimate.
    if text_length > 0:
        max_wait = min(max_wait, estimated * TTS_CAP_FACTOR + TTS_CAP_SLACK_S)

    start = time.time()
    was_playing = False
    consecutive_not_playing = 0
    polling_gave_up = False

    while (time.time() - start) < max_wait:
        try:
            state_data = await multi_ha.get_state(location_id, media_player_id)
            if state_data:
                current_state = (state_data.get("state") or "").lower()
                if current_state == "playing":
                    was_playing = True
                    consecutive_not_playing = 0
                elif was_playing:
                    consecutive_not_playing += 1
                    if consecutive_not_playing >= 2:
                        # Two consecutive non-playing polls → TTS done
                        break
                elif not was_playing and (time.time() - start) > 3.0:
                    # Polling can't see TTS state (expected with current alexa_media_player)
                    # Fall back to time estimate
                    polling_gave_up = True
                    break
        except Exception as e:
            logger.debug(f"TTS poll error for {media_player_id}: {e}")

        await asyncio.sleep(poll_interval)

    if polling_gave_up:
        # Wait remaining estimated time (subtract time already spent polling)
        remaining = estimated - (time.time() - start)
        if remaining > 0:
            logger.info(f"🔊 TTS polling: no state change detected, using estimate "
                        f"({estimated:.1f}s for {text_length} chars, waiting {remaining:.1f}s more)")
            await asyncio.sleep(remaining)

    duration = time.time() - start
    logger.info(f"🔊 TTS completion: {media_player_id} after {duration:.1f}s "
                f"(polling={'detected' if was_playing else 'fallback_estimate'})")
    return duration


async def _post_tts_handler(
    media_player_id: str,
    location_id: str,
    room: str,
    device_id: str,
    is_multi_turn: bool = False,
    text_length: int = 0,
):
    """
    Background task: after TTS is sent to Alexa, wait for playback to finish, then:
    1. Clear speaking state
    2. Send tts_done to device (BUSY → IDLE)
    3. If multi-turn: trigger device to listen again
    """
    try:
        duration = await wait_for_tts_completion(media_player_id, location_id, text_length=text_length)

        # Clear speaking state
        async with speaking_state_lock:
            if room in speaking_state:
                del speaking_state[room]
                logger.info(f"🔇 Speaking state cleared (TTS done after {duration:.1f}s)")

        if is_multi_turn and device_id and device_id != "unknown":
            # Multi-turn: trigger listen directly (skip tts_done to keep relay open)
            # Device transitions BUSY → LISTENING without going through IDLE
            success = await trigger_device_listen(device_id, silent=True)
            if success:
                _ai_agent_followup_triggered.add(device_id)
                logger.info(f"🔄 Multi-turn: triggered listen on {device_id} "
                            f"(after {duration:.1f}s TTS)")
            else:
                logger.warning(f"🔄 Multi-turn: failed to trigger {device_id}")
        elif device_id and device_id != "unknown":
            # Not multi-turn: notify device TTS is done (BUSY → IDLE, closes relay)
            from ws_audio_handler import notify_tts_done
            await notify_tts_done(device_id)

    except asyncio.CancelledError:
        logger.info(f"Post-TTS handler cancelled for device {device_id} (speaker_stop?)")
    except Exception as e:
        logger.error(f"Post-TTS handler error for device {device_id}: {e}")
    finally:
        _pending_tts_tasks.pop(device_id, None)


def schedule_post_tts(
    media_player_id: str,
    location_id: str,
    room: str,
    device_id: str,
    is_multi_turn: bool = False,
    text_length: int = 0,
):
    """
    Schedule a post-TTS handler that polls Alexa state and handles completion.
    Cancels any existing handler for this device.
    """
    # Cancel existing task for this device
    existing = _pending_tts_tasks.get(device_id)
    if existing and not existing.done():
        existing.cancel()
        logger.debug(f"Cancelled previous post-TTS task for {device_id}")

    task = asyncio.create_task(
        _post_tts_handler(media_player_id, location_id, room, device_id, is_multi_turn, text_length)
    )
    _pending_tts_tasks[device_id] = task
    _background_tasks.add(task)
    task.add_done_callback(_background_tasks.discard)
    return task


def cancel_pending_tts_task(device_id: str):
    """Cancel pending post-TTS handler for a device (called on speaker_stop)."""
    task = _pending_tts_tasks.pop(device_id, None)
    if task and not task.done():
        task.cancel()
        logger.info(f"Cancelled post-TTS task for {device_id} (speaker_stop)")


# ===========================================================================
# HELPER: Location Context
# ===========================================================================

def extract_location_from_device(device_id: str) -> Optional[str]:
    """
    Estrae location da device_id.
    1. Prima cerca nel DB voice_devices (path principale per NabuVoice e device configurati)
    2. Fallback: parsing legacy atoms3r_wagmi_salotto -> wagmi
    """
    if not device_id:
        return None

    # Path principale: DB lookup
    device_config = get_device_speaker_config(device_id.upper().strip())
    if device_config and device_config.get("location_id"):
        return device_config["location_id"]

    # Fallback legacy: atoms3r_location_room format
    parts = device_id.lower().split('_')
    if len(parts) >= 2:
        potential_location = parts[1]
        loc = get_location(potential_location)
        if loc:
            return potential_location
    return None


async def resolve_telegram_location(user_id: int, text: str, router_data: dict) -> tuple:
    """
    Risolve la location per un comando Telegram.

    Returns:
        (location_id, needs_keyboard): location risolta o None, True se serve keyboard
    """
    # 1. Check se il router ha parsato una location esplicita
    payload_location = router_data.get("payload", {}).get("location")
    if payload_location and payload_location not in ["unknown", "reset"]:
        # Verifica che la location esista
        loc = get_location(payload_location)
        if loc and loc.enabled:
            # Aggiorna user location (inline)
            set_user_location(user_id, payload_location, "telegram_inline")
            return payload_location, False

    # 2. Check sticky location
    user_loc = get_user_location(user_id)
    if user_loc and user_loc.source in ["telegram_sticky", "telegram_inline"]:
        # Verifica che la location sia ancora valida
        loc = get_location(user_loc.location_id)
        if loc and loc.enabled:
            return user_loc.location_id, False

    # 3. Nessuna location -> serve keyboard
    return None, True


async def send_location_keyboard(chat_id: str, original_text: str, action_context: dict):
    """Invia keyboard inline per selezione location."""
    import aiohttp

    locations = get_all_locations(enabled_only=True)

    # Serializza contesto per callback
    action_id = str(uuid.uuid4())[:8]
    save_action(action_id, {
        "type": "location_select",
        "original_text": original_text,
        "action_context": action_context
    })

    keyboard = {
        "inline_keyboard": [[
            {"text": f"🏠 {loc.name}", "callback_data": f"loc_{loc.id}_{action_id}"}
            for loc in locations
        ]]
    }

    url = f"{config.TELEGRAM_API_URL}/sendMessage"
    payload = {
        "chat_id": chat_id,
        "text": "📍 In quale casa vuoi eseguire questo comando?",
        "reply_markup": keyboard
    }

    try:
        async with aiohttp.ClientSession() as session:
            async with session.post(url, json=payload, timeout=config.TIMEOUTS["telegram"]) as resp:
                return resp.status == 200
    except Exception as e:
        logger.error(f"Send location keyboard error: {e}")
        return False


def get_room_speakers(location_id: str) -> dict:
    """
    Restituisce il mapping stanza -> speaker per una location.
    Legge dall'entity map nel database, con fallback a valori di default.
    """
    from database import get_entities_by_type

    # Cerca media_players nell'entity map della location
    try:
        media_players = get_entities_by_type(location_id, "media_player")
        if media_players:
            speakers = {}
            for mp in media_players:
                room = mp["room"].lower()
                # Converti nome entity in entity_id (es. "Echo Camera" -> "media_player.echo_camera")
                entity_name = mp["name"].lower().replace(" ", "_")
                entity_id = f"media_player.{entity_name}"
                # Prendi il primo speaker di ogni stanza
                if room not in speakers:
                    speakers[room] = entity_id
            if speakers:
                return speakers
    except Exception as e:
        logger.warning(f"Could not load speakers from DB for {location_id}: {e}")

    # Fallback: se entity map non disponibile, usa solo il fallback speaker da config/DB
    fallback_speaker = get_global_preference("default_fallback_speaker", config.DEFAULT_FALLBACK_SPEAKER)
    return {"default": fallback_speaker}


# ===========================================================================
# HELPER: Speaker Context
# ===========================================================================

def build_speaker_context(audio_bytes: Optional[bytes], source: str, explicit_speaker: Optional[str] = None) -> dict:
    """
    Costruisce il contesto speaker da varie fonti.

    Priority:
    1. Speaker esplicito (es. da Telegram con username)
    2. Voice recognition (da audio)
    3. Fallback a "Sconosciuto"
    """
    if explicit_speaker:
        user = get_user_by_name(explicit_speaker)
        if user:
            return {
                "speaker_id": user.id,
                "speaker_name": user.name,
                "is_admin": user.is_admin,
                "speaker_identified": True,
                "identification_method": "explicit"
            }

    if audio_bytes and source in config.VOICE_SOURCES:
        return get_speaker_context(audio_bytes)

    # Fallback
    return {
        "speaker_id": None,
        "speaker_name": "Sconosciuto",
        "is_admin": False,
        "speaker_identified": False,
        "identification_method": "none"
    }


# ===========================================================================
# AI_AGENT STUB (Phase 4)
# ===========================================================================

async def _prewarm_voice_agent():
    """Tiene calda la corsia voce (hermes-shared): il primo giro con skill+tool
    casa costa ~50s; il warmup all'avvio (sessione 'marco') rende la prima
    domanda vera un turno warm (~10s). Il re-warm periodico copre i casi che
    l'orchestrator non vede: restart di hermes e scadenza della sessione —
    la domanda è volutamente 'vera' (tool casa) così una sessione fredda
    ricarica skill e ricette, non solo il keepalive."""
    if not config.AI_AGENT_URL_VOICE:
        return
    await asyncio.sleep(45)  # lascia stabilizzare l'avvio
    while True:
        try:
            ctx = {"location": get_default_location_id() or "wagmi",
                   "source": "AtomS3R", "room": "Ufficio",
                   "speaker_name": "Marco", "speaker_id": 1,
                   "speaker_identified": True}
            t0 = time.time()
            resp, _ = await forward_to_ai_agent(
                "Warmup silenzioso di sistema: leggi il totale kWh di ieri dal report "
                "energia e rispondi SOLO con il numero, nessun testo.",
                ctx, hint="warmup", session_user="marco")
            logger.info(f"Voice-agent prewarm ok in {time.time()-t0:.0f}s: {str(resp)[:60]!r}")
        except Exception as e:
            logger.warning(f"Voice-agent prewarm fallito: {e}")
        await asyncio.sleep(config.VOICE_PREWARM_INTERVAL)


async def _run_home_digest():
    """FASE 4: chiede a hermes (corsia voce, sessione dedicata 'digest') il
    digest comportamentale di ieri e lo salva in jarvis-memory come evento di
    famiglia (profilo shared, source=digest) — testo integro, nessuna estrazione,
    ricercabile da memory_search e dal prefetch di hermes; escluso dal consolidamento."""
    import httpx
    from datetime import timedelta
    tz = zoneinfo.ZoneInfo("Europe/Rome")
    yesterday = (datetime.now(tz) - timedelta(days=1)).strftime("%Y-%m-%d")
    ctx = {"location": get_default_location_id() or "wagmi",
           "source": "AtomS3R", "room": "Ufficio",
           "speaker_name": "Marco", "speaker_id": 1,
           "speaker_identified": True}
    prompt = (
        f"Digest giornaliero della casa per ieri {yesterday}. Usa i tool temporali:\n"
        "1) energy_report con days=2: totale kWh di ieri, i 3-4 dispositivi più "
        "energivori, confronto col giorno prima, minimo tensione fase A.\n"
        "2) get_statistics (period=hour) su temperatura e umidità di 2-3 zone "
        "principali: range notte/giorno, eventuale rischio condensa.\n"
        "3) Se noti un'anomalia energetica, approfondisci con get_history sul "
        "dispositivo sospetto.\n"
        "Chiama i tool ADESSO: non usare numeri che ricordi da conversazioni "
        "precedenti. Output: 6-10 righe in italiano, fatti concreti con numeri, "
        "evidenzia ciò che è ANOMALO rispetto al giorno precedente. Scrivi i numeri in "
        "cifre (es. 32,4 kWh), non in lettere: è un testo da archiviare, non da leggere a voce. Il digest deve "
        "iniziare ESATTAMENTE con 'DIGEST CASA' — tutto ciò che scrivi prima verrà "
        "scartato."
    )
    t0 = time.time()
    # Sessione FRESCA per ogni digest (datata): una sessione riusata risponde
    # coi numeri del giorno prima ricordati invece di richiamare i tool.
    resp, _ = await forward_to_ai_agent(prompt, ctx, hint="digest",
                                        session_user=f"digest-{yesterday}")
    # Guardia anti-fallback: se hermes è giù, forward_to_ai_agent ripiega sul
    # Qwen locale (senza tool) — non salvare un digest inventato. Il marker "DIGEST CASA"
    # basta come prova (la corsia voce a volte scrive i numeri in lettere: 30/09 scartato così).
    if not resp or len(resp) < 120 or ("DIGEST CASA" not in resp and sum(c.isdigit() for c in resp) < 3):
        logger.warning(f"Home digest scartato (risposta sospetta): {str(resp)[:100]!r}")
        return
    # Trim della narrazione tra i tool-call (lo stream SSE concatena tutto):
    # teniamo dal marker in poi.
    _mark = resp.find("DIGEST CASA")
    if _mark > 0:
        resp = resp[_mark:]
    payload = {
        "statement": f"[Digest casa {ctx['location']} {yesterday}] {resp.strip()}",
        "type": "event",
        "profile": "shared",
        "source": "digest",
        "valid_from": yesterday,
        "evidence": {"date": yesterday, "location": ctx["location"], "agent_id": "jarvis-home-digest"},
    }
    async with httpx.AsyncClient(timeout=30) as client:
        r = await client.post(f"{config.JARVIS_MEMORY_URL}/v1/memories", json=payload,
                              headers=config.jarvis_memory_headers())
        r.raise_for_status()
        logger.info(f"Home digest {yesterday} salvato in jarvis-memory "
                    f"(id={str((r.json().get('memory') or {}).get('id', '?'))[:8]}) in {time.time()-t0:.0f}s")


async def _home_digest_loop():
    """Scheduler del digest notturno (HOME_DIGEST_TIME, Europe/Rome)."""
    if not config.HOME_DIGEST_ENABLED or not config.AI_AGENT_ENABLED:
        return
    from datetime import timedelta
    tz = zoneinfo.ZoneInfo("Europe/Rome")
    try:
        hh, mm = (int(x) for x in config.HOME_DIGEST_TIME.split(":"))
    except ValueError:
        logger.error(f"HOME_DIGEST_TIME non valido: {config.HOME_DIGEST_TIME!r}")
        return
    while True:
        now = datetime.now(tz)
        target = now.replace(hour=hh, minute=mm, second=0, microsecond=0)
        if target <= now:
            target += timedelta(days=1)
        await asyncio.sleep((target - now).total_seconds())
        try:
            await _run_home_digest()
        except Exception as e:
            logger.error(f"Home digest fallito: {e}")


AI_AGENT_UNAVAILABLE_MESSAGE = ("Non riesco a raggiungere l'assistente in questo momento "
                                "(configurazione di instradamento incompleta). Riprova più tardi.")


def select_agent_target(context: dict):
    """Endpoint + credential for this request (ai_agent_routing.select_target bound to config)."""
    return select_target(
        context, mode=config.AI_AGENT_ROUTING_MODE, legacy_url=config.AI_AGENT_URL,
        legacy_voice_url=config.AI_AGENT_URL_VOICE, legacy_token=config.AI_AGENT_TOKEN,
        voice_sources=config.VOICE_SOURCES, mux_url=config.AI_AGENT_MUX_URL,
        speaker_profiles=config.AI_AGENT_SPEAKER_PROFILES,
        default_profile=config.AI_AGENT_DEFAULT_PROFILE, env=os.environ)


async def forward_to_ai_agent(text: str, context: dict, hint: str = "",
                              stream_tts_callback=None,
                              session_user: str = None) -> tuple:
    """
    Forward request to AI Agent via Chat Completions API (POST /v1/chat/completions).

    Uses SSE streaming to avoid hard timeout on long multi-turn conversations.
    As long as AI Agent sends SSE events (deltas), the connection stays alive.
    Timeout triggers only on prolonged silence.

    If stream_tts_callback is provided, sentences are delivered progressively
    to TTS as they complete during streaming (sentence boundaries: .!?\n).

    On timeout or error, falls back to local Qwen quick response.

    Args:
        text: User input text
        context: Request context dict
        hint: Optional hint for AI Agent (e.g. "domotics")
        stream_tts_callback: Optional async callable(chunk: str, is_first: bool) -> None
                             Called for each complete sentence during streaming.
        session_user: Optional stable user identifier for AI Agent multi-turn sessions.
                      When provided, AI Agent maintains conversation history across calls.

    Returns:
        tuple: (response_text: str, response_id: str | None)
    """
    import aiohttp
    import json as _json

    # /api/tools/voice_command never forwards to the AI Agent: the caller (voice-live-hub) is
    # already talking to it, and would otherwise get Hermes' answer through a second path.
    if context.get("_capture") is not None:
        context["_capture"]["not_handled"] = f"ai_agent{':' + hint if hint else ''}"
        context["_capture"]["agent_hint"] = hint
        return None, None

    if not config.AI_AGENT_ENABLED:
        logger.warning("AI Agent not configured, falling back to local response")
        return await get_quick_response(text, context), None

    # legacy: corsia voce → profilo hermes veloce (Sonnet), il resto via wa-router.
    # multiplex: profilo scelto qui per speaker (ai_agent_routing), URL e token insieme.
    try:
        _target = select_agent_target(context)
    except RoutingError as e:
        # Explicit unavailability, not the generic local answer: a routing/credential problem must
        # never look like a real reply (REVIEW v3 N6).
        logger.error(f"AI Agent routing failed ({config.AI_AGENT_ROUTING_MODE}): {e}")
        return AI_AGENT_UNAVAILABLE_MESSAGE, None
    _agent_url = _target.base_url
    if _target.profile:
        logger.info(f"AI Agent → profile {_target.profile}")

    # Build message with context for AI Agent
    speaker_name = context.get("speaker_name", "Sconosciuto")
    speaker_id = context.get("speaker_id")
    speaker_identified = context.get("speaker_identified", False)
    source = context.get("source", "unknown")
    location = context.get("location", "")
    room = context.get("room", "")

    # Build [VOICE_SESSION] structured block for AI Agent system message.
    # SOUL.md on AI Agent defines per-hint behavior (live_session, domotics, etc.)
    # and TTS formatting rules. We only pass the structured context here.
    speaker_payload = _json.dumps({
        "user_id": speaker_id if speaker_id is not None else "None",
        "user_name": speaker_name if speaker_name else "Sconosciuto",
        "identified": speaker_identified,
    }, ensure_ascii=False)

    voice_instructions = (
        f"[VOICE_SESSION]\n"
        f"hint: {hint or 'unknown'}\n"
        f"source: {source or 'unknown'}\n"
        f"speaker: {speaker_payload}\n"
        f"datetime: {datetime.now(zoneinfo.ZoneInfo('Europe/Rome')).strftime('%Y-%m-%d %H:%M %Z')}"
    )

    # device_id: serve a Hermes per "avvisami qui" (timer, sveglie, monitor), che
    # alla scadenza richiama POST /api/tools/notify_device su questo device.
    _dev_id = context.get("device_id")
    if _dev_id and _dev_id != "unknown":
        voice_instructions += f"\ndevice_id: {_dev_id}"
        _dev_name = (context.get("device_config") or {}).get("friendly_name")
        if _dev_name:
            voice_instructions += f"\ndevice_name: {_dev_name}"

    # Add location/room context if available
    if location or room:
        loc_parts = []
        if location:
            loc_parts.append(f"location: {location}")
        if room:
            loc_parts.append(f"room: {room}")
        voice_instructions += "\n" + "\n".join(loc_parts)

    payload = {
        "model": "hermes-agent",
        "messages": [
            {"role": "system", "content": voice_instructions},
            {"role": "user", "content": text},
        ],
        "stream": True,
    }

    try:
        timeout = aiohttp.ClientTimeout(
            total=config.AI_AGENT_TIMEOUT_TOTAL,   # 300s max totale
            sock_read=config.AI_AGENT_TIMEOUT_READ  # 90s max silenzio tra chunk
        )
        async with aiohttp.ClientSession() as session:
            headers = {"Content-Type": "application/json"}
            if _target.token:
                headers["Authorization"] = f"Bearer {_target.token}"
            # Multi-turn session via Hermes session header
            if session_user:
                headers["X-Hermes-Session-Id"] = str(session_user)

            async with session.post(
                f"{_agent_url}/v1/chat/completions",
                json=payload,
                headers=headers,
                timeout=timeout,
            ) as resp:
                if resp.status != 200:
                    body = await resp.text()
                    logger.error(f"AI Agent error {resp.status}: {body[:200]}")
                    return await get_quick_response(text, context), None

                # Parse SSE stream (Chat Completions format)
                accumulated_text = ""
                pending_chunk = ""
                chunk_count = 0
                is_first_chunk = True
                chunks_sent = 0

                # Reset chunk counter per streaming TTS
                if stream_tts_callback:
                    _flush_tts_sentences.chunks_sent = 0

                MIN_CHUNK_LEN = 20

                async for raw_line in resp.content:
                    line = raw_line.decode("utf-8", errors="replace").strip()

                    if line == "data: [DONE]":
                        break

                    if not line.startswith("data: "):
                        continue

                    try:
                        event = _json.loads(line[6:])
                    except _json.JSONDecodeError:
                        continue

                    chunk_count += 1

                    # Chat Completions delta format
                    choices = event.get("choices", [])
                    if not choices:
                        continue

                    choice = choices[0]
                    delta = choice.get("delta", {})
                    content = delta.get("content", "")
                    finish_reason = choice.get("finish_reason")

                    if content:
                        accumulated_text += content

                        if stream_tts_callback:
                            pending_chunk += content
                            pending_chunk = await _flush_tts_sentences(
                                pending_chunk, stream_tts_callback,
                                is_first_chunk, MIN_CHUNK_LEN,
                                flush_all=False
                            )
                            if chunks_sent != _flush_tts_sentences.chunks_sent:
                                is_first_chunk = False
                                chunks_sent = _flush_tts_sentences.chunks_sent

                    if finish_reason == "stop":
                        break

                # Flush remaining pending chunk
                if stream_tts_callback and pending_chunk.strip():
                    await _flush_tts_sentences(
                        pending_chunk, stream_tts_callback,
                        is_first_chunk, min_len=0,
                        flush_all=True
                    )

                if accumulated_text:
                    logger.info(
                        f"AI Agent response ({len(accumulated_text)} chars, "
                        f"{chunk_count} chunks, "
                        f"tts_chunks={_flush_tts_sentences.chunks_sent if stream_tts_callback else 'n/a'})"
                    )
                    return accumulated_text, None

                logger.warning(f"AI Agent stream ended with no text ({chunk_count} chunks)")

    except asyncio.TimeoutError:
        logger.warning(
            f"AI Agent stream timeout (total={config.AI_AGENT_TIMEOUT_TOTAL}s, "
            f"read={config.AI_AGENT_TIMEOUT_READ}s)"
        )
        return "Mi dispiace, l'operazione sta richiedendo più tempo del previsto. Riprova tra poco.", None
    except aiohttp.ClientConnectorError:
        logger.warning("AI Agent unreachable, falling back to local")
        service_status.set_offline("ai_agent")
    except Exception as e:
        logger.error(f"AI Agent stream error: {e}")

    # Fallback: local Qwen quick response
    return await get_quick_response(text, context), None


# Sentence boundary regex: split at ". " "! " "? " or "\n" (keeping the delimiter)
_SENTENCE_BOUNDARY_RE = re.compile(r'(?<=[.!?])\s+|(?<=\n)')


async def _flush_tts_sentences(pending: str, callback, is_first: bool,
                                min_len: int = 20, flush_all: bool = False) -> str:
    """
    Split pending text at sentence boundaries and send complete sentences to TTS callback.

    Returns the remaining (unsent) text that doesn't end at a sentence boundary yet.
    Tracks total chunks sent via _flush_tts_sentences.chunks_sent attribute.

    Args:
        pending: Buffer of accumulated text not yet sent to TTS
        callback: async callable(chunk: str, is_first: bool) -> None
        is_first: Whether this is the first chunk (for intro sound)
        min_len: Minimum chunk length before sending (avoids very short TTS)
        flush_all: If True, send everything remaining (end of stream)
    """
    if flush_all:
        # End of stream: send whatever is left
        chunk = pending.strip()
        if chunk:
            try:
                await callback(chunk, is_first)
                _flush_tts_sentences.chunks_sent += 1
            except Exception as e:
                logger.error(f"TTS stream callback error (flush): {e}")
        return ""

    # Split at sentence boundaries
    parts = _SENTENCE_BOUNDARY_RE.split(pending)

    if len(parts) <= 1:
        # No sentence boundary found yet, keep buffering
        return pending

    # Send all complete sentences (everything except the last part which is incomplete)
    for i in range(len(parts) - 1):
        chunk = parts[i].strip()
        if not chunk:
            continue
        if len(chunk) < min_len and i < len(parts) - 2:
            # Chunk too short and not the last complete sentence — merge with next
            parts[i + 1] = parts[i] + " " + parts[i + 1]
            continue
        try:
            await callback(chunk, is_first)
            _flush_tts_sentences.chunks_sent += 1
            is_first = False
        except Exception as e:
            logger.error(f"TTS stream callback error: {e}")

    # Return the remaining incomplete sentence
    return parts[-1]

# Initialize chunk counter
_flush_tts_sentences.chunks_sent = 0



# ===========================================================================
# ENDPOINTS
# ===========================================================================

from fastapi import Depends  # noqa: E402
from pydantic import BaseModel as _BaseModel  # noqa: E402
from tools_api import verify_ai_agent_token  # noqa: E402


class VoiceCommandRequest(_BaseModel):
    text: str
    speaker: Optional[str] = None  # user name as in the users table, e.g. "Marco"
    # Hub session the command comes from (Phase 3): home, room and speaker come from the
    # orchestrator's LiveSession, and an unknown speaker is allowed like an anonymous voice turn.
    call_id: Optional[str] = None
    location_id: Optional[str] = None
    confirmed: bool = False  # the caller heard a spoken yes for this exact command
    # The needs_confirmation the yes was given for: the orchestrator executes only that (A2).
    confirm_target: Optional[dict] = None
    timeout_s: float = 20.0
    # Con call_id: il numero della voce che ha fatto la richiesta (live_voices.py). Chi e' lo decide
    # l'orchestrator; -1 = non attribuibile. None = chi ha aperto la sessione.
    voce: Optional[int] = None


def _agent_hint_for_route(intent: Optional[str], conf: float, text: str,
                          conf_low: float) -> Optional[str]:
    """The hint process_jarvis_logic would pass to the AI Agent for this router decision, as
    its voice branches do (AI_AGENT, VERIFY_WITH_AI_AGENT, IMAGE_GENERATION, low confidence),
    in the same order. None when that turn would not go to the AI Agent (SET_LOCATION, RETRY,
    simple chat, HOME_CONTROL between conf_low and conf_high); "" when it goes without a hint
    (the [VOICE_SESSION] block says 'unknown').

    "verify" does not look at the memory: the voice turn answers "Non ricordo..." by itself when
    there is no previous answer, and otherwise sends Hermes a rewritten "Verifica questa
    risposta: ..." text. The caller already has the conversation, so it gets the hint only."""
    if intent == "SET_LOCATION":
        return None
    if intent == "AI_AGENT":
        import router_model as _rm_alerts
        return "alerts" if _rm_alerts.e_avviso(text) else ""
    if intent == "VERIFY_WITH_AI_AGENT":
        return "verify"
    if intent == "IMAGE_GENERATION":
        return "image_generation"
    if intent == "RETRY":
        return None
    if conf < conf_low:
        return f"low_confidence_{intent}"
    return None


@app.post("/api/tools/voice_command")
async def tool_voice_command(req: VoiceCommandRequest, _: None = Depends(verify_ai_agent_token)):
    """Synchronous home command for the voice-live-hub (Gemini Live calls).

    Runs the same chain as a voice device (safety check, GLiNER/Jev/Qwen routing, entity
    resolution, security levels, scenarios, music) on channel `voice_live`, but returns the
    answer instead of speaking it: the caller says it with its own voice. Only confident
    HOME_CONTROL is handled; anything else comes back `handled: false` and the caller asks
    Hermes, with the `agent_hint` the voice turn would have used. An L3 action without
    `confirmed` comes back as `needs_confirmation`, not executed.
    """
    room, mic_id = "Unknown", "voice-live-hub"
    if req.call_id:
        # With call_id the LiveSession is the authority: the hub never picks the speaker, and
        # the room the session was opened in is where "accendi la luce" goes.
        live = find_hub_session_by_call_id(req.call_id)
        if live is None:
            return {"handled": False, "not_handled": f"sessione live sconosciuta: {req.call_id}",
                    "agent_hint": None}
        speaker_ctx = await _live_voice_speaker_ctx(live, req.voce)
        if req.speaker and speaker_ctx.get("speaker_identified") \
                and req.speaker.strip().lower() != str(speaker_ctx.get("speaker_name", "")).lower():
            logger.warning(f"voice_command {req.call_id}: speaker {req.speaker!r} dall'hub, "
                           f"nella sessione {speaker_ctx.get('speaker_name')!r}: vale la sessione")
        location = live.location_id or get_default_location_id()
        room, mic_id = live.room or "Unknown", live.device_id
    else:
        speaker_ctx = build_speaker_context(None, "voice_live", explicit_speaker=req.speaker)
        if not speaker_ctx.get("speaker_identified"):
            return {"handled": False, "not_handled": f"utente sconosciuto: {req.speaker}",
                    "agent_hint": None}
        location = req.location_id
        if not location:
            user_loc = get_user_location(speaker_ctx["speaker_id"])
            location = user_loc.location_id if user_loc else get_default_location_id()
    capture = {"responses": [], "closed": False}
    context = {
        "source": "voice_live", "room": room, "mic_id": mic_id, "chat_id": "voice_live",
        "location": location, "_capture": capture, "_confirmed": bool(req.confirmed),
        "_confirm_target": req.confirm_target if isinstance(req.confirm_target, dict) else None, **speaker_ctx,
    }
    t0 = time.time()
    timeout_s = max(1.0, min(float(req.timeout_s), 30.0))
    task = asyncio.create_task(process_jarvis_logic(req.text[:500], context))
    done, _ = await asyncio.wait({task}, timeout=timeout_s)
    capture["closed"] = True
    if task not in done and not capture.get("executing"):
        # Still routing or resolving: stop it, nothing has been done yet (A4). A command already
        # executing is left to finish and reported in_progress.
        task.cancel()
        return {"handled": False, "not_handled": "timeout prima dell'esecuzione",
                "agent_hint": None, "elapsed_ms": int((time.time() - t0) * 1000)}
    if task in done and (task.cancelled() or task.exception() is not None):
        err = "cancelled" if task.cancelled() else type(task.exception()).__name__
        logger.error(f"voice_command failed: {err}")
        return {"handled": False, "not_handled": f"errore: {err}",
                "agent_hint": None, "elapsed_ms": int((time.time() - t0) * 1000)}
    texts = [r["text"] for r in capture["responses"]]
    result = {
        "handled": bool(texts or capture.get("needs_confirmation"))
                   and not capture.get("not_handled") and not capture.get("blocked"),
        "response_text": " ".join(texts) or None,
        "needs_confirmation": capture.get("needs_confirmation"),
        "not_handled": capture.get("not_handled"),
        "blocked": capture.get("blocked"),
        # executed: True eseguito, False NON eseguito (reason: unavailable, errore HA),
        # None non verificabile (stato unknown) o nessuna esecuzione (chiarimento,
        # conferma). response_text lo dice gia' a parole; questo e' per chi decide.
        "executed": (capture.get("outcome") or {}).get("executed"),
        "failure": (capture.get("outcome") or {}).get("reason"),
        "offline_entity_ids": (capture.get("outcome") or {}).get("offline_entity_ids") or None,
        "in_progress": task not in done,
        "intent": context.get("_intent"),
        "location_id": location,
        "elapsed_ms": int((time.time() - t0) * 1000),
    }
    # Not handled: the hint the voice turn would have given Hermes ("alerts" for a timer,
    # "low_confidence_<INTENT>", ...), so the caller asks Hermes with it. None if that turn
    # would not have gone to Hermes, "" if it would have gone without a hint.
    result["agent_hint"] = None if result["handled"] else capture.get("agent_hint")
    logger.info(f"voice_command {speaker_ctx.get('speaker_name')}"
                + (f" ({req.call_id}, {room})" if req.call_id else "")
                + f": {req.text[:60]!r} -> handled={result['handled']} "
                f"executed={result['executed']} failure={result['failure']} "
                f"confirm={bool(result['needs_confirmation'])} {result['elapsed_ms']}ms")
    return result


class CasaStatoRequest(_BaseModel):
    cosa: str = "tutto"      # casa_stato.COSE
    stanza: str = ""
    nome: str = ""
    speaker: Optional[str] = None
    call_id: Optional[str] = None  # as in VoiceCommandRequest: the LiveSession is the authority
    voce: Optional[int] = None     # as in VoiceCommandRequest


CASA_STATO_TIMEOUT_S = 5.0


@app.post("/api/tools/casa_stato")
async def tool_casa_stato(req: CasaStatoRequest, _: None = Depends(verify_ai_agent_token)):
    """What the home is like now, for the voice-live-hub (Gemini Live's leggi_casa): read only.

    Same home and same speaker as voice_command. An unknown voice never reads security or
    presence, and nobody reads where people are: the rules are in casa_stato.py.
    """
    import casa_stato
    t0 = time.time()
    if req.call_id:
        live = find_hub_session_by_call_id(req.call_id)
        if live is None:
            return {"errore": "sessione live sconosciuta", "motivo": "sessione"}
        speaker_ctx = await _live_voice_speaker_ctx(live, req.voce)
        location = live.location_id or get_default_location_id()
    else:
        speaker_ctx = build_speaker_context(None, "voice_live", explicit_speaker=req.speaker)
        if not speaker_ctx.get("speaker_identified"):
            return {"errore": "utente sconosciuto", "motivo": "utente"}
        user_loc = get_user_location(speaker_ctx["speaker_id"])
        location = user_loc.location_id if user_loc else get_default_location_id()
    case = get_all_locations()
    altra = casa_stato.altra_casa(f"{req.stanza} {req.nome}", location, case)
    try:
        stati = {} if altra else await asyncio.wait_for(multi_ha.get_states_bulk(location), CASA_STATO_TIMEOUT_S)
    except asyncio.TimeoutError:
        stati = {}
    if altra:
        out = {"errore": f"qui si legge solo questa casa, non {altra.name}", "motivo": "altra_casa"}
    elif stati:
        out = casa_stato.leggi(stati, casa_stato.leggi_mappa(location), cosa=req.cosa, stanza=req.stanza,
                               nome=req.nome, riconosciuto=bool(speaker_ctx.get("speaker_identified")))
    else:
        out = {"errore": "Home Assistant non risponde", "motivo": "offline"}
    nome_casa = next((loc.name for loc in case if loc.id == location), location)
    logger.info(f"casa_stato {speaker_ctx.get('speaker_name')} [{location}] {req.cosa[:20]!r}"
                f" stanza={req.stanza[:40]!r} nome={req.nome[:40]!r} -> righe={len(out.get('righe', []))}"
                f" {out.get('motivo') or 'ok'} {int((time.time() - t0) * 1000)}ms")
    return {"casa": nome_casa, "location_id": location, **out}


async def _live_voice(session: "LiveSession", voce: int):
    """live_voices.Chi for a voice of this session."""
    import live_voices
    device = get_device_speaker_config(session.device_id) or {}
    owner = device.get("forced_user_id")
    opened_by = session.user_id if _speaker_known(session.user_id, session.speaker_name) else None

    def name_of(uid):
        user = get_user_by_id(uid)
        return user.name if user else None
    return live_voices.decidi(await live_voices.scheda(session.hub_call_id, voce),
                              aperta_da=int(opened_by) if opened_by is not None else None,
                              proprietario=int(owner) if owner else None, nome_di=name_of)


async def _live_voice_speaker_ctx(session: "LiveSession", voce: Optional[int]) -> dict:
    """Speaker context of a request made during a hub session: whoever's voice asked for it.
    Without a voice number (service off, older hub): whoever opened the session."""
    if voce is None or not config.VOCI_URL:
        return _live_session_speaker_ctx(session)
    chi = await _live_voice(session, voce)
    user = get_user_by_id(chi.user_id) if chi.user_id is not None else None
    if user:
        return {"speaker_id": user.id, "speaker_name": user.name, "is_admin": user.is_admin,
                "speaker_identified": True, "identification_method": "live_voice"}
    return {"speaker_id": None, "speaker_name": "Sconosciuto", "is_admin": False,
            "speaker_identified": False, "identification_method": "none"}


def _live_session_speaker_ctx(session: "LiveSession") -> dict:
    """Speaker context of a hub session: the identified user, or anonymous like a voice
    turn whose speaker was not recognised (same security levels)."""
    if _speaker_known(session.user_id, session.speaker_name):
        user = get_user_by_id(session.user_id)
        if user:
            return {"speaker_id": user.id, "speaker_name": user.name, "is_admin": user.is_admin,
                    "speaker_identified": True, "identification_method": "live_session"}
    return {"speaker_id": None, "speaker_name": "Sconosciuto", "is_admin": False,
            "speaker_identified": False, "identification_method": "none"}


# ---------------------------------------------------------------------------
# POST /api/live/{call_id}/identify (Phase 3, design 19.4): Gemini's identifica_chi_parla
# ---------------------------------------------------------------------------
# Dedicated hub token, never AI_AGENT_TOKEN: Hermes holds that one too, and a shared run or a
# prompt injection could send a recording of Marco and switch the session's profile.

from fastapi import Header, HTTPException  # noqa: E402


async def verify_live_identify_token(authorization: Optional[str] = Header(None)):
    token = config.VOICE_LIVE_IDENTIFY_TOKEN
    if not token or token == config.AI_AGENT_TOKEN:
        # Off, or misconfigured with the AI Agent token: refuse rather than trust it
        raise HTTPException(status_code=503, detail="live identify not configured")
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(status_code=401, detail="Bearer token required")
    import hmac
    # bytes: compare_digest on a str with non-ASCII characters raises TypeError (a 500)
    if not hmac.compare_digest(authorization[7:].encode("utf-8"), token.encode("utf-8")):
        raise HTTPException(status_code=403, detail="Invalid token")


class LiveIdentifyRequest(_BaseModel):
    audio_b64: str  # pcm_s16le mono 16 kHz, the speaker's last phrase
    claimed_name: Optional[str] = None  # a hint, never a proof
    voce: Optional[int] = None  # the voice of that phrase (live_voices.py): already known = no scoring


@app.post("/api/live/{call_id}/identify")
async def live_identify(call_id: str, req: LiveIdentifyRequest,
                        _: None = Depends(verify_live_identify_token)):
    """Identify who is speaking in a hub session opened as "Famiglia" (identified false).

    At most LIVE_IDENTIFY_MAX_ATTEMPTS per session, counted here. Resemblyzer is the gate:
    the best match among ALL enrolled users must pass threshold and margin; a claimed name only
    picks who must come first, the threshold never drops. On success the LiveSession's speaker
    changes (and the user's location); the profile comes from AI_AGENT_SPEAKER_PROFILES.
    """
    session = find_hub_session_by_call_id(call_id)
    if session is None:
        raise HTTPException(status_code=404, detail="unknown call_id")
    if session.identified:
        raise HTTPException(status_code=409, detail="session already identified")
    max_attempts = max(0, config.LIVE_IDENTIFY_MAX_ATTEMPTS)
    if session.identify_attempts >= max_attempts:
        raise HTTPException(status_code=429, detail="no attempts left")
    pcm = live_wake.decode_pcm(req.audio_b64, max_s=live_wake.MAX_IDENTIFY_CLIP_S)
    if pcm is None:
        raise HTTPException(status_code=400, detail="audio_b64: pcm_s16le 16 kHz, at least 0.3 s")
    session.identify_attempts += 1
    attempts_left = max(0, max_attempts - session.identify_attempts)

    claimed_uid = None
    claimed = (req.claimed_name or "").strip()
    if claimed:
        claimed_user = get_user_by_name(claimed)
        # An unknown claimed name cannot be confirmed by any voice
        claimed_uid = claimed_user.id if claimed_user else -1

    import live_voices
    known = await live_voices.scheda(call_id, req.voce) if req.voce is not None else None
    if known and known.get("uid"):  # a voice voci-live already recognised (0 is Jarvis's own)
        verdict = live_wake.VoiceVerdict(status="ok", scores={int(k): float(v) for k, v in known["punteggi"].items()
                                                              if int(k)}, clip_s=known.get("secondi") or 0.0)
        uid = int(known["uid"]) if claimed_uid in (None, int(known["uid"])) else None
    else:
        verdict = await live_wake.score_clip(pcm, cap_s=5.0)
        uid = live_wake.decide(verdict, config.LIVE_IDENTIFY_THRESHOLD, config.LIVE_IDENTIFY_MARGIN,
                               claimed_uid=claimed_uid)
    user = get_user_by_id(uid) if uid is not None else None
    logger.info(f"🎯 live identify {call_id} ({session.device_id}) tentativo {session.identify_attempts}"
                f"/{max_attempts}, nome dichiarato {claimed or '-'}: {verdict.summary()} -> "
                f"{user.name if user else 'non confermato'}")
    # The session may have ended while resemblyzer ran
    if find_hub_session_by_call_id(call_id) is not session:
        raise HTTPException(status_code=404, detail="session ended")
    if session.identified:
        # A concurrent attempt identified the session while this one ran: never switch from one
        # person to another (design 19.4), only from unknown to identified.
        raise HTTPException(status_code=409, detail="session already identified")
    if user is None:
        profile, name = _hub_identity(None, "")
        return {"identified": False, "user_id": None, "name": name, "profile": profile,
                "confidence": round(verdict.best, 4), "attempts_left": attempts_left}

    session.user_id = user.id
    session.speaker_name = user.name
    session.identified = True
    set_user_location(user.id, session.location_id, "voice")
    profile, name = _hub_identity(user.id, user.name)
    return {"identified": True, "user_id": user.id, "name": name, "profile": profile,
            "confidence": round(verdict.best, 4), "attempts_left": attempts_left}


@app.get("/api/live/{call_id}/voci/{voce}")
async def live_voice(call_id: str, voce: int, _: None = Depends(verify_live_identify_token)):
    """Who a voice of a hub session is, for the hub: the Hermes profile and name its requests run with
    (`name`, `profile`, `identified`) and the name to tell the model (`etichetta`, "" = not recognised).
    voce -1: someone who cannot be told apart. Same rules as voice_command (live_voices.py)."""
    session = find_hub_session_by_call_id(call_id)
    if session is None:
        raise HTTPException(status_code=404, detail="unknown call_id")
    chi = await _live_voice(session, voce)
    user = get_user_by_id(chi.user_id) if chi.user_id is not None else None
    profile, name = _hub_identity(user.id, user.name) if user else _hub_identity(None, "")
    return {"identified": user is not None, "user_id": user.id if user else None, "name": name,
            "profile": profile, "etichetta": chi.etichetta, "jarvis": chi.jarvis}


@app.post("/camera_event")
async def camera_event(request: Request):
    """Riceve gli eventi di riconoscimento da Frigate/DoubleTake."""
    event_data = await request.json()
    await security.handle_camera_event(event_data)
    return {"status": "event_handled"}


@app.post("/telegram_webhook")
async def telegram_webhook(request: Request):
    """Receives Telegram Bot updates via webhook (messages + callback_query).

    This is the unified handler for ALL Telegram approval bot interactions.
    Telegram sends POST with a single Update object.
    """
    # Solo Telegram conosce il segreto registrato con setWebhook: tutto il resto e'
    # qualcuno che si spaccia per Telegram (from.id inventato = comandi a nome di Marco).
    import hmac as _hmac
    _got = request.headers.get("X-Telegram-Bot-Api-Secret-Token", "")
    if not config.TELEGRAM_WEBHOOK_SECRET or not _hmac.compare_digest(_got, config.TELEGRAM_WEBHOOK_SECRET):
        _ip = (request.headers.get("cf-connecting-ip") or request.headers.get("x-real-ip")
               or (request.client.host if request.client else "?"))
        logger.warning(f"Telegram webhook: richiesta senza segreto valido da {_ip}, scartata")
        log_event("SECURITY", f"Telegram webhook: update senza segreto da {_ip}, scartato")
        return JSONResponse(status_code=403, content={"status": "forbidden"})

    try:
        update = await request.json()
    except Exception:
        return {"status": "bad_request"}

    try:
        await _handle_approval_update(update)
    except Exception as e:
        logger.error(f"Error handling telegram webhook update: {e}")

    # Telegram expects 200 OK quickly; actual processing is done above
    return {"status": "ok"}


@app.post("/telegram_callback")
async def telegram_callback(request: Request):
    """Legacy alias — redirects to unified webhook handler."""
    return await telegram_webhook(request)


@app.get("/health")
async def health_check():
    """Health check endpoint."""
    return {"status": "healthy", "timestamp": time.time()}


@app.get("/health/services")
async def health_services():
    """Health check dettagliato di tutti i servizi esterni."""
    return {
        "orchestrator": "healthy",
        "services": service_status.to_dict(),
        "summary": {name: state.value for name, state in service_status.get_summary().items()},
        "critical_online": service_status.is_critical_online(),
        "timestamp": time.time()
    }


@app.get("/device_status")
async def get_device_status(device_id: str = None, room: str = None):
    """
    Endpoint per voice devices per sapere se JARVIS sta parlando.
    """
    # Pulisci stati vecchi (timeout 30 secondi)
    async with speaking_state_lock:
        now = time.time()
        expired = [r for r, s in speaking_state.items() if now - s["started_at"] > 30]
        for r in expired:
            del speaking_state[r]

    is_speaking = False
    target_room = ""

    if room:
        if room in speaking_state:
            is_speaking = True
            target_room = room
    else:
        if speaking_state:
            is_speaking = True
            rooms = list(speaking_state.keys())
            target_room = rooms[0] if rooms else None

    dnd_active = get_global_preference("dnd_mode", "False") == "True"

    return {
        "speaking": is_speaking,
        "target_room": target_room,
        "dnd_active": dnd_active,
        "timestamp": time.time()
    }


@app.post("/device_status")
async def update_device_status(request: Request):
    """
    Endpoint per voice devices per notificare il proprio stato DND.
    Riproduce feedback sonoro sullo speaker associato al device.

    Usa la configurazione dal database (voice_devices) per determinare
    lo speaker corretto. Fallback al mapping room_speakers se il device
    non è configurato.
    """
    data = await request.json()
    device_id = data.get("device_id", "unknown").upper().strip()
    room = data.get("room", "unknown").lower()
    dnd = data.get("dnd", False)

    device_dnd_status[device_id] = {
        "room": room,
        "dnd": dnd,
        "updated_at": time.time()
    }

    logger.info(f"📱 Device {device_id} ({room}) DND: {dnd}")

    # Recupera configurazione device dal database
    device_config = get_device_speaker_config(device_id)

    target_player = None
    location = get_default_location_id()

    if device_config:
        # Device configurato - usa lo speaker configurato
        target_player = device_config.get("output_speaker")
        location = device_config.get("location_id", get_default_location_id())
        logger.debug(f"Device {device_id} configured: speaker={target_player}, location={location}")
    else:
        # Fallback: usa mapping legacy room_speakers
        room_speakers = get_room_speakers(location)
        target_player = room_speakers.get(room)
        logger.debug(f"Device {device_id} not configured, using legacy mapping: {target_player}")

    if target_player:
        # DND attivato: suono neutrale (muto)
        # DND disattivato: suono positivo (riattivato)
        sound_type = "neutral" if dnd else "positive"
        asyncio.create_task(play_feedback_sound(sound_type, target_player, location))

    return {"status": "ok"}


# ===========================================================================
# DEVICE TRIGGER LISTEN (per multi-turn e enrollment remoto)
# ===========================================================================

@app.post("/device/{device_id}/trigger_listen")
async def api_trigger_listen(device_id: str, request: Request):
    """
    REST API to trigger a device to start listening via persistent WebSocket.
    Used by: dashboard for remote enrollment, test/debug.

    Body (optional JSON):
      {"silent": false}  -- false for enrollment (plays wake sound on device)
                            true for multi-turn follow-up (default, no sound)
    """
    silent = True
    try:
        body = await request.json()
        silent = body.get("silent", True)
    except Exception:
        pass  # No body or invalid JSON — use default silent=True

    device_id = device_id.upper().strip()
    success = await trigger_device_listen(device_id, silent=silent)

    if success:
        return {"status": "ok", "device_id": device_id, "silent": silent}
    else:
        return JSONResponse(
            status_code=404,
            content={"status": "error", "message": f"Device {device_id} not connected via persistent WS"}
        )


@app.get("/devices/connected")
async def api_connected_devices():
    """List currently connected devices via persistent WebSocket."""
    devices = await get_connected_devices()
    return {"devices": devices, "count": len(devices)}


# ===========================================================================
# SPEAKER SUPPRESS/RESTORE (per wake word noise reduction)
# ===========================================================================

@app.post("/speaker/suppress")
async def speaker_suppress_endpoint(request: Request):
    """
    Endpoint chiamato dal voice device appena rileva la wake word.
    Abbassa il volume dello speaker Echo associato al device al 10%.

    Flusso:
    1. Lookup device_id → output_speaker + location_id
    2. Controlla se lo speaker sta riproducendo (se idle → skip)
    3. Salva volume corrente, imposta 10%
    4. Avvia safety timeout (30s auto-restore)

    Il restore avviene automaticamente nel /voice_stream dopo lo STT,
    oppure può essere chiamato esplicitamente via /speaker/restore.
    """
    data = await request.json()
    device_id = data.get("device_id", "").upper().strip()

    if not device_id:
        return JSONResponse(status_code=400, content={"status": "error", "message": "device_id required"})

    result = await suppress_speaker(device_id)
    return result


@app.post("/speaker/restore")
async def speaker_restore_endpoint(request: Request):
    """
    Endpoint per ripristinare manualmente il volume dello speaker.
    Normalmente il restore è automatico (dopo STT o safety timeout),
    ma questo endpoint serve come fallback esplicito.
    """
    data = await request.json()
    device_id = data.get("device_id", "").upper().strip()

    if not device_id:
        return JSONResponse(status_code=400, content={"status": "error", "message": "device_id required"})

    result = await restore_speaker(device_id)
    return result


@app.get("/speaker/suppressed")
async def speaker_suppressed_status():
    """Debug endpoint: mostra tutti gli speaker attualmente soppressi."""
    return get_suppressed_speakers()


@app.get("/speaker/live_muted")
async def speaker_live_muted_status():
    """Debug endpoint: stanze mutate dalle sessioni live hub in corso."""
    from live_room_mute import get_live_muted
    return get_live_muted()


@app.post("/speaker/volume_change")
async def speaker_volume_change_endpoint(request: Request):
    """
    Endpoint per volume change da voice device (rotary encoder).
    Proxied dal wakeword-server via Tailscale.  Debounced server-side.
    Body: {"device_id": "AABBCCDDEEFF", "direction": "up|down"}
    """
    from ws_audio_handler import _handle_volume_change

    data = await request.json()
    device_id = data.get("device_id", "").upper().strip()
    direction = data.get("direction", "up").lower().strip()

    if not device_id:
        return JSONResponse(status_code=400, content={"status": "error", "message": "device_id required"})

    if direction not in ("up", "down"):
        return JSONResponse(status_code=400, content={"status": "error", "message": "direction must be 'up' or 'down'"})

    try:
        await _handle_volume_change(device_id, direction)
        return {"status": "ok", "device_id": device_id, "direction": direction}
    except Exception as e:
        logger.error(f"volume_change endpoint failed for {device_id}: {e}")
        return JSONResponse(status_code=500, content={"status": "error", "message": str(e)})


# Temperature caching strategy:
# - WEATHER entities: cache the VALUE for 12h (temperature changes slowly)
# - SENSOR entities: cache only the ENTITY_ID for 24h (entity name doesn't change),
#   but always read the live value via lightweight GET /api/states/<entity_id>
#   (sensor values can change rapidly — fire, heating, etc.)

# Weather value cache: (room, location) -> {"result": dict, "timestamp": float}
_temp_weather_cache: Dict[str, dict] = {}
_TEMP_WEATHER_CACHE_TTL = 3600     # 1 ora

# Entity resolution cache: (room, location) -> {"entity_id": str, "source": str, "loc": str, "timestamp": float}
# Avoids expensive bulk fetch to resolve which entity matches the room name
_temp_entity_cache: Dict[str, dict] = {}
_TEMP_ENTITY_CACHE_TTL = 86400     # 24 ore

# Room-temperature sensors WHITELIST:
# /room_temperature reads HA's raw /api/states (NOT the entity map), so it sees
# ALL device_class=temperature entities — meters (~55°C), heat-pump probes, pool,
# setpoints, outdoor. Guessing what to EXCLUDE is fragile: a new device/meter
# tomorrow would silently pollute room readings. Instead we explicitly ALLOW only
# known room-temperature sensor families. Unrelated devices are ignored by default;
# to support a new room-sensor family, add its pattern below.
_ROOM_TEMP_PATTERNS = (
    re.compile(r"^sensor\.setecna_.*_zone_\d+_temperature$"),  # Setecna per-zone room temp
)
_TEMP_ROOM_MIN_C = 0.0
_TEMP_ROOM_MAX_C = 50.0


def _room_temp_value(entity_id: str, state_val) -> Optional[float]:
    """Return the temp (°C) if entity is a WHITELISTED room sensor, else None.

    Only sensors matching _ROOM_TEMP_PATTERNS count as room temperature, so
    name-matching and whole-house averaging never pick up equipment/setpoint
    sensors — and adding new unrelated devices can't break it.
    """
    eid = entity_id.lower()
    if not any(p.match(eid) for p in _ROOM_TEMP_PATTERNS):
        return None
    try:
        t = float(state_val)
    except (ValueError, TypeError):
        return None
    if not (_TEMP_ROOM_MIN_C <= t <= _TEMP_ROOM_MAX_C):
        return None
    return t


@app.get("/room_temperature/{room}")
async def get_room_temperature(room: str, location_id: str = None):
    """
    Endpoint per ottenere la temperatura di una stanza da Home Assistant.

    Ricerca intelligente con caching:
    1. Weather: se in cache (12h TTL), ritorna il valore cachato
    2. Sensor: se entity già risolta (24h TTL), legge SOLO quell'entity (GET singolo, no bulk)
    3. Fallback: bulk fetch per risolvere l'entity (solo alla prima richiesta)

    Args:
        room: nome della stanza (friendly_name dal device)
        location_id: opzionale, filtra per location specifica
    """
    room_lower = room.lower().strip()
    now = time.time()

    # Determina le location da cercare
    if location_id:
        location_ids = [location_id]
    else:
        location_ids = multi_ha.get_location_ids()

    # --- CHECK ENTITY RESOLUTION CACHE ---
    for loc_id in location_ids:
        cache_key = f"{room_lower}:{loc_id}"
        entity_cached = _temp_entity_cache.get(cache_key)
        if not entity_cached or now - entity_cached["timestamp"] >= _TEMP_ENTITY_CACHE_TTL:
            continue

        entity_id = entity_cached["entity_id"]
        source_type = entity_cached["source"]

        # WEATHER: check value cache first (12h TTL)
        if source_type == "weather":
            weather_cached = _temp_weather_cache.get(cache_key)
            if weather_cached and now - weather_cached["timestamp"] < _TEMP_WEATHER_CACHE_TTL:
                logger.debug(f"Temperature weather cache hit for '{room}': {weather_cached['result']['temperature']}")
                return weather_cached["result"]
            # Weather cache expired — re-fetch the single entity
            try:
                state_data = await multi_ha.get_state(loc_id, entity_id)
                if state_data:
                    attrs = state_data.get("attributes", {})
                    weather_temp = attrs.get("temperature")
                    if weather_temp is not None:
                        result = {
                            "temperature": float(weather_temp),
                            "unit": attrs.get("temperature_unit", "°C"),
                            "entity_id": entity_id,
                            "source": "weather",
                            "location_id": loc_id
                        }
                        _temp_weather_cache[cache_key] = {"result": result, "timestamp": now}
                        logger.debug(f"Temperature for '{room}': {result['temperature']}°C from weather {entity_id}")
                        return result
            except Exception as e:
                logger.debug(f"Weather entity fetch failed for {entity_id}: {e}")
                _temp_entity_cache.pop(cache_key, None)

        # SENSOR: always read live value via lightweight single-entity GET
        elif source_type == "sensor":
            try:
                state_data = await multi_ha.get_state(loc_id, entity_id)
                if state_data:
                    state_val = state_data.get("state", "unavailable")
                    if state_val not in ("unavailable", "unknown", ""):
                        attrs = state_data.get("attributes", {})
                        uom = attrs.get("unit_of_measurement", "°C")
                        result = {
                            "temperature": float(state_val),
                            "unit": uom if uom else "°C",
                            "entity_id": entity_id,
                            "source": "sensor",
                            "location_id": loc_id
                        }
                        logger.debug(f"Temperature for '{room}': {result['temperature']}{result['unit']} from sensor {entity_id}")
                        return result
            except Exception as e:
                logger.debug(f"Sensor entity fetch failed for {entity_id}: {e}")
                _temp_entity_cache.pop(cache_key, None)

    # --- FULL SEARCH (bulk fetch — only when entity not yet resolved) ---
    for loc_id in location_ids:
        cache_key = f"{room_lower}:{loc_id}"
        try:
            all_states = await multi_ha.get_states_bulk(loc_id)
            if not all_states:
                continue

            # Raccogli i sensori-STANZA in whitelist (solo zone Setecna, non meter/impianto)
            room_sensors = []  # (entity_id, friendly_lower, temp, unit)
            for entity_id, state_data in all_states.items():
                if not entity_id.startswith("sensor."):
                    continue

                state_val = state_data.get("state", "unavailable")
                if state_val in ("unavailable", "unknown", ""):
                    continue

                attrs = state_data.get("attributes", {})
                uom = attrs.get("unit_of_measurement", "")
                device_class = attrs.get("device_class", "")

                # Deve essere un sensore di temperatura
                if device_class != "temperature" and uom not in ("°C", "°F", "C", "F"):
                    continue

                # Solo sensori-stanza in whitelist (zone Setecna); scarta il resto
                temp = _room_temp_value(entity_id, state_val)
                if temp is None:
                    continue

                friendly = attrs.get("friendly_name", "").lower()
                room_sensors.append((entity_id, friendly, temp, uom if uom else "°C"))

            # --- STRATEGIA 1: sensore-stanza il cui nome matcha la stanza richiesta ---
            best_match = None
            best_score = 0
            best_entity_id = None

            for entity_id, friendly, temp, unit in room_sensors:
                eid_lower = entity_id.lower()

                score = 0
                if room_lower in eid_lower:
                    score = 10
                if room_lower in friendly:
                    score = max(score, 8)
                if any(word in eid_lower for word in room_lower.split()):
                    score = max(score, 5)
                if any(word in friendly for word in room_lower.split()):
                    score = max(score, 4)

                if score > best_score:
                    best_score = score
                    best_entity_id = entity_id
                    best_match = {
                        "temperature": temp,
                        "unit": unit,
                        "entity_id": entity_id,
                        "source": "sensor",
                        "location_id": loc_id
                    }

            if best_match:
                # Cache entity resolution (24h) — valore letto live ogni volta
                _temp_entity_cache[cache_key] = {
                    "entity_id": best_entity_id,
                    "source": "sensor",
                    "timestamp": now
                }
                logger.info(f"Temperature for '{room}': {best_match['temperature']}{best_match['unit']} from {best_match['entity_id']} (entity resolved, cached 24h)")
                return best_match

            # --- STRATEGIA 2: device mobile/generico (es. "Casa" portatile) → MEDIA stanze ---
            # Nessun match esatto ma esistono sensori-stanza reali: ritorna la media.
            if room_sensors:
                avg = round(sum(t for _, _, t, _ in room_sensors) / len(room_sensors), 1)
                logger.info(f"Temperature for '{room}': avg {avg}°C over {len(room_sensors)} room sensors in '{loc_id}'")
                return {
                    "temperature": avg,
                    "unit": "°C",
                    "entity_id": "__average__",
                    "source": "average",
                    "location_id": loc_id,
                    "sensor_count": len(room_sensors),
                }

            # --- STRATEGIA 3: nessun sensore-stanza → fallback meteo (es. albani20) ---
            for entity_id, state_data in all_states.items():
                if not entity_id.startswith("weather."):
                    continue

                attrs = state_data.get("attributes", {})
                weather_temp = attrs.get("temperature")

                if weather_temp is not None:
                    try:
                        temp_float = float(weather_temp)
                        result = {
                            "temperature": temp_float,
                            "unit": attrs.get("temperature_unit", "°C"),
                            "entity_id": entity_id,
                            "source": "weather",
                            "location_id": loc_id
                        }
                        # Cache entity resolution (24h) + weather value (12h)
                        _temp_entity_cache[cache_key] = {
                            "entity_id": entity_id,
                            "source": "weather",
                            "timestamp": now
                        }
                        _temp_weather_cache[cache_key] = {"result": result, "timestamp": now}
                        logger.info(f"Temperature for '{room}': {temp_float}°C from weather {entity_id} (entity resolved, value cached 12h)")
                        return result
                    except (ValueError, TypeError):
                        continue

        except Exception as e:
            logger.error(f"Error fetching temperature for '{room}' from location '{loc_id}': {e}")
            continue

    logger.warning(f"No temperature found for room '{room}' in any location")
    return {"temperature": None, "error": f"no_sensor_found_for_{room}"}


# ===========================================================================
# WS AUDIO — WebSocket endpoint per ricezione audio Opus
# ===========================================================================

@app.websocket("/ws/audio")
async def ws_audio(websocket: WebSocket):
    """
    Persistent WebSocket for voice devices (AtomS3R, NabuVoice): control + audio on single channel.

    Protocol:
      - Device connects and stays connected (persistent)
      - JSON text frames for control: hello, audio_start, state, trigger_listen
      - Binary frames for Opus audio during active speech sessions
      - Server can trigger device listening via trigger_listen command
      - Backward compatible: legacy ephemeral protocol still works

    Auth via query params: ?device_id=XX&token=YY
    """
    device_id = websocket.query_params.get("device_id", "").upper().strip()
    token = websocket.query_params.get("token", "")

    from ws_audio_handler import ws_audio_endpoint
    await ws_audio_endpoint(
        websocket=websocket,
        device_id=device_id,
        token=token,
        on_speech_complete=_process_ws_audio,
    )


# ── Turni vocali senza comando ───────────────────────────────────────────
# Ogni turno vocale si CHIUDE verso il device, anche quando non c'e' niente da
# eseguire: dopo "speech_end" il device aspetta tts_done (o trigger_listen), e
# senza resta appeso. Il messaggio cambia con il motivo, perche' "non ti ho
# sentito" e "il servizio e' giu'" chiedono all'utente cose diverse.
_VOICE_MSG_STT_UNAVAILABLE = "Il riconoscimento vocale non risponde. Riprova tra qualche secondo."
_VOICE_MSG_NO_SPEECH = "Non ho sentito niente."
_VOICE_MSG_WRONG_LANGUAGE = "Scusa, non ho capito bene. Puoi ripetere?"
_VOICE_MSG_ERROR = "Scusa, qualcosa è andato storto. Riprova."

# Push-to-talk (telefono, watch): l'utente ha toccato il microfono apposta, e
# merita di sapere che non si e' sentito niente. I device a wake word invece si
# svegliano anche per il rumore di fondo: parlare a ogni falso risveglio, di
# notte o con la tv accesa, sarebbe peggio del silenzio — per loro il turno si
# chiude muto.
_PUSH_TO_TALK_SOURCES = frozenset({"AndroidPhone", "AndroidWear"})

# Endpoint HTTP: "no_speech_detected" resta il valore storico.
_HTTP_STT_STATUS = {
    STT_NO_SPEECH: "no_speech_detected",
    STT_WRONG_LANGUAGE: "stt_language_mismatch",
    STT_UNAVAILABLE: "stt_unavailable",
}


def _voice_min_context(device_id: str, source: str, room: str, location: str,
                       device_config: Optional[dict]) -> dict:
    """Il contesto minimo per rispondere a un device prima di sapere chi parla."""
    return {"source": source, "room": room, "mic_id": device_id, "device_id": device_id,
            "location": location, "device_config": device_config}


async def _close_failed_voice_turn(stt: SttResult, ctx: dict) -> None:
    """Chiude un turno in cui la trascrizione non ha prodotto un comando."""
    device_id = ctx.get("device_id")
    if stt.status == STT_UNAVAILABLE:
        logger.error(f"WS: STT non disponibile per {device_id} ({stt.detail}) → avviso l'utente")
        await deliver_final_response(_VOICE_MSG_STT_UNAVAILABLE, ctx, sound_type="negative")
    elif stt.status == STT_WRONG_LANGUAGE:
        # STT spazzatura (es. IT→RU): rispondere COMUNQUE, altrimenti
        # l'AtomS3R resta in speaking state e va riavviato a mano.
        logger.info(f"WS: STT lingua errata da {device_id} ({stt.detail!r}) → chiedo di ripetere")
        await deliver_final_response(_VOICE_MSG_WRONG_LANGUAGE, ctx, sound_type="negative")
    elif ctx.get("source") in _PUSH_TO_TALK_SOURCES:
        logger.info(f"WS: nessun parlato da {device_id} (push-to-talk) → lo dico all'utente")
        await deliver_final_response(_VOICE_MSG_NO_SPEECH, ctx, sound_type="negative")
    else:
        logger.info(f"WS: nessun parlato da {device_id} (wake word) → chiudo il turno in silenzio")
        from ws_audio_handler import notify_tts_done
        await notify_tts_done(device_id)


def _voice_reply_pending(device_id: str) -> bool:
    """Una risposta e' gia' in riproduzione su uno speaker esterno: il post-TTS
    chiudera' il turno da se' a fine audio."""
    task = _pending_tts_tasks.get(device_id)
    return bool(task and not task.done())


async def _ensure_voice_turn_closed(device_id: str) -> None:
    """Rete di sicurezza a fine elaborazione: nessun turno WS resta aperto.

    Se il turno e' ancora aperto e non c'e' un post-TTS in coda, qualche ramo e'
    uscito senza rispondere al device: lo si chiude qui, e il log lo dice.
    """
    from ws_audio_handler import is_turn_open, close_turn_if_open
    if is_turn_open(device_id) and not _voice_reply_pending(device_id):
        await close_turn_if_open(device_id, "nessun ramo ha risposto al device")


async def _process_ws_audio(device_id: str, audio_bytes: bytes):
    """
    Callback da WsAudioSession a fine speech. L'elaborazione sta in
    _process_ws_audio_turn; qui c'e' solo la garanzia che il turno si chiuda,
    qualunque ramo si prenda e anche se solleva un'eccezione.
    """
    import giro
    from ws_audio_handler import sessione_audio
    g = giro.su_frase(device_id, sessione_audio(device_id))
    if g is not None:
        giro.lancia(g, _elabora_turno(device_id, audio_bytes, g))
        return
    await _elabora_turno(device_id, audio_bytes)


async def _elabora_turno(device_id: str, audio_bytes: bytes, giro_in_corso=None) -> None:
    import voice_corpus
    corpus = voice_corpus.start_turn(device_id, audio_bytes)
    try:
        await _process_ws_audio_turn(device_id, audio_bytes, giro_in_corso)
    finally:
        if giro_in_corso is None or not giro_in_corso.annullato:
            await _ensure_voice_turn_closed(device_id)
        # Dopo la chiusura del turno: la risposta e' gia' partita
        await voice_corpus.finish_turn(corpus)


def _voice_device_location(device_config: dict) -> str:
    """La casa a cui va un comando vocale arrivato da questo device.

    Un device fisso (Atom, NabuVoice) sta in una casa, quella della sua scheda.
    Un device PERSONALE (forced_user_id: telefono, watch) si sposta con il suo
    proprietario: vale la posizione corrente dell'utente, la stessa che usa il
    Voice Live Hub. Con la casa fissa, dal 03/11/2026 ogni comando dal watch
    andava a Milano mentre Marco era a Napoli: gli scenari esistono solo a
    Napoli, e "avvia lo scenario esco" accendeva la luce della Sala di Milano.
    La posizione dell'utente si aggiorna quando parla a un device fisso, da
    Telegram o con "sono a Milano"; se manca o non e' valida resta la casa fissa.
    """
    fixed = device_config.get("location_id") or get_default_location_id()
    uid = device_config.get("forced_user_id")
    if not uid:
        return fixed
    try:
        ul = get_user_location(uid)
        loc = get_location(ul.location_id) if ul and ul.location_id else None
        if loc and getattr(loc, "enabled", True):
            if ul.location_id != fixed:
                logger.info(f"Device personale: casa del proprietario '{ul.location_id}' "
                            f"(scheda del device: '{fixed}')")
            return ul.location_id
    except Exception as e:
        logger.warning(f"Posizione del proprietario non leggibile ({e}), uso '{fixed}'")
    return fixed


async def _process_ws_audio_turn(device_id: str, audio_bytes: bytes, giro_in_corso=None):
    """
    Un turno vocale arrivato dal WebSocket.
    Stessa pipeline di /voice_stream: device config → denoise → STT →
    restore speaker → speaker ID → pre-route → dispatch.

    audio_bytes: PCM 16-bit mono 16 kHz
    """
    logger.info(f"WS speech received from {device_id}: {len(audio_bytes)} bytes")

    import voice_corpus
    if has_hub_live_session(device_id):
        # In una sessione live l'audio va diretto all'hub: se un turno arriva qui il
        # device non e' piu' nella sessione (desync: fine persa, app o firmware che non
        # gestiscono il backend hub). Si chiude la sessione in silenzio, senza chiudere
        # il turno, e il turno prosegue sulla pipeline normale ("apri la porta del box").
        logger.warning(f"🎙️ Turno audio da {device_id} durante una sessione hub: "
                       f"il device ne e' uscito, chiudo la sessione e proseguo")
        await end_hub_session_for_turn(device_id)

    # ── AI_AGENT FOLLOW-UP BYPASS ─────────────────────────────────────
    # Se AI Agent ha chiesto chiarimenti, il prossimo input bypassa routing
    # e va diretto a AI Agent. Speaker ID: se anonimo al turno 1, rifa
    # speaker ID; se già riconosciuto, usa identità bloccata.
    # SOLO se il mic è stato riattivato da trigger_device_listen (non bottone fisico).
    if giro_in_corso is not None:
        # Il giro parte solo da una wake o da un tap nuovi (turno_riservato): Hermes non aspetta piu'
        _ai_agent_followup.pop(device_id, None)
        _ai_agent_followup_triggered.discard(device_id)
    if device_id in _ai_agent_followup:
        followup = _ai_agent_followup[device_id]
        if device_id not in _ai_agent_followup_triggered:
            # Bottone fisico premuto → reset follow-up, routing normale
            logger.info(f"🔄 AI Agent follow-up reset by button press on {device_id}")
            _ai_agent_followup.pop(device_id, None)
        elif time.time() - followup["timestamp"] >= 120:  # 2 min timeout
            logger.info(f"🔄 AI Agent follow-up expired for {device_id}")
            _ai_agent_followup.pop(device_id, None)
            _ai_agent_followup_triggered.discard(device_id)
        else:
            _ai_agent_followup_triggered.discard(device_id)  # Consumato
            voice_corpus.note(path="agent_followup")
            logger.info(f"🔄 AI Agent follow-up active for {device_id} — bypassing routing")
            try:
                # Audio normalization
                import numpy as _np_fu
                _raw_fu = _np_fu.frombuffer(audio_bytes, dtype=_np_fu.int16).astype(_np_fu.float32)
                _peak_fu = _np_fu.max(_np_fu.abs(_raw_fu))
                if _peak_fu > 0:
                    _gain_fu = min(28000.0 / _peak_fu, 20.0)
                    _raw_fu = (_raw_fu * _gain_fu).clip(-32768, 32767)
                clean_audio_fu = _raw_fu.astype(_np_fu.int16).tobytes()

                # STT (always needed)
                import asyncio as _aio_fu
                loop_fu = _aio_fu.get_running_loop()
                stt_task_fu = _aio_fu.ensure_future(transcribe_audio(clean_audio_fu))

                # Speaker ID: only if anonymous at turn 1
                speaker_task_fu = None
                if followup["speaker_id"] is None:
                    _ws_dt_fu = followup.get("device_config", {}).get("device_type", "AtomS3R") if followup.get("device_config") else "AtomS3R"
                    speaker_task_fu = loop_fu.run_in_executor(
                        None, build_speaker_context, audio_bytes, _ws_dt_fu
                    )

                stt_fu = await stt_task_fu
                if not stt_fu.ok:
                    if speaker_task_fu:
                        speaker_task_fu.cancel()
                    if stt_fu.status == STT_NO_SPEECH:
                        # Silenzio in una conversazione: si riascolta
                        await trigger_device_listen(device_id, silent=True)
                    else:
                        # STT giu' o lingua errata: riaprire in silenzio sarebbe un
                        # loop muto. Si dice il motivo; il follow-up con la STT giu'
                        # non ha piu' senso e si chiude.
                        if stt_fu.status == STT_UNAVAILABLE:
                            _ai_agent_followup.pop(device_id, None)
                        await _close_failed_voice_turn(stt_fu, _voice_min_context(
                            device_id, followup["source"], followup["room"],
                            followup["location"], followup["device_config"]))
                    return
                text_fu = stt_fu.text
                if is_dirty_audio(text_fu):
                    if speaker_task_fu:
                        speaker_task_fu.cancel()
                    await trigger_device_listen(device_id, silent=True)
                    return

                # STT normalization
                text_fu = await normalize_stt_text(text_fu)
                logger.info(f"🔄 Follow-up transcribed: '{text_fu[:80]}' → sending to AI Agent")

                # Update speaker if re-identified
                fu_speaker_id = followup["speaker_id"]
                fu_speaker_name = followup["speaker_name"]
                fu_speaker_identified = fu_speaker_id is not None
                if speaker_task_fu:
                    speaker_ctx_fu = await speaker_task_fu
                    if speaker_ctx_fu.get("speaker_identified"):
                        # Riconosciuto! Blocca identità per turni successivi
                        fu_speaker_id = speaker_ctx_fu["speaker_id"]
                        fu_speaker_name = speaker_ctx_fu["speaker_name"]
                        fu_speaker_identified = True
                        followup["speaker_id"] = fu_speaker_id
                        followup["speaker_name"] = fu_speaker_name
                        logger.info(f"🔄 Follow-up: speaker identified as {fu_speaker_name}")

                context_fu = {
                    "source": followup["source"],
                    "room": followup["room"],
                    "mic_id": device_id,
                    "device_id": device_id,
                    "location": followup["location"],
                    "device_config": followup["device_config"],
                    "speaker_id": fu_speaker_id,
                    "speaker_name": fu_speaker_name,
                    "speaker_identified": fu_speaker_identified,
                    "is_admin": False,
                }
                # Check admin status if identified
                if fu_speaker_id:
                    from database import get_user_by_id
                    _fu_user = get_user_by_id(fu_speaker_id)
                    if _fu_user:
                        context_fu["is_admin"] = _fu_user.is_admin

                await _handle_ai_agent_voice(text_fu, context_fu, hint="followup")
                return
            except Exception as e:
                logger.error(f"🔄 AI Agent follow-up error: {e}", exc_info=True)
                _ai_agent_followup.pop(device_id, None)
                _ai_agent_followup_triggered.discard(device_id)
                # Fall through to normal pipeline

    # Recupera configurazione device
    device_config = get_device_speaker_config(device_id)
    if device_config:
        location = _voice_device_location(device_config)
        # La "stanza" del device è il suo friendly_name, e regge solo finché i
        # dispositivi si chiamano come le stanze. Un telefono si chiama
        # "Fold 7 Marco" e si sposta: passare quel nome a valle come stanza fa
        # cercare in una stanza che non esiste, e in resolve_entity_id il filtro
        # è HARD, quindi scarta l'entità giusta. Si valida contro la mappa vera.
        _nome_device = device_config.get("friendly_name", "Unknown")
        room_value = _voice_device_room(device_config, location)
        if room_value == "Unknown" and _nome_device not in (None, "Unknown"):
            logger.info(f"WS device {device_id}: '{_nome_device}' non è una stanza di "
                        f"'{location}' — nessun indizio di stanza per questo comando")
        else:
            logger.info(f"WS device {device_id} configured as '{room_value}' in '{location}'")
    else:
        location = extract_location_from_device(device_id) or get_default_location_id()
        room_value = "Unknown"
        logger.warning(f"WS device {device_id} not configured, using legacy mode")

    try:
        # Normalizzazione audio (il mic ES8311 ha output basso ~RMS 0.02)
        import numpy as _np2
        _raw = _np2.frombuffer(audio_bytes, dtype=_np2.int16).astype(_np2.float32)
        _peak = _np2.max(_np2.abs(_raw))
        if _peak > 0:
            _target_peak = 28000.0  # ~85% di 32768, lascia headroom
            _gain = min(_target_peak / _peak, 20.0)  # max 20x gain (~26dB)
            _raw = (_raw * _gain).clip(-32768, 32767)
            logger.info(f"Audio normalized: peak={_peak:.0f} gain={_gain:.1f}x ({20*_np2.log10(_gain):.1f}dB)")
        clean_audio = _raw.astype(_np2.int16).tobytes()

        # ── Auto-enrollment: cattura campioni se un utente ha enrollment in corso ──
        # Se enrollment attivo → cattura campione e SKIPPA il routing (non è un comando)
        try:
            from voice_recognition import voice_recognizer
            import asyncio as _aio_enroll
            active_enrollments = voice_recognizer.get_all_active_enrollments()
            if active_enrollments:
                _enroll_loop = _aio_enroll.get_running_loop()
                for enroll_uid in active_enrollments:
                    # Esegui in thread pool (CPU-bound: resemblyzer embedding)
                    result = await _enroll_loop.run_in_executor(
                        None,
                        voice_recognizer.quick_enroll_from_session,
                        enroll_uid, clean_audio, 16000
                    )
                    if result.get("status") == "sample_added":
                        logger.info(
                            f"🎤 Auto-enrollment: user {enroll_uid} sample "
                            f"{result['samples_collected']}/{result['samples_required']} "
                            f"({result.get('duration', '?')}s) from {device_id}"
                        )
                    elif result.get("auto_completed"):
                        logger.info(
                            f"🎤 Auto-enrollment COMPLETE: user {enroll_uid} "
                            f"({result['samples_collected']} samples) from {device_id}"
                        )
                    elif result.get("status") == "skipped":
                        logger.debug(f"Auto-enrollment: skipped short audio for user {enroll_uid}")
                voice_corpus.note(path="enrollment")
                # Enrollment attivo → audio catturato, skippa routing normale.
                # Il device va comunque rimesso a riposo: il prossimo campione
                # lo chiede la dashboard con un nuovo trigger_listen.
                if giro_in_corso is not None:
                    giro_in_corso.annulla("enrollment")
                logger.info(f"🎤 Enrollment mode active — skipping normal voice routing for {device_id}")
                from ws_audio_handler import notify_tts_done
                await notify_tts_done(device_id)
                return
        except Exception as e:
            logger.error(f"Auto-enrollment error: {e}")

        # ── STT + Speaker ID + Restore in PARALLELO ──────────────────────
        # Speaker ID (resemblyzer) è CPU-bound (~seconds), lo eseguiamo
        # in un thread pool per non bloccare l'event loop, in parallelo con STT.
        import asyncio as _aio
        loop = _aio.get_running_loop()

        stt_start = time.time()

        # Lancia STT, Speaker ID e Restore concorrentemente
        stt_task = _aio.ensure_future(transcribe_audio(clean_audio))
        _ws_device_type = device_config.get("device_type", "AtomS3R") if device_config else "AtomS3R"
        # Device personale (telefono/watch) con utente fisso → bypassa lo speaker recognition
        _forced_uid = device_config.get("forced_user_id") if device_config else None
        speaker_task = None if _forced_uid else loop.run_in_executor(
            None,  # default ThreadPoolExecutor
            build_speaker_context, audio_bytes, _ws_device_type
        )
        restore_task = _aio.ensure_future(restore_speaker(device_id))

        # Attendi STT (critica per procedere)
        stt = await stt_task
        admin_metrics.record_stt((time.time() - stt_start) * 1000)

        # Gestisci restore (non bloccante)
        try:
            restore_result = await restore_task
            if restore_result.get("status") == "restored":
                logger.info(f"Auto-restore volume per {device_id}: "
                            f"{restore_result.get('original_volume', '?')}")
        except Exception as e:
            logger.error(f"Auto-restore fallito per {device_id}: {e}")

        if not stt.ok:
            # Cancella speaker task se non serve
            speaker_task and speaker_task.cancel()
            if giro_in_corso is not None:
                await giro_in_corso.non_trascritta(stt, contesto_device(device_id))
                return
            await _close_failed_voice_turn(stt, _voice_min_context(
                device_id, _ws_device_type, room_value, location, device_config))
            return
        text = stt.text

        logger.info(f"WS transcribed: '{text[:120]}...' from {device_id}")

        # ── STT Normalization (Qwen corregge errori di trascrizione) ──
        norm_start = time.time()
        text = await normalize_stt_text(text)
        norm_ms = (time.time() - norm_start) * 1000
        if norm_ms > 50:  # log solo se significativo
            logger.info(f"STT normalize: {norm_ms:.0f}ms")

        # Storico conversazione (client mobile): invia la trascrizione dell'utente
        try:
            from ws_audio_handler import send_dialog_text
            await send_dialog_text(device_id, "transcript", text)
        except Exception:
            pass

        # Speaker: utente fisso (device personale) oppure speaker recognition
        speaker_start = time.time()
        if _forced_uid:
            from database import get_user_by_id
            _fu = get_user_by_id(_forced_uid)
            speaker_ctx = {
                "speaker_id": _forced_uid,
                "speaker_name": _fu.name if _fu else "Sconosciuto",
                "is_admin": _fu.is_admin if _fu else False,
                "speaker_identified": _fu is not None,
                "identification_method": "forced_device",
            }
            logger.info(f"Speaker fisso per {device_id}: {speaker_ctx['speaker_name']} (uid={_forced_uid})")
        else:
            speaker_ctx = await speaker_task
            # Shadow (19.8, passo 1): voice ID sul pre-roll della wake contro quello sulla frase
            _shadow_cmp = live_wake.compare_with_phrase(device_id, speaker_ctx)
            if _shadow_cmp:
                voice_corpus.note(wake_preroll=_shadow_cmp)
        speaker_elapsed = (time.time() - stt_start) * 1000  # tempo totale dall'inizio
        admin_metrics.record_speaker_id(speaker_elapsed)
        voice_corpus.note(path="command", device_type=_ws_device_type, room=room_value,
                          location=location, speaker={
                              k: speaker_ctx.get(k) for k in ("speaker_id", "speaker_name",
                              "speaker_identified", "identification_method", "speaker_confidence")})

        context = {
            "source": _ws_device_type,
            "room": room_value,
            "mic_id": device_id,
            "device_id": device_id,
            "location": location,
            "device_config": device_config,
            **speaker_ctx,
        }

        # Aggiorna user location, solo da un device fisso: per un device personale la casa
        # e' gia' quella dell'utente (_voice_device_location), riscriverla ne rinfrescherebbe
        # solo updated_at (revisione 14/12)
        if speaker_ctx.get("speaker_id") and not _forced_uid:
            set_user_location(speaker_ctx["speaker_id"], location, "voice")

        if giro_in_corso is not None:
            await giro_in_corso.frase(text, context)
            return

        # "Avvia una sessione live": riconosciuta dalle parole, prima del routing
        if _is_live_session_activation(text):
            logger.info(f"🎙️ Live session activation (keyword match) from {device_id}: '{text}'")
            await _activate_live_session(device_id, context)
            return

        if config.SKIP_PRE_ROUTE or _l3_confirm_key(context) in _l3_confirm_pending:
            # Routing unificato: salta pre-route, vai diretto al routing completo
            await process_jarvis_logic(text, context)
        else:
            # Legacy: pre-route 3-way → dispatch
            pre_route_start = time.time()
            pre_result = await pre_route(text)
            pre_route_ms = (time.time() - pre_route_start) * 1000
            classification = pre_result.get("classification", "ALTRO")
            logger.info(f"WS pre-route: {classification} (conf={pre_result.get('confidence', 0):.2f}, {pre_route_ms:.0f}ms)")

            if classification == "DOMOTICA_CERTA":
                await process_jarvis_logic(text, context)
            elif classification == "DOMOTICA_INCERTA":
                await _handle_ai_agent_voice(text, context, hint="domotics")
            else:
                await _handle_ai_agent_voice(text, context, hint="")

    except Exception as e:
        if giro_in_corso is not None:
            raise  # lo chiude il giro
        logger.error(f"Error processing WS audio from {device_id}: {e}", exc_info=True)
        # Se una risposta e' gia' partita non se ne aggiunge una seconda; se
        # invece il turno e' ancora aperto l'utente deve sapere che e' fallito.
        from ws_audio_handler import is_turn_open
        if is_turn_open(device_id) and not _voice_reply_pending(device_id):
            _src = device_config.get("device_type", "AtomS3R") if device_config else "AtomS3R"
            try:
                await deliver_final_response(_VOICE_MSG_ERROR, _voice_min_context(
                    device_id, _src, room_value, location, device_config), sound_type="negative")
            except Exception as e2:
                logger.error(f"WS: anche l'avviso d'errore e' fallito per {device_id}: {e2}")


@app.post("/voice_stream")
async def voice_stream(
    request: Request,
    room: str = Form(None),
    mic_id: str = Form(None),
    device_id: str = Form(None),
    audio: UploadFile = File(None)
):
    """
    Riceve audio in streaming dai voice devices.
    Supporta sia multipart/form-data streaming che JSON legacy.

    Il device_id è il MAC address del dispositivo (formato AABBCCDDEEFF).
    La configurazione (room, location, speaker) viene letta dal database.
    """
    content_type = request.headers.get("content-type", "")

    audio_bytes = None
    room_value = room
    mic_id_value = mic_id
    device_id_value = device_id

    # Prova a leggere device_id dall'header X-Device-ID (nuovo metodo)
    header_device_id = request.headers.get("X-Device-ID")
    if header_device_id:
        device_id_value = header_device_id.upper().strip()

    # Virtual Microphone: request_id per tracciare la risposta
    vmic_request_id = request.headers.get("X-Request-ID")

    # Handle multipart form data (streaming)
    if "multipart/form-data" in content_type:
        if audio:
            audio_bytes = await audio.read()
            logger.info(f"Received streaming audio: {len(audio_bytes)} bytes from device {device_id_value}")

    # Fallback to JSON (legacy)
    elif "application/json" in content_type:
        try:
            data = await request.json()
            if "audio" in data:
                audio_bytes = bytes.fromhex(data["audio"])
            room_value = data.get("room", room_value)
            mic_id_value = data.get("mic_id", mic_id_value)
            device_id_value = data.get("device_id", device_id_value) or device_id_value
        except Exception as e:
            logger.error(f"Failed to parse JSON: {e}")
            return JSONResponse(
                status_code=400,
                content={"status": "error", "message": "Invalid JSON"}
            )

    if not audio_bytes:
        return JSONResponse(
            status_code=400,
            content={"status": "error", "message": "No audio data received"}
        )

    # Recupera configurazione device dal database
    device_config = None
    is_virtual_mic = device_id_value == "VIRTUALMICBROWSER"

    if is_virtual_mic:
        # Virtual Microphone: build config from request headers
        vmic_speaker = request.headers.get("X-Output-Speaker", "")
        vmic_location = request.headers.get("X-Location", "")
        if vmic_speaker and vmic_location:
            device_config = {
                "location_id": vmic_location,
                "friendly_name": room_value or "VirtualMic",
                "output_speaker": vmic_speaker,
                "fallback_speaker": None,
                "fallback_telegram": True,
                "fallback_local_speaker": False,
            }
    elif device_id_value:
        device_config = get_device_speaker_config(device_id_value)

    if device_config:
        # Device configurato - usa la sua configurazione
        location = device_config.get("location_id", get_default_location_id())
        room_value = device_config.get("friendly_name", room_value or "Unknown")
        logger.info(f"Device {device_id_value} configured as '{room_value}' in location '{location}'")
    else:
        # Device non configurato o sconosciuto - usa fallback legacy
        location = extract_location_from_device(device_id_value or mic_id_value) or get_default_location_id()
        if not room_value:
            room_value = "Unknown"
        logger.warning(f"Device {device_id_value} not configured, using legacy mode: room={room_value}, location={location}")

    # Process audio
    try:
        clean_audio = await denoise_audio(audio_bytes)
        stt_start = time.time()
        stt = await transcribe_audio(clean_audio)
        admin_metrics.record_stt((time.time() - stt_start) * 1000)

        # ── AUTO-RESTORE speaker volume dopo STT ──
        # Il firmware ha chiamato /speaker/suppress alla wake word,
        # ora che la registrazione è finita, ripristiniamo il volume
        # prima di qualsiasi altra operazione (routing, TTS, ecc.)
        if device_id_value and not is_virtual_mic:
            try:
                restore_result = await restore_speaker(device_id_value)
                if restore_result.get("status") == "restored":
                    logger.info(f"🔊 Auto-restore volume per {device_id_value}: "
                                f"{restore_result.get('original_volume', '?')}")
            except Exception as e:
                logger.error(f"Auto-restore fallito per {device_id_value}: {e}")

        if not stt.ok:
            return {"status": _HTTP_STT_STATUS[stt.status], "detail": stt.detail,
                    "use_local_speaker": False}
        text = stt.text

        logger.info(f"Transcribed from stream: '{text[:120]}...'")

        # ── STT Normalization ──
        text = await normalize_stt_text(text)

        # Speaker identification
        source_type = "VirtualMic" if is_virtual_mic else (device_config.get("device_type", "AtomS3R") if device_config else "AtomS3R")
        speaker_start = time.time()
        speaker_ctx = build_speaker_context(audio_bytes, source_type)
        admin_metrics.record_speaker_id((time.time() - speaker_start) * 1000)

        context = {
            "source": source_type,
            "room": room_value,
            "mic_id": mic_id_value or device_id_value or "unknown",
            "device_id": device_id_value or mic_id_value or "unknown",
            "location": location,
            "device_config": device_config,  # Passa la config per la fallback chain
            **speaker_ctx
        }

        # Virtual Microphone: traccia request_id per la risposta
        if vmic_request_id:
            context["vmic_request_id"] = vmic_request_id
            context["_vmic_start_time"] = time.time()

        # Aggiorna user location (voice)
        if speaker_ctx.get("speaker_id"):
            set_user_location(speaker_ctx["speaker_id"], location, "voice")

        if config.SKIP_PRE_ROUTE or _l3_confirm_key(context) in _l3_confirm_pending:
            # Routing unificato: salta pre-route, vai diretto al routing completo
            asyncio.create_task(process_jarvis_logic(text, context))
            classification = "unified"
        else:
            # Legacy: pre-route 3-way → dispatch
            pre_route_start = time.time()
            pre_result = await pre_route(text)
            pre_route_ms = (time.time() - pre_route_start) * 1000
            classification = pre_result.get("classification", "ALTRO")
            logger.info(f"Pre-route: {classification} (conf={pre_result.get('confidence', 0):.2f}, {pre_route_ms:.0f}ms)")

            if classification == "DOMOTICA_CERTA":
                asyncio.create_task(process_jarvis_logic(text, context))
            elif classification == "DOMOTICA_INCERTA":
                asyncio.create_task(_handle_ai_agent_voice(text, context, hint="domotics"))
            else:
                asyncio.create_task(_handle_ai_agent_voice(text, context, hint=""))

        return {
            "status": "processing",
            "speaker": speaker_ctx.get("speaker_name"),
            "location": location,
            "room": room_value,
            "transcribed_text": text,
            "pre_route": classification,
            "use_local_speaker": False  # Default, verrà aggiornato dalla risposta finale
        }

    except Exception as e:
        logger.error(f"Error processing stream: {e}")
        return JSONResponse(
            status_code=500,
            content={"status": "error", "message": str(e), "use_local_speaker": True}
        )


# ===========================================================================
# MULTI-TURN FOLLOW-UP DETECTION
# ===========================================================================

def _needs_followup(response_text: str) -> bool:
    """
    Check if the response warrants a follow-up listen trigger.

    A response needs follow-up if it ends with a question mark,
    indicating AI Agent is asking the user something (multi-turn).

    Simple regex is the right choice: AI Agent produces well-punctuated Italian,
    and false positives (rhetorical questions) are harmless (device just times out).

    Strips markdown artifacts (**, *, _) and whitespace before checking,
    so "vuoi sapere altro?**" or "dimmi pure? " still match.
    """
    if not response_text:
        return False
    import re
    cleaned = re.sub(r'[\s*_`#]+$', '', response_text)
    return cleaned.endswith('?')


# ===========================================================================
# AI_AGENT VOICE HANDLER (for DOMOTICA_INCERTA and ALTRO pre-routes)
# ===========================================================================

async def _handle_ai_agent_voice(text: str, context: dict, hint: str = ""):
    """
    Handle voice commands that need AI Agent (non-certain domotics or general queries).

    For voice device sources: uses streaming TTS — sentences are spoken as they
    arrive from AI Agent SSE, without waiting for the full response. This dramatically
    reduces perceived latency.

    For other sources (Telegram, etc.): waits for full response, then delivers.

    Multi-turn: uses AI Agent 'user' parameter for stable session routing.
    If the speaker is identified, session key = speaker name (e.g. "marco").
    Otherwise, session key = room/device name to group anonymous interactions.
    AI Agent generates: openresponses-main-user:{session_user}
    """
    if context.get("_capture") is not None:  # voice_command: see forward_to_ai_agent
        context["_capture"]["not_handled"] = f"ai_agent{':' + hint if hint else ''}"
        context["_capture"]["agent_hint"] = hint
        return
    context["_user_text"] = text  # Per VirtualMic response tracking
    context["_intent"] = f"AI_AGENT:{hint}" if hint else "AI_AGENT"

    # Build stable session user key for AI Agent multi-turn.
    # Uses speaker name for identified users, room/source for anonymous.
    speaker_id = context.get("speaker_id")
    speaker_name = context.get("speaker_name", "")
    speaker_identified = context.get("speaker_identified", False)
    device_cfg = context.get("device_config")
    room = (device_cfg.get("room") if device_cfg else None) or context.get("room", "")
    if speaker_identified and speaker_name and speaker_name != "Sconosciuto":
        session_user = speaker_name.lower()
    elif room:
        session_user = room.lower()
    else:
        session_user = context.get("source", "unknown").lower()
    logger.info(f"AI Agent multi-turn session_user={session_user}")

    save_chat_message("user", text, context.get("source", "AtomS3R"),
                      context.get("speaker_id"), context.get("speaker_name", "Sconosciuto"))

    source = context.get("source", "")
    location = context.get("location", get_default_location_id())

    # ── Check DND / silent hours — if active, skip streaming TTS and send to Telegram ──
    dnd_mode = get_global_preference("dnd_mode", "False") == "True"
    s_start = int(get_global_preference("silent_hour_start", str(config.SILENT_START)))
    s_end = int(get_global_preference("silent_hour_end", str(config.SILENT_END)))
    now_h = datetime.now().hour
    if s_start > s_end:
        is_silent_time = (now_h >= s_start or now_h < s_end)
    else:
        is_silent_time = (s_start <= now_h < s_end)

    # Resolve internal speaker early — bypasses DND/silent hours
    # (lo speaker interno non disturba nessuno, risponde solo a chi ha premuto il bottone)
    device_cfg = context.get("device_config")
    use_internal_speaker = device_cfg.get("use_internal_speaker", False) if device_cfg else False

    use_streaming_tts = (
        source in config.VOICE_SOURCES
        and (use_internal_speaker or (not dnd_mode and not is_silent_time))
    )

    if use_streaming_tts:
        # ── Streaming TTS path ──
        # Resolve target speaker for TTS delivery
        if device_cfg:
            target_speaker = device_cfg.get("output_speaker") if not use_internal_speaker else None
            loc = device_cfg.get("location_id", location)
        else:
            loc = location
            room_speakers_map = get_room_speakers(loc)
            target_speaker = room_speakers_map.get(context.get("room", ""), None)

        if not target_speaker and not use_internal_speaker:
            # Can't stream without a speaker — fallback to non-streaming
            logger.warning("Streaming TTS: no target speaker found, falling back to non-streaming")
            use_streaming_tts = False

    if use_streaming_tts:
        if not use_internal_speaker:
            # Feedback audio immediato: suono "thinking" (solo per speaker HA)
            asyncio.create_task(play_feedback_sound("neutral", target_speaker, loc))

        # Reset chunk counter per questa sessione
        _flush_tts_sentences.chunks_sent = 0

        # Accumula durata TTS per internal speaker (per post-TTS timing)
        _internal_tts_total_duration = 0.0

        # Build streaming TTS callback
        if use_internal_speaker:
            from internal_tts import speak_to_device
            _internal_device_id = context.get("device_id", "unknown")

            async def _stream_tts_chunk(chunk: str, is_first: bool):
                """Deliver a sentence chunk to device internal speaker via Opus streaming."""
                nonlocal _internal_tts_total_duration
                logger.info(f"🔊 Internal TTS chunk ({len(chunk)} chars, first={is_first}): {chunk[:80]}...")
                try:
                    success, duration = await speak_to_device(chunk, _internal_device_id)
                    if success:
                        _internal_tts_total_duration += duration
                    else:
                        logger.error(f"Internal TTS chunk delivery failed for {_internal_device_id}")
                except Exception as e:
                    logger.error(f"Internal TTS chunk delivery error: {e}")
        else:
            async def _stream_tts_chunk(chunk: str, is_first: bool):
                """Deliver a sentence chunk to TTS speaker immediately."""
                logger.info(f"🔊 TTS stream chunk ({len(chunk)} chars, first={is_first}): {chunk[:80]}...")
                try:
                    # No intro sound on chunks — the "thinking" beep was already played above
                    await speak(chunk, target_speaker, loc)
                except Exception as e:
                    logger.error(f"TTS stream chunk delivery error: {e}")

        # Forward to AI Agent with streaming callback + multi-turn session
        response, response_id = await forward_to_ai_agent(
            text, context, hint=hint,
            stream_tts_callback=_stream_tts_chunk,
            session_user=session_user
        )
        if response_id:
            logger.debug(f"AI Agent response_id={response_id[:30]}... for session={session_user}")

        # Log full response text for debugging
        if response:
            logger.info(f"📝 AI response ({len(response)} chars): {response[:500]}{'...' if len(response) > 500 else ''}")

        # Post-streaming: save chat, update speaking state, VirtualMic tracking
        save_chat_message("assistant", response, "JARVIS", None, "Jarvis")

        # Speaking state + post-TTS handler
        room = context.get("room", "salotto").lower()
        device_id = context.get("device_id", "unknown")
        is_multi_turn = _needs_followup(response) and source in config.VOICE_SOURCES and source != "VirtualMic"

        # ── AI Agent follow-up tracking ──
        # Se AI Agent chiede chiarimenti (?), il prossimo voice input bypassa routing
        if is_multi_turn and device_id and device_id != "unknown":
            _ai_agent_followup[device_id] = {
                "session_user": session_user,
                "speaker_id": speaker_id,
                "speaker_name": speaker_name,
                "location": location,
                "room": room,
                "device_config": device_cfg,
                "source": source,
                "timestamp": time.time(),
            }
            logger.info(f"🔄 AI Agent follow-up SET for {device_id} (session={session_user})")
        elif device_id:
            # Conversazione finita, cleanup
            _ai_agent_followup.pop(device_id, None)

        if use_internal_speaker and device_id and device_id != "unknown":
            # Internal speaker: niente polling HA, gestione diretta
            # speak_to_device() invia frame Opus in modo sincrono — il device
            # riproduce man mano. Dopo l'ultimo frame serve solo un piccolo
            # delay per il flush del buffer DMA (~150ms).
            await asyncio.sleep(0.15)

            if is_multi_turn:
                success = await trigger_device_listen(device_id, silent=True)
                if success:
                    _ai_agent_followup_triggered.add(device_id)
                    logger.info(f"🔄 Multi-turn (internal speaker): triggered listen on {device_id} "
                                f"(after {_internal_tts_total_duration:.1f}s TTS)")
            else:
                from ws_audio_handler import notify_tts_done
                await notify_tts_done(device_id)
                logger.info(f"🔊 Internal TTS done for {device_id} ({_internal_tts_total_duration:.1f}s)")
        elif target_speaker and not target_speaker.startswith("telegram:"):
            await set_speaking_state(room, True, device_id)
            # Schedule polling-based post-TTS handler (replaces estimate-based approach)
            schedule_post_tts(
                media_player_id=target_speaker,
                location_id=loc,
                room=room,
                device_id=device_id,
                is_multi_turn=is_multi_turn,
                text_length=len(response) if response else 0,
            )
            if is_multi_turn:
                logger.info(f"🔄 Multi-turn: waiting for TTS on {target_speaker} "
                            f"(device={device_id}, {len(response)} chars)")

        # VirtualMic response tracking
        vmic_req_id = context.get("vmic_request_id")
        if vmic_req_id:
            duration_ms = int((time.time() - context.get("_vmic_start_time", time.time())) * 1000)
            vmic_data = {
                "request_id": vmic_req_id,
                "response": response,
                "speaker_name": context.get("speaker_name", ""),
                "speaker_target": target_speaker or "",
                "intent": context.get("_intent", ""),
                "duration_ms": duration_ms,
                "user_text": context.get("_user_text", ""),
            }
            _vmic_responses[vmic_req_id] = vmic_data
            async def _cleanup_vmic(rid):
                await asyncio.sleep(60)
                _vmic_responses.pop(rid, None)
            asyncio.create_task(_cleanup_vmic(vmic_req_id))
            try:
                from event_bus import event_bus
                await event_bus.publish("voice_response", vmic_data)
            except Exception:
                pass

        # If no chunks were sent (e.g. very short response or error), deliver full response
        if _flush_tts_sentences.chunks_sent == 0 and response:
            logger.info("TTS stream: no chunks sent during streaming, delivering full response")
            await deliver_final_response(response, context, sound_type="neutral")

    else:
        # ── Non-streaming path (Telegram, DND, silent hours, no speaker) ──
        # Feedback audio immediato (solo se voice source con speaker)
        if source in config.VOICE_SOURCES:
            device_cfg = context.get("device_config")
            if device_cfg:
                fb_speaker = device_cfg.get("output_speaker")
                fb_loc = device_cfg.get("location_id", location)
            else:
                fb_loc = location
                room_speakers_map = get_room_speakers(fb_loc)
                fb_speaker = room_speakers_map.get(context.get("room", ""), None)
            if fb_speaker:
                asyncio.create_task(play_feedback_sound("neutral", fb_speaker, fb_loc))

        response, _ = await forward_to_ai_agent(text, context, hint=hint, session_user=session_user)

        # Log full response text for debugging
        if response:
            logger.info(f"📝 AI response ({len(response)} chars): {response[:500]}{'...' if len(response) > 500 else ''}")

        save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
        await deliver_final_response(response, context, sound_type="neutral")

# ===========================================================================
# PARAMETER EXTRACTION FROM USER TEXT (fallback when Qwen drops params)
# ===========================================================================

_TEXT_COLOR_MAP = {
    "rosso": [255, 0, 0], "rossa": [255, 0, 0], "red": [255, 0, 0],
    "verde": [0, 255, 0], "green": [0, 255, 0],
    "blu": [0, 0, 255], "blue": [0, 0, 255],
    "giallo": [255, 255, 0], "gialla": [255, 255, 0], "yellow": [255, 255, 0],
    "arancione": [255, 165, 0], "arancio": [255, 165, 0], "orange": [255, 165, 0],
    "viola": [128, 0, 128], "purple": [128, 0, 128],
    "rosa": [255, 105, 180], "pink": [255, 105, 180],
    "bianco": [255, 255, 255], "bianca": [255, 255, 255], "white": [255, 255, 255],
    "ciano": [0, 255, 255], "cyan": [0, 255, 255],
    "magenta": [255, 0, 255],
}

def _extract_params_from_text(user_text: str) -> dict:
    """
    Estrae parametri HA (colore, brightness, temperatura) dal testo utente.
    Usato come fallback quando Qwen non include i parametri nel payload.
    """
    params = {}
    text_l = user_text.lower()

    # Colore
    for color_name, rgb in _TEXT_COLOR_MAP.items():
        if color_name in text_l:
            params["rgb_color"] = rgb
            break

    # Luce calda/fredda
    if not params:
        if "luce calda" in text_l or "caldo" in text_l or "warm" in text_l:
            params["color_temp_kelvin"] = 2700
        elif "luce fredda" in text_l or "freddo" in text_l or "cool" in text_l:
            params["color_temp_kelvin"] = 6500

    # Brightness: "al X%", "luminosità X", "X percento"
    bri_match = re.search(r'(?:al\s+|luminosit[àa]\s+(?:al\s+)?|brightness\s+)(\d{1,3})\s*%?', text_l)
    if not bri_match:
        bri_match = re.search(r'(\d{1,3})\s*(?:percento|per\s*cento|%)', text_l)
    if bri_match:
        pct = int(bri_match.group(1))
        if 0 <= pct <= 100:
            params["brightness"] = round(pct * 255 / 100)

    # Temperatura: "a X gradi", "X gradi"
    temp_match = re.search(r'(?:a\s+)?(\d{1,2}(?:\.\d)?)\s*(?:gradi|°|degrees)', text_l)
    if temp_match:
        temp = float(temp_match.group(1))
        if 5 <= temp <= 40:
            params["temperature"] = temp

    return params


# ===========================================================================
# ENTITY RESOLUTION FOR VOICE (single entity, room, zone, floor, all)
# ===========================================================================

def _extract_target_from_user_text(user_text: str, location_id: str) -> Optional[str]:
    """
    Estrae il target (stanza, zona, piano, "tutto") dal testo originale dell'utente,
    confrontandolo con le room/zone/area reali nel database.

    Approccio: carica tutti i nomi reali dal DB e cerca quale appare nel testo utente.
    Questo è molto più affidabile di fidarsi dell'entity name che Qwen restituisce.

    Returns:
        Il nome del target trovato (es. "Cucina", "Zona Giorno") oppure None.
    """
    from database import get_entity_map_locations

    text_lower = re.sub(r'[,\.\!\?\;\:\-]', ' ', user_text.strip().lower())
    text_lower = re.sub(r'\s+', ' ', text_lower).strip()

    # Alias per storpiature STT ricorrenti dei nomi di zona
    # (es. "dependenza"/"di pancia" → "depandance")
    for wrong, right in config.STT_TARGET_ALIASES.items():
        if wrong in text_lower:
            text_lower = re.sub(rf"\b{re.escape(wrong)}\b", right, text_lower)

    # Carica room/zone/area reali dal DB — cerca location specifica PRIMA dei wildcard
    locations = get_entity_map_locations(location_id)
    if locations:
        # Ordina per lunghezza decrescente (match più specifico prima)
        # es. "Zona Giorno" deve matchare prima di "Giorno"
        all_names = sorted(locations, key=len, reverse=True)

        for name in all_names:
            if name.lower() in text_lower:
                return name

        # Fuzzy match per storpiature STT non in alias: confronta ogni nome
        # location con finestre di parole del testo di pari lunghezza
        fuzzy_name = _fuzzy_match_location(text_lower, all_names)
        if fuzzy_name:
            return fuzzy_name

    # Wildcard solo se nessuna location specifica trovata
    wildcard_tokens = {"tutta la casa", "tutto", "tutti", "tutte", "ovunque", "dappertutto"}
    for wt in wildcard_tokens:
        if wt in text_lower:
            return wt

    return None


def _fuzzy_match_location(text_lower: str, all_names: list, threshold: float = 0.78) -> Optional[str]:
    """
    Fuzzy match tra finestre di parole del testo e i nomi di room/area/zone.
    Cattura storpiature STT vicine (es. "de pandance" → "Depandance",
    "zona giorno" → "Piano Giorno") che il substring match non trova.
    """
    from difflib import SequenceMatcher

    # Escludi parole di comando/articoli: riducono il rumore delle finestre
    _stop = {
        "accendi", "spegni", "apri", "chiudi", "alza", "abbassa", "imposta",
        "attiva", "disattiva", "metti", "tutte", "tutti", "tutto", "le", "la",
        "il", "lo", "gli", "i", "un", "una", "di", "del", "della", "dello",
        "delle", "dei", "in", "nel", "nella", "al", "alla", "per", "luce",
        "luci", "lampada", "lampade", "tapparella", "tapparelle", "presa",
        "prese", "clima", "casa", "please", "grazie",
    }
    words = [w for w in text_lower.split() if w not in _stop and len(w) >= 3]
    if not words:
        return None

    best_name, best_ratio = None, 0.0
    for name in all_names:
        name_l = name.lower()
        n = max(1, len(name_l.split()))
        for i in range(len(words)):
            for span in (n, n + 1):
                chunk = " ".join(words[i:i + span])
                if not chunk:
                    continue
                ratio = SequenceMatcher(None, chunk, name_l).ratio()
                if ratio > best_ratio:
                    best_name, best_ratio = name, ratio

    if best_ratio >= threshold:
        logger.info(f"Entity resolution [fuzzy_location]: → '{best_name}' (ratio {best_ratio:.2f})")
        return best_name
    return None


def _detect_scope_phrase(user_text: str) -> Optional[str]:
    """
    Rileva se il testo nomina un luogo specifico (es. "della depandance",
    "in veranda") anche quando non è stato risolto contro il DB.

    Ritorna la frase dopo la preposizione, oppure None se il comando è
    genuinamente whole-house ("spegni tutte le luci", "... di casa").
    """
    tl = re.sub(r"[,\.\!\?\;\:\-']", " ", user_text.lower())
    tl = re.sub(r"\s+", " ", tl).strip()

    # Riferimenti espliciti a tutta la casa → nessuno scope specifico
    for whole in ("di casa", "della casa", "in casa", "in tutta la casa",
                  "a casa", "dell intera casa", "di tutta la casa"):
        if whole in tl:
            return None

    m = re.search(
        r"\b(?:della|dello|delle|degli|dei|del|dell|nella|nello|nelle|negli|nel"
        r"|alla|allo|alle|agli|all|al|in|di)\s+"
        r"([a-zà-ù]{3,}(?:\s+[a-zà-ù]{3,})?)",
        tl,
    )
    return m.group(1) if m else None


def _narrow_scope_by_device_type(location_id: str, scope_name: str, user_text: str) -> Optional[dict]:
    """"<tipo> in/della <stanza>": i dispositivi di quel tipo DENTRO la stanza.

    "accendi la TV in cameretta" arrivava come scope Cameretta + dominio light
    (il router aveva scelto la stanza, e fra i suoi domini vinceva light): bulk
    sulle luci, TV persa. "accendi le lampade in cameretta" accendeva tutte le
    luci invece di "Lampade Giorgio". Vale per qualsiasi router (GLiNER, Jev,
    Qwen): la regola e' `router_model.apparecchi_del_tipo`, la stessa di
    gliner_engine. luce/luci non sono un tipo: "spegni le luci della cameretta"
    non passa di qui e resta il bulk di sempre.

    None = nessun tipo nominato (o il tipo non cambia niente): prosegue la cascata.
    """
    import router_model as _rm
    from database import discover_entities_for_voice
    tipo = _rm.tipo_nel_testo(user_text or "")
    if tipo is None or not scope_name:
        return None
    disc = discover_entities_for_voice(location_id, scope_name, domain=None, visible_only=True)
    # la query e' LIKE: "Camera" prende anche "Cameretta". Se ci sono entita'
    # proprio di quello scope, valgono solo quelle.
    sl = scope_name.strip().lower()
    esatti = [e for e in disc
              if sl in {str(e.get(k) or "").strip().lower() for k in ("room", "area", "zone")}]
    disc = esatti or disc
    if not disc:
        return None
    dom = lambda e: e["entity_id"].split(".", 1)[0]
    scelti = _rm.apparecchi_del_tipo(user_text, [(e["entity_name"], dom(e)) for e in disc], scope_name)
    if scelti is None:
        return None
    if not scelti:
        logger.info(f"Entity resolution [tipo]: nessun dispositivo del tipo in '{scope_name}' "
                    f"per {user_text[:60]!r}")
        return {"mode": "clarify", "entity_ids": [], "entity_names": [],
                "description": f"{tipo.nome} in {scope_name}", "match_type": "type_not_in_scope",
                "clarify_message": f"In {scope_name} non trovo {tipo.nome}."}
    chiavi = set(scelti)
    hit = [e for e in disc if (e["entity_name"], dom(e)) in chiavi]
    if len(hit) == 1:
        logger.info(f"Entity resolution [tipo]: '{scope_name}' + tipo → {hit[0]['entity_id']}")
        return {"mode": "single", "entity_ids": [hit[0]["entity_id"]],
                "description": hit[0]["entity_name"], "match_type": "type_in_scope"}
    names = [e["entity_name"] for e in hit]
    if _rm.tipo_plurale(user_text) or any(dom(e) in tipo.domini_propri for e in hit):
        logger.info(f"Entity resolution [tipo]: '{scope_name}' + tipo → {len(hit)} entità {names}")
        return {"mode": "bulk", "entity_ids": [e["entity_id"] for e in hit],
                "description": " e ".join(names) if len(names) <= 3 else f"{len(hit)} dispositivi in {scope_name}",
                "match_type": "type_in_scope"}
    logger.info(f"Entity resolution [tipo]: '{scope_name}' + tipo ambiguo → {names}")
    return {"mode": "clarify", "entity_ids": [e["entity_id"] for e in hit], "entity_names": names,
            "description": f"ambiguous in {scope_name}", "match_type": "ambiguous"}


def _leggi_stanza(text: str, location_id: Optional[str], room: Optional[str]):
    """stanze.leggi con le stanze vere della casa. Senza mappa non tocca niente."""
    import stanze as st
    try:
        import router_model
        case = {l.id: router_model.carica_bersagli(l.id) for l in get_all_locations(enabled_only=True)}
        qui = case.pop(location_id, None)
        if qui is None:
            return st.Lettura(text)
        return st.leggi(text, qui.stanze, room, [s for b in case.values() for s in b.stanze],
                       [s for s in qui.scopes if s != "ovunque"])
    except Exception as e:
        logger.warning(f"stanze di {location_id} non leggibili: {e}")
        return st.Lettura(text)


def _entita_nel_luogo(location_id: str, nome: str, visible_only: bool = True) -> list:
    """Tutto cio' che sta in una stanza (solo quella), o in una zona o piano se `nome` non e' una stanza."""
    import router_model as rm
    from database import discover_entities_for_voice
    trovate = discover_entities_for_voice(location_id, nome, domain=None, visible_only=visible_only)
    if nome in rm.carica_bersagli(location_id).stanze:
        return [e for e in trovate if (e.get("room") or "").strip().lower() == nome.lower()]
    return trovate


def _bersaglio_fra_omonime(target: dict, luogo, location_id: str, domain: Optional[str], text: str) -> dict:
    """Ultima parola sulle stanze che si somigliano (vedi stanze.py), per qualunque router."""
    target = _stanza_giusta(target, luogo, location_id, domain, text)
    if not luogo.eccezione or not target.get("entity_ids") or target["mode"] == "clarify":
        return target
    import router_model as rm
    from database import get_entity_by_id
    coda, via = luogo.eccezione.lower(), set()
    for n in luogo.tranne:
        li = [(e["entity_id"], (e["entity_name"], e["entity_id"].split(".")[0]))
              for e in _entita_nel_luogo(location_id, n, visible_only=False)]
        scelti = rm.apparecchi_del_tipo(coda, [c for _e, c in li], n)  # "tranne la lampada della camera"
        via |= {e for e, c in li if scelti is None or c in scelti}
    # "chiudi le tapparelle e lascia accesa la luce in camera": la tapparella della camera si chiude
    tipo = rm.tipo_nel_testo(coda)
    domini = set(tipo.domini) if tipo else {"light"} if re.search(r"\bluc[ei]\b", coda) else None
    if domini:
        via = {e for e in via if e.split(".")[0] in domini}
    # "tranne la strip led": l'apparecchio per nome
    for e in target["entity_ids"] if not luogo.tranne else ():
        nome = str((get_entity_by_id(location_id, e) or {}).get("entity_name") or "").lower().strip()
        if nome and re.search(rf"\b{re.escape(nome)}\b", coda):
            via.add(e)
    if not via & set(target["entity_ids"]):
        return target
    ids = [e for e in target["entity_ids"] if e not in via]
    logger.info(f"Entity resolution [stanze]: tranne {luogo.tranne}, da {len(target['entity_ids'])} a {len(ids)}")
    if not ids:
        return {"mode": "clarify", "entity_ids": [], "description": target.get("description"),
                "match_type": "ambiguous", "clarify_message": "Non ho capito cosa lasciare fuori. Puoi ripetere?"}
    return {**target, "entity_ids": ids, "sostituito": True,
            "description": re.sub(r"^\d+", str(len(ids)), str(target.get("description") or ""))}


def _stanza_giusta(target: dict, luogo, location_id: str, domain: Optional[str], text: str) -> dict:
    """Stanza sicura: il bersaglio deve starci dentro. Famiglia nominata senza dire quale: si tiene
    solo se il comando ha senso in una stanza sola, altrimenti si chiede. Un dispositivo chiamato
    per nome ("il boiler del bagno") resta quello che e', e un apparecchio che nella stanza non
    c'e' non si sostituisce con un altro."""
    if not (luogo.stanza or luogo.tutte or luogo.dubbie):
        return target
    import router_model as rm
    import stanze as st
    ids = list(target.get("entity_ids") or [])
    tipo = rm.tipo_nel_testo(text)
    if tipo:
        domini = set(tipo.domini)
    elif re.search(r"\bluc[ei]\b", text.lower()):
        domini = {"light"}
    elif domain:
        domini = {domain}
    elif ids:
        domini = {e.split(".")[0] for e in ids}  # "spegni tutto": di tutto
        if luogo.tutte and "light" in domini and not re.search(r"\btutto\b", text.lower()):
            domini = {"light"}  # "spegni tutti i bagni": sono tutti i bagni, non tutto quello che c'e'
    else:
        return target
    if luogo.con and not tipo and domain not in (None, "light", "cover", "climate", "fan"):
        return target  # "la musica in cucina e in salotto": quale apparecchio lo sa il router, non la stanza

    def dentro(nome) -> list:
        tutte = _entita_nel_luogo(location_id, nome)
        coppie = [(e["entity_name"], e["entity_id"].split(".")[0]) for e in tutte]
        scelti = rm.apparecchi_del_tipo(text, coppie, nome)
        if scelti is not None:
            return [e for e, c in zip(tutte, coppie) if c in scelti]
        return [e for e, c in zip(tutte, coppie) if c[1] in domini]

    nomi = [luogo.stanza] if luogo.stanza else (luogo.tutte or luogo.dubbie)
    per_stanza = {n: v for n in nomi for v in [dentro(n)] if v}
    if not per_stanza:
        # "la presa del balcone": non c'e' in nessun balcone, e l'interruttore della telecamera non e' una presa
        if tipo and ids and target.get("mode") == "single" and rm.apparecchi_del_tipo(
                text, [(str(target.get("description") or ""), ids[0].split(".")[0])]) == []:
            return {"mode": "clarify", "entity_ids": [], "description": luogo.capo, "match_type": "type_not_in_scope",
                    "clarify_message": f"In {luogo.stanza or luogo.capo} non trovo {tipo.nome}."}
        return target
    # Le parole che non dicono ne' la stanza ne' il tipo: "lo specchio", "il boiler", "la doccia"
    # (non quelle di un altro discorso: "accendi la luce in bagno che faccio la doccia")
    comuni = {w for s in rm.carica_bersagli(location_id).stanze for w in s.lower().split()} | {luogo.capo}
    frase = re.split(r"\b(?:che|perch[eé]|mentre|quando|cos[iì]|se)\b", text.lower())[0]
    proprie = {w for w in re.findall(r"[^\W\d_]{4,}", frase)
               if w not in comuni and not rm.e_parola_di_tipo(w)}

    def nominato(nome) -> bool:
        return bool(proprie & set(re.findall(r"[^\W\d_]{4,}", str(nome or "").lower())))

    fuori = not set(ids) & {e["entity_id"] for v in per_stanza.values() for e in v}
    if ids and fuori and nominato(target.get("description")):
        return target
    chiamati = {n: [e for e in v if nominato(e["entity_name"])] for n, v in per_stanza.items()}
    if any(chiamati.values()):
        per_stanza = {n: v for n, v in chiamati.items() if v}
    if luogo.stanza or luogo.tutte or len(per_stanza) == 1:
        altre = {n: dentro(n) for n in luogo.con}
        per_stanza.update({n: v for n, v in altre.items() if v})
        scelte = list({e["entity_id"]: e for v in per_stanza.values() for e in v}.values())
        if fuori and any(not v and set(n.lower().split()) & set(str(target.get("description") or "").lower().split())
                         for n, v in altre.items()):
            # "le luci della piscina e del bagno della piscina": "Luci Piscina" sta in giardino
            scelte += [{"entity_id": e, "entity_name": target.get("description")} for e in ids]
        if ids and set(ids) <= {e["entity_id"] for e in scelte} and not luogo.tutte and not luogo.con:
            return target
        logger.info(f"Entity resolution [stanze]: {ids} → {[e['entity_id'] for e in scelte]} in {list(per_stanza)}")
        return {"mode": "single" if len(scelte) == 1 else "bulk", "entity_ids": [e["entity_id"] for e in scelte],
                "description": scelte[0]["entity_name"] if len(scelte) == 1
                else f"{len(scelte)} dispositivi in {', '.join(per_stanza)}", "match_type": "stanza",
                "sostituito": True}
    logger.info(f"Entity resolution [stanze]: {luogo.capo!r} senza dire quale, chiedo fra {list(per_stanza)}")
    return {"mode": "clarify", "entity_ids": [], "entity_names": list(per_stanza), "description": luogo.capo,
            "match_type": "ambiguous", "clarify_message": st.domanda(luogo.capo, list(per_stanza)),
            "capo": luogo.capo}


def _resolve_home_control_target(
    location_id: str, domain: str, entity_name: str,
    room_hint: str = None, user_text: str = None, target_kind: str = None
) -> dict:
    """
    Risolve il target di un comando HOME_CONTROL voice.

    Strategia a cascata (con tripla fonte):
    A. TESTO UTENTE: estrae room/zona/piano dal testo originale (più affidabile)
    B. ENTITY QWEN: prova match esatto del friendly name che Qwen restituisce
    C. ROOM HINT: usa la stanza del microfono come ultimo resort

    In tutti i casi, non verifica stato on/off — esegue direttamente l'azione.

    Returns:
        {
            "mode": "single" | "bulk",
            "entity_ids": [str],
            "description": str,
            "match_type": str,
        }
    """
    from database import resolve_entity_id, discover_entities_for_voice

    def _make_bulk_result(discovered_list, source_label):
        entity_ids = [e["entity_id"] for e in discovered_list]
        match_type = discovered_list[0]["match_type"]
        rooms = sorted(set(e["room"] for e in discovered_list if e.get("room")))
        rooms_str = ", ".join(rooms) if rooms else source_label
        logger.info(
            f"Entity resolution [{source_label}]: {match_type} match → "
            f"{len(entity_ids)} {domain} entities in [{rooms_str}]"
        )
        return {
            "mode": "bulk",
            "entity_ids": entity_ids,
            "description": f"{len(entity_ids)} {domain} in {rooms_str}",
            "match_type": match_type,
        }

    def _make_clarify_result(discovered_list, source_label):
        """Ambiguous match: multiple entities, ask user to clarify."""
        entity_ids = [e["entity_id"] for e in discovered_list]
        names = [e.get("entity_name") or e.get("friendly_name", "?") for e in discovered_list[:8]]
        rooms = sorted(set(e["room"] for e in discovered_list if e.get("room")))
        rooms_str = ", ".join(rooms) if rooms else source_label
        logger.info(
            f"Entity resolution [{source_label}]: AMBIGUOUS → "
            f"{len(entity_ids)} {domain} entities in [{rooms_str}], asking clarification"
        )
        return {
            "mode": "clarify",
            "entity_ids": entity_ids,
            "entity_names": names,
            "description": f"ambiguous in {rooms_str}",
            "match_type": "ambiguous",
        }

    # ── A0. TIPO DICHIARATO DAL ROUTER (schema scope/device) ──────────
    # Quando il router dice esplicitamente se il bersaglio è un luogo o un
    # dispositivo, non c'è nulla da indovinare: è l'informazione che tutta la
    # cascata sotto cerca di ricostruire dal testo. Se la via diretta non
    # risolve (nome storpiato, entità sparita dalla mappa) si prosegue con la
    # cascata di sempre, che resta invariata.
    # Il TIPO nominato nel testo ("la TV", "le lampade") vale piu' del dominio
    # che il router ha messo accanto a una stanza: un dispositivo dichiarato o un
    # nome esatto di un ALTRO dominio non si esegue ("accendi la TV in cameretta"
    # non e' la luce "Cameretta"), e lo scope si restringe a quel tipo.
    import router_model as _rm
    _tipo = _rm.tipo_nel_testo(user_text or "")
    # ...ma se la parola di tipo sta nel NOME del dispositivo ("Lampada
    # Allattamento" e' una scena, "Sonos Piscina TV autoplay" uno switch) il
    # testo sta nominando proprio quello.
    _tipo_altrove = bool(_tipo and domain and domain not in _tipo.domini
                         and not (entity_name and _rm._ha_radice(entity_name, _tipo.radici)))

    if target_kind == "scope" and entity_name:
        _narrowed = _narrow_scope_by_device_type(location_id, entity_name, user_text)
        if _narrowed is not None:
            return _narrowed
        _disc = discover_entities_for_voice(location_id, entity_name, domain=domain)
        if _disc:
            logger.info(f"Entity resolution [scope dichiarato]: '{entity_name}' → {len(_disc)} entità")
            return _make_bulk_result(_disc, f"scope:'{entity_name}'")
        logger.info(f"Entity resolution [scope dichiarato]: '{entity_name}' non risolto, proseguo")
    elif target_kind == "device" and entity_name and _tipo_altrove:
        logger.info(f"Entity resolution [device dichiarato]: '{entity_name}' ({domain}) non e' del "
                    f"tipo nominato nel testo, proseguo")
    elif target_kind == "device" and entity_name:
        _eid = resolve_entity_id(location_id=location_id, friendly_name=entity_name,
                                 entity_type=domain, room=None, exact_only=True)
        if _eid:
            logger.info(f"Entity resolution [device dichiarato]: '{entity_name}' → {_eid}")
            return {"mode": "single", "entity_ids": [_eid],
                    "description": entity_name, "match_type": "device_dichiarato"}
        logger.info(f"Entity resolution [device dichiarato]: '{entity_name}' non esatto, proseguo")

    # ── B0. NOME ESATTO GLOBALE (con dominio): un friendly name univoco vince
    # sempre sull'estrazione stanza dal testo. Senza questo, "accendi filtraggio
    # piscina" veniva dirottato dalla parola-stanza "piscina" sull'unico switch
    # dell'area (il boiler). Solo match ESATTO: i parziali romperebbero i bulk
    # ("accendi le luci del salotto" non deve diventare una singola lampada).
    if entity_name and domain and not _tipo_altrove:
        _b0 = resolve_entity_id(location_id=location_id, friendly_name=entity_name,
                                entity_type=domain, room=None, exact_only=True)
        if _b0:
            logger.info(f"Entity resolution [qwen_exact_global]: '{entity_name}' → {_b0}")
            return {
                "mode": "single",
                "entity_ids": [_b0],
                "description": entity_name,
                "match_type": "exact",
            }

    # ── A. TESTO UTENTE: estrai target direttamente dal testo originale ──
    if user_text:
        extracted = _extract_target_from_user_text(user_text, location_id)
        if extracted:
            discovered = None
            _wildcards = {"tutta la casa", "tutto", "tutti", "tutte", "ovunque", "dappertutto"}
            if extracted.lower() in _wildcards:
                # ── GUARD wildcard+scope: "tutte le luci della <zona>" non deve
                # MAI diventare "tutta la casa" solo perché lo STT ha storpiato
                # il nome della zona. Se il testo nomina un luogo non risolto:
                # 1) prova l'entity di Qwen come scope, 2) altrimenti chiedi
                # chiarimento invece di agire ovunque.
                scope_phrase = _detect_scope_phrase(user_text)
                if scope_phrase:
                    if entity_name and entity_name.lower().strip() not in _wildcards:
                        scoped = discover_entities_for_voice(location_id, entity_name, domain=domain)
                        if scoped:
                            logger.info(
                                f"Entity resolution [wildcard_guard]: scope '{scope_phrase}' "
                                f"non risolto dal testo, uso entity Qwen '{entity_name}' "
                                f"→ {len(scoped)} entities"
                            )
                            extracted = entity_name
                            discovered = scoped
                    if not discovered:
                        logger.warning(
                            f"Entity resolution [wildcard_guard]: wildcard + scope "
                            f"'{scope_phrase}' non risolto in '{user_text}' → clarify "
                            f"(bloccato bulk su tutta la casa)"
                        )
                        return {
                            "mode": "clarify",
                            "entity_ids": [],
                            "entity_names": [],
                            "description": f"scope non riconosciuto: '{scope_phrase}'",
                            "match_type": "unresolved_scope",
                            "clarify_message": (
                                f"Vuoi agire su una zona specifica, ma non ho riconosciuto "
                                f"'{scope_phrase}'. Puoi ripetere il nome della stanza o della zona?"
                            ),
                        }
            if discovered is None:
                _narrowed = (None if extracted.lower() in _wildcards
                             else _narrow_scope_by_device_type(location_id, extracted, user_text))
                if _narrowed is not None:
                    return _narrowed
                discovered = discover_entities_for_voice(location_id, extracted, domain=domain)
            if discovered:
                # Se c'è un solo entity nel risultato, restituisci direttamente
                if len(discovered) == 1:
                    return _make_bulk_result(discovered, f"user_text:'{extracted}'")

                # Multiple entities: prova a restringere con entity_name di Qwen
                # prima di restituire bulk (evita "accendi luce specchio" → tutte le luci)
                disc_names = [e["entity_name"] for e in discovered]
                logger.info(
                    f"Entity resolution [step_A]: room='{extracted}', "
                    f"qwen_entity='{entity_name}', discovered={disc_names}"
                )

                # PLURALE → BULK (precede il narrowing): "spegni (le) luci giardino",
                # "tutte le tapparelle" ecc. devono agire su TUTTE le entità della zona,
                # non sulla singola che il router potrebbe aver indovinato (es. "Perimetrali").
                _plural_words = {
                    "luci", "lampade", "faretti", "tapparelle", "tende", "prese",
                    "climatizzatori", "termostati", "interruttori", "tutte", "tutti", "tutto",
                }
                _ut_words = set(re.sub(r"[,.\!\?\;\:\-']", " ", user_text.lower()).split())
                if _ut_words & _plural_words:
                    logger.info(f"Entity resolution [plural_bulk]: '{extracted}' → {len(discovered)} entities")
                    return _make_bulk_result(discovered, f"plural:'{extracted}'")

                # Parole generiche da escludere dal keyword matching
                _generic = {
                    "luce", "luci", "lampada", "lampade", "led", "la", "le", "il", "i",
                    "lo", "gli", "un", "una", "del", "della", "dei", "delle", "dello",
                    "di", "in", "nel", "nella", "al", "alla", "accendi", "spegni",
                    "apri", "chiudi", "alza", "abbassa", "imposta", "attiva", "disattiva",
                    "tapparella", "tapparelle", "tenda", "tende",
                    "sensore", "sensori", "interruttore", "interruttori",
                    "presa", "prese", "switch", "clima", "condizionatore",
                }

                if entity_name:
                    entity_lower = entity_name.lower().strip()
                    # Match esatto tra entity_name Qwen e discovered entities
                    exact = [e for e in discovered if e["entity_name"].lower().strip() == entity_lower]
                    if len(exact) == 1:
                        logger.info(
                            f"Entity resolution [user_text+qwen_exact]: "
                            f"'{entity_name}' in room '{extracted}' → {exact[0]['entity_id']}"
                        )
                        return {
                            "mode": "single",
                            "entity_ids": [exact[0]["entity_id"]],
                            "description": exact[0]["entity_name"],
                            "match_type": "exact_in_room",
                        }
                    # Match parziale (substring)
                    partial = [
                        e for e in discovered
                        if entity_lower in e["entity_name"].lower().strip()
                        or e["entity_name"].lower().strip() in entity_lower
                    ]
                    if len(partial) == 1:
                        logger.info(
                            f"Entity resolution [user_text+qwen_partial]: "
                            f"'{entity_name}' in room '{extracted}' → {partial[0]['entity_id']}"
                        )
                        return {
                            "mode": "single",
                            "entity_ids": [partial[0]["entity_id"]],
                            "description": partial[0]["entity_name"],
                            "match_type": "partial_in_room",
                        }

                    # Match per parole chiave da entity_name Qwen
                    keywords = [
                        w for w in re.sub(r'[,.\!\?\;\:\-]', ' ', entity_lower).split()
                        if w not in _generic and len(w) >= 3
                    ]
                    if keywords:
                        scored = []
                        for e in discovered:
                            e_lower = e["entity_name"].lower()
                            hits = sum(1 for kw in keywords if kw in e_lower)
                            if hits:
                                scored.append((hits, e))
                        if len(scored) == 1:
                            best = scored[0][1]
                            logger.info(
                                f"Entity resolution [user_text+qwen_keyword]: "
                                f"keywords={keywords} in room '{extracted}' → {best['entity_id']}"
                            )
                            return {
                                "mode": "single",
                                "entity_ids": [best["entity_id"]],
                                "description": best["entity_name"],
                                "match_type": "keyword_in_room",
                            }
                        elif len(scored) > 1:
                            # Più match: prendi quello con più keyword hits
                            scored.sort(key=lambda x: x[0], reverse=True)
                            if scored[0][0] > scored[1][0]:
                                best = scored[0][1]
                                logger.info(
                                    f"Entity resolution [user_text+qwen_keyword_best]: "
                                    f"keywords={keywords} in room '{extracted}' → {best['entity_id']} (score {scored[0][0]} vs {scored[1][0]})"
                                )
                                return {
                                    "mode": "single",
                                    "entity_ids": [best["entity_id"]],
                                    "description": best["entity_name"],
                                    "match_type": "keyword_in_room",
                                }

                # Fallback: estrai keywords dal testo utente originale
                # (utile quando Qwen ritorna la room come entity o non ritorna entity)
                if user_text:
                    ut_lower = re.sub(r'[,.\!\?\;\:\-\']', ' ', user_text.lower())
                    ut_keywords = [
                        w for w in ut_lower.split()
                        if w not in _generic and len(w) >= 3
                        and w not in extracted.lower().split()  # escludi parole della room
                    ]
                    if ut_keywords:
                        scored = []
                        for e in discovered:
                            e_lower = e["entity_name"].lower()
                            hits = sum(1 for kw in ut_keywords if kw in e_lower)
                            if hits:
                                scored.append((hits, e))
                        if len(scored) == 1:
                            best = scored[0][1]
                            logger.info(
                                f"Entity resolution [user_text_keyword]: "
                                f"keywords={ut_keywords} in room '{extracted}' → {best['entity_id']}"
                            )
                            return {
                                "mode": "single",
                                "entity_ids": [best["entity_id"]],
                                "description": best["entity_name"],
                                "match_type": "user_text_keyword",
                            }
                        elif len(scored) > 1:
                            scored.sort(key=lambda x: x[0], reverse=True)
                            if scored[0][0] > scored[1][0]:
                                best = scored[0][1]
                                logger.info(
                                    f"Entity resolution [user_text_keyword_best]: "
                                    f"keywords={ut_keywords} in room '{extracted}' → {best['entity_id']} (score {scored[0][0]} vs {scored[1][0]})"
                                )
                                return {
                                    "mode": "single",
                                    "entity_ids": [best["entity_id"]],
                                    "description": best["entity_name"],
                                    "match_type": "user_text_keyword",
                                }

                # Nessun match specifico: bulk solo se plurale esplicito
                plural_tokens = {"tutti", "tutte", "tutto", "le luci", "le tapparelle", "i climatizzatori"}
                text_lower = user_text.lower()
                if any(tok in text_lower for tok in plural_tokens):
                    return _make_bulk_result(discovered, f"user_text:'{extracted}'")

                # Singolare senza match → chiedi chiarimento
                return _make_clarify_result(discovered, f"user_text:'{extracted}'")

    # ── B. ENTITY QWEN: prova quello che Qwen ha restituito ──
    # B1. Match esatto friendly name → entity singola
    exact_id = resolve_entity_id(
        location_id=location_id,
        friendly_name=entity_name,
        entity_type=domain,
        room=room_hint
    )
    if not exact_id and room_hint:
        # Il room_hint del microfono è un filtro HARD in resolve_entity_id e
        # nascondeva i nomi univoci di altre stanze ("Pedonale" in Impianti
        # invisibile dal Salotto → fallback sintetico; "Filtraggio Piscina"
        # scivolava sul word-match "piscina" → boiler sbagliato). Retry globale.
        exact_id = resolve_entity_id(
            location_id=location_id,
            friendly_name=entity_name,
            entity_type=domain,
            room=None
        )
    if exact_id:
        logger.info(f"Entity resolution [qwen_exact]: '{entity_name}' → {exact_id}")
        return {
            "mode": "single",
            "entity_ids": [exact_id],
            "description": entity_name,
            "match_type": "exact",
        }

    # B2. Prova entity_name come target di discovery (room/zona/piano)
    discovered = discover_entities_for_voice(location_id, entity_name, domain=domain)
    if discovered:
        if len(discovered) == 1:
            return _make_bulk_result(discovered, f"qwen_entity:'{entity_name}'")
        # Multiple entities: ambiguous → ask clarification
        return _make_clarify_result(discovered, f"qwen_entity:'{entity_name}'")

    # B3. Estrai parole non-generiche dall'entity_name di Qwen
    if " " in entity_name:
        generic_words = {
            "luce", "luci", "lampada", "lampade", "led", "la", "le", "il", "i",
            "del", "della", "dei", "delle", "di", "in", "box",
            "tapparella", "tapparelle", "tenda", "tende",
            "sensore", "sensori", "interruttore", "interruttori",
            "presa", "prese", "switch", "tutte", "tutti", "tutto",
        }
        # Pulisci punteggiatura e split
        cleaned = re.sub(r'[,\.\!\?\;\:\-]', ' ', entity_name)
        words = [w.strip() for w in cleaned.split() if w.strip()]
        for word in words:
            if word.lower() in generic_words or len(word) < 3:
                continue
            discovered = discover_entities_for_voice(location_id, word, domain=domain)
            if discovered:
                if len(discovered) == 1:
                    return _make_bulk_result(discovered, f"qwen_word:'{word}'")
                # Multiple entities: ambiguous → ask clarification
                return _make_clarify_result(discovered, f"qwen_word:'{word}'")

    # ── C. ROOM HINT: stanza del microfono come ultimo resort ──
    if room_hint and room_hint.lower() not in ("unknown", "sconosciuto"):
        discovered = discover_entities_for_voice(location_id, room_hint, domain=domain)
        if discovered:
            if len(discovered) == 1:
                return _make_bulk_result(discovered, f"room_hint:'{room_hint}'")
            # Multiple entities in room: ambiguous → ask clarification
            return _make_clarify_result(discovered, f"room_hint:'{room_hint}'")

    # ── C-bis. FALLBACK SEMANTICO: nessun match testuale → ranking embedding ──
    # Risolve nomi che il match SQL su room/area non trova (es. "Tapparella Salotto"
    # → cover.tapparella_veranda_salotto). Per le AZIONI è conservativo: agisce solo
    # se il match è NETTO; se è ambiguo chiede conferma invece di agire a caso.
    try:
        import semantic_discovery
        _hits = semantic_discovery.search_sync(location_id, entity_name, domain=domain, top_k=4,
                                               include_hidden=False)
        _strong = [h for h in _hits if h.get("score", 0) >= config.SEMANTIC_ACT_MIN_SCORE]
        if _strong:
            _top = _strong[0]
            _margin = _top["score"] - (_strong[1]["score"] if len(_strong) > 1 else 0.0)
            if len(_strong) == 1 or _margin >= config.SEMANTIC_ACT_MIN_MARGIN:
                logger.info(
                    f"Entity resolution [semantic]: '{entity_name}' (domain={domain}) → "
                    f"{_top['entity_id']} (score {_top['score']:.2f}, margin {_margin:.2f})"
                )
                return {
                    "mode": "single",
                    "entity_ids": [_top["entity_id"]],
                    "description": _top.get("entity_name") or entity_name,
                    "match_type": "semantic",
                }
            # Ambiguo: candidati troppo vicini → chiedi quale
            _cands = [
                {"entity_id": h["entity_id"], "entity_name": h.get("entity_name"), "room": h.get("room")}
                for h in _strong[:3]
            ]
            return _make_clarify_result(_cands, f"semantic:'{entity_name}'")
    except Exception as _e:
        logger.debug(f"semantic action resolution failed: {_e}")

    # ── D. FALLBACK SINTETICO (backwards compatible) ──
    # Solo con un dominio valido: senza dominio il fallback produrrebbe l'id
    # letterale "None.<nome>" (visto in prod: "Service None.turn_on not found").
    if domain:
        fallback_id = f"{domain}.{entity_name.lower().replace(' ', '_')}"
        logger.warning(f"Entity resolution: no match for '{entity_name}' (user_text='{user_text}'), fallback → {fallback_id}")
        return {
            "mode": "single",
            "entity_ids": [fallback_id],
            "description": entity_name,
            "match_type": "fallback",
        }
    logger.warning(f"Entity resolution: no match for '{entity_name}' (user_text='{user_text}'), no domain → not_found")
    return {
        "mode": "not_found",
        "entity_ids": [],
        "description": entity_name,
        "match_type": "none",
    }


# ===========================================================================
# ENTITY QUERY HELPER (for SIMPLE_CHAT multi-turn with api_call)
# ===========================================================================

async def _execute_entity_query(payload: dict, location: str, context: dict) -> str | None:
    """
    Execute entity_discover/entity_bulk query from router payload.
    Returns a human-readable summary string, or None on failure.
    """
    try:
        from database import _get_conn, discover_entities_for_voice

        params = payload.get("params", {})
        target_location = params.get("location_id") or location or get_default_location_id()

        # Temporal energy query (oggi/ieri/consumato) → historical comparison from
        # the meter, NOT the live state (which can't answer "vs ieri").
        _utext = (context.get("_user_text") or "").lower()
        if (any(w in _utext for w in ("ieri", "oggi", "stamattina", "consumato",
                                      "rispetto a", "confronta", "l'altro ieri"))
                and ("consum" in _utext or "energia" in _utext or "kwh" in _utext
                     or params.get("device_class") in ("energy", "power"))):
            _hist = await _execute_history_compare(target_location, context)
            if _hist:
                return _hist

        # NAME LISTING: "quali tapparelle ci sono in zona giorno?", "come si
        # chiamano le luci del salotto?" → elenco ESATTO dalla mappa (dominio +
        # scope room/area/zone, solo visibili), niente semantica: la ricerca
        # libera qui porta rumore (valori, entità nascoste, timestamp).
        _LIST_PATTERNS = ("quali ", "come si chiama", "che tapparelle", "che luci",
                          "che dispositivi", "che termostati", "che telecamere",
                          "elenca", "elenco ", "lista d", "nomi d", "dammi i nomi")
        _NOUN2DOMAIN = (("tapparell", "cover"), ("luc", "light"), ("faret", "light"),
                        ("termostat", "climate"), ("clima", "climate"),
                        ("telecamer", "camera"), ("interruttor", "switch"),
                        ("pres", "switch"), ("televisor", "media_player"),
                        ("tv", "media_player"), ("serratur", "lock"),
                        ("scen", "scene"), ("ventilator", "fan"))
        if any(pat in _utext for pat in _LIST_PATTERNS):
            _DOMAIN_SET = {"light", "cover", "climate", "media_player", "switch",
                           "camera", "lock", "fan", "vacuum", "scene", "sensor",
                           "binary_sensor"}
            _ldom = params.get("domain") if params.get("domain") in _DOMAIN_SET else None
            if not _ldom and params.get("device_class") in _DOMAIN_SET:
                _ldom = params.get("device_class")   # il 7B ci mette spesso il dominio
            if not _ldom:
                _blob = f"{params.get('search') or ''} {_utext}".lower()
                for _stem, _d in _NOUN2DOMAIN:
                    if _stem in _blob:
                        _ldom = _d
                        break
            _lscope = params.get("room") or params.get("zone") or params.get("floor")
            if _ldom:
                _lents = discover_entities_for_voice(target_location, _lscope, domain=_ldom) \
                    if _lscope else []
                if not _lents and not _lscope:
                    _conn = _get_conn(); _c = _conn.cursor()
                    _c.execute("""SELECT entity_name, room FROM entity_maps
                                  WHERE location_id=? AND entity_type=?
                                    AND COALESCE(visible,1)=1 ORDER BY room, entity_name""",
                               (target_location, _ldom))
                    _lents = [{"entity_name": r["entity_name"], "room": r["room"]}
                              for r in _c.fetchall()]
                    _conn.close()
                _label = {"cover": "tapparelle", "light": "luci", "climate": "termostati",
                          "camera": "telecamere", "switch": "interruttori",
                          "media_player": "media player", "lock": "serrature",
                          "fan": "ventilatori", "scene": "scene"}.get(_ldom, _ldom)
                if not _lents and _lscope:
                    # scope valido ma dominio assente lì: risposta onesta, niente
                    # fallback semantico (porterebbe rumore o "non ho trovato")
                    return f"Non ci sono {_label} in {_lscope}."
                if _lents:
                    _names = [e["entity_name"] for e in _lents][:15]
                    _where = f" in {_lscope}" if _lscope else ""
                    if len(_names) == 1:
                        return f"C'è una sola {_label[:-1] if _label.endswith('e') else _label}{_where}: {_names[0]}."
                    return (f"Ci sono {len(_lents)} {_label}{_where}: " + ", ".join(_names)
                            + ("" if len(_lents) <= 15 else f" e altre {len(_lents)-15}") + ".")

        # Semantic resolution for free-text searches (handles language/synonyms,
        # e.g. "temperatura" -> "...temperature"); falls back to the SQL map query.
        discovered = []
        if params.get("search"):
            try:
                import semantic_discovery
                # The router confuses device_class with domain (a vacuum query gets
                # device_class="switch", which would hard-filter out the vacuum).
                # Trust only real measured-quantity classes; else use the text hint.
                _DOMAIN_LIKE = {"switch", "light", "cover", "climate", "media_player",
                                "vacuum", "fan", "lock", "camera", "scene", "script",
                                "binary_sensor", "sensor", "number"}
                _router_dc = params.get("device_class")
                if _router_dc in _DOMAIN_LIKE:
                    _router_dc = None
                _dc = _router_dc or semantic_discovery.device_class_hint(params["search"])
                _hits = await semantic_discovery.search(
                    target_location, params["search"],
                    # NB: the router's `domain` is unreliable for device/info queries
                    # ("pompa di calore" -> wrongly domain=climate, excluding the
                    # heat-pump sensors). search + device_class are the solid signals.
                    room=params.get("room"), domain=None,
                    device_class=_dc, top_k=8,
                )
                discovered = [
                    {"entity_id": h["entity_id"], "friendly_name": h["entity_name"],
                     "domain": h["entity_type"], "room": h.get("room")}
                    for h in _hits
                ]
            except Exception as _e:
                logger.debug(f"semantic state-query failed, SQL fallback: {_e}")

        if not discovered:
            # Build DB query to find matching entities (SQL map fallback)
            conn = _get_conn()
            c = conn.cursor()
            query = """
                SELECT entity_id, entity_name, entity_type, room, device_name, area, zone
                FROM entity_maps
                WHERE location_id = ? AND entity_id IS NOT NULL
                  AND COALESCE(visible, 1) = 1
            """
            q_params: list = [target_location]

            if params.get("domain"):
                query += " AND entity_type = ?"
                q_params.append(params["domain"])

            if params.get("room"):
                # Qwen spesso mette zone/piani nel campo room — cerca in room, area e zone
                _room_val = params["room"]
                query += " AND (LOWER(room) LIKE LOWER(?) OR LOWER(area) LIKE LOWER(?) OR LOWER(zone) LIKE LOWER(?))"
                q_params.extend([f"%{_room_val}%", f"%{_room_val}%", f"%{_room_val}%"])

            if params.get("zone"):
                query += " AND (LOWER(area) LIKE LOWER(?) OR LOWER(zone) LIKE LOWER(?))"
                q_params.extend([f"%{params['zone']}%", f"%{params['zone']}%"])

            if params.get("floor"):
                query += " AND LOWER(zone) LIKE LOWER(?)"
                q_params.append(f"%{params['floor']}%")

            if params.get("search"):
                # Una LIKE sulla stringa INTERA non trova niente quando l'ordine
                # delle parole differisce: `search="temperatura Soggiorno"` non
                # matcha "Rehom Soggiorno Temperatura". E succede spesso, perche'
                # il router mette di proposito la stanza dentro `search` (i
                # sensori in HA hanno spesso room=Sconosciuto e il filtro room li
                # escluderebbe). Ogni parola va cercata per conto suo: e' il
                # percorso di riserva quando l'indice semantico e' freddo — al
                # primo avvio restituisce [] e costruisce in background.
                for _w in str(params["search"]).split():
                    if len(_w) < 3:
                        continue
                    query += " AND (LOWER(entity_name) LIKE LOWER(?) OR LOWER(entity_id) LIKE LOWER(?))"
                    q_params.extend([f"%{_w}%", f"%{_w}%"])

            query += " ORDER BY room, entity_type, entity_name LIMIT 200"
            c.execute(query, q_params)
            rows = c.fetchall()
            conn.close()

            for row in rows:
                discovered.append({
                    "entity_id": row["entity_id"],
                    "friendly_name": row["entity_name"],
                    "domain": row["entity_type"],
                    "room": row["room"],
                })

        if not discovered:
            return "Non ho trovato dispositivi corrispondenti."

        entity_ids = [e["entity_id"] for e in discovered]
        states = await multi_ha.get_states_bulk(target_location, entity_ids)

        # Build human-readable summary
        domain = params.get("domain", "entity")
        domain_label = {
            "light": "luci", "cover": "tapparelle", "climate": "termostati",
            "media_player": "media player", "sensor": "sensori",
            "binary_sensor": "sensori binari", "switch": "switch",
            "fan": "ventilatori", "vacuum": "aspirapolvere",
        }.get(domain, domain)

        scope = params.get("room") or params.get("zone") or params.get("floor") or "tutta la casa"

        # Value-style answer when the result set is sensors (or a measured quantity
        # was asked). The router frequently omits `domain`, so decide from the actual
        # discovered entities instead of trusting params.domain (else sensors get
        # wrongly summarised as on/off).
        _disc_domains = {e.get("domain") for e in discovered}
        _is_value_query = bool(params.get("device_class")) or (
            bool(_disc_domains) and _disc_domains <= {"sensor", "binary_sensor"}
        )

        # Power aggregation for a zone: "quanto consuma la depandance" → sum the
        # device-level power sensors in scope (skip meters/totals/estimates to avoid
        # double-counting). Honest framing: "dei dispositivi", "circa".
        _agg = any(w in _utext for w in ("quanto consum", "consumo", "consumi",
                                         "totale", "complessiv", "quanto sta consumando"))
        _scope_name = params.get("room") or params.get("zone") or params.get("floor")
        # Gate sull'unità reale (W) delle entità trovate, NON su params.device_class:
        # il 7B lo omette spesso ("consumo totale della depandance" → niente dc).
        if (_agg and _scope_name
                and _scope_name.lower() not in ("casa", "wagmi", "tutta la casa")):
            _tot = 0.0
            _contrib = []
            for ent in discovered:
                _eid = ent["entity_id"].lower()
                # Allineato al modello consumi della dashboard (consumi.js): fuori i
                # totali di linea, gli aggregati/stime e i canali-prese RAW (il frigo
                # e le TV hanno sensori propri: in scope entrano i canali "netto").
                if any(x in _eid for x in ("meter_principale", "casa_potenza", "_meter_",
                                           "potenza_totale_stimata", "standby",
                                           "potenza_apparente", "fattore_di_potenza",
                                           "impianti_prese_comandate_depandance_potenza",
                                           "deumidificatore_camere_potenza",
                                           "deumidificatore_dependance_potenza",
                                           "deumidificatore_soggiorno_potenza")):
                    continue
                _live = states.get(ent["entity_id"], {})
                if _live.get("attributes", {}).get("unit_of_measurement") != "W":
                    continue
                try:
                    _w = float(_live.get("state"))
                except (ValueError, TypeError):
                    continue
                _tot += _w
                _contrib.append((ent["friendly_name"], _w))
            if _contrib:
                _contrib.sort(key=lambda x: -x[1])
                _top = ", ".join(f"{n}: {round(w)} W" for n, w in _contrib[:3])
                return (f"Consumo dei dispositivi in {_scope_name}: circa {round(_tot)} W "
                        f"totali (principali: {_top}).")

        if _is_value_query:
            parts = []
            for ent in discovered:
                live = states.get(ent["entity_id"], {})
                attrs = live.get("attributes", {})
                unit = attrs.get("unit_of_measurement", "")
                state = live.get("state", "sconosciuto")
                val = f"{ent['friendly_name']}: {state}{' ' + unit if unit else ''}"
                parts.append(val)
            return f"Valori in {scope}: " + ", ".join(parts[:15])

        on_states = {"on", "heat", "cool", "auto", "open", "playing"}
        on_items = []
        off_items = []
        for ent in discovered:
            live = states.get(ent["entity_id"], {})
            if live.get("state", "").lower() in on_states:
                on_items.append(ent["friendly_name"])
            else:
                off_items.append(ent["friendly_name"])

        total = len(discovered)
        on_count = len(on_items)
        off_count = len(off_items)

        # Analizza il testo utente per capire cosa chiede
        _user_text = (context.get("_user_text") or "").lower()
        _asks_on = any(k in _user_text for k in ("acces", "attiv", "aperte", "aperti"))
        _asks_off = any(k in _user_text for k in ("spent", "spegn", "chiuse", "chiusi", "disattiv"))
        _asks_count = any(k in _user_text for k in ("quant", "numer"))

        # Risposta mirata in base alla domanda
        if _asks_count and _asks_on:
            if on_count == 0:
                return f"Nessuna {domain_label} accesa in {scope}."
            return f"{on_count} {domain_label} accese su {total} in {scope}."
        elif _asks_count and _asks_off:
            if off_count == 0:
                return f"Nessuna {domain_label} spenta in {scope}."
            return f"{off_count} {domain_label} spente su {total} in {scope}."
        elif _asks_count:
            return f"Ci sono {total} {domain_label} in {scope} ({on_count} accese, {off_count} spente)."
        elif _asks_on:
            if on_count == 0:
                return f"Nessuna {domain_label} accesa in {scope}."
            return f"{on_count} {domain_label} accese in {scope}: {', '.join(on_items[:15])}."
        elif _asks_off:
            if off_count == 0:
                return f"Nessuna {domain_label} spenta in {scope}."
            return f"{off_count} {domain_label} spente in {scope}: {', '.join(off_items[:15])}."

        # Domanda generica ("cosa c'è in..."): elenca tutto ma conciso
        if on_count == 0:
            return f"In {scope}: {total} {domain_label}, tutte spente."
        elif on_count == total:
            return f"In {scope}: {total} {domain_label}, tutte accese."
        else:
            return (f"In {scope}: {total} {domain_label}. "
                    f"Accese ({on_count}): {', '.join(on_items[:15])}. "
                    f"Spente ({off_count}): {', '.join(off_items[:15])}.")

    except Exception as e:
        logger.error(f"Entity query from SIMPLE_CHAT failed: {e}")
        return None


async def _phrase_ha_data(user_text: str, ha_data: str, context: dict,
                          speaker_id=None, location: str = None) -> str:
    """Turn structured HA data into a natural, spoken Italian answer.

    The entity executors return a compact technical string ("Salotto temperature:
    27.4 °C"); read verbatim it sounds like JSON. This rephrases it like a voice
    assistant would, picking the value relevant to the question.
    """
    try:
        phrased = await get_quick_response(
            f"L'utente ha chiesto: \"{user_text}\"\n\n"
            f"Dati attuali da Home Assistant:\n{ha_data}\n\n"
            f"Rispondi in italiano in modo naturale, breve e parlato, basandoti SOLO su "
            f"questi dati. NON elencare in formato tecnico o JSON, niente nomi di entità "
            f"grezzi. Se ci sono più valori scegli quello pertinente alla domanda. "
            f"Usa le unità di misura ESATTE come nei dati (W = watt, kW = kilowatt, "
            f"°C = gradi, % = percento); non inventare o convertire unità. "
            f"REGOLA CRITICA: usa ESCLUSIVAMENTE i valori presenti nei dati qui sopra. "
            f"Se i dati NON contengono quanto chiesto (es. uno storico, un confronto con "
            f"ieri/il passato, un valore non presente), DILLO che non hai quel dato — "
            f"NON inventare MAI numeri, date o valori non presenti.",
            context, user_id=speaker_id, location_id=location, enable_tools=False,
        )
        return phrased or ha_data
    except Exception as e:
        logger.debug(f"_phrase_ha_data failed, using raw: {e}")
        return ha_data


# Main electricity meter energy sensor (cumulative kWh, total_increasing) per location.
_ENERGY_METER = {"wagmi": "sensor.impianti_meter_principale_casa_energia"}


# Music Assistant player per stanza. Salotto usa la soundbar MASS nativa; le altre
# stanze usano gli Echo esposti da MA (provider alexa: il play su questi player
# carica la coda MA e attiva da solo l'Echo via skill "la mia radio").
# None = default quando la stanza non è indicata o non ha un player.
# Mappa player + resolver condivisi con tools_api (Fase 2)
from music import MUSIC_PLAYERS as _MUSIC_PLAYERS, resolve_music_player as _resolve_music_player
import funzioni_casa
from scenario_watcher import watch_scenario_run, scenario_error_sweep_loop

_MUSIC_MEDIA_TYPES = {"artist", "album", "track", "playlist", "radio"}
_MUSIC_ENQUEUE = {"play", "replace", "next", "replace_next", "add"}

# Azione router → azione canonica trasporto musica. Volutamente SENZA le forme
# corte "stop"/"open"/"close" (usate dalle cover) — il gate su domain_raw
# media_player/None fa il resto.
_MUSIC_TRANSPORT_ALIASES = {
    "media_pause": "media_pause", "pause": "media_pause",
    "media_play": "media_play", "play": "media_play", "media_resume": "media_play",
    "resume": "media_play",
    "media_stop": "media_stop",
    "media_next_track": "media_next_track", "next_track": "media_next_track",
    "media_next": "media_next_track", "skip": "media_next_track",
    "media_previous_track": "media_previous_track",
    "previous_track": "media_previous_track", "media_previous": "media_previous_track",
    "volume_up": "volume_up", "volume_down": "volume_down", "volume_set": "volume_set",
    "now_playing": "now_playing",
    "transfer": "transfer", "transfer_queue": "transfer", "music_transfer": "transfer",
}


async def _execute_history_compare(location: str, context: dict) -> str | None:
    """Today-so-far vs yesterday electricity consumption from the main meter.

    The meter energy sensor is total_increasing (never resets), so a day's kWh =
    value(end of day) - value(start of day). We read the value at each local
    midnight boundary via /api/history plus the current value. Returns None if the
    history isn't available (the phrasing guardrail then says so, never invents).
    """
    from datetime import datetime, timedelta, timezone
    try:
        from zoneinfo import ZoneInfo
        tz = ZoneInfo("Europe/Rome")
    except Exception:
        tz = timezone(timedelta(hours=2))  # CEST fallback (estate)

    eid = _ENERGY_METER.get(location)
    if not eid:
        return None
    now_local = datetime.now(tz)
    today0 = now_local.replace(hour=0, minute=0, second=0, microsecond=0)
    yest0 = today0 - timedelta(days=1)

    def _iso(dt):
        return dt.astimezone(timezone.utc).isoformat()

    async def _val_at(dt):
        pts = await multi_ha.get_history(location, eid, _iso(dt), _iso(dt + timedelta(minutes=30)))
        for p in pts:
            try:
                return float(p["state"])
            except (ValueError, TypeError):
                continue
        return None

    try:
        v_yest = await _val_at(yest0)
        v_today = await _val_at(today0)
        st = await multi_ha.get_state(location, eid)
        cur = float(st["state"]) if st and str(st.get("state")) not in ("None", "unknown", "unavailable") else None
    except Exception as e:
        logger.debug(f"history compare failed: {e}")
        return None

    if cur is None or v_today is None or v_yest is None:
        return None

    today_kwh = max(0.0, cur - v_today)
    yest_kwh = max(0.0, v_today - v_yest)
    delta = today_kwh - yest_kwh
    trend = "in linea con" if abs(delta) < 0.5 else ("più di" if delta > 0 else "meno di")
    return (f"Consumo elettrico casa — oggi finora: {today_kwh:.1f} kWh; "
            f"ieri (intera giornata): {yest_kwh:.1f} kWh. Oggi {trend} ieri.")


async def _execute_entity_status(payload: dict, location: str, context: dict) -> str | None:
    """
    Restituisce stato dettagliato + attributi + capacità di un'entità specifica.
    Usato da SIMPLE_CHAT con api_call="entity_status".
    """
    try:
        from database import resolve_entity_id, resolve_entity_id_fuzzy

        params = payload.get("params", {})
        entity_name = params.get("entity", "")
        target_location = params.get("location_id") or location or get_default_location_id()
        domain_hint = params.get("domain")
        room_hint = params.get("room")

        if not entity_name:
            return "Non ho capito quale dispositivo vuoi controllare."

        # Risolvi entity_id
        entity_id = resolve_entity_id(target_location, entity_name, domain_hint, room_hint)
        if not entity_id:
            # Fuzzy match
            fuzzy = resolve_entity_id_fuzzy(target_location, entity_name, domain_hint)
            if fuzzy:
                entity_id = fuzzy[0]["entity_id"]
                entity_name = fuzzy[0].get("entity_name", entity_name)
            else:
                return f"Non ho trovato il dispositivo '{entity_name}'."

        # Fetch live state da HA
        states = await multi_ha.get_states_bulk(target_location, [entity_id])
        live = states.get(entity_id, {})
        if not live:
            return f"Non riesco a leggere lo stato di '{entity_name}'."

        state = live.get("state", "sconosciuto")
        attrs = live.get("attributes", {})
        eid_domain = entity_id.split(".")[0]

        # Build risposta dettagliata per dominio
        parts = [f"{entity_name} ({eid_domain}) — stato: {state}"]

        if eid_domain == "light":
            if attrs.get("brightness") is not None:
                bri_pct = round(attrs["brightness"] / 255 * 100)
                parts.append(f"Luminosità: {bri_pct}%")
            if attrs.get("color_temp_kelvin") is not None:
                parts.append(f"Temperatura colore: {attrs['color_temp_kelvin']}K")
            if attrs.get("rgb_color") is not None:
                r, g, b = attrs["rgb_color"]
                parts.append(f"Colore RGB: ({r}, {g}, {b})")
            if "color_mode" in attrs:
                parts.append(f"Modalità colore: {attrs['color_mode']}")
            modes = attrs.get("supported_color_modes", [])
            if modes:
                caps = []
                if "brightness" in modes or "color_temp" in modes or "hs" in modes or "rgb" in modes or "xy" in modes:
                    caps.append("luminosità")
                if "color_temp" in modes:
                    caps.append("temperatura colore (caldo/freddo)")
                if any(m in modes for m in ("hs", "rgb", "xy", "rgbw", "rgbww")):
                    caps.append("colore RGB")
                if caps:
                    parts.append(f"Puoi configurare: {', '.join(caps)}")
                else:
                    parts.append("Solo accensione/spegnimento")

        elif eid_domain == "climate":
            if attrs.get("temperature") is not None:
                parts.append(f"Temperatura target: {attrs['temperature']}°C")
            if attrs.get("current_temperature") is not None:
                parts.append(f"Temperatura attuale: {attrs['current_temperature']}°C")
            if "hvac_modes" in attrs:
                parts.append(f"Modalità: {', '.join(attrs['hvac_modes'])}")

        elif eid_domain == "cover":
            if "current_position" in attrs:
                parts.append(f"Posizione: {attrs['current_position']}%")
            parts.append("Puoi configurare: posizione (0-100%)")

        elif eid_domain == "media_player":
            if "volume_level" in attrs:
                parts.append(f"Volume: {round(attrs['volume_level'] * 100)}%")
            if "source" in attrs:
                parts.append(f"Sorgente: {attrs['source']}")
            if "source_list" in attrs:
                parts.append(f"Sorgenti disponibili: {', '.join(attrs['source_list'][:8])}")

        elif eid_domain == "fan":
            if "percentage" in attrs:
                parts.append(f"Velocità: {attrs['percentage']}%")

        else:
            # Generic: mostra attributi non-system
            skip = {"friendly_name", "icon", "entity_picture", "supported_features",
                    "device_class", "attribution"}
            for k, v in list(attrs.items())[:10]:
                if k not in skip and not k.startswith("_"):
                    parts.append(f"{k}: {v}")

        return "\n".join(parts)

    except Exception as e:
        logger.error(f"Entity status query failed: {e}", exc_info=True)
        return None


# ===========================================================================
# CORE LOGIC
# ===========================================================================


def _check_target_security(entity_ids, domain, action, source_channel):
    """check_security over every target entity: (allowed, reason, level, channel_max, domain, l3_ids).

    The first refusal wins; otherwise the entity with the highest level decides. l3_ids lists every
    target at L3 or above (domain level or per-entity override, e.g. the BTicino gate button).
    """
    refused = top = None
    l3_ids = []
    for eid in entity_ids:
        dom = eid.split(".")[0] if "." in eid else (domain or "light")
        res = check_security(dom, _map_action_for_domain(action, dom), source_channel, entity_id=eid)
        if res[2] >= SecurityLevel.L3_PROTECTED:
            l3_ids.append(eid)
        if not res[0] and refused is None:
            refused = (res, dom)
        if top is None or res[2] > top[0][2]:
            top = (res, dom)
    (allowed, reason, level, channel_max), dom = refused or top
    return allowed, reason, level, channel_max, dom, l3_ids


def _map_action_for_domain(base_action: str, entity_domain: str) -> str:
    """Action generico del router → action valido per il dominio dell'entità.

    Il 7B generalizza: emette "press" anche su switch ("apri mandata irrigazione"),
    "open/close" su cover/lock, ecc. La normalizzazione avviene qui, per entità
    RISOLTA (mai fidarsi del domain del payload), ed è usata sia dall'esecuzione
    diretta sia dal path di approvazione sicurezza.
    """
    if entity_domain == "cover":
        return {"turn_on": "open_cover", "turn_off": "close_cover",
                "open": "open_cover", "close": "close_cover", "press": "open_cover",
                "stop": "stop_cover", "toggle": "toggle"}.get(base_action, base_action)
    if entity_domain == "lock":
        return {"turn_on": "unlock", "turn_off": "lock",
                "open": "unlock", "close": "lock", "press": "unlock",
                "toggle": "toggle"}.get(base_action, base_action)
    if entity_domain == "vacuum":
        return {"turn_on": "start", "toggle": "start", "press": "start", "open": "start",
                "turn_off": "return_to_base", "close": "return_to_base"}.get(base_action, base_action)
    if entity_domain == "alarm_control_panel":
        return {"turn_on": "alarm_arm_away", "press": "alarm_arm_away", "lock": "alarm_arm_away",
                "close": "alarm_arm_away", "turn_off": "alarm_disarm", "unlock": "alarm_disarm",
                "open": "alarm_disarm"}.get(base_action, base_action)
    if entity_domain == "button":
        return "press"  # i button si premono e basta
    if entity_domain == "script":
        # gli script si ESEGUONO: "disattiva privacy telecamere" arriva già
        # flippato sullo script opposto, ma con action=turn_off che per HA
        # significa "ferma lo script in corso" (no-op) — non "eseguilo".
        return "turn_on"
    # domini on/off (light, switch, media_player, fan, scene, script, ...):
    # press/open → turn_on, close → turn_off
    return {"press": "turn_on", "open": "turn_on", "close": "turn_off"}.get(
        base_action, base_action)


def _comando_deterministico(text: str) -> Optional[dict]:
    """Antifurto, telecomando della TV e "sei sicuro?": vocabolari chiusi, decisi da regole.

    L'antifurto non va lasciato a un modello: "allarme" e' anche il nome delle telecamere
    EZVIZ e della sveglia, e l'azione (inserire o disinserire) non si tira a indovinare.
    Il bersaglio (la centrale, la TV della stanza) si sceglie dopo, nella casa giusta."""
    azione = funzioni_casa.comando_antifurto(text)
    if azione:
        return {"intent": "HOME_CONTROL", "confidence": 0.99, "interim_response": "",
                "payload": {"domain": "alarm_control_panel", "action": azione,
                            "entity": "antifurto", "device": "antifurto", "_antifurto": True},
                "_via": "regola"}
    import router_model as _rm_det
    if _rm_det.e_verifica(text):
        return {"intent": "VERIFY_WITH_AI_AGENT", "confidence": 0.99, "payload": {}, "_via": "regola"}
    dominio = funzioni_casa.dominio_nominato(text)
    # robot e deumidificatore: serve un comando ("il roomba ha finito di pulire" non lo avvia);
    # le lame con i gradi espliciti bastano, purche' non sia una domanda
    _domanda = text.strip().endswith("?") or bool(_rm_det._INTERROGATIVO.search(text))
    _natura = _rm_det.natura(text)
    if dominio and not _domanda and (_natura == "comando"
                                     or (dominio != "vacuum" and _natura != "domanda")
                                     or (dominio == "cover" and funzioni_casa.gradi_lame(text) is not None)):
        azione = "turn_off" if re.search(r"\bspegn\w*", text.lower()) else "turn_on"
        return {"intent": "HOME_CONTROL", "confidence": 0.99, "interim_response": "",
                "payload": {"domain": dominio, "action": azione, "entity": dominio, "device": dominio,
                            "_dominio": dominio},
                "_via": "regola"}
    tasti = funzioni_casa.tasti_telecomando(text)
    if tasti:
        return {"intent": "HOME_CONTROL", "confidence": 0.99, "interim_response": "",
                "payload": {"domain": "remote", "action": "send_command", "entity": "tv",
                            "device": "tv", "_tasti": tasti},
                "_via": "regola"}
    return None


def _bersaglio_antifurto(location_id: str) -> dict:
    """La centrale antifurto della casa: fra i pannelli quello della centrale (Ksenia/BTicino),
    non le telecamere EZVIZ o Blink."""
    from database import get_entities_by_type
    pannelli = [p for p in get_entities_by_type(location_id, "alarm_control_panel") if p.get("entity_id")]
    def _peso(p):
        blob = f"{p['entity_id']} {p.get('name') or ''}".lower()
        if re.search(r"ezviz|blink|nvr|camer", blob):
            return 2
        return 0 if re.search(r"antifurto|centrale|bt_4200|bticino|ksenia|lares", blob) else 1
    pannelli.sort(key=_peso)
    if not pannelli or _peso(pannelli[0]) == 2:
        return {"mode": "single", "entity_ids": [], "description": "l'antifurto", "match_type": "regola"}
    return {"mode": "single", "entity_ids": [pannelli[0]["entity_id"]],
            "description": "l'antifurto", "match_type": "regola"}


def _bersaglio_tv(location_id: str, text: str, room_hint: Optional[str]) -> dict:
    """Il telecomando (remote.*) della TV nominata o della stanza del microfono."""
    import router_model as _rm_tv
    from database import get_entities_by_type
    remoti = [r for r in get_entities_by_type(location_id, "remote") if r.get("entity_id")]
    if not remoti:
        return {"mode": "single", "entity_ids": [], "description": "il telecomando della TV"}
    try:
        scopes = _rm_tv.carica_bersagli(location_id).scopes
    except Exception:
        scopes = []
    # la stanza nominata vince su quella del microfono: prima fra le stanze dei telecomandi
    # (non sono nel vocabolario dei bersagli), poi fra quelle della casa
    _tl = f" {text.lower()} "
    stanza = next((r.get("room") for r in remoti
                   if r.get("room") and re.search(rf"\b{re.escape(r['room'].lower())}\b", _tl)), None) \
        or _rm_tv.stanza_nel_testo(text, scopes) \
        or (room_hint if room_hint not in (None, "Unknown") else None)
    if stanza:
        s = stanza.lower()
        nella = [r for r in remoti if (r.get("room") or "").lower() == s] \
            or [r for r in remoti if s in (r.get("room") or "").lower() or (r.get("room") or "").lower() in s]
        if nella:
            r = nella[0]
            return {"mode": "single", "entity_ids": [r["entity_id"]], "room": r.get("room"),
                    "description": f"la TV {r.get('room')}", "match_type": "regola"}
    if len(remoti) == 1:
        r = remoti[0]
        return {"mode": "single", "entity_ids": [r["entity_id"]], "room": r.get("room"),
                "description": f"la TV {r.get('room')}", "match_type": "regola"}
    stanze = sorted({r.get("room") for r in remoti if r.get("room")})
    return {"mode": "clarify", "entity_ids": [r["entity_id"] for r in remoti],
            "clarify_message": "Su quale TV? " + ", ".join(stanze) + "?"}


async def _tv_spenta(location_id: str, remote_id: str, stanza: Optional[str]) -> bool:
    """I tasti arrivano solo a TV accesa (il websocket Samsung esiste solo da accesa)."""
    st = await multi_ha.get_state(location_id, remote_id)
    if (st or {}).get("state") in ("off", "unavailable"):
        return True
    if (st or {}).get("state") == "on":
        return False
    # samsungtv_smart: il remote e' sempre "unknown", fa fede il media_player della TV
    from database import get_entities_by_type
    for mp in get_entities_by_type(location_id, "media_player"):
        if (mp.get("room") or "") == (stanza or "") and re.search(r"\btv\b", (mp.get("name") or "").lower()) \
                and "dlna" not in (mp.get("entity_id") or "") and "chromecast" not in (mp.get("name") or "").lower():
            mst = await multi_ha.get_state(location_id, mp["entity_id"])
            return (mst or {}).get("state") in ("off", "unavailable", "standby")
    return False


def _risolvi_coreferenza(text: str, speaker_id: Optional[int], location: str) -> Optional[dict]:
    """Routing per le frasi che si riferiscono all'ultima azione eseguita.

    Ritorna un router_data completo, oppure None se la frase non è una
    coreferenza o se non c'è un'azione recente a cui riferirsi (nel qual caso
    si passa al router normale, che almeno può chiedere di ripetere).
    """
    if not speaker_id or not text:
        return None
    import router_model
    try:
        vocab = set(router_model.carica_bersagli(location).scopes) if location else set()
    except Exception:
        vocab = set()
    if not router_model.riferimento_a_turno_precedente(text, vocab):
        return None
    ultima = get_last_action(speaker_id)
    if not ultima:
        logger.info(f"Coreferenza rilevata in {text!r} ma nessuna azione recente: passo al router")
        return None
    azione = router_model.azione_dal_verbo(text, ultima["dominio"], ultima["azione"])
    if not azione:
        return None
    payload = {"domain": ultima["dominio"], "action": azione,
               "entity": ultima["entity"], ultima["tipo"]: ultima["entity"]}
    if ultima.get("descrizione") and ultima.get("location_id") == location:
        # Il bersaglio non era quello del router (stanza corretta dopo): ricostruirlo dal nome sbaglierebbe
        payload.update(_ids=ultima["entity_ids"], _descrizione=ultima["descrizione"])
    logger.info(
        f"Coreferenza risolta senza modello: {text!r} → {azione} su "
        f"{ultima['entity']!r} ({ultima['tipo']}, azione precedente {ultima['azione']})"
    )
    return {"intent": "HOME_CONTROL", "confidence": 0.95, "payload": payload,
            "interim_response": "", "_via": "coreferenza"}


async def _scenario_sicurezza(scr: str, label: str, loc: str, text: str, context: dict) -> bool:
    """Controllo di sicurezza di uno scenario deterministico, prima di eseguirlo.

    True se il turno e' gia' chiuso qui (conferma chiesta, approvazione mandata, rifiuto),
    False se lo scenario puo' partire. Stessi rami del comando diretto (HOME_CONTROL): un
    canale con tetto L2 manda l'approvazione sul bot, un device voce chiede "confermi?",
    voice_live riceve needs_confirmation; il si' vale solo per QUESTO script."""
    source = context.get("source", "unknown")
    speaker_id, speaker_name = context.get("speaker_id"), context.get("speaker_name", "Sconosciuto")
    channel = "voice" if source in config.VOICE_SOURCES else source.lower()
    allowed, reason, level, channel_max, _dom, l3_ids = _check_target_security(
        [scr], "script", "turn_on", channel)
    if not allowed:
        if level == SecurityLevel.L3_PROTECTED and channel_max < SecurityLevel.L3_PROTECTED:
            action_id = str(uuid.uuid4())[:8]
            save_action(action_id, {"domain": "script", "action": "turn_on",
                                    "data": {"entity_id": [scr]}, "location": loc}, speaker_id)
            sent = await send_telegram_approval(f"Richiesta: scenario {label} ({loc}, {scr})", action_id)
            log_event("APPROVAL", f"L3 scenario {action_id} proposto: {reason}", speaker_id, speaker_name)
            msg = (f"Lo scenario {label} va approvato: ti ho mandato la richiesta sul bot."
                   if sent else f"Lo scenario {label} va approvato, ma non riesco a mandare la richiesta.")
            neg = "negative" if not sent else "neutral"
        else:
            log_event("SECURITY", f"BLOCKED: {reason}", speaker_id, speaker_name)
            if context.get("_capture") is not None:
                context["_capture"]["blocked"] = reason
            msg, neg = f"Azione bloccata per sicurezza: lo scenario {label} non è consentito da {source}.", "negative"
        save_chat_message("assistant", msg, "JARVIS", None, "Jarvis")
        await deliver_final_response(msg, context, sound_type=neg)
        return True
    if level < SecurityLevel.L3_PROTECTED:
        return False
    want = context.get("_confirm_target") or {}
    if (context.get("_confirmed") and want.get("action") == "turn_on"
            and set(l3_ids) <= set(want.get("entity_ids") or [])):
        log_event("APPROVAL", f"scenario {scr} confermato, eseguo", speaker_id, speaker_name)
        return False
    cap, ckey = context.get("_capture"), _l3_confirm_key(context)
    if cap is None and not ckey:
        if source in config.VOICE_SOURCES:
            msg = "Per sicurezza questo comando va confermato da un dispositivo vocale configurato."
            log_event("SECURITY", f"voce {source}: scenario L3 {scr} senza device, rifiutato",
                      speaker_id, speaker_name)
            save_chat_message("assistant", msg, "JARVIS", None, "Jarvis")
            await deliver_final_response(msg, context, sound_type="negative")
            return True
        return False  # canale con tetto L3 e niente accessi (vedi CHANNELS_WITHOUT_CONFIRMATION)
    needs = {"level": int(level), "domain": "script", "action": "turn_on",
             "entity_ids": [scr], "l3_entity_ids": list(l3_ids),
             "description": f"lo scenario {label}"}
    if cap is not None:
        cap["needs_confirmation"] = needs
        log_event("APPROVAL", f"voice_command: scenario L3 {scr} in attesa di conferma vocale",
                  speaker_id, speaker_name)
        return True
    _l3_confirm_pending[ckey] = {
        "needs": needs, "text": context.get("_user_text") or text, "ts": time.time(),
        "requested_by": speaker_id, "location": context.get("location"), "room": context.get("room"),
        "who": {k: context.get(k) for k in ("speaker_id", "speaker_name", "speaker_identified",
                                            "is_admin", "identification_method")},
    }
    _ai_agent_followup.pop(ckey, None)
    log_event("APPROVAL", f"voce {source}: scenario L3 {scr} in attesa di conferma vocale",
              speaker_id, speaker_name)
    msg = _frase_conferma_l3("turn_on", needs["description"])
    save_chat_message("assistant", msg, "JARVIS", None, "Jarvis")
    await deliver_final_response(msg, {**context, "_expect_reply": True}, sound_type="neutral")
    return True


def _segna_esito(context: dict, esito: str, **altro) -> None:
    """Giro a turni (giro.py): com'e' finito il comando, per decidere cosa dire. Senza `_capture`
    non fa niente."""
    cap = context.get("_capture")
    if cap is not None:
        cap["esito"] = esito
        cap.update(altro)


async def _giro_puo_agire(context: dict) -> bool:
    """Da chiamare un istante prima di agire, dove il ramo non controlla gia' la `_capture`: il giro
    a turni fa uscire il device dall'attesa del live, e se nel frattempo e' stato annullato non si
    agisce. Fuori dal giro sempre True."""
    cap = context.get("_capture")
    if cap is None or not cap.get("giro"):
        return True
    if cap["closed"]:
        return False
    cap["executing"] = True
    return await cap["giro"].via_libera()


async def process_jarvis_logic(text: str, context: dict):
    """Main processing logic per tutti i comandi."""
    context["_user_text"] = text  # Per VirtualMic response tracking
    source = context.get("source", "unknown")
    speaker_id = context.get("speaker_id")
    speaker_name = context.get("speaker_name", "Sconosciuto")
    is_admin = context.get("is_admin", False)
    chat_id = context.get("chat_id", "default")
    location = context.get("location")  # Può essere None per Telegram
    source_id = f"{source}_{chat_id}_{speaker_id or 'anon'}"

    _ctx_t0 = time.time()
    logger.info(f"Processing: '{text[:50]}...' from {source} (speaker: {speaker_name}, location: {location})")

    # 0. RISPOSTA A UNA CONFERMA L3 IN ATTESA su questo device voce. Prima del filtro
    # sull'audio sporco: "si'" e "no" sono piu' corti di _MIN_MEANINGFUL_LENGTH.
    _ckey = _l3_confirm_key(context)
    if _ckey and _ckey in _l3_confirm_pending and not context.get("_confirmed"):
        _pend = _l3_confirm_pending.pop(_ckey)
        _ans = _risposta_conferma(text)
        _late = time.time() - _pend["ts"] > L3_CONFIRM_TTL_S
        _pend_spk = _pend.get("requested_by")
        if _ans and _late:
            response = "La conferma è arrivata troppo tardi, ripeti il comando."
            log_event("APPROVAL", f"conferma vocale L3 scaduta su {_ckey}", speaker_id, speaker_name)
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="negative")
            return
        if _ans and _pend_spk and context.get("speaker_identified") and speaker_id != _pend_spk:
            response = "La conferma deve darla chi ha chiesto il comando. Annullato."
            log_event("SECURITY", f"conferma vocale L3 da un'altra voce su {_ckey}: annullata",
                      speaker_id, speaker_name)
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="negative")
            return
        if _ans == "no":
            response = "Ok, annullato."
            log_event("APPROVAL", f"conferma vocale L3 negata su {_ckey}", speaker_id, speaker_name)
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="neutral")
            return
        if _ans == "si":
            log_event("APPROVAL", f"conferma vocale L3 data su {_ckey}: {_pend['needs'].get('l3_entity_ids')}",
                      speaker_id, speaker_name)
            _ctx2 = {**context, **(_pend.get("who") or {}), "_confirmed": True,
                     "_confirm_target": _pend["needs"]}
            if _pend.get("location"):
                _ctx2["location"] = _pend["location"]
            if _pend.get("room"):
                _ctx2["room"] = _pend["room"]
            await process_jarvis_logic(_pend["text"], _ctx2)
            return
        logger.info(f"Conferma L3 su {_ckey} abbandonata: '{text[:60]}' e' un comando nuovo")

    # 0a. DIRTY AUDIO CHECK (era nel pre-route, ora qui — puro Python, no LLM)
    if is_dirty_audio(text):
        logger.debug(f"Dirty audio detected, ignoring: {text!r}")
        return

    # 0b. IMAGE GENERATION KEYWORD CHECK (puro Python)
    # Se è un comando di generazione immagini, forwarda a AI Agent che ha Cloud LLM
    if is_image_generation_intent(text):
        logger.info(f"Image generation keyword detected: '{text[:50]}'")
        await _handle_ai_agent_voice(text, context, hint="image_generation")
        return

    # SCENARI deterministici (router_model.SCENARI): esco, rientro a casa,
    # buongiorno, buonanotte non passano dal router. Sono nomi fissi, e i modelli li
    # sbagliavano in modo pericoloso: "avvia lo scenario esco" e' diventato "accendi
    # la luce della Sala" (GLiNER), "esco" da solo "Rientro a casa" (Qwen). La casa e'
    # quella del contesto, non quella di default: prima "buonanotte" detto a Milano
    # avviava lo scenario di Napoli. Se lo script li' non esiste lo si dice, invece
    # di ripiegare su un altro comando. Sta PRIMA del controllo sul router e della
    # cache: e' una regola, non deve dipendere dal modello, e un "Fatto!" in
    # cache non deve far saltare l'esecuzione.
    import router_model as _rm_scen
    _scen = _rm_scen.scenario_richiesto(text)
    if _scen:
        _scr, _label, _ = _rm_scen.SCENARI[_scen]
        _scen_loc = location or get_default_location_id() or "wagmi"
        if not await multi_ha.get_state(_scen_loc, _scr):
            _loc_obj = get_location(_scen_loc)
            _casa = (_loc_obj.name if _loc_obj else _scen_loc) or _scen_loc
            logger.info(f"Scenario {_scr} assente in '{_scen_loc}' — non eseguo niente")
            _msg = f"Lo scenario {_label} non c'è in {_casa}."
            save_chat_message("assistant", _msg, "JARVIS", None, "Jarvis")
            _segna_esito(context, "detto")
            await deliver_final_response(_msg, context, sound_type="negative")
            return
        # Livelli e conferma come per un comando diretto: Rientro a casa di Wagmi preme
        # l'apriporta del Carrabile ed e' L3 (decisione di Marco del 14/12/2026). Prima questo
        # percorso eseguiva senza controllo su ogni canale, voice_live compreso.
        if await _scenario_sicurezza(_scr, _label, _scen_loc, text, context):
            return
        if not await _giro_puo_agire(context):
            return
        _resp = {"buonanotte": "Buonanotte! Avvio lo scenario.",
                 "buongiorno": "Buongiorno! Avvio lo scenario."}.get(_scen, f"Avvio lo scenario {_label}.")
        _scen_t0 = time.time()
        logger.info(f"Scenario deterministico: {_scr} in '{_scen_loc}' (da {text[:60]!r})")

        async def _run_scenario(scr=_scr, loc=_scen_loc, ctx=dict(context),
                                t0=_scen_t0, lbl=_label):
            await multi_ha.call_service(loc, "script", "turn_on", {"entity_id": scr})
            # annuncio differito: se il run fallisce lo dice sul device richiedente
            await watch_scenario_run(loc, scr, lbl, ctx, deliver_final_response, t0)

        asyncio.create_task(_run_scenario())
        save_chat_message("assistant", _resp, "JARVIS", None, "Jarvis")
        _segna_esito(context, "riuscito", annuncio=_resp)
        await deliver_final_response(_resp, context, sound_type="positive")
        return

    # 0c. CHECK CRITICAL SERVICES
    if not service_status.is_critical_online():
        logger.error("Router model offline - cannot process request")
        _segna_esito(context, "non_domotica")
        await deliver_final_response(
            "Mi dispiace, il mio cervello è temporaneamente offline. Riprova tra qualche minuto.",
            context,
            sound_type="negative"
        )
        return

    # 1. CHECK CACHE
    # voice_command never answers from the cache: a cached "Fatto!" would skip the command.
    cached_response = smart_cache.check(text) if context.get("_capture") is None else None
    if cached_response:
        logger.info("Cache hit!")
        admin_metrics.record_cache_hit()
        # Cache hit con suono neutrale (es: "che ore sono?" dalla cache)
        await deliver_final_response(cached_response, context, sound_type="neutral")
        return

    admin_metrics.record_cache_miss()

    # 1b. QUICK CONTEXTUAL ANSWERS (richiedono contesto, non cache statica)
    _text_lower = text.lower().strip().rstrip("?!.")

    _quick = None
    if _text_lower in ("chi sono", "chi sono io", "come mi chiamo", "mi riconosci", "sai chi sono"):
        _quick = f"Sei {speaker_name}!" if speaker_name and speaker_name != "Sconosciuto" else "Non ti ho riconosciuto, chi sei?"
    elif _text_lower in ("dove sono", "in che stanza sono", "dove mi trovo"):
        _room = context.get("room", "Unknown")
        _loc = location or "sconosciuta"
        if _room and _room != "Unknown":
            _quick = f"Sei in {_room}, location {_loc}."
        else:
            _quick = f"Sei nella location {_loc}, ma non so in quale stanza."
    if _quick:
        logger.info(f"Quick contextual answer: '{_text_lower}'")
        _segna_esito(context, "non_domotica")
        save_chat_message("assistant", _quick, "JARVIS", None, "Jarvis")
        await deliver_final_response(_quick, context, sound_type="neutral")
        return

    # 2. SAFETY CHECK
    _t = time.time()
    is_safe_result, reason = await is_safe(text, source)
    _safety_ms = (time.time() - _t) * 1000
    if not is_safe_result:
        log_event("SECURITY", f"Comando bloccato da {source}: {reason}", speaker_id, speaker_name)
        if context.get("_capture") is not None:
            context["_capture"]["blocked"] = reason
            return
        await send_telegram(f"⚠️ Comando bloccato: {reason}")
        return

    # 3. MEMORIA RECENTE per routing (ultimi N turni, pura SQLite — no vector/embedding)
    # Qwen 3B non fa coreference complessa, ma 3 turni in 5 min coprono
    # "accendi X" → "spegnila" senza portare rumore da ore prima.
    # Il contesto completo (weighted + vector + stratified) resta per AI Agent/reasoning.
    _t = time.time()
    recent_turns = get_recent_turns(
        max_turns=config.ROUTER_MEMORY_TURNS,
        max_seconds=config.ROUTER_MEMORY_WINDOW_SECONDS,
    )
    # SOLO turni utente: se il router vede le proprie conferme ("Fatto! acceso: X")
    # ricopia l'entità passata invece di risolvere dalla mappa — un errore di
    # routing diventa autorinforzante (verificato: con le righe JARVIS in memoria
    # il 7B ripete l'entità sbagliata anche con regola+esempio contrari nel
    # prompt). I follow-up ("spegnila") restano coperti da [INTENT PRECEDENTE].
    recent_turns = [t for t in recent_turns if t.get("role") == "user"]
    router_memory_prompt = format_recent_turns_for_llm(recent_turns)
    _memory_ms = (time.time() - _t) * 1000

    # 4. SALVA INPUT
    _t = time.time()
    user_chat_id = save_chat_message("user", text, source, speaker_id, speaker_name)
    _save_ms = (time.time() - _t) * 1000

    # 5. ROUTING (con memoria ridotta per velocità)
    # Inietta status servizi nel contesto per routing intelligente
    _t = time.time()
    service_status_prompt = service_status.get_status_for_prompt(location)

    # Recupera location disponibili per il prompt
    available_locations = [{"id": loc.id, "name": loc.name, "city": loc.city}
                          for loc in get_all_locations(enabled_only=True)]
    _misc_ms = (time.time() - _t) * 1000

    _ctx_total_ms = (time.time() - _ctx_t0) * 1000
    logger.info(
        f"Context build timing: total={_ctx_total_ms:.0f}ms | "
        f"safety={_safety_ms:.0f}ms memory={_memory_ms:.0f}ms "
        f"save_msg={_save_ms:.0f}ms misc={_misc_ms:.0f}ms"
    )

    # Previous intent per continuità multi-turn
    prev_intent = get_last_intent(speaker_id, max_age_seconds=config.ROUTER_MEMORY_WINDOW_SECONDS) if speaker_id else None

    router_context = {
        **context,
        "memory": router_memory_prompt,
        "history_length": len(recent_turns),
        "service_status": service_status_prompt if service_status_prompt else "tutti i servizi online",
        "available_locations": available_locations,
        "location": location or "unknown"
    }
    if prev_intent:
        router_context["previous_intent"] = prev_intent["intent"]
        router_context["previous_confidence"] = prev_intent["confidence"]
        router_context["previous_payload"] = prev_intent.get("payload", {})

    routing_start = time.time()
    # "ora spegnila", "rifallo": il bersaglio non è nella frase perché è quello
    # dell'ultima azione eseguita. È una domanda a cui l'orchestrator sa già
    # rispondere — mandarla a un modello costa un secondo per riscoprire un
    # dato che ha in memoria, e con lo STT rovinato spesso non lo riscopre.
    router_data = _risolvi_coreferenza(text, speaker_id, location)
    # "il bagno della cucina", "il bagno dei pannanzi": da qui in poi il testo ha il nome vero
    if router_data is None:
        text = _rm_scen.raddrizza_spegni(text)
    _testo_detto = text
    _luogo = _leggi_stanza(text, location if router_data is None else None, context.get("room"))
    if _luogo.testo != text:
        logger.info(f"Stanza: {text[:80]!r} → {_luogo.testo[:80]!r}")
        text = _luogo.testo
    if router_data is None:
        router_data = _comando_deterministico(text)
    if router_data is None:
        router_data = await get_routing(text, router_context)
        _p = router_data.get("payload") or {}
        if _luogo.tranne and router_data.get("intent") == "HOME_CONTROL" and _p.get("domain") \
                and not (_p.get("entity") or _p.get("scope") or _p.get("device")) \
                and re.search(r"\btutt[eiao]\b|\bovunque\b", text, re.I):
            # Qwen legge la frase intera nella cronologia e mette l'eccezione in un campo suo, senza
            # bersaglio: l'eccezione la applica _bersaglio_fra_omonime, il bersaglio e' tutto
            router_data["payload"] = {**{k: v for k, v in _p.items() if k != "parameters"}, "entity": "tutte"}
    admin_metrics.record_routing((time.time() - routing_start) * 1000)

    intent = router_data.get("intent")
    conf = router_data.get("confidence", 0)
    interim_text = router_data.get("interim_response", "Hmm... ci penso...")

    # Arricchisce la riga utente con il routing per il job notturno di habit extraction.
    # Campi domotica-specifici (entity_id/ha_status) saranno aggiunti dopo l'esecuzione HA.
    try:
        update_chat_meta(user_chat_id, {
            "route": intent,
            "confidence": round(float(conf), 3) if conf is not None else None,
            "payload": router_data.get("payload", {}),
        })
    except Exception as _e:
        logger.debug(f"update_chat_meta(routing) failed: {_e}")

    # Salva intent per continuità multi-turn
    if speaker_id and intent:
        save_last_intent(speaker_id, intent, conf, router_data.get('payload', {}))

    # Recupera soglie confidenza da DB
    conf_high, conf_low = get_confidence_thresholds()

    if _luogo.tranne and not (intent == "HOME_CONTROL" and conf >= conf_high):
        text = _testo_detto  # l'eccezione e' stata tolta per il router: a chi risponde serve intera

    # /api/tools/voice_command handles confident home commands only. Anything else (chat,
    # questions, AI_AGENT, low confidence) goes back to the caller, which asks Hermes: the later
    # branches would forward to the AI Agent, which the caller is already talking to.
    if context.get("_capture") is not None and not (intent == "HOME_CONTROL" and conf >= conf_high):
        context["_capture"]["not_handled"] = f"intent {intent} conf {conf:.2f}"
        _segna_esito(context, "non_capito" if intent in ("HOME_CONTROL", "RETRY") else "non_domotica")
        # The hint the branches below would give Hermes, so the caller forwards with it
        context["_capture"]["agent_hint"] = _agent_hint_for_route(intent, conf, text, conf_low)
        return

    logger.info(f"Routed: intent={intent}, confidence={conf:.2f}, speaker={speaker_name}, payload={router_data.get('payload', {})}")
    context["_intent"] = intent  # Per VirtualMic response tracking

    # Pubblica evento SSE per dashboard real-time
    try:
        from event_bus import event_bus
        await event_bus.publish("new_request", {
            "text": text[:80],
            "source": source,
            "speaker": speaker_name,
            "intent": intent,
            "confidence": round(conf, 2)
        })
    except Exception:
        pass

    # 6. DISPATCH PER INTENT

    # --- HOME CONTROL ---
    if intent == "HOME_CONTROL" and conf >= conf_high:
        payload = router_data.get("payload", {})
        domain_raw = payload.get("domain") or None
        action = payload.get("action", "toggle")
        # Schema nuovo (generato da router_model): il router distingue
        #   scope  = stanza/zona/"ovunque" → si esegue su TUTTO ciò che contiene
        #   device = una entità precisa    → si esegue solo su quella
        # Schema vecchio: un unico campo "entity" che poteva essere l'una o l'altra
        # cosa, e il resolver doveva indovinare. Qui i due mondi si incontrano:
        # se il router ha dichiarato il tipo, lo si conserva in _target_kind e il
        # resolver salta la parte a indovinare.
        _scope_raw = payload.get("scope") or None
        _device_raw = payload.get("device") or None
        _target_kind = "scope" if _scope_raw else ("device" if _device_raw else None)
        entity_raw = _device_raw or _scope_raw or payload.get("entity", "unknown")
        ha_params = payload.get("parameters", {}) or {}

        # --- MUSICA via Music Assistant ---
        # "metti i Pink Floyd in ufficio" → music_assistant.play_media sul player
        # della stanza (soundbar MASS in salotto, Echo altrove via provider alexa).
        # Location: contesto device se presente, altrimenti default. La location
        # nel payload è ignorata di proposito: il 7B ci mette la stanza
        # ("Depandance") e non è un id di casa valido.
        _mloc = location or get_default_location_id() or "wagmi"
        _music_query = ""
        if ha_params:
            _music_query = str(ha_params.get("query") or ha_params.get("media_id") or "").strip()
        if action in ("play_music", "music_play") or (action == "play_media" and _music_query):
            _room_hint = ""
            if entity_raw and entity_raw != "unknown":
                _room_hint = str(entity_raw)
            elif ha_params and ha_params.get("room"):
                _room_hint = str(ha_params["room"])
            elif context.get("room"):
                _room_hint = str(context["room"])
            if (context.get("_capture") or {}).get("giro"):
                # Che musica mettere lo sceglie Gemini, che puo' chiedere e cercare
                _segna_esito(context, "non_domotica", not_handled="musica")
                return
            player, _room_label = _resolve_music_player(_mloc, _room_hint)
            if not player:
                response = "Non ho un player musicale configurato per questa casa."
            elif not _music_query:
                response = "Cosa vuoi ascoltare?"
            else:
                _svc_data = {"entity_id": player, "media_id": _music_query}
                # media_type solo quando inequivocabile (playlist/radio): il 7B
                # sbaglia spesso artist/track ("stelle di geolier" ≠ artista) e
                # la ricerca libera di MA risolve meglio da sola.
                _mt = str(ha_params.get("media_type") or "").lower()
                if _mt in ("playlist", "radio"):
                    _svc_data["media_type"] = _mt
                _enq = str(ha_params.get("enqueue") or "").lower()
                if _enq in _MUSIC_ENQUEUE:
                    _svc_data["enqueue"] = _enq
                # Fire-and-forget: la ricerca+coda+aggancio Echo di MA può superare
                # il timeout del client HA; rispondiamo subito e logghiamo l'esito.
                async def _play_bg(svc_data=_svc_data, ploc=_mloc, pplayer=player):
                    _ok, _msg = await multi_ha.call_service(ploc, "music_assistant", "play_media", svc_data)
                    if _ok:
                        logger.info(f"play_music OK su {pplayer}: {svc_data.get('media_id')}")
                    else:
                        logger.warning(f"play_music fallito su {pplayer}: {_msg}")
                asyncio.create_task(_play_bg())
                if _enq == "add":
                    response = f"Aggiungo {_music_query} alla coda in {_room_label}."
                else:
                    response = f"Metto {_music_query} in {_room_label}."
            # NOTA: niente smart_cache.learn — un comando d'azione cacheato
            # verrebbe replayato senza eseguire play_media.
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            _ok_music = response.startswith(("Metto", "Aggiungo"))
            await deliver_final_response(response, context,
                                         sound_type="positive" if _ok_music else "negative")
            return

        # --- TRASPORTO MUSICA (Fase 2): pausa/riprendi/salta/volume/sposta/che-suona ---
        # Stessa risoluzione player di play_music (stanza → player MASS/Echo,
        # room del device come default): "pausa" detto all'AtomS3R dell'ufficio
        # agisce sull'Echo Ufficio, come farebbe Alexa. Hint TV o stanza-musica
        # sconosciuta → lascia il path generico (resolver entità).
        _t_action = _MUSIC_TRANSPORT_ALIASES.get(action)
        if _t_action and domain_raw in (None, "media_player"):
            _room_hint = ""
            if entity_raw and entity_raw != "unknown":
                _room_hint = str(entity_raw)
            elif ha_params and ha_params.get("room"):
                _room_hint = str(ha_params["room"])
            elif context.get("room"):
                _room_hint = str(context["room"])
            _hint_l = _room_hint.strip().lower()
            _tvish = any(w in _hint_l for w in ("tv", "telev", "samsung"))
            _known = (not _hint_l) or any(
                k in _hint_l or _hint_l in k
                for k in _MUSIC_PLAYERS.get(_mloc, {}) if k)
            if not _tvish and _known:
                if _t_action == "now_playing" and (context.get("_capture") or {}).get("giro"):
                    _segna_esito(context, "non_domotica", not_handled="domanda")
                    return
                if not await _giro_puo_agire(context):
                    return
                player, _room_label = _resolve_music_player(_mloc, _room_hint)
                if not player:
                    response = "Non ho un player musicale configurato per questa casa."
                elif _t_action == "now_playing":
                    _st = await multi_ha.get_state(_mloc, player)
                    _attrs = (_st or {}).get("attributes", {}) or {}
                    _title = _attrs.get("media_title")
                    _artist = _attrs.get("media_artist") or _attrs.get("media_album_artist")
                    if _st and _st.get("state") == "playing" and _title:
                        response = (f"In {_room_label} sta suonando {_title}"
                                    + (f" di {_artist}." if _artist else "."))
                    elif _title:
                        response = f"In {_room_label} c'è {_title}, in pausa."
                    else:
                        response = f"Non c'è musica in riproduzione in {_room_label}."
                elif _t_action == "transfer":
                    # source_player omesso: MASS usa il player attualmente in riproduzione
                    _ok, _msg = await multi_ha.call_service(
                        _mloc, "music_assistant", "transfer_queue",
                        {"entity_id": player})
                    if _ok:
                        response = f"Sposto la musica in {_room_label}."
                    else:
                        logger.warning(f"transfer_queue fallito su {player}: {_msg}")
                        response = "Non sono riuscito a spostare la musica."
                elif _t_action == "volume_set":
                    _vol = ha_params.get("volume_level", ha_params.get("volume"))
                    try:
                        _vol = float(_vol)
                        if _vol > 1:
                            _vol = _vol / 100.0
                        _vol = min(max(_vol, 0.0), 1.0)
                    except (TypeError, ValueError):
                        _vol = None
                    if _vol is None:
                        response = "A che volume?"
                    else:
                        _ok, _msg = await multi_ha.call_service(
                            _mloc, "media_player", "volume_set",
                            {"entity_id": player, "volume_level": _vol})
                        response = (f"Volume al {round(_vol * 100)}% in {_room_label}."
                                    if _ok else "Non ci sono riuscito.")
                else:
                    _ok, _msg = await multi_ha.call_service(
                        _mloc, "media_player", _t_action, {"entity_id": player})
                    _verbs = {"media_pause": "Metto in pausa",
                              "media_play": "Riprendo",
                              "media_stop": "Fermo la musica",
                              "media_next_track": "Salto",
                              "media_previous_track": "Torno indietro",
                              "volume_up": "Alzo il volume",
                              "volume_down": "Abbasso il volume"}
                    if _ok:
                        response = f"{_verbs[_t_action]} in {_room_label}."
                    else:
                        logger.warning(f"music transport {_t_action} fallito su {player}: {_msg}")
                        response = "Non ci sono riuscito."
                # niente smart_cache: azioni, non risposte replayabili
                save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
                _segna_esito(context, "detto" if response.startswith(("Non ", "A che")) else "riuscito")
                await deliver_final_response(
                    response, context,
                    sound_type="negative" if response.startswith(("Non ", "A che")) else "positive")
                return

        # Qwen a volte rotta domande informative come HOME_CONTROL
        # Detect: azione non-HA, o testo è una domanda di stato → redirect a SIMPLE_CHAT entity_discover
        _valid_ha_actions = {
            "turn_on", "turn_off", "toggle",
            "open_cover", "close_cover", "stop_cover", "set_cover_position",
            "set_temperature", "set_hvac_mode",
            "volume_set", "volume_up", "volume_down", "media_play", "media_pause",
            "media_stop", "media_next_track", "media_previous_track", "select_source",
            "set_percentage",
            "lock", "unlock",
            "press",
            # forme corte che il 7B emette spesso (normalizzate per dominio dopo)
            "open", "close", "stop",
            # funzioni oltre on/off (funzioni_casa): clima, deumidificatore, robot,
            # lame, antifurto, telecomando
            "set_preset_mode", "set_fan_mode", "set_humidity", "set_mode",
            "start", "pause", "return_to_base", "locate",
            "set_cover_tilt_position", "open_cover_tilt", "close_cover_tilt",
            "alarm_arm_away", "alarm_arm_home", "alarm_arm_night", "alarm_disarm",
            "send_command",
        }
        _query_patterns = {"quali ", "quante ", "quanti ", "che stato ", "sono acces",
                           "è acces", "sono spen", "è spen", "cosa c'è ", "cosa ce ",
                           "elenco ", "elenca ", "mostrami ", "dimmi "}
        _text_lower = text.lower()
        _is_query = any(p in _text_lower for p in _query_patterns)
        if action not in _valid_ha_actions or _is_query:
            if (context.get("_capture") or {}).get("giro"):
                _segna_esito(context, "non_domotica" if _is_query else "non_capito", not_handled="domanda")
                return
            logger.info(f"HOME_CONTROL redirected to entity_discover: action='{action}' is_query={_is_query}")
            _disc_params = {"domain": domain_raw} if domain_raw else {}
            if entity_raw and entity_raw != "unknown":
                # entity potrebbe essere room/zona/piano
                _disc_params["room"] = entity_raw
            _disc_payload = {"api_call": "entity_discover", "params": _disc_params}
            query_response = await _execute_entity_query(_disc_payload, location, context)
            response = query_response or "Non ho trovato dispositivi."
            smart_cache.learn(text, response, "SIMPLE_CHAT")
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="neutral")
            return

        # Detect multi-entity/multi-command → redirect to AI Agent (Qwen 3B can't split)
        _entity_str = str(entity_raw) if entity_raw else ""
        _has_multi_entity = "," in _entity_str or (isinstance(entity_raw, list) and len(entity_raw) > 1)
        _has_array_params = any(isinstance(v, list) for v in ha_params.values()) if ha_params else False
        # Detect "verbo + e + verbo" pattern (comandi combinati)
        _domotica_verbs = {"accendi", "spegni", "apri", "chiudi", "alza", "abbassa",
                           "imposta", "metti", "cambia", "attiva", "disattiva",
                           # "inserisci l'antifurto e spegni le luci" e' composta: all'agent
                           "inserisci", "disinserisci", "avvia", "ferma", "inclina"}
        _text_words = text.lower().split()
        _verb_positions = [i for i, w in enumerate(_text_words) if w in _domotica_verbs]
        _has_multi_command = len(_verb_positions) >= 2
        if _has_multi_entity or _has_array_params or _has_multi_command:
            logger.info(f"HOME_CONTROL multi-entity detected, redirecting to AI Agent: entity={entity_raw}")
            if source in config.VOICE_SOURCES:
                await _handle_ai_agent_voice(text, context, hint="")
            else:
                response, _ = await forward_to_ai_agent(text, context)
                if response:
                    save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
                    await deliver_final_response(response, context)
            return

        # Fallback: se Qwen non ha estratto parametri, prova a estrarli dal testo utente
        # Solo per azioni che accettano parametri (non turn_off, close, lock, etc.)
        _no_param_actions = {"turn_off", "close_cover", "lock", "media_stop", "media_pause"}
        _regola = bool(payload.get("_tasti") or payload.get("_antifurto") or payload.get("_dominio"))
        if not ha_params and action not in _no_param_actions and not _regola:
            ha_params = _extract_params_from_text(text)
            if ha_params:
                logger.info(f"Params extracted from user text: {ha_params}")

        # Fix Qwen: se parametri contengono colore/brightness → forza light + turn_on
        _light_hint_keys = {"color", "colour", "colore", "rgb_color", "brightness", "brightness_pct", "color_temp_kelvin"}
        # "il deumidificatore al 50%", "l'umidita' al 55%": la percentuale non e' una luminosita'
        _non_luce = re.search(r"deumidific|umidit|tapparell|\blame\b|lamell|robot|roomba|braava|"
                              r"aspirapolvere|clima|termostat|temperatur|volume|ventol", text.lower())
        if ha_params and any(k in ha_params for k in _light_hint_keys) and not _non_luce and not _regola:
            if domain_raw != "light":
                logger.info(f"Domain fix: '{domain_raw}' → 'light' (params contain light attributes)")
                domain_raw = "light"
            if action not in ("turn_on",):
                logger.info(f"Action fix: '{action}' → 'turn_on' (params require turn_on for light)")
                action = "turn_on"

        # Normalizza domain — Qwen può restituire "light|switch|media_player", lista, o None (tutti)
        VALID_DOMAINS = {"light", "switch", "cover", "climate", "lock", "fan",
                         "media_player", "sensor", "binary_sensor", "camera",
                         "automation", "scene", "script", "input_boolean",
                         "button", "vacuum", "humidifier", "alarm_control_panel", "remote"}
        if domain_raw is None:
            domain = None
        elif isinstance(domain_raw, list):
            domain = domain_raw[0] if domain_raw else None
        else:
            domain = str(domain_raw).strip().lower()
            # Se contiene pipe o non è un dominio valido HA → None (discovery trova tutto)
            if "|" in domain or domain not in VALID_DOMAINS:
                logger.info(f"Domain '{domain_raw}' non valido o multi-domain, usando discovery senza filtro dominio")
                domain = None

        # Override domain: se l'utente dice "tutto/tutti/tutte" senza tipo specifico → all domains
        # Qwen 3B tende a forzare domain="light" anche per "spegni tutto"
        if domain:
            _all_tokens = {"tutto", "tutti", "tutte", "dispositivi", "ogni cosa"}
            _type_tokens = {"luc", "tapparell", "clima", "volume", "ventilator", "serratur", "interruttor"}
            text_l = text.lower()
            has_all = any(tok in text_l for tok in _all_tokens)
            has_type = any(tok in text_l for tok in _type_tokens)
            if has_all and not has_type:
                logger.info(f"Domain override: '{domain}' → None (user text has wildcard without type)")
                domain = None

        # Normalizza entity — Qwen può restituire lista o stringa con pipe
        if isinstance(entity_raw, list):
            entity = entity_raw[0] if entity_raw else "unknown"
            logger.info(f"Qwen returned entity as list ({len(entity_raw)} items), using first: '{entity}'")
        elif isinstance(entity_raw, str) and "|" in entity_raw:
            entity = entity_raw.split("|")[0].strip()
            logger.info(f"Qwen returned entity with pipes, using first: '{entity}'")
        else:
            entity = str(entity_raw) if entity_raw else "unknown"

        # Risolvi location — accetta dal payload solo id di casa NOTI: il 7B
        # a volte ci mette la stanza ("Depandance") e dirotterebbe il comando
        _pl = payload.get("location")
        if _pl and _pl not in service_status.get_available_locations():
            logger.info(f"Payload location '{_pl}' non valida, uso contesto/default")
            _pl = None
        target_location = _pl or location

        # Per Telegram: risolvi location se mancante
        if source == "Telegram" and not target_location:
            resolved_location, needs_keyboard = await resolve_telegram_location(
                speaker_id, text, router_data
            )
            if needs_keyboard:
                await send_location_keyboard(
                    chat_id,
                    text,
                    {"intent": intent, "payload": payload}
                )
                return  # Aspetta callback
            target_location = resolved_location

        # Se nessuna location determinata, verifica se ci sono location disponibili
        if not target_location:
            available_locations = service_status.get_available_locations()
            if available_locations:
                # Default esplicito, NON il primo della lista: l'ordine è
                # arbitrario e mandava i comandi alla casa sbagliata (albani20)
                _default = get_default_location_id()
                target_location = _default if _default in available_locations \
                    else available_locations[0]
            else:
                # Nessuna location configurata/disponibile
                response = "Non ho case Home Assistant configurate. Vai nella dashboard per aggiungere una location."
                _segna_esito(context, "detto")
                save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
                await deliver_final_response(response, context, sound_type="negative")
                return

        # Check se Home Assistant per questa location è disponibile
        if not service_status.can_do_home_control(target_location):
            response = service_status.get_offline_message("HOME_CONTROL", target_location)
            _segna_esito(context, "detto")
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="negative")
            return

        # Entity resolution: singola entity, stanza, zona, piano o "tutto"
        # Passa il testo originale dell'utente per estrazione diretta (più affidabile di entity Qwen)
        room_hint = context.get("room")
        _frase_fc = None  # risposta parlata delle funzioni oltre on/off
        if payload.get("_antifurto"):
            target = _bersaglio_antifurto(target_location)
        elif payload.get("_dominio"):
            from database import get_entities_by_type as _get_by_type
            _scelta = funzioni_casa.scegli_bersaglio(
                payload["_dominio"], text, _get_by_type(target_location, payload["_dominio"]), room_hint)
            if _scelta.get("clarify"):
                target = {"mode": "clarify", "entity_ids": [], "clarify_message": _scelta["clarify"]}
            else:
                target = {"mode": "single" if len(_scelta["entity_ids"]) == 1 else "bulk",
                          "entity_ids": _scelta["entity_ids"], "description": _scelta["description"],
                          "match_type": "regola"}
        elif payload.get("_tasti"):
            target = _bersaglio_tv(target_location, text, room_hint)
            ha_params = {"command": list(payload["_tasti"]), "delay_secs": 0.4}
            _frase_fc = "Fatto."
            if target["mode"] == "single" and target.get("entity_ids") \
                    and await _tv_spenta(target_location, target["entity_ids"][0], target.get("room")):
                response = f"{target['description'][0].upper()}{target['description'][1:]} è spenta: prima accendila."
                _segna_esito(context, "detto")
                save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
                await deliver_final_response(response, context, sound_type="negative")
                return
        elif payload.get("_ids"):  # "riaccendile": proprio quelle di prima
            target = {"mode": "single" if len(payload["_ids"]) == 1 else "bulk", "entity_ids": list(payload["_ids"]),
                      "description": payload.get("_descrizione") or entity, "match_type": "coreferenza"}
        else:
            target = _resolve_home_control_target(
                target_location, domain, entity, room_hint, user_text=text,
                target_kind=_target_kind
            )

        if target_location == location and not payload.get("_antifurto") and not payload.get("_tasti"):
            if _luogo.dubbie and (context.get("_capture") or {}).get("giro") and not _rm_scen.sembra_comando(text):
                # "devo andare in bagno" e' una frase, non un comando
                _segna_esito(context, "non_domotica", not_handled="nessun comando")
                return
            target = _bersaglio_fra_omonime(target, _luogo, target_location, domain, text)
        elif _luogo.tranne:  # tolta dal testo per il router, ma qui non si sa applicare: mai far finta di niente
            target = {"mode": "clarify", "entity_ids": [], "description": "", "match_type": "ambiguous",
                      "clarify_message": "Con le eccezioni qui non ci riesco. Dimmi le stanze una per una."}

        # ── CLARIFICATION: ambiguous entity → ask user to specify ──
        if target["mode"] == "clarify":
            response = target.get("clarify_message")
            if not response:
                names_list = ", ".join(target.get("entity_names", [])[:6])
                more = len(target.get("entity_names", [])) - 6
                if more > 0:
                    names_list += f" e altri {more}"
                response = f"Non sono sicuro a quale ti riferisci. Ho trovato: {names_list}. Quale intendi?"
            logger.info(f"HOME_CONTROL clarification: {len(target['entity_ids'])} candidates → asking user")
            _segna_esito(context, "non_capito", chiarimento=True)
            if target.get("capo") and context.get("_capture") is not None:
                context["_capture"]["capo"] = target["capo"]
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context)
            # Multi-turn: override post-TTS handler with multi-turn=True for clarification.
            # Non con la voce del device: li' il microfono l'ha gia' riaperto deliver_final_response
            if source in config.VOICE_SOURCES and context.get("_capture") is None \
                    and not (context.get("device_config") or {}).get("use_internal_speaker"):
                cl_device_id = context.get("device_id")
                cl_device_cfg = context.get("device_config")
                if cl_device_id and cl_device_cfg:
                    cl_speaker = cl_device_cfg.get("output_speaker")
                    cl_loc = cl_device_cfg.get("location_id", context.get("location"))
                    cl_room = context.get("room", "").lower()
                    if cl_speaker and cl_loc:
                        schedule_post_tts(
                            media_player_id=cl_speaker,
                            location_id=cl_loc,
                            room=cl_room,
                            device_id=cl_device_id,
                            is_multi_turn=True,
                            text_length=len(response) if response else 0,
                        )
                        logger.info(f"🔄 Clarification follow-up: waiting for TTS on {cl_speaker}")
            return

        # Coppia privacy/sicurezza telecamere: "DISATTIVA privacy" significa
        # riattivare la sorveglianza (e viceversa), ma il 7B copia il nome che
        # sente e risolverebbe lo script OPPOSTO. Correzione deterministica.
        _neg = any(w in _text_lower for w in ("disattiva", "togli", "rimuovi", "spegni"))
        if _neg and target.get("entity_ids") == ["script.privacy_telecamere"] and "privacy" in _text_lower:
            target = {**target, "entity_ids": ["script.sicurezza_telecamere"],
                      "description": "Sicurezza Telecamere"}
            logger.info("Privacy/sicurezza flip: 'disattiva privacy' → script.sicurezza_telecamere")
        elif _neg and target.get("entity_ids") == ["script.sicurezza_telecamere"] and "sicurezza" in _text_lower:
            target = {**target, "entity_ids": ["script.privacy_telecamere"],
                      "description": "Privacy Telecamere"}
            logger.info("Privacy/sicurezza flip: 'disattiva sicurezza' → script.privacy_telecamere")

        # Nessuna entità risolta → risposta onesta (mai chiamare HA con id sintetici)
        if not target.get("entity_ids"):
            response = f"Non ho trovato nessun dispositivo chiamato {target.get('description') or entity}."
            _segna_esito(context, "non_capito")
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="negative")
            return

        # Uno scenario vuole l'ordine di avviarlo ("avvia ..."): il nome da solo, o una frase che il
        # modello ha scambiato per uno scenario ("chiudi la sessione" → Esco), e' conversazione
        import router_model as _rm_sc
        if router_data.get("_via") != "coreferenza" and _rm_sc.scenario_senza_ordine(text, target["entity_ids"]):
            logger.info(f"Scenario {target['entity_ids']} senza 'avvia' in {text[:60]!r}: non parte")
            if (context.get("_capture") or {}).get("giro"):
                _segna_esito(context, "non_domotica", not_handled="scenario senza avvia", agent_hint="")
            elif context.get("_capture") is not None:
                # Gemini: risposta data qui, altrimenti l'hub passa il comando a Hermes, che lo avvia
                await deliver_final_response(
                    "Non ho avviato niente: per uno scenario serve dire avvia e il nome.", context)
            elif source in config.VOICE_SOURCES:
                await _handle_ai_agent_voice(text, context, hint="")
            else:
                response, _ = await forward_to_ai_agent(text, context)
                if response:
                    save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
                    await deliver_final_response(response, context)
            return

        # Funzioni oltre on/off (funzioni_casa): azione e parametri definitivi dal testo e
        # dagli attributi reali, PRIMA del controllo di sicurezza, cosi' livelli e conferma
        # vedono l'azione vera (inserire l'antifurto, inclinare le lame).
        _senza = funzioni_casa.escludi_non_nominati(text, target["entity_ids"])
        if _senza != target["entity_ids"]:
            logger.info(f"funzioni_casa: fuori dal comando di massa {sorted(set(target['entity_ids']) - set(_senza))}")
            target = {**target, "entity_ids": _senza, "mode": "single" if len(_senza) == 1 else "bulk"}
            if not _senza:
                response = "Non ho trovato niente da comandare."
                _segna_esito(context, "non_capito")
                save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
                await deliver_final_response(response, context, sound_type="negative")
                return
        _fc_ids = [e for e in target["entity_ids"] if e.split(".")[0] in funzioni_casa.DOMINI]
        if _fc_ids:
            try:
                _fc_stati = await multi_ha.get_states_bulk(target_location, _fc_ids) or {}
            except Exception as _e:
                logger.warning(f"funzioni_casa: stati non letti ({_e}), raffino senza attributi")
                _fc_stati = {}
            _raff = funzioni_casa.raffina(text, action, target["entity_ids"], _fc_stati, ha_params)
            if _raff:
                logger.info(f"funzioni_casa: {action} → {_raff.azione} {_raff.parametri} su {_raff.entity_ids}")
                action = _raff.azione
                ha_params = dict(_raff.parametri)  # sostituiti, non mescolati (vedi raffina)
                if _raff.entity_ids and set(_raff.entity_ids) != set(target["entity_ids"]):
                    target = {**target, "entity_ids": list(_raff.entity_ids),
                              "mode": "single" if len(_raff.entity_ids) == 1 else "bulk"}
                _frase_fc = _raff.frase or _frase_fc

        # L1-L4 security check over EVERY target entity. A bulk or a wildcard ("apri tutto") mixes
        # domains: checking only the first one let a light carry the gate button, the locks and the
        # cameras through (adversarial review 2026-10-25, A1). Any refusal refuses; otherwise the
        # highest level decides.
        source_channel = "voice" if source in config.VOICE_SOURCES else source.lower()
        # "Tapparella al livello preferito" preme button.<cover>_livello_predefinito (piu' sotto):
        # il livello di sicurezza va preso anche su quei button, che sono L3.
        _sec_ids = list(target["entity_ids"])
        _fp = (ha_params or {}).get("position") if isinstance(ha_params, dict) else None
        if ("preferit" in text.lower() or (_fp is not None and not str(_fp).strip().isdigit())):
            _sec_ids += [e.replace("cover.", "button.", 1) + "_livello_predefinito"
                         for e in target["entity_ids"] if e.startswith("cover.")]
        allowed, sec_reason, domain_level, channel_max, sec_domain, _l3_ids = _check_target_security(
            _sec_ids, domain, action, source_channel)

        # voice_command: an L3 action (locks, alarm, cameras, gate) runs only after the caller's
        # spoken yes for THIS action on THESE entities. The confirmed call is routed again, so the
        # yes is bound to what was described (A2): a re-route that reaches another L3 entity, or a
        # different action, asks again. No execution, no Telegram.
        _cap = context.get("_capture")
        if _cap is not None and _cap.get("giro"):
            _freno = _cap["giro"].controlla(
                text, action, target, room_hint, l3_ids=_l3_ids, coreferenza=router_data.get("_via") == "coreferenza",
                regola=bool(payload.get("_antifurto") or payload.get("_dominio") or payload.get("_tasti")))
            if _freno:
                _segna_esito(context, "non_capito", chiarimento=True)
                await deliver_final_response(_freno, context)
                return
        _ckey_l3 = _l3_confirm_key(context)
        if (_cap is None and not _ckey_l3 and source in config.VOICE_SOURCES and allowed
                and domain_level >= SecurityLevel.L3_PROTECTED):
            # Turno voce senza un device a cui legare il si': niente conferma possibile, niente azione.
            response = "Per sicurezza questo comando va confermato da un dispositivo vocale configurato."
            log_event("SECURITY", f"voce {source}: L3 {sec_domain}.{action} su {_l3_ids} senza device, rifiutato",
                      speaker_id, speaker_name)
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="negative")
            return
        if (_cap is not None or _ckey_l3) and allowed and domain_level >= SecurityLevel.L3_PROTECTED:
            _want = context.get("_confirm_target") or {}
            _bound = (context.get("_confirmed") and _want.get("action") == action
                      and set(_l3_ids) <= set(_want.get("entity_ids") or []))
            if not _bound:
                _base = target.get("description") or entity
                if "None" in str(_base):
                    _base = entity
                _labels = ", ".join(e.split(".", 1)[-1].replace("_", " ") for e in _l3_ids)
                _needs = {
                    "level": int(domain_level), "domain": sec_domain, "action": action,
                    "entity_ids": list(_sec_ids), "l3_entity_ids": list(_l3_ids),
                    "description": _base if len(target["entity_ids"]) == 1 else f"{_base} (compresi: {_labels})",
                }
                if _cap is not None:
                    _cap["needs_confirmation"] = _needs
                    log_event("APPROVAL", f"voice_command: L3 {sec_domain}.{action} su {_l3_ids} in attesa di conferma vocale",
                              speaker_id, speaker_name)
                    return
                # Device voce: stessa conferma, chiesta qui. Il microfono si riapre dopo la domanda.
                _l3_confirm_pending[_ckey_l3] = {
                    "needs": _needs, "text": context.get("_user_text") or text, "ts": time.time(),
                    "requested_by": speaker_id, "location": context.get("location"),
                    "room": context.get("room"),
                    # chi ha chiesto: il comando riproposto dopo il si' gira con la SUA identita'
                    # (coreferenza, ultima azione), non con quella del "si'" (spesso anonimo).
                    "who": {k: context.get(k) for k in ("speaker_id", "speaker_name", "speaker_identified",
                                                        "is_admin", "identification_method")},
                }
                _ai_agent_followup.pop(_ckey_l3, None)
                log_event("APPROVAL", f"voce {source}: L3 {sec_domain}.{action} su {_l3_ids} in attesa di conferma vocale",
                          speaker_id, speaker_name)
                response = _frase_conferma_l3(action, _needs["description"])
                save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
                await deliver_final_response(response, {**context, "_expect_reply": True}, sound_type="neutral")
                return

        if not allowed:
            if domain_level == SecurityLevel.L3_PROTECTED and channel_max < SecurityLevel.L3_PROTECTED:
                # L3 action from L2 channel → send to JARVIS approval bot
                action_id = str(uuid.uuid4())[:8]
                save_action(action_id, {
                    "domain": sec_domain,
                    "action": action,
                    "data": {"entity_id": target["entity_ids"]},
                    "location": target_location
                }, speaker_id)
                _sent = await send_telegram_approval(f"Richiesta: {router_data.get('response', action)}", action_id)
                log_event("APPROVAL", f"L3 azione {action_id} proposta: {sec_reason}", speaker_id, speaker_name)
                # Chi ha chiesto lo deve sapere (dal 14/12 ci passano anche porte e antifurto
                # chiesti dal bot diretto): prima il turno finiva senza risposta.
                _segna_esito(context, "detto")
                response = ("Per sicurezza va approvato: ti ho mandato la richiesta sul bot." if _sent
                            else "Per sicurezza va approvato, ma non riesco a mandare la richiesta.")
                save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
                await deliver_final_response(response, context,
                                             sound_type="neutral" if _sent else "negative")
            else:
                # L4 blocked or other denial
                _segna_esito(context, "detto")
                response = f"Azione bloccata per sicurezza: {sec_domain}.{action} non è consentito da {source}."
                log_event("SECURITY", f"BLOCKED: {sec_reason}", speaker_id, speaker_name)
                save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
                await deliver_final_response(response, context, sound_type="negative")
            return
        else:
            # voice_command: past its timeout the caller was already told; never act behind it (A4).
            if _cap is not None:
                if _cap["closed"]:
                    logger.info("voice_command: timed out before execution, nothing executed")
                    return
                _cap["executing"] = True
                if not await _giro_puo_agire(context):
                    return
                _cap["azione"] = {"action": action, "entity_ids": list(target["entity_ids"]),
                                  "description": target.get("description") or entity}
            hass_start = time.time()

            # ── COVER "PREFERITO" (Cherubini): premi il button per-tapparella ──
            # Il router manda set_cover_position con position non-numerica ("preferita")
            # o il testo dice "preferito"; la posizione preferita è esposta come
            # button.<cover>_livello_predefinito (componente cherubini_meta).
            _fav_pos = ha_params.get("position")
            _is_cover_fav = (
                (domain_raw == "cover" or (not domain_raw and target["entity_ids"]
                    and all(e.startswith("cover.") for e in target["entity_ids"])))
                and ("preferit" in _text_lower
                     or (_fav_pos is not None and not str(_fav_pos).strip().isdigit()))
            )
            if _is_cover_fav:
                _cover_ids = [e for e in target["entity_ids"] if e.startswith("cover.")]
                _preset_btns = [e.replace("cover.", "button.") + "_livello_predefinito" for e in _cover_ids]
                _ok, _msg = await multi_ha.call_service(
                    target_location, "button", "press", {"entity_id": _preset_btns}
                )
                logger.info(f"Cover favourite: pressed {len(_preset_btns)} preset buttons ok={_ok}")
                _segna_esito(context, "riuscito" if _ok else "incerto")
                _n = len(_preset_btns)
                response = (
                    f"Ho messo {'la tapparella' if _n == 1 else f'le {_n} tapparelle'} alla posizione preferita."
                    if _ok else "Non sono riuscito a impostare la posizione preferita."
                )
                save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
                await deliver_final_response(response, context, sound_type="positive" if _ok else "negative")
                return


            # Normalizza parametri Qwen → formato HA
            def _normalize_ha_params(params: dict) -> dict:
                """Converte parametri 'creativi' di Qwen in formato HA standard."""
                if not params:
                    return params
                normalized = dict(params)

                # color/colour name → rgb_color
                COLOR_MAP = {
                    "rosso": [255, 0, 0], "red": [255, 0, 0],
                    "verde": [0, 255, 0], "green": [0, 255, 0],
                    "blu": [0, 0, 255], "blue": [0, 0, 255],
                    "giallo": [255, 255, 0], "yellow": [255, 255, 0],
                    "arancione": [255, 165, 0], "orange": [255, 165, 0],
                    "viola": [128, 0, 128], "purple": [128, 0, 128],
                    "rosa": [255, 105, 180], "pink": [255, 105, 180],
                    "bianco": [255, 255, 255], "white": [255, 255, 255],
                    "ciano": [0, 255, 255], "cyan": [0, 255, 255],
                    "magenta": [255, 0, 255],
                    "caldo": None, "warm": None,  # → color_temp
                    "freddo": None, "cool": None,  # → color_temp
                }
                for key in ("color", "colour", "colore"):
                    if key in normalized:
                        color_val = str(normalized.pop(key)).lower().strip()
                        rgb = COLOR_MAP.get(color_val)
                        if rgb is not None:
                            normalized["rgb_color"] = rgb
                        elif color_val in ("caldo", "warm"):
                            normalized["color_temp_kelvin"] = 2700
                        elif color_val in ("freddo", "cool"):
                            normalized["color_temp_kelvin"] = 6500

                # brightness_pct → brightness (0-255)
                if "brightness_pct" in normalized and "brightness" not in normalized:
                    try:
                        pct = int(normalized.pop("brightness_pct"))
                        normalized["brightness"] = round(pct * 255 / 100)
                    except (ValueError, TypeError):
                        normalized.pop("brightness_pct", None)

                return normalized

            # Sanitizza parametri HA da Qwen (rimuove valori nulli/vuoti)
            def _sanitize_ha_params(params: dict, entity_domain: str) -> dict:
                """Filtra e valida parametri per il dominio."""
                if not params:
                    return {}
                # Whitelist parametri validi per dominio
                VALID_PARAMS = {
                    "light": {"brightness", "color_temp_kelvin", "rgb_color", "transition"},
                    "climate": {"temperature", "hvac_mode", "preset_mode", "fan_mode", "humidity",
                                "target_temp_low", "target_temp_high"},
                    "cover": {"position", "tilt_position"},
                    "humidifier": {"humidity", "mode"},
                    "vacuum": {"fan_speed"},
                    "remote": {"command", "delay_secs"},
                    "media_player": {"volume_level", "is_volume_muted", "media_content_id",
                                     "media_content_type", "source"},
                    "fan": {"percentage", "preset_mode"},
                    "input_number": {"value"},
                    "input_select": {"option"},
                }
                allowed = VALID_PARAMS.get(entity_domain)
                if not allowed:
                    return {}
                return {k: v for k, v in params.items() if k in allowed and v is not None}

            # ── PRE-CHECK DISPONIBILITÀ ──────────────────────────────────
            # HA accetta turn_on/turn_off anche su entità unavailable (device
            # offline) e risponde 200 → dicevamo "Fatto!" a vuoto (es. relè
            # Shelly filtraggio piscina staccato). Gate SOLO su None/"unavailable"
            # (mai "unknown": transiente legittimo) e SOLO sui domini stateful:
            # button/scene/script/input_button hanno state timestamp/unknown e
            # il gate li romperebbe.
            _STATEFUL_DOMAINS = {
                "light", "switch", "fan", "climate", "cover", "lock",
                "media_player", "humidifier", "water_heater", "vacuum", "valve",
                "alarm_control_panel",
            }

            def _is_offline(st) -> bool:
                return st is None or st.get("state") == "unavailable"

            def _ename(eid, st) -> str:
                return ((st or {}).get("attributes", {}) or {}).get("friendly_name") \
                    or eid.split(".", 1)[-1].replace("_", " ")

            offline_ids: list = []
            offline_names: list = []
            _state_unknown = False   # single: stato "unknown", comando inviato ma non verificabile
            _bulk_partial = False    # bulk: almeno un gruppo di dominio fallito, almeno uno riuscito

            if target["mode"] == "bulk" and len(target["entity_ids"]) > 1:
                # Pre-check bulk: una sola get_states_bulk sui domini stateful.
                # Fail-open: se la fetch stati fallisce in toto non blocchiamo
                # il comando per un singhiozzo della GET.
                _gated = [eid for eid in target["entity_ids"]
                          if (eid.split(".")[0] if "." in eid else "light") in _STATEFUL_DOMAINS]
                _states = {}
                if _gated:
                    try:
                        _states = await multi_ha.get_states_bulk(target_location, _gated) or {}
                    except Exception as _e:
                        logger.warning(f"[{target_location}] pre-check states bulk fallito (fail-open): {_e}")
                        _states = {}
                if _states:
                    for eid in _gated:
                        _st = _states.get(eid)
                        if _is_offline(_st):
                            offline_ids.append(eid)
                            offline_names.append(_ename(eid, _st))
                    if _cap is not None and _cap.get("giro") and not offline_ids and not ha_params \
                            and len(_gated) == len(target["entity_ids"]):
                        import giro
                        _cap["gia"] = giro.gia_cosi(_map_action_for_domain(action, _gated[0].split(".")[0]),
                                                    {e: _states.get(e) for e in _gated}, target["description"])
                    if offline_ids:
                        logger.warning(
                            f"[{target_location}] pre-check: {len(offline_ids)} entità "
                            f"unavailable escluse dal bulk: {offline_ids}"
                        )

                # Raggruppa entity per dominio (dal prefisso entity_id)
                from collections import defaultdict
                domain_groups = defaultdict(list)
                for eid in target["entity_ids"]:
                    if eid in offline_ids:
                        continue
                    eid_domain = eid.split(".")[0] if "." in eid else "light"
                    domain_groups[eid_domain].append(eid)

                # Esegui per ogni gruppo di dominio
                total_ok = 0
                total_fail = 0
                errors = []
                for grp_domain, grp_ids in domain_groups.items():
                    grp_action = _map_action_for_domain(action, grp_domain)
                    # funzioni_casa: chiamate per entita' (setpoint Setecna, lame, centrale)
                    _gc, _gestito = [], False
                    if grp_domain in funzioni_casa.DOMINI:
                        _gestito = True
                        for _eid in grp_ids:
                            _c = funzioni_casa.chiamate(grp_domain, grp_action, _eid,
                                                         ((_states.get(_eid) or {}).get("attributes") or {}),
                                                         ha_params)
                            if _c is None:
                                _gestito = False
                                break
                            _gc += _c
                    if _gestito and not _gc:
                        total_fail += len(grp_ids)
                        errors.append(f"{grp_domain}: comando non supportato")
                        continue
                    if _gestito:
                        _g_ok = True
                        for _d, _s, _data in funzioni_casa.deduplica(_gc):
                            _ok, _e = await call_hass_service(target_location, _d, _s, _data)
                            if not _ok:
                                _g_ok = False
                                errors.append(f"{_d}.{_s}: {_e}")
                        if _g_ok:
                            total_ok += len(grp_ids)
                        else:
                            total_fail += len(grp_ids)
                        continue
                    # Passa parametri anche per bulk (es: brightness per tutte le luci)
                    grp_params = _sanitize_ha_params(_normalize_ha_params(ha_params), grp_domain) or None
                    grp_success, grp_err = await call_hass_service_bulk(
                        target_location, grp_domain, grp_action, grp_ids, grp_params
                    )
                    if grp_success:
                        total_ok += len(grp_ids)
                        logger.info(f"[{target_location}] BULK {grp_action} su {len(grp_ids)} {grp_domain} entities OK")
                    else:
                        total_fail += len(grp_ids)
                        errors.append(f"{grp_domain}: {grp_err}")
                        logger.warning(f"[{target_location}] BULK {grp_action} su {grp_domain} FAILED: {grp_err}")

                success = total_ok > 0
                err = "; ".join(errors) if errors else None
                _bulk_partial = bool(total_ok and total_fail)
                if offline_ids and not domain_groups:
                    # tutte le entità offline: nessuna chiamata fatta
                    err = "unavailable"
                entity_desc = target["description"]
                log_detail = (
                    f"[{target_location}] BULK {action} su {entity_desc} "
                    f"({total_ok} ok, {total_fail} fail, {len(domain_groups)} domains)"
                )
            else:
                # Single entity
                entity_id = target["entity_ids"][0]
                eid_domain = entity_id.split(".")[0] if "." in entity_id else (domain or "light")
                mapped_action = _map_action_for_domain(action, eid_domain)
                service_data = {"entity_id": entity_id}
                # Aggiungi parametri extra da Qwen (brightness, temperature, position, etc.)
                normalized = _normalize_ha_params(ha_params)
                clean_params = _sanitize_ha_params(normalized, eid_domain)
                if ha_params:
                    logger.info(
                        f"HOME_CONTROL param pipeline: raw={ha_params} → "
                        f"normalized={normalized} → sanitized={clean_params} (domain={eid_domain})"
                    )
                if clean_params:
                    service_data.update(clean_params)
                # Pre-check disponibilità (solo domini stateful, GET leggera)
                _skip_offline = False
                if eid_domain in _STATEFUL_DOMAINS:
                    _st = await multi_ha.get_state(target_location, entity_id)
                    if _is_offline(_st):
                        _skip_offline = True
                        offline_ids.append(entity_id)
                    elif (_st or {}).get("state") == "unknown":
                        # "unknown" puo' essere un transiente legittimo: il comando
                        # parte, ma il "fatto" non lo possiamo garantire
                        _state_unknown = True
                if _skip_offline:
                    success, err = False, "unavailable"
                    logger.warning(
                        f"[{target_location}] {entity_id} unavailable → "
                        f"{mapped_action} NON inviato"
                    )
                else:
                    if _cap is not None and _cap.get("giro") and eid_domain in _STATEFUL_DOMAINS and not ha_params:
                        import giro
                        _cap["gia"] = giro.gia_cosi(mapped_action, {entity_id: _st}, target["description"])
                    _attrs_fc = ((_st or {}).get("attributes") or {}) if eid_domain in _STATEFUL_DOMAINS else {}
                    _calls = funzioni_casa.chiamate(eid_domain, mapped_action, entity_id, _attrs_fc, ha_params)
                    if _calls == []:
                        success, err = False, "questo dispositivo non supporta il comando"
                    elif _calls:
                        success, err = True, None
                        for _d, _s, _data in funzioni_casa.deduplica(_calls):
                            logger.info(f"HOME_CONTROL call (funzioni_casa): {_d}.{_s} {_data}")
                            _ok, _e = await call_hass_service(target_location, _d, _s, _data)
                            if not _ok:
                                success, err = False, _e
                                break
                    else:
                        logger.info(f"HOME_CONTROL call: {eid_domain}.{mapped_action} service_data={service_data}")
                        success, err = await call_hass_service(target_location, eid_domain, mapped_action, service_data)
                entity_desc = target["description"]
                # scenari avviati a voce: watcher per l'annuncio differito degli errori
                if success and eid_domain == "script" and mapped_action == "turn_on":
                    asyncio.create_task(watch_scenario_run(
                        target_location, entity_id, entity_desc or entity_id,
                        dict(context), deliver_final_response, time.time() - 2))
                log_detail = f"[{target_location}] {mapped_action} su {entity_desc} ({entity_id})" + (f" params={clean_params}" if clean_params else "")

            admin_metrics.record_hass((time.time() - hass_start) * 1000)

            # Arricchisce la riga utente con l'outcome HA per il job notturno di habit extraction.
            try:
                if target["mode"] == "bulk" and len(target["entity_ids"]) > 1:
                    ha_meta = {
                        "ha_mode": "bulk",
                        "ha_entity_ids": list(target["entity_ids"]),
                        "ha_action": action,
                        "ha_params": _normalize_ha_params(ha_params) or {},
                        "ha_status": ("unavailable" if err == "unavailable"
                                      else "ok" if success
                                      else ("partial" if total_ok else "error")),
                        "ha_error": err,
                        "ha_location": target_location,
                    }
                    if offline_ids:
                        ha_meta["ha_offline_ids"] = list(offline_ids)
                else:
                    ha_meta = {
                        "ha_mode": "single",
                        "ha_entity_id": entity_id,
                        "ha_domain": eid_domain,
                        "ha_action": mapped_action,
                        "ha_params": clean_params or {},
                        "ha_status": ("unavailable" if err == "unavailable"
                                      else "ok" if success else "error"),
                        "ha_error": err,
                        "ha_location": target_location,
                    }
                update_chat_meta(user_chat_id, ha_meta)
            except Exception as _e:
                logger.debug(f"update_chat_meta(home_control) failed: {_e}")

            # Riferimento per il turno dopo ("ora spegnila"). Si registra solo
            # l'esito riuscito: un comando fallito non deve diventare il
            # bersaglio a cui punta il pronome successivo.
            # Di un tipo solo: "riaccendile" dopo "spegni tutto" non deve alzare le tapparelle
            _esatte = (target.get("sostituito") or target.get("match_type") == "coreferenza") \
                and len({e.split(".")[0] for e in target["entity_ids"]}) == 1
            if success and ((entity_raw and entity_raw != "unknown") or _esatte):
                try:
                    _dom = (target["entity_ids"][0].split(".")[0]
                            if target.get("entity_ids") else (domain or "light"))
                    save_last_action(
                        speaker_id, entity_raw or target.get("description"),
                        _target_kind or ("scope" if target["mode"] == "bulk" else "device"),
                        _dom, action, target_location, target.get("entity_ids"),
                        descrizione=target.get("description") if _esatte else None)
                except Exception as _e:
                    logger.debug(f"save_last_action failed: {_e}")

            # Esito per /api/tools/voice_command: il chiamante (Gemini Live) deve
            # poter dire "non l'ho fatto" invece di "fatto" (2026-11-11: TV Cameretta
            # unavailable, turn_on NON inviato, e Marco ha sentito "fatto").
            if _cap is not None:
                if not success:
                    _executed, _reason = False, ("unavailable" if err == "unavailable" else "ha_error")
                elif offline_ids:
                    _executed, _reason = True, "partly_unavailable"
                elif _bulk_partial:
                    # bulk: un gruppo di dominio e' riuscito, un altro no
                    _executed, _reason = True, "partly_failed"
                elif _state_unknown:
                    _executed, _reason = None, "state_unknown"
                else:
                    _executed, _reason = True, None
                _cap["outcome"] = {"executed": _executed, "reason": _reason,
                                   "offline_entity_ids": list(offline_ids)}
                if _executed:
                    _segna_esito(context, "detto" if _reason else "riuscito")
                elif _executed is None:
                    _segna_esito(context, "incerto")
                elif err == "unavailable":
                    _segna_esito(context, "fallito")
                elif "non supporta" in str(err) or "non supportato" in str(err):
                    _segna_esito(context, "detto")
                else:
                    # Errore dopo aver chiamato HA: rifarlo e' innocuo solo dove due volte e' come
                    # una (accendi, chiudi), mai su porte, cancelli e comandi relativi
                    _ripetibile = not _l3_ids and domain_level < SecurityLevel.L3_PROTECTED and action in (
                        "turn_on", "turn_off", "open_cover", "close_cover", "open", "close", "set_cover_position",
                        "set_temperature", "set_hvac_mode", "volume_set", "set_percentage") \
                        and "delta" not in (ha_params or {})
                    _segna_esito(context, "fallito" if _ripetibile else "incerto")

            if success:
                action_verb = {
                    "turn_on": "acceso", "turn_off": "spento", "toggle": "cambiato",
                    "open_cover": "aperto", "close_cover": "chiuso", "stop_cover": "fermato",
                    "set_temperature": "impostato", "set_hvac_mode": "impostato",
                    "set_cover_position": "posizionato", "volume_set": "impostato",
                    "volume_up": "alzato volume", "volume_down": "abbassato volume",
                    "media_play": "avviato", "media_pause": "messo in pausa",
                    "media_stop": "fermato", "media_next_track": "avanti",
                    "media_previous_track": "indietro", "select_source": "selezionato",
                    "set_percentage": "impostato", "set_value": "impostato",
                    "lock": "bloccato", "unlock": "sbloccato",
                    "trigger": "eseguito",
                }.get(action, action)
                # Usa response del router se disponibile (più naturale)
                router_response = router_data.get("response", "")
                if _frase_fc:
                    response = _frase_fc
                elif router_response and ha_params:
                    response = router_response
                elif target["mode"] == "bulk" and len(target["entity_ids"]) > 1:
                    response = f"Fatto! Ho {action_verb} {target['description']}."
                else:
                    response = f"Fatto! {action_verb}: {entity_desc}."
                # Coda onesta se nel bulk c'erano entità offline saltate
                if offline_ids and target["mode"] == "bulk":
                    _off = ", ".join(offline_names[:4])
                    if len(offline_names) > 4:
                        _off += f" e altre {len(offline_names) - 4}"
                    _n = len(offline_ids)
                    response = response.rstrip(".") + (
                        f" ({_n} non rispondeva: {_off})." if _n == 1
                        else f" ({_n} non rispondevano: {_off})."
                    )
                    # niente smart_cache: la coda offline è contingente
                    log_event("HASS", log_detail + f" [{_n} offline skipped]", speaker_id, speaker_name)
                elif _bulk_partial:
                    # un dominio del bulk e' fallito: non spacciarlo per un "Fatto!" pieno
                    response = response.rstrip(".") + f", ma non su tutto ({total_fail} non riusciti)."
                    log_event("HASS", log_detail + f" [parziale: {err}]", speaker_id, speaker_name)
                elif _state_unknown:
                    # comando inviato a un'entita' dallo stato sconosciuto: niente
                    # "Fatto!" e niente cache, l'esito non e' verificabile
                    response = (f"Ho mandato il comando a {entity_desc}, ma il suo stato è "
                                f"sconosciuto: non posso confermare che abbia funzionato.")
                    log_event("HASS", log_detail + " [stato unknown]", speaker_id, speaker_name)
                else:
                    smart_cache.learn(text, response, intent)
                    log_event("HASS", log_detail, speaker_id, speaker_name)
            elif err == "unavailable":
                # Mai una frase che si possa leggere come riuscita: chi la ripete
                # (Gemini Live, un TTS) deve dire che NON e' stato fatto.
                if target["mode"] == "bulk" and len(target["entity_ids"]) > 1:
                    response = (f"Non l'ho fatto: {entity_desc} non sono raggiungibili, "
                                f"sembrano offline. Il comando non è partito.")
                else:
                    response = (f"Non l'ho fatto: {entity_desc} non è raggiungibile, "
                                f"sembra offline. Il comando non è partito.")
                log_event("HARDWARE_ERROR", f"Offline {log_detail}", speaker_id, speaker_name)
            else:
                response = f"Non l'ho fatto: problema con {entity_desc}: {err}"
                log_event("HARDWARE_ERROR", f"Fallito {log_detail}: {err}", speaker_id, speaker_name)

            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")

            # Quick feedback: suono breve per comandi vocali (voice devices)
            # Solo Telegram riceve TTS completo, o in caso di errore
            quick_feedback_enabled = get_global_preference("ha_quick_feedback", "True") == "True"
            device_cfg = context.get("device_config")
            use_internal_speaker = device_cfg.get("use_internal_speaker", False) if device_cfg else False
            if source in config.VOICE_SOURCES and quick_feedback_enabled and _cap is None:
                # VirtualMic: manda testo alla dashboard (no TTS)
                if source == "VirtualMic":
                    vmic_req_id = context.get("vmic_request_id")
                    if vmic_req_id:
                        # Salva risposta per polling dashboard (senza TTS)
                        duration_ms = int((time.time() - context.get("_vmic_start_time", time.time())) * 1000)
                        vmic_data = {
                            "request_id": vmic_req_id,
                            "response": response,
                            "speaker_name": context.get("speaker_name", "Sconosciuto"),
                            "speaker_target": "",
                            "intent": "HOME_CONTROL",
                            "duration_ms": duration_ms,
                            "user_text": context.get("_user_text", text),
                        }
                        _vmic_responses[vmic_req_id] = vmic_data
                        async def _cleanup_vmic_hc(rid):
                            await asyncio.sleep(60)
                            _vmic_responses.pop(rid, None)
                        asyncio.create_task(_cleanup_vmic_hc(vmic_req_id))
                        try:
                            from event_bus import event_bus
                            await event_bus.publish("voice_response", vmic_data)
                        except Exception:
                            pass
                        logger.info(f"VirtualMic HOME_CONTROL response stored for {vmic_req_id} (no TTS)")
                else:
                    # Voice device: feedback rapido
                    device_id = context.get("device_id", "unknown")
                    if use_internal_speaker and device_id != "unknown":
                        # Speaker interno: breve TTS via Opus streaming
                        from internal_tts import speak_to_device
                        from ws_audio_handler import notify_tts_done
                        feedback_text = response if not success else "Fatto!"
                        try:
                            await speak_to_device(feedback_text, device_id)
                        except Exception as e:
                            logger.error(f"Internal speaker feedback failed: {e}")
                        await asyncio.sleep(0.15)
                        await notify_tts_done(device_id)
                    else:
                        # Speaker Alexa della stanza
                        from ws_audio_handler import notify_tts_done
                        room = context.get("room", "salotto").lower()
                        room_speakers = get_room_speakers(target_location)
                        if room_speakers:
                            target_player = room_speakers.get(room) or next(iter(room_speakers.values()), config.DEFAULT_FALLBACK_SPEAKER)
                        else:
                            target_player = config.DEFAULT_FALLBACK_SPEAKER
                        await quick_feedback(success, target_player, err, target_location)
                        await notify_tts_done(device_id)
            else:
                # Telegram o quick feedback disabilitato: risposta TTS completa
                # Solo in caso di errore forza il TTS, altrimenti suono
                if not success:
                    await deliver_final_response(response, context, sound_type="negative")
                else:
                    sound = "positive"
                    await deliver_final_response(response, context, sound_type=sound)

    # --- SET LOCATION ---
    elif intent == "SET_LOCATION":
        payload = router_data.get("payload", {})
        new_location = payload.get("location")

        if new_location == "reset":
            if speaker_id:
                clear_user_location(speaker_id)
            response = "Ho rimosso la tua posizione. La prossima volta ti chiederò dove sei."
            log_event("LOCATION", f"Reset posizione utente", speaker_id, speaker_name)
        else:
            loc = get_location(new_location)
            if loc and loc.enabled:
                if speaker_id:
                    set_user_location(speaker_id, new_location, "telegram_sticky")
                response = f"Perfetto! Ho impostato {loc.name} come tua posizione attuale."
                log_event("LOCATION", f"Impostata location {new_location}", speaker_id, speaker_name)
            else:
                response = f"Non conosco la location '{new_location}'."

        save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
        await deliver_final_response(response, context, sound_type="positive")

    # --- AI_AGENT (reasoning via AI Agent gateway) ---
    elif intent == "AI_AGENT":
        # Timer/sveglie/monitor: hint dedicato, Hermes usa il modello piu' veloce
        # e risponde con una conferma di una riga (niente sessione live).
        import router_model as _rm_alerts
        _agent_hint = "alerts" if _rm_alerts.e_avviso(text) else ""
        logger.info(f"AI_AGENT intent, forwarding to AI Agent (hint={_agent_hint or '-'})")
        if source in config.VOICE_SOURCES:
            # Voice: usa streaming TTS (sentence-by-sentence) per latenza percepita minima
            await _handle_ai_agent_voice(text, context, hint=_agent_hint)
        else:
            # Telegram/altro: non-streaming
            response, _ = await forward_to_ai_agent(text, context, hint=_agent_hint)
            log_event("AI_AGENT", f"Domanda: {text[:50]}...", speaker_id, speaker_name)
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="neutral")
            # Track follow-up per Telegram
            _tg_key = f"tg_{chat_id}"
            if _needs_followup(response):
                _tg_session = speaker_name.lower() if speaker_name and speaker_name != "Sconosciuto" else f"tg_{chat_id}"
                _ai_agent_followup[_tg_key] = {
                    "session_user": _tg_session,
                    "speaker_id": speaker_id,
                    "speaker_name": speaker_name,
                    "location": location,
                    "context": context,
                    "timestamp": time.time(),
                }
                logger.info(f"🔄 Telegram AI Agent follow-up SET for {_tg_key}")
            else:
                _ai_agent_followup.pop(_tg_key, None)
        return

    # --- VERIFY_WITH_AI_AGENT (confronto risposta precedente) ---
    elif intent == "VERIFY_WITH_AI_AGENT":
        last_exchange = get_last_exchange(speaker_id, before_id=user_chat_id)
        if not last_exchange:
            response = "Non ricordo cosa ti ho detto. Puoi ripetere la domanda?"
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="neutral")
            return

        if source in config.VOICE_SOURCES:
            verify_text = f"Verifica questa risposta: alla domanda '{last_exchange['question']}' ho risposto '{last_exchange['answer']}'. È corretto?"
            await _handle_ai_agent_voice(verify_text, context, hint="verify")
        else:
            await deliver_final_response("Chiedo conferma...", context)
            verify_text = f"Verifica questa risposta: alla domanda '{last_exchange['question']}' ho risposto '{last_exchange['answer']}'. È corretto?"
            response, _ = await forward_to_ai_agent(verify_text, context)
            log_event("VERIFY_AI_AGENT", f"Verifica risposta precedente", speaker_id, speaker_name)
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="neutral")
        return

    # --- IMAGE_GENERATION → forwarda a AI Agent (ha Cloud LLM nativo) ---
    elif intent == "IMAGE_GENERATION":
        logger.info("IMAGE_GENERATION intent, forwarding to AI Agent")
        if source in config.VOICE_SOURCES:
            await _handle_ai_agent_voice(text, context, hint="image_generation")
        else:
            response, _ = await forward_to_ai_agent(text, context, hint="image_generation")
            log_event("IMAGE_GEN", f"Richiesta: {text[:50]}...", speaker_id, speaker_name)
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="neutral")
        return

    # --- RETRY ---
    elif intent == "RETRY":
        response = router_data.get("response", "Puoi ripetere specificando meglio?")
        save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
        # Richiesta chiarimento con suono neutrale
        await deliver_final_response(response, context, sound_type="neutral")

    # --- LOW CONFIDENCE: forward to AI Agent ---
    elif conf < conf_low:
        logger.info(f"Low confidence ({conf:.2f} < {conf_low}), forwarding to AI Agent")
        if source in config.VOICE_SOURCES:
            await _handle_ai_agent_voice(text, context, hint=f"low_confidence_{intent}")
        else:
            response, _ = await forward_to_ai_agent(text, context, hint=f"low_confidence_{intent}")
            save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
            await deliver_final_response(response, context, sound_type="neutral")

    # --- SIMPLE CHAT / UNKNOWN ---
    else:
        payload = router_data.get("payload", {})
        api_call = payload.get("api_call") if isinstance(payload, dict) else None

        # Auto-upgrade: se Qwen manda entity_discover ma il testo chiede parametri/configurazione
        # di un'entità specifica, promuovi a entity_status
        if api_call == "entity_discover":
            _params = payload.get("params", {})
            # Auto-upgrade SOLO per domande su parametri/configurazione di un'entità
            # specifica — NON per la semplice presenza di `search`, altrimenti OGNI
            # domanda di stato finirebbe sul path entity_status (non-semantico).
            _status_keywords = {"parametr", "impostazion", "configurar", "configurazion",
                                "che può fare", "cosa può fare"}
            _text_lower = text.lower()
            if any(kw in _text_lower for kw in _status_keywords):
                if not _params.get("entity"):
                    _params["entity"] = _params.get("search", "") or ""
                api_call = "entity_status"
                payload["api_call"] = "entity_status"
                logger.info(f"SIMPLE_CHAT: auto-upgraded entity_discover → entity_status (params={_params})")

        # Multi-turn: if router indicated an api_call, execute it for live HA data
        if api_call == "entity_status":
            logger.info(f"SIMPLE_CHAT: executing entity_status with params={payload.get('params', {})}")
            status_response = await _execute_entity_status(payload, location, context)
            if status_response:
                response = await _phrase_ha_data(text, status_response, context, speaker_id, location)
            else:
                response = router_data.get("response") or await get_quick_response(text, context)
        elif api_call in ("entity_discover", "entity_bulk"):
            logger.info(f"SIMPLE_CHAT multi-turn: executing {api_call} with params={payload.get('params', {})}")
            query_response = await _execute_entity_query(payload, location, context)
            if query_response and not query_response.startswith("Non ho trovato"):
                # Frasizza i dati HA in una risposta naturale parlata (no "json")
                response = await _phrase_ha_data(text, query_response, context, speaker_id, location)
            elif query_response:
                response = query_response  # messaggio "non trovato", letto così com'è
            else:
                # Query failed, use router's interim response or quick response
                response = router_data.get("response")
                if not response:
                    response = await get_quick_response(text, context)
        elif api_call in ("web_search", "web_fetch"):
            # Il router ha già estratto la query → esegui ricerca, poi formula risposta
            logger.info(f"SIMPLE_CHAT: {api_call} requested, executing search directly")
            try:
                from web_tools import execute_web_search
                _query = payload.get("params", {}).get("query", text)
                search_results = await execute_web_search(_query)
                # Passa risultati a Qwen per formulare risposta naturale (senza tools)
                response = await get_quick_response(
                    f"L'utente ha chiesto: {text}\n\nRisultati ricerca web:\n{search_results}\n\n"
                    f"Rispondi in modo conciso basandoti sui risultati.",
                    context, user_id=speaker_id, location_id=location, enable_tools=False
                )
            except Exception as e:
                logger.error(f"Web search failed: {e}", exc_info=True)
                response = "Mi dispiace, non sono riuscito a cercare sul web."
        else:
            # Small-talk / risposta conversazionale pura: il router NON ha chiesto
            # una ricerca (nessun api_call), quindi NON esporre i tool — altrimenti il
            # modello 7B auto-triggera web_search anche su saluti ("ciao, mi riconosci?").
            # Se serviva davvero il web, il router avrebbe messo api_call=web_search.
            response = router_data.get("response")
            # GUARD: qui ci finisce anche un HOME_CONTROL con confidenza fra
            # conf_low e conf_high — il dispatch sopra non l'ha eseguito. In quel
            # caso `response` e' la frase dell'AZIONE ("Chiudo.") e pronunciarla
            # significa dire di aver fatto una cosa che non e' stata fatta.
            # Misurato dal vero: "chiudi la porta del box" a confidenza 0,75
            # rispondeva "Chiudo" senza nessuna chiamata a Home Assistant.
            if isinstance(payload, dict) and payload.get("action") and payload.get("entity"):
                logger.warning(
                    f"Comando domotico non eseguito (conf={conf:.2f} < {conf_high}) su "
                    f"{payload.get('entity')!r}: chiedo di ripetere invece di dire 'fatto'"
                )
                response = "Non sono sicuro di aver capito il comando. Puoi ripetere?"
            if not response:
                response = await get_quick_response(
                    text, context,
                    user_id=speaker_id, location_id=location, enable_tools=False,
                )

        smart_cache.learn(text, response, intent)
        save_chat_message("assistant", response, "JARVIS", None, "Jarvis")
        # Risposta conversazionale con suono neutrale
        await deliver_final_response(response, context, sound_type="neutral")


async def deliver_final_response(text: str, context: dict, sound_type: str = None):
    """
    Helper per mandare risposta sul canale corretto con suono contestuale.

    Implementa la fallback chain per speaker:
    1. Speaker principale configurato (output_speaker)
    2. Speaker fallback configurato (fallback_speaker)
    3. Telegram utente (se fallback_telegram=True e utente ha Telegram)
    4. Speaker locale voice device (se fallback_local_speaker=True)

    Args:
        text: Testo della risposta
        context: Contesto della richiesta (source, room, location, device_config, etc.)
        sound_type: Tipo di suono introduttivo ("positive", "neutral", "negative", None)
    """
    # /api/tools/voice_command: the caller (voice-live-hub) speaks the answer itself. A late
    # answer (scenario watcher, background music task) after the endpoint returned is dropped:
    # it must never come out of a house speaker or Telegram behind the caller's back.
    _cap = context.get("_capture")
    if _cap is not None and _cap["closed"] and _cap.get("giro") and not _cap["giro"].annullato:
        # Giro a turni gia' chiuso: l'avviso tardivo (scenario fallito) si dice, come un annuncio
        context = {**context, "_capture": None, "_expect_reply": False}
    elif _cap is not None:
        if _cap["closed"]:
            logger.info(f"voice_command: late answer dropped: {str(text)[:80]!r}")
        elif text:
            _cap["responses"].append({"text": text, "sound": sound_type})
        return

    source = context.get("source", "unknown")
    room = context.get("room", "salotto").lower()
    location = context.get("location", get_default_location_id())
    speaker_name = context.get("speaker_name", "")
    speaker_id = context.get("speaker_id")
    device_config = context.get("device_config")  # Configurazione dal database

    dnd_mode = get_global_preference("dnd_mode", "False") == "True"
    s_start = int(get_global_preference("silent_hour_start", str(config.SILENT_START)))
    s_end = int(get_global_preference("silent_hour_end", str(config.SILENT_END)))
    now_h = datetime.now().hour

    if s_start > s_end:
        is_silent_time = (now_h >= s_start or now_h < s_end)
    else:
        is_silent_time = (s_start <= now_h < s_end)

    # Helper: immediately notify device that response is done (no audio to wait for)
    async def _immediate_tts_done():
        if context.get("_turno_aperto"):
            return  # giro a turni: il turno continua (sta riprovando il comando)
        dev_id = context.get("device_id")
        if dev_id and dev_id != "unknown":
            try:
                from ws_audio_handler import notify_tts_done
                await notify_tts_done(dev_id)
            except Exception:
                pass

    if dnd_mode:
        await send_telegram(f"🔕 {text}")
        await _immediate_tts_done()
        return

    if is_silent_time and source == "AI Agent":
        await send_telegram(f"🌙 {text}")
        await _immediate_tts_done()
        return

    if source == "Telegram":
        await send_telegram(text)
        await _immediate_tts_done()
        return

    # Device in sessione live sull'hub (full-duplex con Gemini): la voce non e' nostra.
    # Niente audio sugli speaker di stanza ne' tts_done, la risposta va su Telegram.
    hub_dev = context.get("device_id")
    if hub_dev and hub_dev != "unknown" and has_hub_live_session(hub_dev):
        logger.info(f"🎧 {hub_dev} in sessione hub: risposta su Telegram invece che a voce")
        await send_telegram(f"🎧 {text}")
        return

    # === FALLBACK CHAIN per voice devices ===

    # Determina target speaker usando la fallback chain
    target_player = None
    use_local_speaker = False
    internal_failed = False  # la voce del device ha gia' fallito: inutile riprovarla come ripiego

    if device_config:
        # Device configurato - usa la fallback chain configurata
        output_speaker = device_config.get("output_speaker")
        fallback_speaker = device_config.get("fallback_speaker")
        fallback_telegram = device_config.get("fallback_telegram", True)
        fallback_local = device_config.get("fallback_local_speaker", True)
        use_internal = device_config.get("use_internal_speaker", False)

        # 0. Internal speaker: TTS diretto al device
        if use_internal:
            dev_id = context.get("device_id")
            if dev_id and dev_id != "unknown":
                from internal_tts import speak_to_device
                success, duration = await speak_to_device(text, dev_id)
                if success:
                    logger.info(f"Audio delivered to internal speaker: {dev_id} ({duration:.1f}s)")
                    await asyncio.sleep(0.15)  # flush DMA buffer
                    if context.get("_turno_aperto"):
                        return  # giro a turni: il turno continua (sta riprovando il comando)
                    # Multi-turn: riapre l'ascolto se lo dice il chiamante, altrimenti se la
                    # risposta finisce con ?
                    _riapri = context.get("_expect_reply")
                    if _riapri is None:
                        _riapri = _needs_followup(text)
                    if _riapri and source in config.VOICE_SOURCES and source != "VirtualMic":
                        await trigger_device_listen(dev_id, silent=True)
                        logger.info(f"🔄 Multi-turn (internal speaker fallback): triggered listen on {dev_id}")
                    else:
                        from ws_audio_handler import notify_tts_done
                        await notify_tts_done(dev_id)
                    return
                else:
                    internal_failed = True
                    logger.error(f"Internal speaker TTS failed for {dev_id}, trying fallbacks")

        # 1. Prova speaker principale
        if output_speaker:
            success = await try_speak(text, output_speaker, location, sound_type)
            if success:
                target_player = output_speaker
                logger.info(f"Audio delivered to primary speaker: {output_speaker}")

        # 2. Fallback speaker
        if not target_player and fallback_speaker:
            success = await try_speak(text, fallback_speaker, location, sound_type)
            if success:
                target_player = fallback_speaker
                logger.info(f"Audio delivered to fallback speaker: {fallback_speaker}")

        # 3. Telegram utente (se abilitato e utente ha telegram)
        if not target_player and fallback_telegram and speaker_id:
            user = get_user_by_id(speaker_id)
            if user and user.telegram_id:
                await send_telegram(f"🔊 {text}", chat_id=user.telegram_id)
                target_player = f"telegram:{user.telegram_id}"
                logger.info(f"Audio delivered to Telegram user: {user.name}")
                # La risposta e' andata altrove: il device che ha parlato non ha
                # audio da aspettare, e senza questo resterebbe in attesa.
                await _immediate_tts_done()

        # 4. Speaker locale voice device (ultimo fallback)
        if not target_player and fallback_local:
            use_local_speaker = True
            logger.info("All speakers failed, falling back to local device speaker")

    else:
        # Legacy mode - usa room_speakers mapping
        room_speakers = get_room_speakers(location)
        if room_speakers:
            target_player = room_speakers.get(room) or next(iter(room_speakers.values()), config.DEFAULT_FALLBACK_SPEAKER)
        else:
            target_player = config.DEFAULT_FALLBACK_SPEAKER

        # Setta stato SPEAKING prima di parlare (per notificare voice devices)
        device_id = context.get("device_id", "unknown")
        await set_speaking_state(room, True, device_id)

        # Usa suono contestuale se specificato
        if sound_type:
            await speak_with_sound(text, target_player, sound_type, location)
        else:
            await speak(text, target_player, location)

    # Se abbiamo usato un target_player (non local), gestisci lo speaking state
    if target_player and not target_player.startswith("telegram:") and not use_local_speaker:
        device_id = context.get("device_id", "unknown")
        await set_speaking_state(room, True, device_id)
        if context.get("_turno_aperto"):
            return

        # Schedule post-TTS handler (estimate-based, future-proofed for polling).
        # Multi-turn solo se la risposta aspetta un si' (conferma L3): il device riascolta.
        schedule_post_tts(
            media_player_id=target_player,
            location_id=location,
            room=room,
            device_id=device_id,
            is_multi_turn=bool(context.get("_expect_reply")) and source in config.VOICE_SOURCES
                          and source != "VirtualMic",
            text_length=len(text) if text else 0,
        )

    # Fallback a speaker locale del device. Se e' lo stesso altoparlante che ha
    # appena fallito come voce interna, riprovarlo raddoppia solo l'attesa (e il
    # testo sul client mobile): si chiude il turno e basta.
    if use_local_speaker and internal_failed:
        logger.error(f"Nessuna uscita audio per {context.get('device_id')}: la voce del device "
                     f"ha gia' fallito, chiudo il turno")
        await _immediate_tts_done()
    elif use_local_speaker:
        dev_id = context.get("device_id")
        if dev_id and dev_id != "unknown":
            from internal_tts import speak_to_device
            success, duration = await speak_to_device(text, dev_id)
            if success:
                logger.info(f"Fallback to local speaker for {dev_id} ({duration:.1f}s)")
                await asyncio.sleep(0.1)
                await _immediate_tts_done()
            else:
                logger.error(f"Local speaker fallback also failed for {dev_id}")
                # Nessuna uscita audio ha funzionato: il turno si chiude lo stesso
                await _immediate_tts_done()
        else:
            logger.warning(f"Local speaker fallback triggered but no device_id available")

    # Virtual Microphone: salva risposta e notifica dashboard via SSE
    vmic_req_id = context.get("vmic_request_id")
    if vmic_req_id:
        duration_ms = int((time.time() - context.get("_vmic_start_time", time.time())) * 1000)
        vmic_data = {
            "request_id": vmic_req_id,
            "response": text,
            "speaker_name": speaker_name,
            "speaker_target": target_player or "",
            "intent": context.get("_intent", ""),
            "duration_ms": duration_ms,
            "user_text": context.get("_user_text", ""),
        }
        _vmic_responses[vmic_req_id] = vmic_data
        # Auto-cleanup dopo 60s
        async def _cleanup_vmic(rid):
            await asyncio.sleep(60)
            _vmic_responses.pop(rid, None)
        asyncio.create_task(_cleanup_vmic(vmic_req_id))
        # SSE push
        try:
            from event_bus import event_bus
            await event_bus.publish("voice_response", vmic_data)
        except Exception:
            pass
        logger.info(f"VirtualMic response stored for request {vmic_req_id}")


async def try_speak(text: str, target_player: str, location: str, sound_type: str = None) -> bool:
    """
    Prova a inviare audio a uno speaker specifico.
    Ritorna True se successo, False se fallisce.
    """
    try:
        if sound_type:
            ok, detail = await speak_with_sound(text, target_player, sound_type, location)
        else:
            ok, detail = await speak(text, target_player, location)
    except Exception as e:
        logger.warning(f"Failed to speak to {target_player}: {e}")
        return False
    # speak() segnala il fallimento col valore di ritorno, non con un'eccezione.
    # Contarlo come riuscito saltava tutta la catena dei ripieghi e metteva in
    # coda un post-TTS che interroga il media player fino a 90 s: con Home
    # Assistant o il GX10 giu' il device restava in attesa di un audio mai partito.
    if not ok:
        logger.warning(f"Failed to speak to {target_player}: {detail}")
    return bool(ok)


def normalize_preference(key: str, value: str) -> tuple[str, str]:
    """Normalizza chiavi e valori preferenze."""
    key = key.lower().strip().replace(" ", "_")
    key = CANONICAL_KEYS.get(key, key)

    if "hour" in key:
        match = re.search(r'\d+', str(value))
        if match:
            return key, match.group()

    if key == "dnd_mode":
        if str(value).lower() in ["true", "on", "attiva", "attivo", "sì", "si", "1"]:
            return key, "True"
        return key, "False"

    return key, str(value)


def _find_exec_approval_by_slug(slug: str) -> Optional[str]:
    """Find the full approval ID from pending_exec_approvals by its slug prefix."""
    # Direct match (slug == full id, or slug is first 8 chars)
    if slug in pending_exec_approvals:
        return slug
    for full_id in pending_exec_approvals:
        if full_id.startswith(slug) or full_id[:8] == slug:
            return full_id
    return None


# ===========================================================================
# MAIN
# ===========================================================================

if __name__ == "__main__":
    uvicorn.run("main:app", host="0.0.0.0", port=5000, reload=False, log_level="info")
