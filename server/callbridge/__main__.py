import asyncio
import logging
import os

from . import config
from .bluez import Bluetooth
from .server import Bridge


async def main() -> None:
    config.ensure_identity()
    config.RUN_DIR.mkdir(parents=True, exist_ok=True)
    config.print_pairing()
    bt = await Bluetooth.create()
    asyncio.create_task(bt.run())
    await Bridge().run()


if __name__ == "__main__":
    logging.basicConfig(
        level=os.environ.get("CALLBRIDGE_LOG", "INFO"),
        format="%(asctime)s %(name)s: %(message)s",
    )
    asyncio.run(main())
