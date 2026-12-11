"""BlueZ side: pairing agent, pairing window and keeping the iPhone connected."""

import asyncio
import logging
import time

from dbus_next import BusType, DBusError, Variant
from dbus_next.aio import MessageBus
from dbus_next.service import ServiceInterface, method

from . import config

log = logging.getLogger("bluez")
AGENT_PATH = "/tandem/agent"


class Agent(ServiceInterface):
    """NoInputNoOutput agent: accepts pairing only while the pairing window is open."""

    def __init__(self, owner):
        super().__init__("org.bluez.Agent1")
        self.owner = owner

    def _check(self, device: str) -> None:
        if not self.owner.pairing_open:
            log.warning("Rejected pairing from %s (pairing window closed)", device)
            raise DBusError("org.bluez.Error.Rejected", "pairing window closed")
        asyncio.get_event_loop().create_task(self.owner.trust(device))

    @method()
    def Release(self):  # noqa: N802
        pass

    @method()
    def RequestPinCode(self, device: "o") -> "s":  # noqa: N802,F821
        self._check(device)
        return "0000"

    @method()
    def DisplayPinCode(self, device: "o", pincode: "s"):  # noqa: N802,F821
        self._check(device)

    @method()
    def RequestPasskey(self, device: "o") -> "u":  # noqa: N802,F821
        self._check(device)
        return 0

    @method()
    def DisplayPasskey(self, device: "o", passkey: "u", entered: "q"):  # noqa: N802,F821
        pass

    @method()
    def RequestConfirmation(self, device: "o", passkey: "u"):  # noqa: N802,F821
        log.info("Pairing confirmation for %s (passkey %06d) - accepting", device, passkey)
        self._check(device)

    @method()
    def RequestAuthorization(self, device: "o"):  # noqa: N802,F821
        self._check(device)

    @method()
    def AuthorizeService(self, device: "o", uuid: "s"):  # noqa: N802,F821
        # Services from already paired devices are fine; HFP needs this.
        pass

    @method()
    def Cancel(self):  # noqa: N802
        pass


class Bluetooth:
    def __init__(self, bus: MessageBus):
        self.bus = bus
        self.pairing_open = False
        self.adapter_path: str | None = None

    @classmethod
    async def create(cls) -> "Bluetooth":
        bus = await MessageBus(bus_type=BusType.SYSTEM).connect()
        self = cls(bus)
        bus.export(AGENT_PATH, Agent(self))
        for _ in range(30):
            try:
                intro = await bus.introspect("org.bluez", "/org/bluez")
                mgr = bus.get_proxy_object("org.bluez", "/org/bluez", intro).get_interface(
                    "org.bluez.AgentManager1"
                )
                await mgr.call_register_agent(AGENT_PATH, "NoInputNoOutput")
                await mgr.call_request_default_agent(AGENT_PATH)
                log.info("Pairing agent registered")
                break
            except Exception as e:  # bluetoothd may still be starting
                log.debug("agent registration retry: %s", e)
                await asyncio.sleep(1)
        return self

    async def _objects(self) -> dict:
        intro = await self.bus.introspect("org.bluez", "/")
        om = self.bus.get_proxy_object("org.bluez", "/", intro).get_interface(
            "org.freedesktop.DBus.ObjectManager"
        )
        return await om.call_get_managed_objects()

    async def _props(self, path: str):
        intro = await self.bus.introspect("org.bluez", path)
        return self.bus.get_proxy_object("org.bluez", path, intro).get_interface(
            "org.freedesktop.DBus.Properties"
        )

    async def trust(self, device: str) -> None:
        await asyncio.sleep(0.5)
        try:
            props = await self._props(device)
            await props.call_set("org.bluez.Device1", "Trusted", Variant("b", True))
            log.info("Trusted %s", device)
        except Exception as e:
            log.warning("Could not trust %s: %s", device, e)

    async def _set_adapter(self, name: str, value: bool) -> None:
        if not self.adapter_path:
            return
        props = await self._props(self.adapter_path)
        await props.call_set("org.bluez.Adapter1", name, Variant("b", value))

    async def paired_devices(self) -> list[dict]:
        out = []
        for path, ifaces in (await self._objects()).items():
            if "org.bluez.Adapter1" in ifaces and not self.adapter_path:
                self.adapter_path = path
            dev = ifaces.get("org.bluez.Device1")
            if dev and dev.get("Paired", Variant("b", False)).value:
                out.append(
                    {
                        "path": path,
                        "name": dev.get("Alias", dev.get("Name", Variant("s", "?"))).value,
                        "address": dev["Address"].value,
                        "connected": dev.get("Connected", Variant("b", False)).value,
                        "uuids": [u.lower() for u in dev.get("UUIDs", Variant("as", [])).value],
                    }
                )
        return out

    async def message_phone(self) -> str | None:
        """Address of a connected, paired iPhone that offers Bluetooth messages (MAP)."""
        from .maps import MAP_MSE_UUID

        for d in await self.paired_devices():
            if d["connected"] and MAP_MSE_UUID in d["uuids"]:
                return d["address"]
        return None

    async def run(self) -> None:
        """Watches the pairing window and reconnects to paired phones that dropped off."""
        last_reconnect = 0.0
        while True:
            try:
                devices = await self.paired_devices()
                until = 0.0
                if config.PAIR_FLAG.exists():
                    try:
                        until = float(config.PAIR_FLAG.read_text().strip() or 0)
                    except ValueError:
                        until = 0.0
                want_open = time.time() < until
                if want_open != self.pairing_open:
                    self.pairing_open = want_open
                    await self._set_adapter("Pairable", want_open)
                    await self._set_adapter("Discoverable", want_open)
                    log.info("Pairing window %s", "OPEN" if want_open else "closed")
                if time.time() - last_reconnect > 20:
                    last_reconnect = time.time()
                    for d in devices:
                        if not d["connected"]:
                            asyncio.create_task(self._connect(d))
            except Exception as e:
                log.debug("bluetooth loop: %s", e)
            await asyncio.sleep(2)

    async def _connect(self, d: dict) -> None:
        try:
            intro = await self.bus.introspect("org.bluez", d["path"])
            dev = self.bus.get_proxy_object("org.bluez", d["path"], intro).get_interface(
                "org.bluez.Device1"
            )
            await dev.call_connect()
            log.info("Connected to %s", d["name"])
        except Exception as e:
            log.debug("connect %s failed: %s", d["name"], e)
