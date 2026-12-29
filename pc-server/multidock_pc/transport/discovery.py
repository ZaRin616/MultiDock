"""Zero-dependency LAN auto-discovery via UDP beacon (port 8764)."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
import json
import time

DISCOVERY_PORT = 8764


@dataclass(frozen=True)
class DiscoveredPhone:
    host: str
    port: int
    device: str
    last_seen: float


class _DiscoveryProtocol(asyncio.DatagramProtocol):
    def __init__(self, peers: dict[str, DiscoveredPhone]) -> None:
        self.peers = peers

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        if len(data) > 512:
            return
        try:
            payload = json.loads(data.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            return
        if payload.get("service") != "multidock":
            return
        port = int(payload.get("port", 8765))
        if not (1 <= port <= 65535):
            return
        device = str(payload.get("device", "Android"))[:64]
        host = addr[0]
        self.peers[host] = DiscoveredPhone(host=host, port=port, device=device, last_seen=time.time())


class LanDiscovery:
    """Listens for MultiDock UDP beacons on the local network."""

    def __init__(self, port: int = DISCOVERY_PORT) -> None:
        self.port = port
        self.peers: dict[str, DiscoveredPhone] = {}
        self._transport: asyncio.DatagramTransport | None = None

    async def start(self) -> None:
        loop = asyncio.get_running_loop()
        try:
            self._transport, _ = await loop.create_datagram_endpoint(
                lambda: _DiscoveryProtocol(self.peers),
                local_addr=("0.0.0.0", self.port),
                allow_broadcast=True,
            )
        except OSError:
            self._transport = None

    def active_peers(self, max_age: float = 15.0) -> list[dict[str, object]]:
        now = time.time()
        return [
            {"host": p.host, "port": p.port, "device": p.device}
            for p in self.peers.values()
            if now - p.last_seen <= max_age
        ]

    def close(self) -> None:
        if self._transport is not None:
            self._transport.close()
            self._transport = None
