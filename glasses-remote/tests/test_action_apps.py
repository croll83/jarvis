"""Web App a un'icona per azione (/chiedi/, /live/, /stop/) e idempotenza con `once`."""

import asyncio
import json
import re
import secrets
from pathlib import Path
from urllib.parse import urljoin

import pytest
from conftest import HOST, PhoneSim, add_device, register_phone, send_cmd, signed_headers

from glasses_remote import auth
from glasses_remote.app import ACTION_APPS, STATIC_FILES

ROOT = Path(__file__).resolve().parent.parent


async def send_body(client, device_id, key, obj, **kw):
    body = json.dumps(obj, separators=(",", ":")).encode()
    return await client.post("/api/v1/cmd", data=body,
                             headers=signed_headers(device_id, key, body, **kw))


def new_once():
    return auth.b64u(secrets.token_bytes(16))


# ---- pagine, manifest, icone ---------------------------------------------------------
@pytest.mark.parametrize("folder,cmd", sorted(ACTION_APPS.items()))
async def test_action_app_served(pub, folder, cmd):
    r = await pub.get(f"/{folder}/", headers={"Host": HOST})
    assert r.status == 200 and r.headers["Content-Type"].startswith("text/html")
    assert r.headers["Cache-Control"] == "max-age=300"
    html = await r.text()
    assert f'<body data-cmd="{cmd}">' in html
    assert 'name="mrbd-web-app-capable" content="yes"' in html
    # script e stile condivisi, percorsi assoluti (stessa origine, stessa chiave)
    assert re.search(r'<script src="/app\.js\?v=[0-9.]+" defer></script>', html)
    assert 'href="/style.css"' in html
    for el in ("status", "retry", "pair", "code"):
        assert f'id="{el}"' in html
    # senza la barra finale non è una cartella: lista chiusa
    assert (await pub.get(f"/{folder}", headers={"Host": HOST})).status == 404
    assert (await pub.get(f"/{folder}/index.html", headers={"Host": HOST})).status == 404


@pytest.mark.parametrize("folder", sorted(ACTION_APPS))
async def test_action_app_manifest_and_icon(pub, folder):
    launch = f"https://{HOST}/{folder}/"
    # il manifest sta in .well-known accanto alla cartella dell'URL di lancio (doc app-icons)
    murl = urljoin(launch, ".well-known/meta-wearables-manifest.json")
    path = murl.removeprefix(f"https://{HOST}")
    r = await pub.get(path, headers={"Host": HOST})
    assert r.status == 200
    assert r.headers["Content-Type"] == "application/json; charset=utf-8"
    raw = await r.read()
    assert len(raw) <= 64 * 1024
    m = json.loads(raw)
    assert m["version"] == 1
    assert 0 < len(m["name"].strip()) <= 100 and m["name"] != "Jarvis"
    assert len(m.get("description", "")) <= 500
    ap = m["appearance"]
    assert re.fullmatch(r"#[0-9A-Fa-f]{6}", ap["theme_color"])
    assert ap["icon"]["type"] == "monochrome"
    # l'icona si risolve rispetto all'URL del manifest
    icon = urljoin(murl, ap["icon"]["src"]).removeprefix(f"https://{HOST}")
    assert icon == f"/{folder}/icon.svg"
    r = await pub.get(icon, headers={"Host": HOST})
    assert r.status == 200 and r.headers["Content-Type"] == "image/svg+xml"
    assert (await r.text()).startswith("<svg ")


async def test_action_apps_have_distinct_names_and_icons(remote):
    names, icons = set(), set()
    for folder in ACTION_APPS:
        body, _ = remote.static[f"/{folder}/.well-known/meta-wearables-manifest.json"]
        names.add(json.loads(body)["name"])
        icons.add(remote.static[f"/{folder}/icon.svg"][0])
    assert len(names) == len(icons) == len(ACTION_APPS)


def test_every_web_file_is_listed():
    """Ogni file di web/ è servito (e nient'altro): niente file dimenticati fuori dalla lista."""
    on_disk = {p.relative_to(ROOT / "web").as_posix()
               for p in (ROOT / "web").rglob("*") if p.is_file()}
    assert on_disk == {name for name, _ in STATIC_FILES.values()}


def check_web_app_size(remote):
    """Quello che scarica un'apertura: pagina, script, stile, manifest e icona."""
    for prefix in ["/", *(f"/{f}/" for f in ACTION_APPS)]:
        paths = [prefix, "/app.js", "/style.css", f"{prefix}icon.svg",
                 f"{prefix}.well-known/meta-wearables-manifest.json"]
        assert sum(len(remote.companion_script if prefix == "/" and p == "/app.js"
                       and remote.companion_script else remote.static[p][0]) for p in paths) < 18 * 1024, prefix


async def test_each_web_app_is_small(remote):
    check_web_app_size(remote)


def _waf_get_paths(text):
    m = re.search(r'http\.request\.method eq "GET" and http\.request\.uri\.path in \{([^}]*)\}',
                  text)
    assert m, "espressione WAF non trovata"
    return set(re.findall(r'"([^"]+)"', m.group(1)))


def test_readme_waf_allowlist_matches_static_files():
    """L'espressione WAF del README elenca esattamente i GET serviti."""
    readme = (ROOT / "README.md").read_text()
    assert _waf_get_paths(readme) == set(STATIC_FILES)


# ---- once: una sola esecuzione per intenzione -----------------------------------------
async def test_once_duplicate_not_forwarded(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    await register_phone(phone_client)
    sim = PhoneSim(phone_client, fake_fcm)
    once = new_once()
    r1 = await (await send_body(pub, did, key, {"cmd": "live", "once": once})).json()
    assert r1["ok"] is True and r1["result"] == "started" and "dup" not in r1
    # stessa intenzione, firma e nonce nuovi, subito (senza il limite di 2 s)
    r2 = await (await send_body(pub, did, key, {"cmd": "live", "once": once})).json()
    assert r2["ok"] is True and r2["result"] == "started" and r2["dup"] is True
    assert r2["state"]["phone"] == "registered"
    await asyncio.sleep(0.05)
    assert len(fake_fcm.messages) == 1 and sim.keep == [True]


async def test_once_in_flight_duplicate_waits(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm, delay=0.2)
    once = new_once()
    a, b = await asyncio.gather(
        send_body(pub, did, key, {"cmd": "ask", "once": once}),
        send_body(pub, did, key, {"cmd": "ask", "once": once}))
    ra, rb = await a.json(), await b.json()
    assert ra["ok"] is True and rb["ok"] is True
    assert sorted(bool(x.get("dup")) for x in (ra, rb)) == [False, True]
    assert len(fake_fcm.messages) == 1


async def test_once_keeps_failure(pub, remote, phone_client, fake_fcm):
    """Anche un rifiuto del telefono vale per l'intenzione: niente secondo invio."""
    did, key = add_device(remote)
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm, ack={"ok": False, "reason": "busy"})
    once = new_once()
    for _ in range(2):
        r = await (await send_body(pub, did, key, {"cmd": "live", "once": once})).json()
        assert r["ok"] is False and r["reason"] == "busy"
    assert len(fake_fcm.messages) == 1


async def test_once_rate_is_not_remembered(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm)
    assert (await (await send_cmd(pub, did, key, "ask")).json())["ok"] is True
    once = new_once()
    r = await (await send_body(pub, did, key, {"cmd": "live", "once": once})).json()
    assert r["reason"] == "rate"
    # "rate" non ha fatto nulla: la stessa intenzione si ripete e arriva al telefono
    remote.dev_cmd.interval = 0
    r = await (await send_body(pub, did, key, {"cmd": "live", "once": once})).json()
    assert r["ok"] is True and "dup" not in r
    assert len(fake_fcm.messages) == 2


async def test_new_once_is_a_new_command(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    remote.dev_cmd.interval = 0
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm)
    for _ in range(2):
        r = await (await send_body(pub, did, key, {"cmd": "live", "once": new_once()})).json()
        assert r["ok"] is True and "dup" not in r
    assert len(fake_fcm.messages) == 2


async def test_once_is_per_device(pub, remote, phone_client, fake_fcm):
    d1, k1 = add_device(remote)
    d2, k2 = add_device(remote, "altro")
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm)
    once = new_once()
    assert "dup" not in await (await send_body(pub, d1, k1, {"cmd": "ask", "once": once})).json()
    assert "dup" not in await (await send_body(pub, d2, k2, {"cmd": "ask", "once": once})).json()
    assert len(fake_fcm.messages) == 2


async def test_once_with_stop(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm, ack={"ok": True, "result": "stopped"})
    once = new_once()
    r1 = await (await send_body(pub, did, key, {"cmd": "stop", "once": once})).json()
    r2 = await (await send_body(pub, did, key, {"cmd": "stop", "once": once})).json()
    assert r1["result"] == r2["result"] == "stopped" and r2["dup"] is True
    assert len(fake_fcm.messages) == 1


@pytest.mark.parametrize("body", [
    {"cmd": "status", "once": "A" * 22},
    {"cmd": "live", "once": "corto"},
    {"cmd": "live", "once": 12345},
    {"cmd": "live", "once": None},
    {"cmd": "live", "once": "A" * 22, "x": 1},
    {"once": "A" * 22},
])
async def test_once_malformed(pub, remote, body):
    did, key = add_device(remote)
    r = await send_body(pub, did, key, body)
    assert r.status == 400 and (await r.json()) == {"err": "bad_request"}


async def test_once_expires(pub, remote, phone_client, fake_fcm):
    did, key = add_device(remote)
    remote.dev_cmd.interval = 0
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm)
    t = [0.0]
    remote.once.clock = lambda: t[0]
    once = new_once()
    await send_body(pub, did, key, {"cmd": "ask", "once": once})
    t[0] += auth.ONCE_TTL_S + 1
    r = await (await send_body(pub, did, key, {"cmd": "ask", "once": once})).json()
    assert r["ok"] is True and "dup" not in r
    assert len(fake_fcm.messages) == 2
    remote.prune()
    assert len(remote.once) == 1


async def test_once_needs_valid_signature(pub, remote, phone_client, fake_fcm):
    """Un doppione non scavalca firma e nonce: il replay della stessa richiesta è 401."""
    did, key = add_device(remote)
    await register_phone(phone_client)
    PhoneSim(phone_client, fake_fcm)
    body = json.dumps({"cmd": "live", "once": new_once()}, separators=(",", ":")).encode()
    h = signed_headers(did, key, body)
    assert (await pub.post("/api/v1/cmd", data=body, headers=h)).status == 200
    assert (await pub.post("/api/v1/cmd", data=body, headers=h)).status == 401
    assert len(fake_fcm.messages) == 1


async def test_script_version_same_on_every_page(pub):
    """`?v=` cambia a ogni versione della pagina: Cloudflare tiene /app.js in cache per ore
    (chiave con la query), e una pagina nuova con lo script vecchio non deve capitare."""
    versions = set()
    for prefix in ["/", *(f"/{f}/" for f in ACTION_APPS)]:
        html = await (await pub.get(prefix, headers={"Host": HOST})).text()
        versions.update(re.findall(r'src="/app\.js\?v=([0-9.]+)"', html))
    assert len(versions) == 1
    r = await pub.get(f"/app.js?v={versions.pop()}", headers={"Host": HOST})
    assert r.status == 200 and "javascript" in r.headers["Content-Type"]


async def test_companion_link_only_on_home(tmp_path, aiohttp_client):
    from glasses_remote.app import Config, Remote, build_public_app

    env = {"PUBLIC_HOST": HOST, "PHONE_TOKEN": secrets.token_hex(32),
           "DATA_DIR": str(tmp_path), "COMPANION_HOST": "display.example.org"}
    remote = Remote(Config.from_env(env))
    try:
        check_web_app_size(remote)
        client = await aiohttp_client(build_public_app(remote))
        for path in ["/", *(f"/{folder}/" for folder in ACTION_APPS)]:
            response = await client.get(path, headers={"Host": HOST})
            html = await response.text()
            if path == "/":
                assert '<button id="companion">Companion</button>' in html
                assert '/app.js?companion=1&v=' in html
                js = await client.get("/app.js?companion=1", headers={"Host": HOST})
                assert "companion.launch" in await js.text()
            else:
                assert "companion" not in html
    finally:
        await remote.fcm.close()


async def test_companion_link_optional(remote):
    assert b'id="companion"' not in remote.static["/"][0]


def test_companion_rejects_non_host():
    from glasses_remote.app import Config

    with pytest.raises(SystemExit, match="COMPANION_HOST"):
        Config.from_env({"PUBLIC_HOST": HOST, "PHONE_TOKEN": secrets.token_hex(32),
                         "COMPANION_HOST": 'display.example.org/" onclick="alert(1)'})


async def test_companion_relay_requires_signature_and_limits_destination(pub, remote, monkeypatch):
    from aiohttp import ClientSession

    remote.cfg.companion_host = "display.example.org"
    device, key = add_device(remote)
    token = auth.b64u(secrets.token_bytes(32))
    calls = []

    class Reply:
        status = 200

        async def __aenter__(self):
            return self

        async def __aexit__(self, *exc):
            pass

        async def text(self):
            return token

    def fake_post(self, url, *, data, headers, allow_redirects):
        assert not allow_redirects
        calls.append((url, data, headers))
        reply = Reply()
        if url.endswith("/open"):
            reply.status = 401
        return reply

    monkeypatch.setattr(ClientSession, "post", fake_post)
    pair = {"pair": "12345678"}
    assert (await send_cmd(pub, device, secrets.token_bytes(32), pair)).status == 401
    for cmd in ({"pair": "bad"}, {"open": "bad"}, {"open": token, "path": "/other"}):
        assert (await send_cmd(pub, device, key, cmd)).status == 400
    assert not calls
    res = await send_cmd(pub, device, key, pair)
    assert (await res.json()) == {"status": 200, "token": token}
    assert res.headers["Cache-Control"] == "no-store"
    res = await send_cmd(pub, device, key, {"open": token})
    assert res.status == 200 and (await res.json()) == {"status": 401}
    origin = "https://display.example.org"
    assert calls == [(origin + "/pair", pair["pair"], {"Origin": origin}),
                     (origin + "/open", "", {"Origin": origin, "Authorization": "Bearer " + token})]
