"""Registro dei device collegati (/api/devices, avvisi, OTA)."""
import time

from fastapi.testclient import TestClient

import server


def test_old_connection_cleanup_keeps_the_new_one(monkeypatch):
    """Device riavviato in fretta: il vecchio WS cade (timeout) dopo che il nuovo e' gia' su."""
    monkeypatch.setattr(server, "DEVICE_API_TOKEN", "")
    server._connections.clear()
    with TestClient(server.app) as client:
        old = client.websocket_connect("/ws/audio?device_id=AABB").__enter__()
        first = server._connections["AABB"]
        with client.websocket_connect("/ws/audio?device_id=AABB"):
            deadline = time.time() + 5
            while server._connections.get("AABB") in (first, None) and time.time() < deadline:
                time.sleep(0.01)
            new = server._connections["AABB"]
            old.__exit__(None, None, None)      # attende la fine del vecchio handler
            assert server._connections.get("AABB") is new
        assert "AABB" not in server._connections
