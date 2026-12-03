"""oFono side: the iPhone appears as an HFP 'modem'. Tracks calls and controls them."""
from __future__ import annotations

import asyncio
import logging
from typing import Callable

from dbus_next import BusType, Variant
from dbus_next.aio import MessageBus

log = logging.getLogger("ofono")


def _v(d: dict, key: str, default=None):
    val = d.get(key)
    return val.value if isinstance(val, Variant) else (val if val is not None else default)


class Telephony:
    """Calls `on_change()` whenever calls or phone status change."""

    def __init__(self, on_change: Callable[[], None]):
        self.on_change = on_change
        self.bus: MessageBus | None = None
        self.modems: dict[str, dict] = {}  # path -> {name, powered, vcm}
        self.calls: dict[str, dict] = {}  # call path -> {number, name, state, modem}
        self._call_ifaces: dict[str, object] = {}

    async def start(self) -> None:
        self.bus = await MessageBus(bus_type=BusType.SYSTEM).connect()
        for _ in range(30):
            try:
                intro = await self.bus.introspect("org.ofono", "/")
                break
            except Exception:
                await asyncio.sleep(1)
        else:
            raise RuntimeError("oFono is not running")
        mgr = self.bus.get_proxy_object("org.ofono", "/", intro).get_interface("org.ofono.Manager")
        mgr.on_modem_added(lambda p, props: asyncio.create_task(self._add_modem(p, props)))
        mgr.on_modem_removed(self._remove_modem)
        for path, props in await mgr.call_get_modems():
            await self._add_modem(path, props)

    # ---------- modems (one per paired iPhone) ----------
    async def _add_modem(self, path: str, props: dict) -> None:
        if _v(props, "Type") != "hfp":
            return
        name = _v(props, "Name", "iPhone")
        log.info("Phone found: %s (%s)", name, path)
        self.modems[path] = {"name": name, "powered": _v(props, "Powered", False), "vcm": None}
        intro = await self.bus.introspect("org.ofono", path)
        obj = self.bus.get_proxy_object("org.ofono", path, intro)
        modem = obj.get_interface("org.ofono.Modem")

        def changed(key, value):
            if key == "Powered":
                self.modems[path]["powered"] = value.value
                self.on_change()
            elif key == "Interfaces" and "org.ofono.VoiceCallManager" in value.value:
                asyncio.create_task(self._attach_vcm(path))

        modem.on_property_changed(changed)
        try:
            await modem.call_set_property("Powered", Variant("b", True))
        except Exception as e:
            log.debug("power on %s: %s", path, e)
        await asyncio.sleep(1)
        await self._attach_vcm(path)
        self.on_change()

    def _remove_modem(self, path: str) -> None:
        if path in self.modems:
            log.info("Phone disconnected: %s", self.modems[path]["name"])
            self.modems.pop(path, None)
            for c in [c for c, info in self.calls.items() if info["modem"] == path]:
                self.calls.pop(c, None)
            self.on_change()

    async def _attach_vcm(self, path: str) -> None:
        m = self.modems.get(path)
        if not m or m["vcm"] is not None:
            return
        intro = await self.bus.introspect("org.ofono", path)
        obj = self.bus.get_proxy_object("org.ofono", path, intro)
        try:
            vcm = obj.get_interface("org.ofono.VoiceCallManager")
        except Exception:
            return  # not ready yet; Interfaces change will retry
        m["vcm"] = vcm
        vcm.on_call_added(lambda p, props: asyncio.create_task(self._add_call(path, p, props)))
        vcm.on_call_removed(self._remove_call)
        for cpath, props in await vcm.call_get_calls():
            await self._add_call(path, cpath, props)
        log.info("Call control ready for %s", m["name"])
        self.on_change()

    # ---------- calls ----------
    async def _add_call(self, modem: str, path: str, props: dict) -> None:
        self.calls[path] = {
            "modem": modem,
            "number": _v(props, "LineIdentification", ""),
            "name": _v(props, "Name", ""),
            "state": _v(props, "State", "incoming"),
        }
        log.info("Call %s: %s %s", path, self.calls[path]["state"], self.calls[path]["number"])
        intro = await self.bus.introspect("org.ofono", path)
        call = self.bus.get_proxy_object("org.ofono", path, intro).get_interface("org.ofono.VoiceCall")
        self._call_ifaces[path] = call

        def changed(key, value):
            if path not in self.calls:
                return
            if key == "State":
                self.calls[path]["state"] = value.value
                log.info("Call %s -> %s", path, value.value)
            elif key == "LineIdentification":
                self.calls[path]["number"] = value.value
            elif key == "Name":
                self.calls[path]["name"] = value.value
            self.on_change()

        call.on_property_changed(changed)
        self.on_change()

    def _remove_call(self, path: str) -> None:
        if self.calls.pop(path, None) is not None:
            log.info("Call %s ended", path)
        self._call_ifaces.pop(path, None)
        self.on_change()

    # ---------- actions ----------
    def connected_phone(self) -> str | None:
        for path, m in self.modems.items():
            if m["vcm"] is not None:
                return path
        return None

    def phone_name(self) -> str | None:
        p = self.connected_phone()
        return self.modems[p]["name"] if p else None

    async def answer(self, path: str) -> None:
        await self._call_ifaces[path].call_answer()

    async def hangup(self, path: str) -> None:
        await self._call_ifaces[path].call_hangup()

    async def dial(self, number: str) -> None:
        p = self.connected_phone()
        if not p:
            raise RuntimeError("iPhone not connected")
        await self.modems[p]["vcm"].call_dial(number, "default")

    async def tones(self, digits: str) -> None:
        p = self.connected_phone()
        if p:
            await self.modems[p]["vcm"].call_send_tones(digits)
