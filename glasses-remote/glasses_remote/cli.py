"""Gestione da riga di comando, utile con il telefono offline.

    python -m glasses_remote.cli [--data DIR] list
    python -m glasses_remote.cli [--data DIR] revoke <device_id>
    python -m glasses_remote.cli [--data DIR] disable
    python -m glasses_remote.cli [--data DIR] enable

Nel container: `docker compose exec glasses-remote python -m glasses_remote.cli list`.
Il servizio acceso vede le modifiche subito (rilegge devices.json quando cambia).
Le chiavi non vengono mai stampate.
"""

from __future__ import annotations

import argparse
import os
import sys
import time

from .store import PhoneStore, Store


def _fmt(ms: int | None) -> str:
    if not ms:
        return "-"
    return time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(ms / 1000))


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="glasses_remote.cli")
    p.add_argument("--data", default=os.environ.get("DATA_DIR", "data"),
                   help="cartella dei dati (default: $DATA_DIR o ./data)")
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("list", help="dispositivi abbinati, anche revocati")
    rv = sub.add_parser("revoke", help="revoca un dispositivo")
    rv.add_argument("device_id")
    sub.add_parser("disable", help="spegne il telecomando (risposta 'disabled')")
    sub.add_parser("enable", help="riaccende il telecomando")
    args = p.parse_args(argv)

    store = Store(args.data)
    if args.cmd == "list":
        print(f"telecomando: {'attivo' if store.enabled else 'SPENTO'}")
        ph = PhoneStore(args.data)
        if ph.fid:
            print(f"telefono: registrato (app {ph.app or '?'}, aggiornato {_fmt(ph.updated)}), "
                  f"telecomando sul telefono {'attivo' if ph.remote_on else 'spento'}")
        else:
            print("telefono: nessuna registrazione FCM")
        devs = store.list_devices(include_revoked=True)
        if not devs:
            print("nessun dispositivo abbinato")
        for d in devs:
            stato = f"revocato {_fmt(d['revoked'])}" if d.get("revoked") else "attivo"
            print(f"{d['device_id']}  {d['name']!r}  creato {_fmt(d['created'])}  "
                  f"ultimo uso {_fmt(d['last_used'])}  {stato}")
        return 0
    if args.cmd == "revoke":
        if store.revoke(args.device_id):
            print("revocato")
            return 0
        print("dispositivo inesistente o già revocato", file=sys.stderr)
        return 1
    if args.cmd in ("disable", "enable"):
        store.set_enabled(args.cmd == "enable")
        print("telecomando " + ("attivo" if args.cmd == "enable" else "spento"))
        return 0
    return 2


if __name__ == "__main__":
    sys.exit(main())
