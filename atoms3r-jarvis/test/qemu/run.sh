#!/bin/bash
# Prova OTA e rollback in QEMU con i componenti veri. Uso: test/qemu/run.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
mkdir -p test/qemu/build/ccache
docker run --rm -i -u "$(id -u):$(id -g)" -e HOME=/tmp -e IDF_CCACHE_ENABLE=1 \
    -e CCACHE_DIR=/project/test/qemu/build/ccache -v "$PWD:/project" -w /project/test/qemu \
    espressif/idf:v5.5.2 bash -s <<'IN'
set -euo pipefail
out=build/out; mkdir -p $out
build() {  # nome-file versione progetto: una cartella ciascuno, cosi' vanno in parallelo
    if TEST_VER=$2 TEST_PROJECT=$3 idf.py -B build/$1 -DSDKCONFIG=build/$1.sdkconfig build > $out/build-$1.log 2>&1
    then cp build/$1/$3.bin $out/$1.bin
    else tail -30 $out/build-$1.log; return 1; fi
}
build v1 v1 jarvis_atoms3r          # la prima riempie la ccache per le altre
pids=()
for v in v2 v3 v4; do build $v $v jarvis_atoms3r & pids+=($!); done
build other v9 other_project & pids+=($!)
for p in "${pids[@]}"; do wait $p; done
cp build/v1/bootloader/bootloader.bin build/v1/partition_table/partition-table.bin build/v1/ota_data_initial.bin $out/
printf 'key,type,encoding,value\nhouse,namespace,,\nssid,data,string,test\npassword,data,string,test\nhost,data,string,10.0.2.2\nport,data,u16,8200\n' > $out/jcfg.csv
python $IDF_PATH/components/nvs_flash/nvs_partition_generator/nvs_partition_gen.py generate $out/jcfg.csv $out/jcfg.bin 0x6000 > /dev/null
echo "build pronte, avvio QEMU"
python run.py $out
IN
