# voci-live

Dice chi sta parlando durante una sessione live (Gemini): separa le voci con Nemotron-3-Diarization in
streaming (un passo ogni 0,24 s) e da' loro un nome confrontandole con le impronte di casa (TitaNet).
Il Voice Live Hub manda l'audio del microfono in parallelo a Gemini; l'orchestrator rilegge da qui chi
e' una voce prima di usare i suoi permessi (`jarvis-orchestrator/live_voices.py`). L'audio non viene mai
scritto.

| Endpoint | |
|---|---|
| `WS /chiamate/{call_id}` | dentro PCM s16le mono 16 kHz, fuori chi parla e i confronti |
| `GET /chiamate/{call_id}/voci/{n}` | chi e' la voce n (anche 2 minuti dopo la fine) |
| `PUT`/`DELETE /impronte/{uid}` | registra o toglie una persona, solo da questo host |
| `GET /salute` | pronto, impronte caricate, chiamate aperte |

Porta 11438, GPU (circa 850 MB di VRAM, 2,4 GB di RAM). Le impronte stanno in `VOCI_IMPRONTE`
(`<user_id>.npy`, la 0 e' la voce di Jarvis) e **non vanno nel repository**: le crea l'orchestrator alla
fine di un enrollment dalla dashboard.

## Accendere e spegnere

- orchestrator: `VOCI_URL=http://localhost:11438` nel `.env` (vuoto = spento);
- hub: `voices_url` in `config.json` (vuoto = spento), `voices_on_glasses` per gli occhiali.

Spento, o se cade a meta' sessione, la sessione va avanti con i permessi di chi l'ha aperta.

## Ambiente

Python 3.12, `torch` 2.11.0 (cu128), `nemo_toolkit[asr]` 3.0.0, `transformers` 4.57.6, `numpy` 2.4.3,
`fastapi`, `uvicorn`, `websockets`. Attenzione: la 3.0.0 di PyPI non carica Nemotron (manca `rope`),
serve quella compilata dal main di NeMo. I modelli si scaricano una volta da Hugging Face, poi la unit
gira offline (`voci-live.service`).

Prove senza GPU: `python -m unittest prova_scegli`.
