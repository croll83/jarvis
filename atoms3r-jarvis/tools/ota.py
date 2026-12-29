#!/usr/bin/env python3
"""Aggiorna gli AtomS3R di una casa via WiFi, passando dal wakeword-server.

  tools/ota.py wagmi                     elenca gli Atom collegati e la loro versione
  tools/ota.py wagmi Casa                aggiorna uno (nome o device_id)
  tools/ota.py wagmi all                 aggiorna tutti, uno alla volta
  tools/ota.py wagmi all --bin FILE      immagine diversa da build/jarvis_atoms3r.bin

Se il nuovo firmware non si ricollega al server entro 3 minuti l'Atom torna da solo al
precedente. Al primo errore ci si ferma, senza toccare gli altri.
"""
import argparse
import json
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DOWNLOAD_TIMEOUT_S = 180
RECONNECT_TIMEOUT_S = 270   # rollback dopo 180 s, piu' riavvio e riconnessione


def load_house(name):
    path = ROOT / "houses" / f"{name}.env"
    if not path.is_file():
        sys.exit(f"Manca {path}")
    lines = (l.strip() for l in path.read_text().splitlines())
    return dict(l.split("=", 1) for l in lines if l and not l.startswith("#"))


def call(house, path, data=None):
    req = urllib.request.Request(house["OTA_URL"] + path, data=data, headers={
        "Authorization": f"Bearer {house['API_TOKEN']}", "Content-Type": "application/octet-stream"})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return json.load(r)
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"{e.code}: {json.load(e).get('detail')}") from None


def atoms(house):
    return {d["device_id"]: d for d in call(house, "/api/devices") if d["device_type"] == "AtomS3R"}


def room(house, device_id):
    try:
        return call(house, f"/device_config?device_id={device_id}").get("friendly_name") or "?"
    except Exception:
        return "?"


def update(house, device_id, image):
    info = call(house, f"/api/ota/{device_id}", image)
    old, new = info["from"], info["to"]
    print(f"  {old} -> {new}", flush=True)

    deadline, last, left = time.time() + DOWNLOAD_TIMEOUT_S, None, False
    while time.time() < deadline:
        time.sleep(1)
        dev = atoms(house).get(device_id)
        ota = (dev or {}).get("ota")
        if ota is None:            # connessione caduta o gia' nuova: si e' riavviato
            left = True
            break
        if ota != last:
            last = ota
            print(f"  {ota['status']} {ota['detail'] or ''}".rstrip(), flush=True)
        if ota["status"] in ("error", "busy"):
            return False
    if not left:
        print("  nessun riavvio: aggiornamento non riuscito")
        return False

    # Con la vecchia versione prima del "rebooting" e' solo il WebSocket che si e' riaperto
    # durante il download: si continua ad aspettare
    rebooted = last is not None and last["status"] == "rebooting"
    deadline, current = time.time() + RECONNECT_TIMEOUT_S, None
    while time.time() < deadline:
        dev = atoms(house).get(device_id)
        current = dev["firmware"] if dev and dev["firmware"] != "unknown" else None
        if current == new:
            print(f"  ok, collegato con la {new}")
            return True
        if current and rebooted:
            break
        time.sleep(2)
    print(f"  tornato alla {current}: la {new} non si e' confermata" if current
          else "  non si e' ricollegato: controllare il device")
    return False


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("house")
    ap.add_argument("target", nargs="?", help="nome della stanza, device_id o 'all'")
    ap.add_argument("--bin", type=Path, default=ROOT / "build" / "jarvis_atoms3r.bin")
    args = ap.parse_args()

    house = load_house(args.house)
    devices = {i: (room(house, i), d) for i, d in atoms(house).items()}
    if not args.target:
        for i, (name, d) in devices.items():
            print(f"{name:14} {i}  {d['firmware']:12} {d['state']:10} "
                  f"{'OTA' if d.get('ota_capable') else 'solo USB'}")
        return
    chosen = [i for i, (name, _) in devices.items()
              if args.target == "all" or args.target.lower() in (name.lower(), i.lower())]
    if not chosen:
        sys.exit(f"'{args.target}' non e' collegato")

    image = args.bin.read_bytes()
    for i in chosen:
        print(f"{devices[i][0]} ({i})", flush=True)
        try:
            ok = update(house, i, image)
        except RuntimeError as e:
            print(f"  rifiutato: {e}")
            ok = False
        if not ok:
            sys.exit(1)


if __name__ == "__main__":
    main()
