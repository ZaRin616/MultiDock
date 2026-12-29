"""Safe ADB wrapper for USB port forwarding without shell invocation."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
import os
from pathlib import Path
import shutil

from ..security import validate_device_serial


class AdbError(RuntimeError):
    """Raised when ADB is missing or a device forwarding command fails."""


@dataclass(frozen=True)
class AdbDevice:
    serial: str
    state: str


class AdbBridge:
    """Manages ADB USB port forwards for MultiDock control and proxy channels."""

    def __init__(self, adb_path: str | None = None) -> None:
        self._adb_path = adb_path or self._discover_adb()

    @staticmethod
    def _discover_adb() -> str | None:
        found = shutil.which("adb")
        if found:
            return found
        local_app_data = os.environ.get("LOCALAPPDATA")
        if local_app_data:
            candidate = Path(local_app_data) / "Android" / "Sdk" / "platform-tools" / "adb.exe"
            if candidate.is_file():
                return str(candidate)
        return None

    @property
    def adb_path(self) -> str:
        if not self._adb_path:
            raise AdbError(
                "adb not found in PATH or %LOCALAPPDATA%\\Android\\Sdk\\platform-tools. "
                "Install Android Platform-Tools or use --transport wifi."
            )
        return self._adb_path

    async def _run(self, *args: str, timeout: float = 10.0) -> str:
        proc = await asyncio.create_subprocess_exec(
            self.adb_path,
            *args,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        try:
            stdout, stderr = await asyncio.wait_for(proc.communicate(), timeout=timeout)
        except asyncio.TimeoutError as exc:
            proc.kill()
            await proc.wait()
            raise AdbError(f"adb command timed out: {' '.join(args)}") from exc
        out = stdout.decode("utf-8", errors="replace").strip()
        err = stderr.decode("utf-8", errors="replace").strip()
        if proc.returncode != 0:
            raise AdbError(f"adb failed ({proc.returncode}): {err or out}")
        return out

    async def list_devices(self) -> list[AdbDevice]:
        out = await self._run("devices")
        devices: list[AdbDevice] = []
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2:
                devices.append(AdbDevice(serial=parts[0], state=parts[1]))
        return devices

    async def resolve_serial(self, preferred: str | None = None) -> str:
        if preferred:
            return validate_device_serial(preferred)
        devices = [d for d in await self.list_devices() if d.state == "device"]
        if not devices:
            raise AdbError("No authorized Android device found over USB. Enable USB debugging.")
        if len(devices) > 1:
            serials = ", ".join(d.serial for d in devices)
            raise AdbError(f"Multiple Android devices detected ({serials}); specify --adb-serial.")
        return validate_device_serial(devices[0].serial)

    async def setup_forward(
        self,
        local_port: int,
        remote_port: int,
        serial: str | None = None,
    ) -> str:
        resolved = await self.resolve_serial(serial)
        await self._run("-s", resolved, "forward", f"tcp:{local_port}", f"tcp:{remote_port}")
        return resolved

    async def setup_reverse(
        self,
        remote_port: int,
        local_port: int,
        serial: str | None = None,
    ) -> str:
        resolved = await self.resolve_serial(serial)
        await self._run("-s", resolved, "reverse", f"tcp:{remote_port}", f"tcp:{local_port}")
        return resolved

    async def remove_forward(self, local_port: int, serial: str | None = None) -> None:
        args = ["-s", validate_device_serial(serial)] if serial else []
        await self._run(*args, "forward", "--remove", f"tcp:{local_port}")
