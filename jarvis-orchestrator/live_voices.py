"""Chi sta parlando in una sessione live, e con quali permessi (Marco, 30/12/2026).

Il servizio voci-live ascolta l'audio della sessione, separa le voci e le confronta con le impronte di
casa. L'hub manda solo il NUMERO della voce che ha fatto la richiesta: chi e' lo si rilegge qui, dal
servizio, quindi ne' l'hub ne' il modello possono dichiarare un nome. Regole:
  - voce riconosciuta: i permessi di quella persona, su qualunque dispositivo;
  - la prima voce di una sessione aperta da una persona riconosciuta e' quella persona, finche' la sua
    voce non dice il contrario;
  - voce non riconosciuta: su un dispositivo personale (forced_user_id: telefono, orologio, occhiali)
    il proprietario, altrove la famiglia (profilo condiviso).
"""
from __future__ import annotations

import logging
from dataclasses import dataclass
from typing import Any, Optional

import httpx

import config

logger = logging.getLogger("JARVIS_VOICES")

TIMEOUT_S = 0.8
# Sotto questo punteggio, con una frase di almeno SMENTITA_S, la prima voce non e' chi ha aperto la
# sessione (gli stessi valori di voci-live/server.py)
SMENTITA_PUNTEGGIO = 0.22
SMENTITA_S = 1.5
NESSUNA = -1  # voce della richiesta non attribuibile (piu' persone insieme): vale come non riconosciuta


@dataclass(frozen=True)
class Chi:
    """user_id None = la famiglia. etichetta: il nome da dire al modello, "" se la voce non si riconosce."""
    user_id: Optional[int]
    etichetta: str
    jarvis: bool = False


async def scheda(call_id: str, voce: int) -> Optional[dict]:
    """La voce come la conosce il servizio, o None (servizio spento, voce mai sentita)."""
    if not config.VOCI_URL or voce < 0:
        return None
    try:
        async with httpx.AsyncClient(timeout=TIMEOUT_S) as client:
            r = await client.get(f"{config.VOCI_URL}/chiamate/{call_id}/voci/{voce}")
        return r.json() if r.status_code == 200 else None
    except (httpx.HTTPError, ValueError) as e:
        logger.warning(f"voci-live non risponde: {type(e).__name__}")
        return None


def _numero(v: Any) -> Optional[int]:
    try:
        return int(v)
    except (TypeError, ValueError):
        return None


def decidi(s: Optional[dict], *, aperta_da: Optional[int], proprietario: Optional[int], nome_di) -> Chi:
    """aperta_da: utente riconosciuto all'apertura. proprietario: utente fisso del dispositivo.
    nome_di(user_id) -> nome, None se l'utente non esiste."""
    s = s or {}
    if s.get("jarvis"):
        return Chi(proprietario, "", True)
    uid = _numero(s.get("uid"))
    if uid is not None and nome_di(uid):
        return Chi(uid, nome_di(uid))
    if s.get("prima") and aperta_da is not None and nome_di(aperta_da):
        punti = {_numero(k): float(v) for k, v in (s.get("punteggi") or {}).items()}
        smentita = float(s.get("secondi") or 0) >= SMENTITA_S and punti.get(aperta_da, 1.0) < SMENTITA_PUNTEGGIO
        if not smentita:
            return Chi(aperta_da, nome_di(aperta_da))
    return Chi(proprietario if proprietario is not None and nome_di(proprietario) else None, "")


async def registra_impronta(user_id: int, pcm: Optional[bytes]) -> bool:
    """Alla fine di un enrollment: la stessa voce anche per le sessioni live (None = cancellala).
    False = non fatto."""
    if not config.VOCI_URL or pcm == b"":
        return False
    url = f"{config.VOCI_URL}/impronte/{int(user_id)}"
    try:
        async with httpx.AsyncClient(timeout=30.0) as client:
            r = await (client.delete(url) if pcm is None else client.put(url, content=pcm))
        r.raise_for_status()
        logger.info(f"Impronta live per l'utente {user_id}: {r.json()}")
        return True
    except (httpx.HTTPError, ValueError) as e:
        logger.warning(f"Impronta live per l'utente {user_id} non aggiornata: {e}")
        return False
