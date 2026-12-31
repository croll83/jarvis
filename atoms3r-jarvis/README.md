# JARVIS AtomS3R - Wake Word Device

Firmware ESP-IDF per M5Stack AtomS3R che funge da dispositivo di input vocale per JARVIS.

## Features

- **Wake word**: rilevata dal wakeword-server, che riceve lo stream Opus continuo del microfono
- **Aggiornamento via WiFi** con rollback automatico (vedi "Build e flash")
- **Streaming Audio con VAD**: Invia audio in tempo reale, termina automaticamente quando rileva silenzio
- **Display TFT 128x128**: Mostra stato, ora e temperatura
- **DND Mode**: Click sul bottone (GPIO0) per attivare/disattivare "Do Not Disturb"
- **Integrazione Home Assistant**: Mostra temperatura della stanza

## Hardware

- **M5Stack AtomS3R** (ESP32-S3-PICO-1-N8R8)
  - ESP32-S3 + 8MB Flash OPI + 8MB PSRAM OPI
  - Display TFT 128x128 ST7789
  - Microfono PDM integrato (GPIO1 CLK, GPIO2 DATA)
  - Bottone integrato (GPIO0)

### Pinout

| Periferica | Pin ESP32-S3 | Note |
|------------|--------------|------|
| LCD SCK | 17 | Clock display |
| LCD MOSI | 21 | Dati display |
| LCD DC | 33 | Data/Command |
| LCD RST | 34 | Reset |
| LCD CS | 15 | Chip Select |
| MIC DATA | 2 | I2S Microphone |
| MIC CLK | 1 | I2S Clock |
| SCREEN BTN | 0 | Bottone sotto il display |

## Layout partizioni (8MB)

```
nvs      24KB  impostazioni utente (DND, rotazione dello schermo)
otadata   8KB  slot da avviare
jcfg     24KB  WiFi, wakeword-server e token della casa (scritta solo via USB)
ota_0     3MB  firmware
ota_1     3MB  firmware (l'OTA scrive nello slot che non è in uso)
```

Il firmware non contiene credenziali: lo stesso binario va bene per tutte le case.

## Build e flash

Serve solo Docker (immagine `espressif/idf:v5.5.2`).

1. Copia `houses/example.env.example` in `houses/<casa>.env` (gitignorato) e compilalo.
2. `tools/build.sh` crea `dist/<versione>/` con il firmware, una `jcfg-<casa>.bin` per casa e `flash.sh`.
   Quella cartella contiene password WiFi e token: non va pubblicata.

La versione è `PROJECT_VER` in `CMakeLists.txt`: va alzata a ogni rilascio.

### Via USB

Obbligatorio la prima volta (dalla 5.3 in giù cambiano partizioni e bootloader) e quando cambiano WiFi,
indirizzo del server o token.

```bash
cd dist/<versione> && ./flash.sh wagmi          # macOS o Linux, la porta la trova da solo
```

### Via WiFi (OTA)

Dalla 5.4.0, passando dal wakeword-server della casa (`OTA_URL`):

```bash
tools/ota.py wagmi            # elenco degli Atom e versione
tools/ota.py wagmi Casa       # ne aggiorna uno
tools/ota.py wagmi all        # tutti, uno alla volta; si ferma al primo errore
```

L'Atom accetta solo a riposo, scarica l'immagine dal wakeword-server, ne controlla lo SHA-256, la scrive
nello slot libero e riavvia. Il nuovo firmware è confermato quando il server risponde al suo hello: se non
succede entro 3 minuti, o se va in crash prima, si torna da soli al precedente.

### Test

```bash
test/host/run_tests.sh        # logica pura
test/qemu/run.sh              # OTA e rollback in QEMU, con i componenti veri
```

## Utilizzo

1. **Accensione**: Il device si connette al WiFi e mostra ora/temperatura
2. **Attivazione**: Dì "Jarvis" per attivare l'ascolto
3. **Comando**: Parla normalmente, il device invia l'audio in streaming
4. **Fine**: Quando smetti di parlare (~1s di silenzio), l'audio viene processato
5. **Risposta**: Il display mostra "Speaking..." mentre JARVIS risponde

### Stati del Display

| Stato | Visualizzazione |
|-------|-----------------|
| IDLE | Ora + Temperatura |
| LISTENING | Icona microfono + animazione onde |
| PROCESSING | Icona microfono + "Processing..." |
| BUSY | Icona megafono + "Speaking..." |
| DND | Come IDLE ma con bordo rosso |

### DND Mode (Do Not Disturb)

- **Attivazione**: Premi il bottone (GPIO0) sotto il display
- **Effetto**: Il wake word viene ignorato, bordo rosso sul display
- **Disattivazione**: Premi di nuovo il bottone

## Configurazione per stanza

Il `device_id` è il MAC address; nome, casa, sensibilità e volume si impostano nella dashboard
dell'orchestrator e arrivano al device via WebSocket.

## Integrazione con Orchestrator

### Endpoint Utilizzati

| Funzione | Endpoint | Metodo |
|----------|----------|--------|
| Streaming audio | `/voice_stream` | POST (chunked) |
| Polling stato | `/device_status?room={room}` | GET |
| Notifica DND | `/device_status` | POST |
| Temperatura | `/room_temperature/{room}` | GET |

### Flow Audio

```
AtomS3R → (streaming audio) → Orchestrator
    ↓
Orchestrator → RNNoise (denoise)
    ↓
Orchestrator → Faster-Whisper (STT)
    ↓
Orchestrator → Resemblyzer (speaker ID)
    ↓
Orchestrator → LLM + azioni
```

## Troubleshooting

- **"NO CONFIG (USB)" sul display**: manca la partizione `jcfg`, rifare il flash con `flash.sh`.
- **"Waiting WiFi..."**: rete non raggiungibile; l'Atom riprova da solo, anche dopo ore. Se SSID o password
  sono cambiati serve un flash USB con il nuovo `houses/<casa>.env`.
- **La porta USB non compare**: cavo solo di ricarica, oppure tenere premuto il reset laterale per ~3 s
  finché si accende il LED verde (modalità download).
