"""Ring sync tests: the store on its own, and end to end over the real TLS WebSocket.

Run from server/:  pip install -r requirements.txt pytest && python -m pytest -q
"""
import asyncio
import json
import os
import ssl
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))


def hr(uid, v, t=1000):
    return {"uid": uid, "type": "heart_rate", "start_ms": t, "end_ms": t, "value": v}


def test_store_roundtrip(tmp_path):
    from tandem.ring import RingStore
    s = RingStore(tmp_path / "r.db")
    assert s.push("fold", [hr("a", 60), hr("b", 61)]) == {"received": 2, "changed": 2}
    assert s.push("fold", [hr("a", 60)])["changed"] == 0          # unchanged re-send
    own = s.pull("fold", 0)
    assert own["records"] == [] and own["cursor"] == 2            # never your own records back
    got = s.pull("iphone", 0)
    assert [r["uid"] for r in got["records"]] == ["a", "b"] and "session" not in got["records"][0]
    s.push("fold", [hr("a", 70)])
    assert [r["value"] for r in s.pull("iphone", got["cursor"])["records"]] == [70]


def test_store_paging_and_validation(tmp_path):
    from tandem.ring import RingStore
    s = RingStore(tmp_path / "r.db")
    s.push("iphone", [hr(f"r{i}", i) for i in range(5)])
    seen, cur = [], 0
    while True:
        p = s.pull("fold", cur, limit=2)
        seen += [r["uid"] for r in p["records"]]
        cur = p["cursor"]
        if not p["more"]:
            break
    assert seen == [f"r{i}" for i in range(5)]
    with pytest.raises(ValueError):
        s.push("fold", [{"uid": "x", "type": "sleep_stage", "start_ms": 0, "end_ms": 1, "stage": "deep"}])
    with pytest.raises(ValueError):
        s.push("fold", [{"uid": "y", "type": "nope", "start_ms": 0, "end_ms": 1}])


def test_new_types(tmp_path):
    from tandem.ring import RingStore
    s = RingStore(tmp_path / "r.db")
    s.push("iphone", [
        {"uid": "d", "type": "distance", "start_ms": 0, "end_ms": 60000, "value": 812.5},
        {"uid": "t", "type": "body_temperature", "start_ms": 5, "end_ms": 5, "value": 36.4},
        {"uid": "w", "type": "workout", "start_ms": 0, "end_ms": 1800000, "value": 250, "stage": "running"},
        {"uid": "w2", "type": "workout", "start_ms": 0, "end_ms": 60, "stage": "kitesurfing"},
    ])
    got = {r["uid"]: r for r in s.pull("fold", 0)["records"]}
    assert got["w"]["stage"] == "running" and got["w2"]["stage"] == "other" and got["d"]["value"] == 812.5


def test_websocket_end_to_end(tmp_path, monkeypatch):
    monkeypatch.setenv("TANDEM_DATA", str(tmp_path))
    monkeypatch.setenv("TANDEM_PORT", "18765")
    import importlib
    from tandem import config
    importlib.reload(config)
    from tandem import server
    importlib.reload(server)
    from websockets.asyncio.client import connect

    config.ensure_identity()
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    tls.check_hostname = False
    tls.verify_mode = ssl.CERT_NONE

    async def call(ws, msg):
        await ws.send(json.dumps(msg))
        while True:
            reply = json.loads(await asyncio.wait_for(ws.recv(), 5))
            if reply.get("req") == msg.get("req"):
                return reply

    async def main():
        bridge = server.Bridge()            # no notifications/messages links in the test
        task = asyncio.create_task(bridge.run())   # no D-Bus here: telephony fails, ring sync must still run
        await asyncio.sleep(1.5)
        url = "wss://127.0.0.1:18765/"
        try:
            async with connect(url, ssl=tls) as fold:
                await fold.send(json.dumps({"type": "auth", "token": config.token(), "ring": "fold"}))
                pushed = await call(fold, {"type": "ring_push", "req": 1, "records": [hr("f1", 55)]})
                assert pushed["changed"] == 1
            async with connect(url, ssl=tls) as phone:
                await phone.send(json.dumps({"type": "auth", "token": config.token(), "ring": "iphone"}))
                got = await call(phone, {"type": "ring_pull", "req": 7, "since": 0})
                assert [r["uid"] for r in got["records"]] == ["f1"]
                assert len(bridge.clients) == 0          # iPhone isn't treated as a call client
                await call(phone, {"type": "ring_push", "req": 8, "records": [hr("i1", 66)]})
                bad = await call(phone, {"type": "ring_push", "req": 9, "records": [{"uid": "z", "type": "x"}]})
                assert bad["type"] == "error"
            async with connect(url, ssl=tls) as fold:
                await fold.send(json.dumps({"type": "auth", "token": config.token(), "ring": "fold"}))
                got = await call(fold, {"type": "ring_pull", "req": 2, "since": 0})
                assert [r["uid"] for r in got["records"]] == ["i1"]
            async with connect(url, ssl=tls) as intruder:
                await intruder.send(json.dumps({"type": "auth", "token": "wrong", "ring": "iphone"}))
                with pytest.raises(Exception):
                    await asyncio.wait_for(intruder.recv(), 5)
        finally:
            task.cancel()

    asyncio.run(main())
