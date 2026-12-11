"""WebSocket (TLS) server the Fold app connects to. Text frames are JSON, binary frames are audio.

Server -> app:
  {"type":"state","phone":"Dayo's iPhone"|null,"calls":[{"id","number","name","state","here"}],
   "notifications":bool,"messages":bool}              (are those links to the iPhone up)
  {"type":"notifs","items":[notif...]}              full list, after connecting or a reconnect
  {"type":"notif", uid, app, app_name, title, subtitle, message, time, category, silent,
   important, preexisting, positive, negative}       added or changed (positive/negative are button labels)
  {"type":"notif_removed","uid":n}
  {"type":"messages","items":[msg...]}              recent texts, newest first
  {"type":"message", id, incoming, number, name, text, time, read, alert}
  {"type":"message_removed","id":"local:..."}       a Fold-sent text, now replaced by the iPhone's copy
  {"type":"sent","id","ref"}  {"type":"send_failed","ref","message"}
  {"type":"error","message":"..."}
App -> server:
  {"type":"auth","token":"..."}           (first message, required)
  {"type":"auth","token":"...","ring":"fold"|"iphone"}   a ring-sync-only connection: no calls, texts or
                                          notifications, just ring_push / ring_pull (see ring.py)
  {"type":"answer","id":"..."}  {"type":"hangup","id":"..."}  {"type":"dial","number":"..."}
  {"type":"dtmf","digits":"1"}  {"type":"take","id":"..."}    {"type":"give","id":"..."}
  {"type":"notif_action","uid":n,"positive":true}
  {"type":"send_text","to":"+44...","text":"..."}  {"type":"read","id":"inbox:message123"}
  {"type":"refresh_messages"}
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
from .ancs import Notifications
from .audio import AudioBridge
from .maps import Messages
from .ofono import Telephony
from .ring import RingStore

log = logging.getLogger("server")
ACTIVE = {"active"}


class Bridge:
    def __init__(self, notifications: Notifications | None = None, messages: Messages | None = None):
        self.notifications = notifications
        self.messages = messages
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

    def on_event(self, kind: str, payload: dict) -> None:
        """Events from the notification and message links, forwarded to every connected app."""
        if kind == "notif_reset":
            msg = {"type": "notifs", "items": self.notifications.snapshot()}
        elif kind == "messages_state":
            self._changed()
            return
        else:
            msg = dict(payload, type=kind)
        if kind in ("notif_reset",):
            self._changed()
        asyncio.get_event_loop().create_task(self.broadcast(msg))

    def state_message(self) -> dict:
        return {
            "type": "state",
            "phone": self.tel.phone_name(),
            "notifications": bool(self.notifications and self.notifications.connected),
            "messages": bool(self.messages and self.messages.connected),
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

        if first.get("ring") in ("fold", "iphone"):
            await self._ring_only(ws, first["ring"])
            return

        log.info("App connected from %s", ws.remote_address)
        self.clients.add(ws)
        # Re-attach audio to a call that lost its app (e.g. the Fold switched networks).
        for cid, owner in self.owner.items():
            if owner is not None and owner not in self.clients:
                self.owner[cid] = ws
        await self._send(ws, self.state_message())
        if self.notifications:
            await self._send(ws, {"type": "notifs", "items": self.notifications.snapshot()})
        if self.messages:
            await self._send(ws, {"type": "messages", "items": self.messages.snapshot()})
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

    # ---------------- ring sync ----------------
    async def _ring_only(self, ws: ServerConnection, device: str) -> None:
        """A short ring-sync connection from the Fold or the iPhone. Kept apart from calls and texts."""
        log.info("Ring sync from the %s (%s)", device, ws.remote_address)
        try:
            async for message in ws:
                if isinstance(message, bytes):
                    continue
                msg = json.loads(message)
                t, req = msg.get("type"), msg.get("req")
                try:
                    if t == "ring_push":
                        res = await asyncio.to_thread(self.ring.push, device, list(msg.get("records") or []))
                        await self._send(ws, {"type": "ring_pushed", "req": req, **res})
                    elif t == "ring_pull":
                        res = await asyncio.to_thread(self.ring.pull, device, int(msg.get("since") or 0))
                        await self._send(ws, {"type": "ring_records", "req": req, **res})
                    elif t == "ping":
                        await self._send(ws, {"type": "pong", "req": req})
                except Exception as e:
                    log.warning("ring sync from the %s failed: %s", device, e)
                    await self._send(ws, {"type": "error", "req": req, "message": str(e)})
        except ConnectionClosed:
            pass

    async def _command(self, ws: ServerConnection, msg: dict) -> None:
        t = msg.get("type")
        cid = msg.get("id", "")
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
        elif t == "notif_action":
            if not self.notifications:
                raise RuntimeError("Notifications aren't set up")
            await self.notifications.act(int(msg["uid"]), bool(msg.get("positive")))
            return
        elif t == "send_text":
            if not self.messages:
                raise RuntimeError("Texts aren't set up")
            # Sending can take a few seconds; don't hold up this connection (it may carry call audio).
            async def send() -> None:
                try:
                    m = await self.messages.send(str(msg.get("to", "")), str(msg.get("text", ""))[:2000])
                    await self._send(ws, {"type": "sent", "id": m["id"], "ref": msg.get("ref")})
                except Exception as e:
                    log.warning("send text failed: %s", e)
                    await self._send(ws, {"type": "send_failed", "ref": msg.get("ref"), "message": str(e)})

            asyncio.create_task(send())
            return
        elif t == "read":
            if self.messages:
                await self.messages.mark_read(str(msg.get("id", "")))
            return
        elif t == "refresh_messages":
            if self.messages:
                self.messages._kick.set()
            return
        elif t == "ping":
            await self._send(ws, {"type": "pong"})
        self._changed()

    async def _start_telephony(self) -> None:
        try:
            await self.tel.start()
        except Exception as e:
            log.error("Calls unavailable (%s); texts, notifications and ring sync carry on", e)

    async def run(self) -> None:
        # Listen straight away: oFono can take up to 30 s to appear (or never, without a dongle).
        asyncio.create_task(self._start_telephony())
        asyncio.create_task(self.sync_loop())
        async with serve(
            self.handler,
            "0.0.0.0",
            config.PORT,
            ssl=config.ssl_context(),
            # The phone sends the keep-alives (every 1.5–4 min, set by its battery mode), so the
            # server only checks rarely: fewer wake-ups for the phone's radio.
            ping_interval=300,
            ping_timeout=60,
            max_size=1 << 20,  # ring sync batches
        ):
            log.info("Listening on port %d", config.PORT)
            await asyncio.Future()
