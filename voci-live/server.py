"""Chi sta parlando in una sessione live: diarizzazione in tempo reale e nome della voce.

Il Voice Live Hub manda qui, in parallelo a Gemini, l'audio del microfono di una sessione. Nemotron
(nvidia/Nemotron-3-Diarization) dice quale voce parla, ogni 0,24 s; TitaNet confronta l'audio di
ciascuna voce con le impronte di casa e le da' un nome. L'orchestrator rilegge da qui chi e' una voce
prima di usare i suoi permessi (GET /chiamate/{id}/voci/{n}): l'hub non puo' dichiararlo da solo.

L'audio resta in memoria per la durata della sessione e non viene mai scritto ne' messo nei log.
Le impronte stanno in VOCI_IMPRONTE (una <user_id>.npy a testa), mai nel repository. La 0 e' la voce di
Jarvis: la sua eco nel microfono non e' una persona.
"""
from __future__ import annotations

import asyncio
import json
import logging
import math
import os
import re
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
from fastapi import FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect

log = logging.getLogger("voci")

RATE = 16_000
HOP = 160                 # 10 ms per frame di feature
CHUNK, LATO = 24, 8       # 0,24 s per passo, 80 ms di contesto a sinistra e a destra
BORDO = 4                 # frame in piu' calcolati ai lati, poi scartati (finestra dell'STFT)
SOGLIA_ATTIVA = 0.5
JARVIS = 0

# Misurate il 30/12/2026 sulle registrazioni di casa e su 250 voci italiane di FLEURS: gli estranei non
# passano 0,33, Marco e Giorgio con 3 s di voce stanno sopra 0,45 nel 92-98% dei casi.
SOGLIA = float(os.getenv("VOCI_SOGLIA", "0.42"))
DISTACCO = float(os.getenv("VOCI_DISTACCO", "0.15"))
# Un nome gia' dato cade se una frase di almeno SMENTITA_S somiglia a quella persona meno di cosi': ogni
# frase si riconfronta da sola, perche' Nemotron puo' mettere due persone simili nella stessa voce.
SOGLIA_SMENTITA = 0.22    # a 1,5 s: sotto il 98% degli estranei, il 7% delle frasi di Marco (4% a 2 s)
SMENTITA_S = 1.5
MIN_S = 1.0               # parlato (da solo) che serve per un confronto
PAUSA_S = 0.6             # un silenzio piu' lungo comincia una frase nuova
TIENI_S = 8.0             # audio per confronto: gli ultimi secondi
DOPO_FINE_S = 120.0       # quanto resta leggibile una chiamata finita (conferme, comandi in coda)
MAX_CHIAMATE = int(os.getenv("VOCI_MAX_CHIAMATE", "4"))
IMPRONTE = Path(os.getenv("VOCI_IMPRONTE", str(Path.home() / "voci-live" / "impronte")))


def scegli(punteggi: dict[int, float], secondi: float, prima: int | None) -> int | None:
    """L'utente di una voce, dai punteggi contro ogni impronta. `prima`: il nome che aveva."""
    if not punteggi:
        return None
    ordine = sorted(punteggi.items(), key=lambda kv: kv[1], reverse=True)
    uid, meglio = ordine[0]
    secondo = ordine[1][1] if len(ordine) > 1 else -1.0
    if meglio >= SOGLIA and meglio - secondo >= DISTACCO:
        return uid
    if prima is not None and not (secondi >= SMENTITA_S and punteggi.get(prima, -1.0) < SOGLIA_SMENTITA):
        return prima  # un momento incerto non toglie un nome gia' dato
    return None


class Voce:
    def __init__(self) -> None:
        self.tutto = np.zeros(0, np.float32)  # le ultime frasi in fila, per chi dice solo cose brevi
        self.frase = np.zeros(0, np.float32)
        self.ultimo = 0          # frame di feature a cui ha parlato l'ultima volta
        self.confronto = 0.0     # secondi della frase all'ultimo confronto
        self.uid: int | None = None
        self.punteggi: dict[int, float] = {}
        self.secondi = 0.0       # audio dell'ultimo confronto
        self.totale = 0.0

    def aggiungi(self, x: np.ndarray, frame: int) -> None:
        if (frame - self.ultimo) * HOP > PAUSA_S * RATE:
            self.frase, self.confronto = np.zeros(0, np.float32), 0.0
        self.ultimo = frame + CHUNK
        self.totale += len(x) / RATE
        self.frase = np.concatenate([self.frase, x])
        self.tutto = np.concatenate([self.tutto, x])[-int(TIENI_S * RATE):]

    def da_confrontare(self) -> np.ndarray | None:
        """L'audio da confrontare adesso: la frase, o tutto quello che ha detto se non ha ancora un nome
        e parla solo a pezzi corti."""
        s = len(self.frase) / RATE
        if s >= MIN_S:
            if s - self.confronto < (0.5 if s < 4 else 2.0):
                return None
            self.confronto = s
            return self.frase[-int(TIENI_S * RATE):]
        if self.uid is None and len(self.tutto) >= MIN_S * RATE and len(self.tutto) / RATE - self.secondi >= 0.5:
            return self.tutto
        return None


class Modelli:
    """Nemotron e TitaNet sulla GPU. Tutto passa da un solo thread: le chiamate si alternano."""

    def __init__(self) -> None:
        import torch
        from nemo.collections.asr.models import EncDecSpeakerLabelModel, SortformerEncLabelModel

        self.torch = torch
        self.diar = SortformerEncLabelModel.from_pretrained("nvidia/Nemotron-3-Diarization").eval().cuda()
        q = self.diar.sortformer_modules
        q.spkcache_len, q.fifo_len, q.chunk_len, q.chunk_right_context, q.spkcache_update_period = 264, 264, 3, 1, 222
        self.diar._check_streaming_parameters()
        self.sinistra = q.chunk_left_context * q.subsampling_factor
        self.n_voci = q.n_spk
        self.chi = EncDecSpeakerLabelModel.from_pretrained("nvidia/speakerverification_en_titanet_large").eval().cuda()
        self.impronte: dict[int, np.ndarray] = {}
        self.leggi_impronte()

    def leggi_impronte(self) -> None:
        IMPRONTE.mkdir(parents=True, exist_ok=True)
        self.impronte = {int(f.stem): np.load(f) for f in IMPRONTE.glob("*.npy") if f.stem.isdigit()}

    def impronta(self, x: np.ndarray) -> np.ndarray:
        t = self.torch
        with t.inference_mode():
            x = x / (float(np.abs(x).max()) + 1e-6)
            _, e = self.chi.forward(input_signal=t.tensor(x[None], dtype=t.float32).cuda(),
                                    input_signal_length=t.tensor([len(x)]).cuda())
            e = e[0] / e[0].norm()
        return e.float().cpu().numpy()

    def stato_nuovo(self):
        return self.diar.sortformer_modules.init_streaming_state(
            batch_size=1, async_streaming=self.diar.async_streaming, device=self.diar.device)

    def passo(self, stato, audio: np.ndarray, scarta: int, sinistra: int):
        """Un passo da 0,24 s. `audio` comincia `scarta` frame prima del contesto sinistro.
        Torna (stato, attivita' [frame, voci])."""
        t = self.torch
        with t.inference_mode():
            sig = t.tensor(audio[None], dtype=t.float32).cuda()
            mel, _ = self.diar.preprocessor(input_signal=sig, length=t.tensor([sig.shape[1]]).cuda())
            n = sinistra + CHUNK + LATO
            mel = mel[:, :, scarta:scarta + n]
            stato, p = self.diar.forward_streaming_step(
                processed_signal=mel.transpose(1, 2), processed_signal_length=t.tensor([n]).cuda(),
                streaming_state=stato, total_preds=t.zeros((1, 0, self.n_voci), device=self.diar.device),
                left_offset=sinistra, right_offset=LATO)
        return stato, p[0].float().cpu().numpy()


class Chiamata:
    """Lo stato di una sessione: audio in arrivo, voci sentite, nomi."""

    def __init__(self, call_id: str, modelli: Modelli) -> None:
        self.id = call_id
        self.m = modelli
        self.stato = modelli.stato_nuovo()
        self.audio = np.zeros(0, np.float32)
        self.base = 0            # campione del flusso a cui comincia self.audio
        self.frame = 0           # frame di feature gia' elaborati
        self.voci: dict[int, Voce] = {}
        self.prima: int | None = None
        self.finita_a: float | None = None
        self.passi = 0
        self.tempo = 0.0

    def aggiungi(self, pcm: bytes) -> None:
        x = np.frombuffer(pcm[:len(pcm) // 2 * 2], np.int16).astype(np.float32) / 32768
        self.audio = np.concatenate([self.audio, x])

    def pronto(self) -> bool:
        serve = (self.frame + CHUNK + LATO + BORDO) * HOP
        return self.base + len(self.audio) >= serve

    def avanza(self) -> list[dict]:
        """Un passo; torna i messaggi per l'hub."""
        t0 = time.monotonic()
        sinistra = min(self.m.sinistra, self.frame)
        scarta = min(BORDO, self.frame - sinistra)
        da = (self.frame - sinistra - scarta) * HOP - self.base
        a = (self.frame + CHUNK + LATO + BORDO) * HOP - self.base
        self.stato, p = self.m.passo(self.stato, self.audio[da:a], scarta, sinistra)
        attive = p >= SOGLIA_ATTIVA
        dt = CHUNK * HOP // len(attive)  # campioni per frame di uscita
        inizio = self.frame * HOP
        voci: dict[int, float] = {}
        for n in range(attive.shape[1]):
            if attive[:, n].any():
                voci[n] = round(float(attive[:, n].sum()) * dt / RATE, 2)
                self.voci.setdefault(n, Voce())
        if voci and self.prima is None:
            self.prima = max(voci, key=voci.get)
        sola = attive.sum(1) == 1
        fuori: list[dict] = []
        for n in voci:
            pezzi = [self.audio[inizio - self.base + i * dt: inizio - self.base + (i + 1) * dt]
                     for i in np.flatnonzero(sola & attive[:, n])]
            if pezzi:
                self.voci[n].aggiungi(np.concatenate(pezzi), self.frame)
        self.frame += CHUNK
        fuori.append({"t": round(self.frame * HOP / RATE, 2), "voci": voci})
        for n in voci:
            x = self.voci[n].da_confrontare()
            if x is not None:
                self.confronta(n, x)
                fuori.append({"voce": n, **self.scheda(n)})
        tieni = max(0, (self.frame - self.m.sinistra - BORDO) * HOP - self.base)
        self.audio, self.base = self.audio[tieni:], self.base + tieni
        self.passi += 1
        self.tempo += time.monotonic() - t0
        return fuori

    def confronta(self, n: int, x: np.ndarray) -> None:
        v = self.voci[n]
        v.secondi = len(x) / RATE
        e = self.m.impronta(x)
        v.punteggi = {uid: round(float(e @ imp), 3) for uid, imp in self.m.impronte.items()}
        prima, v.uid = v.uid, scegli(v.punteggi, v.secondi, v.uid)
        if v.uid != prima:
            log.info("%s voce %d: utente %s -> %s, %s con %.1f s", self.id, n, prima, v.uid, v.punteggi, v.secondi)

    def scheda(self, n: int) -> dict:
        """punteggi e secondi: dell'ultimo confronto."""
        v = self.voci[n]
        return {"uid": v.uid, "punteggi": v.punteggi, "secondi": round(v.secondi, 1), "prima": n == self.prima,
                "jarvis": v.uid == JARVIS}


app = FastAPI()
modelli: Modelli | None = None
gpu = ThreadPoolExecutor(1, thread_name_prefix="gpu")
chiamate: dict[str, Chiamata] = {}


@app.on_event("startup")
async def carica() -> None:
    global modelli
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(message)s")
    log.setLevel(logging.INFO)

    def prova() -> Modelli:
        m = Modelli()
        c = Chiamata("riscaldamento", m)
        c.aggiungi((np.random.default_rng(0).normal(0, 500, RATE * 3)).astype(np.int16).tobytes())
        while c.pronto():
            c.avanza()
        m.impronta(np.random.default_rng(0).normal(0, .1, RATE * 2).astype(np.float32))
        return m

    modelli = await asyncio.get_running_loop().run_in_executor(gpu, prova)
    log.info("pronto: impronte %s", sorted(modelli.impronte))


def _pulisci() -> None:
    ora = time.monotonic()
    for k in [k for k, c in chiamate.items() if c.finita_a is not None and ora - c.finita_a > DOPO_FINE_S]:
        chiamate.pop(k, None)


@app.get("/salute")
async def salute() -> dict:
    if modelli is None:
        raise HTTPException(503, "modelli non caricati")
    return {"ok": True, "impronte": sorted(modelli.impronte),
            "chiamate": sum(c.finita_a is None for c in chiamate.values())}


@app.websocket("/chiamate/{call_id}")
async def ascolta(ws: WebSocket, call_id: str) -> None:
    """Dentro: PCM s16le mono 16 kHz. Fuori: {"t", "voci": {n: secondi}} a ogni passo (t = fin dove
    si e' ascoltato, in secondi dall'inizio del flusso) e {"voce", "uid", ...} a ogni confronto."""
    await ws.accept()
    _pulisci()
    viva = chiamate.get(call_id)
    if modelli is None or not re.fullmatch(r"[\w-]{1,64}", call_id) or (viva and viva.finita_a is None) \
            or sum(c.finita_a is None for c in chiamate.values()) >= MAX_CHIAMATE:
        await ws.close(1013, "non disponibile")
        return
    c = chiamate[call_id] = Chiamata(call_id, modelli)
    loop = asyncio.get_running_loop()
    try:
        while True:
            c.aggiungi(await ws.receive_bytes())
            while c.pronto():
                for msg in await loop.run_in_executor(gpu, c.avanza):
                    await ws.send_text(json.dumps(msg))
    except (WebSocketDisconnect, RuntimeError, KeyError):
        pass
    finally:
        c.finita_a = time.monotonic()
        c.audio = np.zeros(0, np.float32)
        for v in c.voci.values():
            v.tutto = v.frase = np.zeros(0, np.float32)
        c.stato = None
        log.info("%s finita: %.0f s, %.1f ms a passo, voci %s", call_id, c.frame * HOP / RATE,
                 1000 * c.tempo / max(1, c.passi), {n: (v.uid, round(v.totale, 1)) for n, v in c.voci.items()})


@app.get("/chiamate/{call_id}/voci/{n}")
async def voce(call_id: str, n: int) -> dict:
    c = chiamate.get(call_id)
    if c is None or n not in c.voci:
        raise HTTPException(404, "voce sconosciuta")
    return c.scheda(n)


def _solo_da_qui(request: Request) -> None:
    if not request.client or not request.client.host.startswith("127."):
        raise HTTPException(403, "solo dall'orchestrator")


@app.delete("/impronte/{uid}")
async def togli_impronta(uid: int, request: Request) -> dict:
    _solo_da_qui(request)
    if modelli is None:
        raise HTTPException(503, "modelli non caricati")
    (IMPRONTE / f"{uid}.npy").unlink(missing_ok=True)
    await asyncio.get_running_loop().run_in_executor(gpu, modelli.leggi_impronte)
    return {"ok": True}


@app.put("/impronte/{uid}")
async def nuova_impronta(uid: int, request: Request) -> dict:
    """Registra una persona: corpo = PCM s16le 16 kHz con le sue frasi in fila. Solo da questo host
    (l'orchestrator): dal resto della tailnet no, un'impronta decide dei permessi."""
    _solo_da_qui(request)
    if modelli is None:
        raise HTTPException(503, "modelli non caricati")
    x = np.frombuffer(await request.body(), np.int16).astype(np.float32) / 32768
    if uid < 0 or len(x) < 10 * RATE:
        raise HTTPException(400, "servono almeno 10 secondi di voce")

    def calcola() -> float:
        pezzi = [p for p in np.array_split(x, math.ceil(len(x) / (3 * RATE))) if np.abs(p).max() > 0.005]
        e = np.array([modelli.impronta(p) for p in pezzi])
        c = e.mean(0)
        c /= np.linalg.norm(c)
        np.save(IMPRONTE / f"{uid}.npy", c)
        modelli.leggi_impronte()
        return float(np.median(e @ c))

    coesione = await asyncio.get_running_loop().run_in_executor(gpu, calcola)
    log.info("impronta %d: %.0f s, coesione %.2f", uid, len(x) / RATE, coesione)
    return {"ok": True, "secondi": round(len(x) / RATE), "coesione": round(coesione, 2)}
