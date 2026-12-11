"""iPhone texts over Bluetooth MAP (Message Access Profile), the profile car stereos use to
read and send messages. Uses BlueZ's obexd, which lives on the D-Bus *session* bus.
"""
from __future__ import annotations

import asyncio
import datetime as dt
import json
import logging
import os
import re
import tempfile
import time
from pathlib import Path
from typing import Awaitable, Callable

from dbus_next import BusType, Variant
from dbus_next.aio import MessageBus

from . import config

log = logging.getLogger("maps")

MAP_MSE_UUID = "00001132-0000-1000-8000-00805f9b34fb"  # the iPhone's Message Access Server
CACHE_FILE = config.DATA / "messages.json"
KEEP = 1000
POLL_SECONDS = 30
TMP = Path(tempfile.gettempdir()) / "tandem-map"


# ---------------------------------------------------------------- bMessage (pure, testable)
def parse_bmessage(text: str) -> dict:
    """Returns {"text", "name", "number"} from a bMessage. Name/number are the originator's."""
    lines = text.replace("\r\n", "\n").split("\n")
    name = number = ""
    depth_vcard = False
    in_env = False
    for ln in lines:
        if ln.startswith("BEGIN:BENV"):
            in_env = True
        if ln.startswith("BEGIN:VCARD"):
            depth_vcard = True
            continue
        if ln.startswith("END:VCARD"):
            depth_vcard = False
            continue
        if depth_vcard and not in_env:  # the originator vCard comes before BENV
            if ln.startswith("FN") and ":" in ln:
                name = ln.split(":", 1)[1].strip() or name
            elif ln.startswith("N") and ":" in ln and not name:
                parts = [p for p in ln.split(":", 1)[1].split(";") if p]
                name = " ".join(reversed(parts[:2])).strip()
            elif ln.startswith("TEL") and ":" in ln:
                number = ln.split(":", 1)[1].strip() or number
    m = re.search(r"BEGIN:MSG\n(.*?)\nEND:MSG", "\n".join(lines), re.S)
    body = m.group(1) if m else ""
    return {"text": body, "name": name, "number": number}


def build_bmessage(to: str, body: str) -> bytes:
    body = body.replace("\r\n", "\n").replace("\n", "\r\n")
    msg = f"BEGIN:MSG\r\n{body}\r\nEND:MSG\r\n"
    out = (
        "BEGIN:BMSG\r\nVERSION:1.0\r\nSTATUS:UNREAD\r\nTYPE:SMS_GSM\r\nFOLDER:telecom/msg/outbox\r\n"
        "BEGIN:BENV\r\nBEGIN:VCARD\r\nVERSION:2.1\r\n"
        f"TEL:{to}\r\nEND:VCARD\r\nBEGIN:BBODY\r\nCHARSET:UTF-8\r\n"
        f"LENGTH:{len(msg.encode())}\r\n{msg}END:BBODY\r\nEND:BENV\r\nEND:BMSG\r\n"
    )
    return out.encode()


def parse_timestamp(s: str) -> int:
    for fmt in ("%Y%m%dT%H%M%S", "%Y%m%dT%H%M%S%z"):
        try:
            return int(dt.datetime.strptime(s, fmt).timestamp() * 1000)
        except Exception:
            pass
    return int(time.time() * 1000)


def _v(d: dict, k: str, default=None):
    x = d.get(k)
    return x.value if isinstance(x, Variant) else (default if x is None else x)


# ---------------------------------------------------------------- controller
class Messages:
    """Keeps recent texts in `items` (by handle) and calls `on_event('message', msg)` for new ones."""

    def __init__(self, find_phone: Callable[[], Awaitable[str | None]], on_event: Callable[[str, dict], None]):
        self.find_phone = find_phone
        self.on_event = on_event
        self.bus: MessageBus | None = None
        self.session: str | None = None
        self.mas = None
        self.items: dict[str, dict] = {}
        self._kick = asyncio.Event()
        self._lock = asyncio.Lock()
        try:
            for m in json.loads(CACHE_FILE.read_text()):
                self.items[m["id"]] = m
        except Exception:
            pass

    @property
    def connected(self) -> bool:
        return self.session is not None

    def snapshot(self, limit: int = 400) -> list[dict]:
        return sorted(self.items.values(), key=lambda m: m["time"], reverse=True)[:limit]

    def _save(self) -> None:
        keep = self.snapshot(KEEP)
        self.items = {m["id"]: m for m in keep}
        try:
            CACHE_FILE.write_text(json.dumps(keep))
        except Exception as e:
            log.debug("save cache: %s", e)

    async def run(self) -> None:
        TMP.mkdir(parents=True, exist_ok=True)
        addr = os.environ.get("DBUS_SESSION_BUS_ADDRESS")
        for _ in range(30):
            try:
                self.bus = await (MessageBus(bus_address=addr) if addr else MessageBus(bus_type=BusType.SESSION)).connect()
                await self.bus.introspect("org.bluez.obex", "/org/bluez/obex")
                break
            except Exception as e:
                log.debug("waiting for obexd: %s", e)
                self.bus = None
                await asyncio.sleep(2)
        if self.bus is None:
            log.warning("obexd is not running, so texts are off")
            return
        await self._watch_new_messages()
        while True:
            try:
                if self.session is None:
                    await self._open()
                if self.session is not None:
                    await self.sync()
            except Exception as e:
                log.info("Messages connection dropped: %s", e)
                self.session = None
                self.mas = None
                self.on_event("messages_state", {})
            try:
                await asyncio.wait_for(self._kick.wait(), timeout=POLL_SECONDS)
            except asyncio.TimeoutError:
                pass
            self._kick.clear()

    async def _watch_new_messages(self) -> None:
        """obexd announces a new Message object when the iPhone sends a 'new message' event."""
        try:
            intro = await self.bus.introspect("org.bluez.obex", "/")
            om = self.bus.get_proxy_object("org.bluez.obex", "/", intro).get_interface(
                "org.freedesktop.DBus.ObjectManager"
            )
            om.on_interfaces_added(lambda path, ifaces: "org.bluez.obex.Message1" in ifaces and self._kick.set())
        except Exception as e:
            log.debug("no ObjectManager on obexd: %s", e)

    async def _open(self) -> None:
        addr = await self.find_phone()
        if not addr:
            return
        intro = await self.bus.introspect("org.bluez.obex", "/org/bluez/obex")
        client = self.bus.get_proxy_object("org.bluez.obex", "/org/bluez/obex", intro).get_interface(
            "org.bluez.obex.Client1"
        )
        session = await client.call_create_session(addr, {"Target": Variant("s", "map")})
        intro = await self.bus.introspect("org.bluez.obex", session)
        mas = self.bus.get_proxy_object("org.bluez.obex", session, intro).get_interface(
            "org.bluez.obex.MessageAccess1"
        )
        try:
            await mas.call_set_folder("/telecom/msg")
        except Exception:
            await mas.call_set_folder("telecom")
            await mas.call_set_folder("msg")
        self.session, self.mas = session, mas
        log.info("Connected to the iPhone's messages")
        self.on_event("messages_state", {})

    async def sync(self) -> None:
        async with self._lock:
            first_ever = not self.items
            new: list[dict] = []
            for folder in ("inbox", "sent"):
                listing = await self.mas.call_list_messages(folder, {
                    "MaxCount": Variant("q", 60),
                    "SubjectLength": Variant("y", 255),
                })
                for path, props in listing:
                    handle = path.rsplit("/", 1)[-1]
                    mid = f"{folder}:{handle}"
                    if mid in self.items:
                        cur = self.items[mid]
                        cur["read"] = bool(_v(props, "Read", cur.get("read", False)))
                        continue
                    m = await self._fetch(path, props, folder, mid)
                    if m:
                        self.items[mid] = m
                        new.append(m)
            # A text sent from the Fold shows up here once the iPhone has filed it under 'sent'.
            for m in new:
                if not m["incoming"]:
                    for lid, lm in list(self.items.items()):
                        if lid.startswith("local:") and lm["text"].strip() == m["text"].strip() and \
                                _digits(lm["number"])[-9:] == _digits(m["number"])[-9:]:
                            self.items.pop(lid, None)
                            self.on_event("message_removed", {"id": lid})
            if new:
                self._save()
                now = time.time() * 1000
                for m in sorted(new, key=lambda m: m["time"]):
                    alert = m["incoming"] and not first_ever and now - m["time"] < 15 * 60 * 1000
                    self.on_event("message", dict(m, alert=alert))

    async def _fetch(self, path: str, props: dict, folder: str, mid: str) -> dict | None:
        incoming = folder == "inbox"
        number = _v(props, "SenderAddress" if incoming else "RecipientAddress", "") or ""
        name = _v(props, "Sender" if incoming else "Recipient", "") or ""
        text = _v(props, "Subject", "") or ""
        try:
            body = await self._get_body(path)
            if body["text"]:
                text = body["text"]
            if incoming:
                number = number or body["number"]
                name = name or body["name"]
        except Exception as e:
            log.debug("get %s: %s (using preview)", path, e)
        return {
            "id": mid,
            "incoming": incoming,
            "number": number,
            "name": name if name != number else "",
            "text": text,
            "time": parse_timestamp(_v(props, "Timestamp", "") or ""),
            "read": bool(_v(props, "Read", not incoming)),
            "type": _v(props, "Type", "sms"),
        }

    async def _get_body(self, path: str) -> dict:
        target = TMP / (path.rsplit("/", 1)[-1] + ".bmsg")
        target.unlink(missing_ok=True)
        intro = await self.bus.introspect("org.bluez.obex", path)
        msg = self.bus.get_proxy_object("org.bluez.obex", path, intro).get_interface("org.bluez.obex.Message1")
        transfer, _ = await msg.call_get(str(target), False)
        await self._wait_transfer(transfer, target)
        try:
            return parse_bmessage(target.read_text("utf-8", "replace"))
        finally:
            target.unlink(missing_ok=True)

    async def _wait_transfer(self, transfer: str, target: Path | None, timeout: float = 15) -> None:
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            try:
                intro = await self.bus.introspect("org.bluez.obex", transfer)
                props = self.bus.get_proxy_object("org.bluez.obex", transfer, intro).get_interface(
                    "org.freedesktop.DBus.Properties"
                )
                status = (await props.call_get("org.bluez.obex.Transfer1", "Status")).value
                if status == "complete":
                    return
                if status == "error":
                    raise RuntimeError("transfer failed")
            except RuntimeError:
                raise
            except Exception:
                # Finished transfers disappear from D-Bus.
                if target is None or target.exists():
                    return
            await asyncio.sleep(0.2)
        raise TimeoutError("transfer timed out")

    async def send(self, to: str, text: str) -> dict:
        to = "".join(ch for ch in to if ch.isdigit() or ch == "+")
        if not to or not text.strip():
            raise ValueError("Need a number and a message")
        if self.mas is None:
            raise RuntimeError("The iPhone's messages aren't connected")
        src = TMP / f"out-{int(time.time() * 1000)}.bmsg"
        src.write_bytes(build_bmessage(to, text))
        try:
            transfer, _ = await self.mas.call_push_message(str(src), "outbox", {"Charset": Variant("s", "utf8")})
            await self._wait_transfer(transfer, None, timeout=30)
        finally:
            src.unlink(missing_ok=True)
        m = {
            "id": f"local:{int(time.time() * 1000)}", "incoming": False, "number": to, "name": "",
            "text": text, "time": int(time.time() * 1000), "read": True, "type": "sms",
        }
        self.items[m["id"]] = m
        self._save()
        self.on_event("message", dict(m, alert=False))
        asyncio.get_running_loop().call_later(5, self._kick.set)
        return m

    async def mark_read(self, mid: str) -> None:
        m = self.items.get(mid)
        if not m or m.get("read") or self.mas is None or ":" not in mid:
            return
        folder, handle = mid.split(":", 1)
        if folder != "inbox":
            return
        m["read"] = True
        self._save()
        try:
            path = f"{self.session}/{handle}"  # handle is the object's last path part, e.g. message4001
            intro = await self.bus.introspect("org.bluez.obex", path)
            props = self.bus.get_proxy_object("org.bluez.obex", path, intro).get_interface(
                "org.freedesktop.DBus.Properties"
            )
            await props.call_set("org.bluez.obex.Message1", "Read", Variant("b", True))
        except Exception as e:
            log.debug("mark read %s: %s", mid, e)


def _digits(s: str) -> str:
    return "".join(ch for ch in s if ch.isdigit())
