"""Call audio between the Bluetooth (SCO) link and the app: 16 kHz mono PCM, 20 ms frames."""
from __future__ import annotations

import asyncio
import logging
from typing import Awaitable, Callable

log = logging.getLogger("audio")

RATE = 16000
FRAME_BYTES = RATE // 50 * 2  # 20 ms of 16-bit mono = 640 bytes
FMT = ["--raw", "--format=s16le", f"--rate={RATE}", "--channels=1"]


async def _pactl(*args: str) -> str:
    proc = await asyncio.create_subprocess_exec(
        "pactl", *args, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL
    )
    out, _ = await proc.communicate()
    return out.decode(errors="replace")


async def _find(kind: str, prefix: str) -> str | None:
    for line in (await _pactl("list", "short", kind)).splitlines():
        parts = line.split("\t")
        if len(parts) > 1 and parts[1].startswith(prefix) and not parts[1].endswith(".monitor"):
            return parts[1]
    return None


async def set_profile(profile: str) -> None:
    card = await _find("cards", "bluez_card.")
    if card:
        await _pactl("set-card-profile", card, profile)
        log.info("Bluetooth audio profile -> %s", profile)


class AudioBridge:
    def __init__(self):
        self.rec: asyncio.subprocess.Process | None = None
        self.play: asyncio.subprocess.Process | None = None
        self.task: asyncio.Task | None = None
        self.running = False

    async def start(self, on_frame: Callable[[bytes], Awaitable[None]]) -> bool:
        if self.running:
            return True
        await set_profile("headset_audio_gateway")
        src = sink = None
        for _ in range(40):  # SCO can take a few seconds to come up
            src = await _find("sources", "bluez_source.")
            sink = await _find("sinks", "bluez_sink.")
            if src and sink:
                break
            await asyncio.sleep(0.2)
        if not (src and sink):
            log.error("Bluetooth call audio did not appear (source=%s sink=%s)", src, sink)
            return False
        log.info("Audio bridge on %s / %s", src, sink)
        self.rec = await asyncio.create_subprocess_exec(
            "parec", "-d", src, *FMT, "--latency-msec=40",
            stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
        )
        self.play = await asyncio.create_subprocess_exec(
            "pacat", "-p", "-d", sink, *FMT, "--latency-msec=60",
            stdin=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
        )
        self.running = True
        self.task = asyncio.create_task(self._pump(on_frame))
        return True

    async def _pump(self, on_frame) -> None:
        try:
            while self.running and self.rec and self.rec.stdout:
                frame = await self.rec.stdout.readexactly(FRAME_BYTES)
                await on_frame(frame)
        except (asyncio.IncompleteReadError, asyncio.CancelledError):
            pass
        except Exception as e:
            log.warning("audio pump stopped: %s", e)

    def write(self, frame: bytes) -> None:
        if self.running and self.play and self.play.stdin and not self.play.stdin.is_closing():
            try:
                self.play.stdin.write(frame)
            except Exception:
                pass

    async def stop(self) -> None:
        if not self.running:
            return
        self.running = False
        if self.task:
            self.task.cancel()
        for p in (self.rec, self.play):
            if p and p.returncode is None:
                p.kill()
                try:
                    await p.wait()
                except Exception:
                    pass
        self.rec = self.play = self.task = None
        log.info("Audio bridge stopped")

    async def release_to_phone(self) -> None:
        """Drop the Bluetooth audio link so the iPhone uses its own earpiece/speaker."""
        await self.stop()
        await set_profile("off")
