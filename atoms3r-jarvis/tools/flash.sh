#!/bin/bash
# Flash USB di un AtomS3R (macOS o Linux). Uso: ./flash.sh <casa> [porta]
# Non cancella le impostazioni utente (DND, rotazione dello schermo).
set -euo pipefail
cd "$(dirname "$0")"

HOUSE=${1:-}
if [ -z "$HOUSE" ] || [ ! -f "jcfg-$HOUSE.bin" ]; then
    echo "Uso: $0 <casa> [porta]   case disponibili: $(ls jcfg-*.bin | sed 's/jcfg-//; s/\.bin//' | xargs)"
    exit 1
fi

PORT=${2:-$(ls /dev/cu.usbmodem* /dev/ttyACM* 2>/dev/null | head -1 || true)}
[ -n "$PORT" ] || { echo "Nessun Atom trovato. Collegalo via USB-C (cavo dati); se non compare, tieni premuto il
tasto reset laterale ~3 s finche' si accende il LED verde, poi riprova."; exit 1; }

if command -v esptool >/dev/null; then ESPTOOL=(esptool)
elif command -v esptool.py >/dev/null; then ESPTOOL=(esptool.py)
elif command -v uvx >/dev/null; then ESPTOOL=(uvx --from "esptool<5" esptool.py)
else
    [ -d .venv ] || python3 -m venv .venv
    .venv/bin/python -m esptool version >/dev/null 2>&1 || .venv/bin/pip install -q "esptool<5"
    ESPTOOL=(.venv/bin/python -m esptool)
fi

echo "Flash per '$HOUSE' su $PORT"
"${ESPTOOL[@]}" --chip esp32s3 --port "$PORT" write_flash \
    --flash_mode dio --flash_freq 80m --flash_size 8MB \
    0x0     bootloader.bin \
    0x8000  partition-table.bin \
    0x10000 ota_data_initial.bin \
    0x12000 "jcfg-$HOUSE.bin" \
    0x20000 jarvis_atoms3r.bin
echo "Fatto: l'Atom si riavvia da solo (se resta spento, premi il tasto reset laterale)."
