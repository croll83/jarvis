#!/bin/bash
# Compila il firmware e prepara dist/<versione>/ con tutto quello che serve al flash USB.
# Serve solo Docker (immagine espressif/idf). Uso: tools/build.sh
set -euo pipefail
cd "$(dirname "$0")/.."

IDF_IMAGE=espressif/idf:v5.5.2
idf() { docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -v "$PWD:/project" -w /project "$IDF_IMAGE" "$@"; }

# sdkconfig e' sempre rigenerato dai defaults: nessuna impostazione locale nascosta
rm -f sdkconfig
idf idf.py build

VERSION=$(sed -n 's/^set(PROJECT_VER "\(.*\)")/\1/p' CMakeLists.txt)
OUT="dist/$VERSION"
rm -rf "$OUT"
(umask 077; mkdir -p "$OUT")   # le jcfg contengono WiFi e token
cp build/bootloader/bootloader.bin build/partition_table/partition-table.bin \
   build/ota_data_initial.bin build/jarvis_atoms3r.bin tools/flash.sh "$OUT/"

# Una partizione jcfg per casa
for env in houses/*.env; do
    [ -f "$env" ] || { echo "Nessun houses/<casa>.env: solo il firmware, niente flash USB"; break; }
    house=$(basename "$env" .env)
    get() { sed -n "s/^$1=//p" "$env"; }
    {
        echo "key,type,encoding,value"
        echo "house,namespace,,"
        echo "ssid,data,string,\"$(get WIFI_SSID)\""
        echo "password,data,string,\"$(get WIFI_PASSWORD)\""
        echo "host,data,string,\"$(get SERVER_HOST)\""
        echo "port,data,u16,$(get SERVER_PORT)"
        echo "token,data,string,\"$(get API_TOKEN)\""
    } > "$OUT/jcfg.csv"
    idf python /opt/esp/idf/components/nvs_flash/nvs_partition_generator/nvs_partition_gen.py \
        generate "$OUT/jcfg.csv" "$OUT/jcfg-$house.bin" 0x6000 > /dev/null
    rm "$OUT/jcfg.csv"

    # L'immagine OTA va a tutte le case: non deve contenere la password di nessuna
    for secret in "$(get WIFI_PASSWORD)" "$(get API_TOKEN)"; do
        if [ -n "$secret" ] && grep -qaF -- "$secret" build/jarvis_atoms3r.bin; then
            echo "ERRORE: credenziali di $house dentro il binario"; exit 1
        fi
    done
done

echo; echo "Pronto: $OUT"; ls -l "$OUT"
