"""WebSocket (TLS) server the Fold app connects to. Text frames are JSON, binary frames are audio.

Server -> app:
  {"type":"state","phone":"Dayo's iPhone"|null,"calls":[{"id","number","name","state","here"}]}
  {"type":"error","message":"..."}
App -> server:
  {"type":"auth","token":"...","device":"fold"|"iphone"}   (first message, required; device defaults to "fold")
  "iphone" connections are ring-sync only: they get no call state and never own call audio.
  Ring sync (both devices): {"type":"ring_push"|"ring_pull",...}, see ring.py.
  {"type":"answer","id":"..."}  {"type":"hangup","id":"..."}  {"type":"dial","number":"..."}
  {"type":"dtmf","digits":"1"}  {"type":"take","id":"..."}    {"type":"give","id":"..."}
Binary both ways: 16 kHz mono s16le, 20 ms (640 byte) frames, only during a call the app owns.
"""
from __future__ import annotations

import asyncio
import hmac
import json
import logging

from websockets.asyncio.server import ServerConnection, serve
from websockets.exceptions import ConnectionClosed

from . import config
from .audio import AudioBridge
from .ofono import Telephony
from .ring import RingStore

log = logging.getLogger("server")
ACTIVE = {"active"}


class Bridge:
    def __init__(self):
        self.tel = Telephony(self._changed)
        self.audio = AudioBridge()
        self.clients: set[ServerConnection] = set()
        self.owner: dict[str, ServerConnection | None] = {}  # call id -> app connection that has the audio
        self.released: set[str] = set()  # calls handed back to the iPhone
        self.pending_dial: ServerConnection | None = None
        self.audio_client: ServerConnection | None = None
        self._dirty = asyncio.Event()
        self.ring = RingStore(config.DATA / "ring.db")

    def _changed(self) -> None:
        self._dirty.set()

    # ---------------- state sync ----------------
    async def sync_loop(self) -> None:
        while True:
            await self._dirty.wait()
            self._dirty.clear()
            try:
                await self._sync()
            except Exception:
                log.exception("sync failed")

    async def _sync(self) -> None:
        calls = self.tel.calls
        for cid in list(self.owner):
            if cid not in calls:
                self.owner.pop(cid, None)
        self.released &= set(calls)

        for cid, c in calls.items():
            if cid not in self.owner and self.pending_dial and c["state"] in ("dialing", "alerting"):
                self.owner[cid] = self.pending_dial
                self.pending_dial = None

        owned_active = [cid for cid, c in calls.items() if c["state"] in ACTIVE and self.owner.get(cid)]
        if owned_active:
            client = self.owner[owned_active[0]]
            if client in self.clients:
                await self._start_audio(client)
        else:
            await self._stop_audio()
            for cid, c in calls.items():
                if c["state"] in ACTIVE and cid not in self.owner and cid not in self.released:
                    # Answered or dialled on the iPhone itself: keep the audio on the iPhone.
                    self.released.add(cid)
                    await self.audio.release_to_phone()

        await self.broadcast(self.state_message())

    def state_message(self) -> dict:
        return {
            "type": "state",
            "phone": self.tel.phone_name(),
            "calls": [
                {
                    "id": cid,
                    "number": c["number"],
                    "name": c["name"],
                    "state": c["state"],
                    "here": self.owner.get(cid) is not None,
                }
                for cid, c in self.tel.calls.items()
            ],
        }

    async def broadcast(self, msg: dict) -> None:
        data = json.dumps(msg)
        for ws in list(self.clients):
            try:
                await ws.send(data)
            except ConnectionClosed:
                self.clients.discard(ws)

    # ---------------- audio ----------------
    async def _start_audio(self, client: ServerConnection) -> None:
        if self.audio.running and self.audio_client is client:
            return
        await self.audio.stop()
        self.audio_client = client

        async def uplink(frame: bytes) -> None:
            c = self.audio_client
            if c is not None:
                try:
                    await c.send(frame)
                except ConnectionClosed:
                    pass

        ok = await self.audio.start(uplink)
        if not ok:
            await self._send(client, {"type": "error", "message": "Call audio from the iPhone did not start"})

    async def _stop_audio(self) -> None:
        self.audio_client = None
        await self.audio.stop()

    # ---------------- connections ----------------
    async def _send(self, ws: ServerConnection, msg: dict) -> None:
        try:
            await ws.send(json.dumps(msg))
        except ConnectionClosed:
            pass

    async def handler(self, ws: ServerConnection) -> None:
        try:
            first = json.loads(await asyncio.wait_for(ws.recv(), timeout=10))
        except Exception:
            await ws.close(4001, "auth required")
            return
        if first.get("type") != "auth" or not hmac.compare_digest(
            str(first.get("token", "")), config.token()
        ):
            log.warning("Rejected connection from %s (bad token)", ws.remote_address)
            await ws.close(4003, "bad token")
            return

        device = "iphone" if first.get("device") == "iphone" else "fold"
        if device == "iphone":
            await self._ring_only(ws)
            return

        log.info("App connected from %s", ws.remote_address)
        self.clients.add(ws)
        # Re-attach audio to a call that lost its app (e.g. the Fold switched networks).
        for cid, owner in self.owner.items():
            if owner is not None and owner not in self.clients:
                self.owner[cid] = ws
        await self._send(ws, self.state_message())
        self._changed()
        try:
            async for message in ws:
                if isinstance(message, bytes):
                    if ws is self.audio_client:
                        self.audio.write(message)
                    continue
                try:
                    await self._command(ws, json.loads(message))
                except Exception as e:
                    log.warning("command failed: %s", e)
                    await self._send(ws, {"type": "error", "message": str(e)})
        except ConnectionClosed:
            pass
        finally:
            self.clients.discard(ws)
            if self.audio_client is ws:
                await self._stop_audio()
            log.info("App disconnected")

    async def _ring_only(self, ws: ServerConnection) -> None:
        """iPhone companion: health sync only, kept apart from calls."""
        log.info("iPhone ring sync connected from %s", ws.remote_address)
        try:
            async for message in ws:
                if isinstance(message, bytes):
                    continue
                msg = json.loads(message)
                try:
                    if not await self._ring(ws, "iphone", msg) and msg.get("type") == "ping":
                        await self._send(ws, {"type": "pong"})
                except Exception as e:
                    await self._send(ws, {"type": "error", "req": msg.get("req"), "message": str(e)})
        except ConnectionClosed:
            pass

    async def _ring(self, ws: ServerConnection, device: str, msg: dict) -> bool:
        t, req = msg.get("type"), msg.get("req")
        if t == "ring_push":
            res = await asyncio.to_thread(self.ring.push, device, list(msg.get("records") or []))
            await self._send(ws, {"type": "ring_pushed", "req": req, **res})
        elif t == "ring_pull":
            res = await asyncio.to_thread(self.ring.pull, device, int(msg.get("since") or 0))
            await self._send(ws, {"type": "ring_records", "req": req, **res})
        else:
            return False
        return True

    async def _command(self, ws: ServerConnection, msg: dict) -> None:
        t = msg.get("type")
        cid = msg.get("id", "")
        if isinstance(t, str) and t.startswith("ring_"):
            try:
                await self._ring(ws, "fold", msg)
            except Exception as e:
                await self._send(ws, {"type": "error", "req": msg.get("req"), "message": str(e)})
            return
        if t == "answer":
            self.owner[cid] = ws
            self.released.discard(cid)
            await self.tel.answer(cid)
        elif t == "hangup":
            await self.tel.hangup(cid)
        elif t == "dial":
            number = "".join(ch for ch in str(msg.get("number", "")) if ch in "+0123456789*#")
            if not number:
                raise ValueError("No number to dial")
            self.pending_dial = ws
            await self.tel.dial(number)
        elif t == "dtmf":
            await self.tel.tones(str(msg.get("digits", ""))[:32])
        elif t == "take":
            self.owner[cid] = ws
            self.released.discard(cid)
        elif t == "give":
            self.owner.pop(cid, None)
        elif t == "ping":
            await self._send(ws, {"type": "pong"})
        self._changed()

    async def _start_telephony(self) -> None:
        try:
            await self.tel.start()
        except Exception as e:
            # Ring sync still works without Bluetooth/oFono; only calls are unavailable.
            log.error("Telephony unavailable (%s) - calls disabled, ring sync still running", e)

    async def run(self) -> None:
        # Start listening straight away; oFono can take up to 30 s to appear (or never, without a dongle).
        asyncio.create_task(self._start_telephony())
        asyncio.create_task(self.sync_loop())
        async with serve(
            self.handler,
            "0.0.0.0",
            config.PORT,
            ssl=config.ssl_context(),
            ping_interval=25,
            ping_timeout=20,
            max_size=1 << 20,  # ring sync batches; audio frames are 640 bytes
        ):
            log.info("Listening on port %d", config.PORT)
            await asyncio.Future()
