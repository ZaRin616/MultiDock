"""Base interface and registry for pluggable MultiDock peripheral modules."""

from __future__ import annotations

from abc import ABC, abstractmethod
from typing import Any

from ..protocol import Envelope
from ..transport.client import MultiDockClient


class MultiDockModule(ABC):
    """Contract implemented by every peripheral module (network, bluetooth, sensors, etc.)."""

    name: str

    def __init__(self, client: MultiDockClient) -> None:
        self.client = client

    async def handle_event(self, envelope: Envelope) -> None:
        """Handle unsolicited push events emitted by the Android side for this module."""

    @abstractmethod
    def summary(self) -> dict[str, Any]:
        """Return a JSON-serializable snapshot of this module's current state."""


class ModuleRegistry:
    """Routes events and exposes state across all registered peripheral modules."""

    def __init__(self) -> None:
        self._modules: dict[str, MultiDockModule] = {}

    def register(self, module: MultiDockModule) -> None:
        if module.name in self._modules:
            raise ValueError(f"Module already registered: {module.name}")
        self._modules[module.name] = module

    def get(self, name: str) -> MultiDockModule:
        if name not in self._modules:
            raise KeyError(f"Unknown module: {name}")
        return self._modules[name]

    async def dispatch_event(self, envelope: Envelope) -> None:
        module = self._modules.get(envelope.module)
        if module is not None:
            await module.handle_event(envelope)

    def snapshot(self) -> dict[str, dict[str, Any]]:
        return {name: mod.summary() for name, mod in self._modules.items()}
