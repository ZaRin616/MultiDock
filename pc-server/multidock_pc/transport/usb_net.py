"""Zero-developer-mode USB connection: auto-detects Android USB Tethering (RNDIS) gateway IP."""

from __future__ import annotations

import asyncio
import re
import sys

_IPV4_RE = re.compile(r"\b(\d{1,3}(?:\.\d{1,3}){3})\b")
_RNDIS_HINTS = ("remote ndis", "rndis", "usb", "android", "tether", "gadget")


def parse_rndis_gateway_from_ipconfig(output: str) -> str | None:
    """Parse Windows `ipconfig /all` output to find the Default Gateway of a USB/RNDIS adapter."""
    blocks = re.split(r"\r?\n(?=\S)", output)
    for block in blocks:
        low = block.lower()
        if not any(hint in low for hint in _RNDIS_HINTS):
            continue
        # Skip disconnected media
        if "media disconnected" in low or "mídia desconectada" in low:
            continue
        for line in block.splitlines():
            l_low = line.lower()
            if "default gateway" in l_low or "gateway padr" in l_low:
                m = _IPV4_RE.search(line)
                if m and m.group(1) != "0.0.0.0":
                    return m.group(1)
    return None


async def discover_usb_tethering_gateway(timeout: float = 5.0) -> str | None:
    """Return the Android phone's IP over USB Tethering (RNDIS) on Windows, or None."""
    if sys.platform != "win32":
        return None
    proc = await asyncio.create_subprocess_exec(
        "ipconfig",
        "/all",
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    try:
        stdout, _ = await asyncio.wait_for(proc.communicate(), timeout=timeout)
    except asyncio.TimeoutError:
        proc.kill()
        await proc.wait()
        return None
    text = stdout.decode("cp1252", errors="replace")
    return parse_rndis_gateway_from_ipconfig(text)
