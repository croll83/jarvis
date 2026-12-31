"""Banco OTA in QEMU (gira dentro l'immagine espressif/idf, lo lancia run.sh).

Un solo avvio dell'emulatore percorre tutti i casi; ogni passo aspetta il comportamento
atteso e fallisce se compare altro.
"""
import hashlib
import http.server
import os
import subprocess
import sys
import threading
import time
from urllib.parse import parse_qs, urlparse

OUT = sys.argv[1]
IDF = os.environ["IDF_PATH"]


def read(name):
    with open(f"{OUT}/{name}", "rb") as f:
        return f.read()


files = {f"/{v}.bin": read(f"{v}.bin") for v in ("v2", "v3", "v4", "other")}
files["/cut.bin"] = files["/v2.bin"]


def ota(name, sha=None):
    data = files[f"/{name}.bin"]
    return f"ota /{name}.bin {sha or hashlib.sha256(data).hexdigest()} {len(data)}"


# (caso, ordine da dare, versione attesa dopo, errore atteso, risposta mentre si aspetta)
STEPS = [
    ("sha256 sbagliato: rifiutato",             ota("v2", "0" * 64), "v1", "sha256_mismatch", "wait"),
    ("firmware di un altro progetto: rifiutato", ota("other"),       "v1", "not_an_atom_firmware", "wait"),
    ("download interrotto: rifiutato",          ota("cut"),          "v1", "download_interrupted", "wait"),
    ("aggiornamento buono v1 -> v2",            ota("v2"),           "v2", "", "confirm"),
    ("riavvio dopo la conferma: resta v2",      "reboot",            "v2", "", "confirm"),
    ("v3 mai confermata: torna v2",             ota("v3"),           "v2", "", "wait"),
    ("v4 va in crash: torna v2",                ota("v4"),           "v2", "", "crash-v4"),
]
step, sent, seen, boots, t0 = -1, False, set(), 0, time.time()
done, failed = threading.Event(), []


def decide(version, state, err):
    """Un passo e' finito quando il device, dopo l'ordine, si ripresenta come previsto."""
    global step, sent, seen, boot_mark
    if step < 0:
        if version != "v1":
            failed.append(f"primo avvio con {version}")
            done.set()
        step = 0
    if step < len(STEPS):
        name, order, want, want_err, reply = STEPS[step]
        if not sent:
            sent, seen, boot_mark = True, {version}, boots
            return order
        seen.add(version)
        if want_err:
            finished = state == 3
            good = version == want and err == want_err
        else:
            target = order[5:7] if order.startswith("ota") else want
            finished = boots > boot_mark and version == want and target in seen
            good = finished
            if state == 3:
                finished = True
        if not finished:
            if reply == "crash-v4":
                return "crash" if version == "v4" else "wait"
            return reply
        print(f"[{time.time() - t0:5.1f}s] {'OK  ' if good else 'FAIL'} {name}  (ora {version}, err={err or '-'})", flush=True)
        if not good:
            failed.append(name)
            done.set()
        step, sent = step + 1, False
        if step == len(STEPS):
            done.set()
    return "confirm" if version == "v2" else "wait"


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        url = urlparse(self.path)
        if url.path == "/hello":
            q = parse_qs(url.query)
            body = decide(q["v"][0], int(q["state"][0]), q.get("err", [""])[0]).encode()
        else:
            body = files[url.path]
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body[:len(body) // 2] if url.path == "/cut.bin" else body)


server = http.server.ThreadingHTTPServer(("127.0.0.1", 8200), Handler)
threading.Thread(target=server.serve_forever, daemon=True).start()

flash = bytearray(b"\xff" * 0x800000)
for off, name in ((0x0, "bootloader.bin"), (0x8000, "partition-table.bin"),
                  (0x10000, "ota_data_initial.bin"), (0x12000, "jcfg.bin"), (0x20000, "v1.bin")):
    data = read(name)
    flash[off:off + len(data)] = data
with open(f"{OUT}/flash.bin", "wb") as f:
    f.write(flash)

qemu = subprocess.Popen(
    ["qemu-system-xtensa", "-M", "esp32s3", "-nographic",
     "-drive", f"file={OUT}/flash.bin,if=mtd,format=raw",
     "-global", "driver=timer.esp32s3.timg,property=wdt_disable,value=true",
     "-nic", "user,model=open_eth"],
    stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")


def console():
    global boots
    with open(f"{OUT}/console.log", "w") as log:
        for line in qemu.stdout:
            log.write(line)
            log.flush()
            if "Running " in line and "OTA" in line:
                boots += 1


threading.Thread(target=console, daemon=True).start()
ok = done.wait(80) and not failed
qemu.kill()
if not ok:
    print("FALLITO:", failed or f"fermo al passo {step}: {STEPS[max(step, 0)][0]}")
    print("".join(open(f"{OUT}/console.log").readlines()[-40:]))
sys.exit(0 if ok else 1)
