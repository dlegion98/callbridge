import asyncio
import logging
import os

from . import config
from .ancs import Notifications
from .bluez import Bluetooth
from .maps import Messages
from .server import Bridge


async def main() -> None:
    config.ensure_identity()
    config.RUN_DIR.mkdir(parents=True, exist_ok=True)
    config.print_pairing()
    bt = await Bluetooth.create()
    asyncio.create_task(bt.run())

    bridge = Bridge()
    bridge.notifications = Notifications(bt.bus, bridge.on_event)
    bridge.messages = Messages(bt.message_phone, bridge.on_event)
    asyncio.create_task(bridge.notifications.run())
    asyncio.create_task(bridge.messages.run())
    await bridge.run()


if __name__ == "__main__":
    logging.basicConfig(
        level=os.environ.get("TANDEM_LOG", "INFO"),
        format="%(asctime)s %(name)s: %(message)s",
    )
    asyncio.run(main())
