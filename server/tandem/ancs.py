"""iPhone notifications over Bluetooth Low Energy, using Apple's ANCS
(Apple Notification Center Service). This is how smartwatches get iPhone notifications.

The server advertises over LE asking for ANCS. Once the iPhone connects and bonds, BlueZ
exposes the iPhone's ANCS characteristics on D-Bus and we subscribe to them.
"""
from __future__ import annotations

import asyncio
import datetime as dt
import json
import logging
import struct
from typing import Callable

from dbus_next import Variant
from dbus_next.aio import MessageBus
from dbus_next.service import PropertyAccess, ServiceInterface, dbus_property, method

from . import config

log = logging.getLogger("ancs")

ANCS_SERVICE = "7905f431-b5ce-4e99-a40f-4b1e122d00d0"
NOTIFICATION_SOURCE = "9fbf120d-6301-42d9-8c58-25e699a21dbd"
CONTROL_POINT = "69d1d8f3-45e1-49a8-9821-9bbdfdaad9d9"
DATA_SOURCE = "22eac6e9-24d6-4bb5-be44-b36ace7c7bfb"

ADVERT_PATH = "/tandem/advert0"

CATEGORIES = [
    "other", "incoming_call", "missed_call", "voicemail", "social", "schedule", "email",
    "news", "health", "business", "location", "entertainment",
]
EVENTS = {0: "added", 1: "modified", 2: "removed"}

# Notification attribute IDs
A_APP, A_TITLE, A_SUBTITLE, A_MESSAGE, A_SIZE, A_DATE, A_POS, A_NEG = range(8)
# The attributes we ask for, with a max length for the ones that take one.
REQUESTED = [(A_APP, None), (A_TITLE, 128), (A_SUBTITLE, 128), (A_MESSAGE, 1024), (A_DATE, None),
             (A_POS, None), (A_NEG, None)]
APP_DISPLAY_NAME = 0


# ---------------------------------------------------------------- wire format (pure, testable)
def parse_source(data: bytes) -> dict | None:
    """Notification Source packet: event, flags, category, count, uid (8 bytes)."""
    if len(data) < 8:
        return None
    event, flags, cat, _count, uid = struct.unpack("<BBBBI", data[:8])
    return {
        "event": EVENTS.get(event, "unknown"),
        "uid": uid,
        "category": CATEGORIES[cat] if cat < len(CATEGORIES) else "other",
        "silent": bool(flags & 0x01),
        "important": bool(flags & 0x02),
        "preexisting": bool(flags & 0x04),
        "positive": bool(flags & 0x08),
        "negative": bool(flags & 0x10),
    }


def get_notification_attributes(uid: int) -> bytes:
    out = struct.pack("<BI", 0, uid)
    for attr, maxlen in REQUESTED:
        out += bytes([attr]) + (struct.pack("<H", maxlen) if maxlen else b"")
    return out


def get_app_attributes(app_id: str) -> bytes:
    return b"\x01" + app_id.encode() + b"\x00" + bytes([APP_DISPLAY_NAME])


def perform_action(uid: int, positive: bool) -> bytes:
    return struct.pack("<BIB", 2, uid, 0 if positive else 1)


def _attrs(buf: bytes, pos: int, count: int) -> tuple[dict[int, str], int] | None:
    out: dict[int, str] = {}
    for _ in range(count):
        if pos + 3 > len(buf):
            return None
        attr, ln = buf[pos], struct.unpack_from("<H", buf, pos + 1)[0]
        pos += 3
        if pos + ln > len(buf):
            return None
        out[attr] = buf[pos:pos + ln].decode("utf-8", "replace")
        pos += ln
    return out, pos


class DataAssembler:
    """Data Source responses can be split over several BLE packets; this joins them back up."""

    def __init__(self):
        self.buf = b""

    def feed(self, chunk: bytes) -> list[dict]:
        self.buf += chunk
        done = []
        while self.buf:
            cmd = self.buf[0]
            if cmd == 0:
                if len(self.buf) < 5:
                    break
                uid = struct.unpack_from("<I", self.buf, 1)[0]
                parsed = _attrs(self.buf, 5, len(REQUESTED))
                if parsed is None:
                    break
                attrs, end = parsed
                done.append({"kind": "notification", "uid": uid, "attrs": attrs})
            elif cmd == 1:
                nul = self.buf.find(b"\x00", 1)
                if nul < 0:
                    break
                app = self.buf[1:nul].decode("utf-8", "replace")
                parsed = _attrs(self.buf, nul + 1, 1)
                if parsed is None:
                    break
                attrs, end = parsed
                done.append({"kind": "app", "app": app, "name": attrs.get(APP_DISPLAY_NAME, "")})
            else:
                log.debug("dropping unexpected data source bytes %s", self.buf[:16].hex())
                self.buf = b""
                break
            self.buf = self.buf[end:]
        return done


def parse_date(s: str) -> int | None:
    """ANCS dates look like 20261211T083500 (iPhone local time). Returns epoch ms."""
    try:
        t = dt.datetime.strptime(s, "%Y%m%dT%H%M%S")
        return int(t.timestamp() * 1000)
    except Exception:
        return None


# ---------------------------------------------------------------- LE advertisement
class Advertisement(ServiceInterface):
    """Advertises 'Tandem' and solicits ANCS, so it can be connected from the iPhone's Bluetooth settings."""

    def __init__(self):
        super().__init__("org.bluez.LEAdvertisement1")

    @method()
    def Release(self):  # noqa: N802
        log.info("advertisement released")

    @dbus_property(access=PropertyAccess.READ)
    def Type(self) -> "s":  # noqa: N802,F821
        return "peripheral"

    @dbus_property(access=PropertyAccess.READ)
    def LocalName(self) -> "s":  # noqa: N802,F821
        return "Tandem"

    @dbus_property(access=PropertyAccess.READ)
    def ServiceSolicitUUIDs(self) -> "as":  # noqa: N802,F821
        return [ANCS_SERVICE]

    # Flags (3) + 128-bit solicitation (18) + name (8) = 29 of the 31 bytes an LE advert allows.
    @dbus_property(access=PropertyAccess.READ)
    def Discoverable(self) -> "b":  # noqa: N802,F821
        return True


# ---------------------------------------------------------------- controller
class Notifications:
    """Keeps the current iPhone notifications in `items` and calls `on_event(kind, payload)`
    with kind 'notif', 'notif_removed' or 'notif_reset'."""

    APPS_FILE = config.DATA / "ios-apps.json"

    def __init__(self, bus: MessageBus, on_event: Callable[[str, dict], None]):
        self.bus = bus
        self.on_event = on_event
        self.items: dict[int, dict] = {}
        self.connected_device: str | None = None
        self.chars: dict[str, str] = {}
        self._cp = None
        self._asm = DataAssembler()
        self._queue: asyncio.Queue[int] = asyncio.Queue()
        self._waiting: dict[int, asyncio.Future] = {}
        self._app_waiting: dict[str, asyncio.Future] = {}
        self._handlers: list = []
        try:
            self.app_names: dict[str, str] = json.loads(self.APPS_FILE.read_text())
        except Exception:
            self.app_names = {}

    @property
    def connected(self) -> bool:
        return self.connected_device is not None

    def snapshot(self) -> list[dict]:
        return sorted(self.items.values(), key=lambda n: n.get("time") or 0, reverse=True)

    async def run(self) -> None:
        await self._advertise()
        asyncio.create_task(self._worker())
        while True:
            try:
                await self._scan()
            except Exception as e:
                log.debug("ancs scan: %s", e)
            await asyncio.sleep(3)

    async def _advertise(self) -> None:
        self.bus.export(ADVERT_PATH, Advertisement())
        for _ in range(20):
            try:
                objs = await self._objects()
                adapter = next(p for p, i in objs.items() if "org.bluez.LEAdvertisingManager1" in i)
                intro = await self.bus.introspect("org.bluez", adapter)
                mgr = self.bus.get_proxy_object("org.bluez", adapter, intro).get_interface(
                    "org.bluez.LEAdvertisingManager1"
                )
                await mgr.call_register_advertisement(ADVERT_PATH, {})
                log.info("Advertising over Bluetooth LE for iPhone notifications")
                return
            except StopIteration:
                pass
            except Exception as e:
                log.debug("advertise retry: %s", e)
            await asyncio.sleep(2)
        log.warning("Could not start LE advertising; the Bluetooth dongle may not support LE")

    async def _objects(self) -> dict:
        intro = await self.bus.introspect("org.bluez", "/")
        om = self.bus.get_proxy_object("org.bluez", "/", intro).get_interface(
            "org.freedesktop.DBus.ObjectManager"
        )
        return await om.call_get_managed_objects()

    async def _scan(self) -> None:
        objs = await self._objects()
        found: dict[str, dict[str, str]] = {}
        for path, ifaces in objs.items():
            ch = ifaces.get("org.bluez.GattCharacteristic1")
            if not ch:
                continue
            uuid = ch["UUID"].value.lower()
            if uuid in (NOTIFICATION_SOURCE, CONTROL_POINT, DATA_SOURCE):
                dev = path.split("/service")[0]
                found.setdefault(dev, {})[uuid] = path

        complete = {d: c for d, c in found.items() if len(c) == 3}
        if self.connected_device and self.connected_device not in complete:
            self._lost()
        if not self.connected_device and complete:
            dev, chars = next(iter(complete.items()))
            await self._subscribe(dev, chars)

    async def _iface(self, path: str, name: str):
        intro = await self.bus.introspect("org.bluez", path)
        return self.bus.get_proxy_object("org.bluez", path, intro).get_interface(name)

    async def _subscribe(self, dev: str, chars: dict[str, str]) -> None:
        log.info("iPhone notifications found on %s, subscribing", dev)
        self._asm = DataAssembler()
        self._cp = await self._iface(chars[CONTROL_POINT], "org.bluez.GattCharacteristic1")
        for uuid, handler in ((DATA_SOURCE, self._on_data), (NOTIFICATION_SOURCE, self._on_source)):
            props = await self._iface(chars[uuid], "org.freedesktop.DBus.Properties")

            def changed(iface, changed, _inv, handler=handler):
                if "Value" in changed:
                    handler(bytes(changed["Value"].value))

            props.on_properties_changed(changed)
            self._handlers.append((props, changed))
            char = await self._iface(chars[uuid], "org.bluez.GattCharacteristic1")
            await char.call_start_notify()  # triggers LE pairing/encryption if needed
        self.connected_device = dev
        self.chars = chars
        log.info("iPhone notifications connected")
        self.on_event("notif_reset", {})

    def _lost(self) -> None:
        log.info("iPhone notifications disconnected")
        for props, cb in self._handlers:
            try:
                props.off_properties_changed(cb)
            except Exception:
                pass
        self._handlers.clear()
        self.connected_device = None
        self._cp = None
        self.items.clear()
        self.on_event("notif_reset", {})

    # ---------- incoming packets ----------
    def _on_source(self, data: bytes) -> None:
        ev = parse_source(data)
        if not ev:
            return
        uid = ev["uid"]
        if ev["event"] == "removed":
            if self.items.pop(uid, None) is not None:
                self.on_event("notif_removed", {"uid": uid})
            return
        base = self.items.get(uid, {})
        base.update({k: ev[k] for k in ("uid", "category", "silent", "important", "preexisting")})
        base["has_positive"], base["has_negative"] = ev["positive"], ev["negative"]
        self.items[uid] = base
        self._queue.put_nowait(uid)

    def _on_data(self, data: bytes) -> None:
        for resp in self._asm.feed(data):
            if resp["kind"] == "notification":
                fut = self._waiting.pop(resp["uid"], None)
                if fut and not fut.done():
                    fut.set_result(resp["attrs"])
            else:
                fut = self._app_waiting.pop(resp["app"], None)
                if fut and not fut.done():
                    fut.set_result(resp["name"])

    async def _write(self, data: bytes) -> None:
        if self._cp is None:
            raise RuntimeError("iPhone notifications are not connected")
        await self._cp.call_write_value(data, {"type": Variant("s", "request")})

    async def _worker(self) -> None:
        """Fetches title/body for each new notification, one at a time (ANCS requires that)."""
        while True:
            uid = await self._queue.get()
            if uid not in self.items or self._cp is None:
                continue
            fut = asyncio.get_running_loop().create_future()
            self._waiting[uid] = fut
            try:
                await self._write(get_notification_attributes(uid))
                attrs = await asyncio.wait_for(fut, timeout=5)
            except Exception as e:
                log.debug("attributes for %s failed: %s", uid, e)
                self._waiting.pop(uid, None)
                self._asm = DataAssembler()
                continue
            item = self.items.get(uid)
            if item is None:
                continue
            app = attrs.get(A_APP, "")
            item.update({
                "app": app,
                "app_name": await self._app_name(app),
                "title": attrs.get(A_TITLE, ""),
                "subtitle": attrs.get(A_SUBTITLE, ""),
                "message": attrs.get(A_MESSAGE, ""),
                "time": parse_date(attrs.get(A_DATE, "")),
                "positive": attrs.get(A_POS, "") if item.get("has_positive") else "",
                "negative": attrs.get(A_NEG, "") if item.get("has_negative") else "",
            })
            self.on_event("notif", dict(item))

    async def _app_name(self, app: str) -> str:
        if not app:
            return ""
        if app in self.app_names:
            return self.app_names[app]
        fut = asyncio.get_running_loop().create_future()
        self._app_waiting[app] = fut
        try:
            await self._write(get_app_attributes(app))
            name = await asyncio.wait_for(fut, timeout=4)
        except Exception:
            self._app_waiting.pop(app, None)
            return app.rsplit(".", 1)[-1]
        if name:
            self.app_names[app] = name
            try:
                self.APPS_FILE.write_text(json.dumps(self.app_names))
            except Exception:
                pass
        return name or app

    # ---------- commands from the Fold ----------
    async def act(self, uid: int, positive: bool) -> None:
        await self._write(perform_action(int(uid), positive))
