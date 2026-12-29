"""Bluetooth BLE bridge module: scan and connect BLE peripherals via the phone's radio."""

from __future__ import annotations

from typing import Any

from ..protocol import Envelope
from ..security import validate_ble_address
from .base import MultiDockModule


class BluetoothModule(MultiDockModule):
    name = "bluetooth"

    def __init__(self, client) -> None:
        super().__init__(client)
        self.adapter_status: dict[str, Any] = {"enabled": False, "ble_supported": False}
        self.discovered: dict[str, dict[str, Any]] = {}
        self.connected_devices: set[str] = set()

    async def get_status(self) -> dict[str, Any]:
        resp = await self.client.request(self.name, "status")
        if resp.ok is False:
            raise RuntimeError(resp.error or "Failed to fetch Bluetooth status")
        self.adapter_status = dict(resp.payload)
        return self.adapter_status

    async def start_scan(self, duration_ms: int = 5000) -> dict[str, Any]:
        if not (1000 <= duration_ms <= 30_000):
            raise ValueError("duration_ms must be between 1000 and 30000")
        resp = await self.client.request(
            self.name, "scan.start", {"duration_ms": duration_ms}
        )
        if resp.ok is False:
            raise RuntimeError(resp.error or "Failed to start BLE scan")
        for dev in resp.payload.get("devices", []):
            self._record_device(dev)
        return dict(resp.payload)

    async def stop_scan(self) -> dict[str, Any]:
        resp = await self.client.request(self.name, "scan.stop")
        if resp.ok is False:
            raise RuntimeError(resp.error or "Failed to stop BLE scan")
        return dict(resp.payload)

    async def connect_gatt(self, address: str) -> dict[str, Any]:
        normalized = validate_ble_address(address)
        resp = await self.client.request(self.name, "gatt.connect", {"address": normalized})
        if resp.ok is False:
            raise RuntimeError(resp.error or f"Failed to connect to {normalized}")
        self.connected_devices.add(normalized)
        return dict(resp.payload)

    async def disconnect_gatt(self, address: str) -> dict[str, Any]:
        normalized = validate_ble_address(address)
        resp = await self.client.request(self.name, "gatt.disconnect", {"address": normalized})
        if resp.ok is False:
            raise RuntimeError(resp.error or f"Failed to disconnect from {normalized}")
        self.connected_devices.discard(normalized)
        return dict(resp.payload)

    def _record_device(self, dev: dict[str, Any]) -> None:
        addr = dev.get("address")
        if isinstance(addr, str):
            try:
                normalized = validate_ble_address(addr)
            except ValueError:
                return
            self.discovered[normalized] = {
                "address": normalized,
                "name": dev.get("name") or "Unknown",
                "rssi": dev.get("rssi"),
            }

    async def handle_event(self, envelope: Envelope) -> None:
        if envelope.action == "scan.device":
            self._record_device(envelope.payload)
        elif envelope.action == "gatt.disconnected":
            addr = envelope.payload.get("address")
            if isinstance(addr, str):
                self.connected_devices.discard(addr.upper())

    def summary(self) -> dict[str, Any]:
        return {
            "adapter": self.adapter_status,
            "discovered": list(self.discovered.values()),
            "connected": sorted(self.connected_devices),
        }
