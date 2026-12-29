"""Network / Wi-Fi adapter replacement module (status, authenticated proxy, USB tethering)."""

from __future__ import annotations

from typing import Any
from urllib.parse import quote

from ..protocol import Envelope
from ..security import validate_token
from ..win_native import get_windows_proxy, set_windows_proxy
from .base import MultiDockModule


class NetworkModule(MultiDockModule):
    name = "network"

    def __init__(self, client, *, proxy_host: str = "127.0.0.1", proxy_port: int = 8766) -> None:
        super().__init__(client)
        self.proxy_host = proxy_host
        self.proxy_port = proxy_port
        self.last_status: dict[str, Any] = {
            "transport": "unknown",
            "proxy_running": False,
            "proxy_port": proxy_port,
        }

    async def get_status(self) -> dict[str, Any]:
        resp = await self.client.request(self.name, "status")
        if resp.ok is False:
            raise RuntimeError(resp.error or "Failed to fetch network status")
        self.last_status = dict(resp.payload)
        return self.last_status

    async def start_proxy(self) -> dict[str, Any]:
        resp = await self.client.request(self.name, "proxy.start")
        if resp.ok is False:
            raise RuntimeError(resp.error or "Failed to start Android proxy")
        self.last_status.update(resp.payload)
        return dict(resp.payload)

    async def stop_proxy(self) -> dict[str, Any]:
        resp = await self.client.request(self.name, "proxy.stop")
        if resp.ok is False:
            raise RuntimeError(resp.error or "Failed to stop Android proxy")
        self.last_status.update(resp.payload)
        return dict(resp.payload)

    async def open_tethering_settings(self) -> dict[str, Any]:
        resp = await self.client.request(self.name, "tethering.open_settings")
        if resp.ok is False:
            raise RuntimeError(resp.error or "Failed to open USB tethering settings")
        return dict(resp.payload)

    def set_system_proxy(self, enabled: bool) -> dict[str, Any]:
        endpoint = f"{self.proxy_host}:{self.proxy_port}"
        return set_windows_proxy(enabled, endpoint)

    def build_proxy_url(self, token: str) -> str:
        """Return authenticated HTTP/HTTPS proxy URL for Windows apps or CLI tools."""
        validate_token(token)
        return f"http://multidock:{quote(token, safe='')}@{self.proxy_host}:{self.proxy_port}"

    async def handle_event(self, envelope: Envelope) -> None:
        if envelope.action == "status.changed":
            self.last_status.update(envelope.payload)

    def summary(self) -> dict[str, Any]:
        return {
            "proxy_endpoint": f"{self.proxy_host}:{self.proxy_port}",
            "windows_proxy": get_windows_proxy(),
            **self.last_status,
        }
