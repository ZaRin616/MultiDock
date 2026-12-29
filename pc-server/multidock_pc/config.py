"""Configuration for MultiDock PC server with secure-by-default settings."""

from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class MultiDockConfig:
    transport: str = "usb"  # "usb" (adb forward) or "wifi"
    host: str = "127.0.0.1"
    control_port: int = 8765
    proxy_port: int = 8766
    web_host: str = "127.0.0.1"  # Loopback-only by default for security
    web_port: int = 8080
    token: str = ""
    adb_serial: str | None = None
    request_timeout: float = 10.0
    headless: bool = False

    def validate(self) -> None:
        if self.transport not in ("usb", "wifi"):
            raise ValueError(f"Unsupported transport: {self.transport!r}")
        for name, port in (
            ("control_port", self.control_port),
            ("proxy_port", self.proxy_port),
            ("web_port", self.web_port),
        ):
            if not (1 <= port <= 65535):
                raise ValueError(f"{name} must be between 1 and 65535, got {port}")
        if self.transport == "wifi" and not self.host.strip():
            raise ValueError("host is required when transport='wifi'")
        if self.request_timeout <= 0:
            raise ValueError("request_timeout must be positive")
