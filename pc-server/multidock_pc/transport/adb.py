"""Safe ADB wrapper for USB port forwarding, mDNS wireless ADB discovery, and Turbo controls."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
import logging
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

from ..security import validate_device_serial

log = logging.getLogger(__name__)
_MDNS_ENDPOINT_RE = re.compile(r"(\d{1,3}(?:\.\d{1,3}){3}:\d{2,5})")


class AdbError(RuntimeError):
    """Raised when ADB is missing or a device forwarding command fails."""


@dataclass(frozen=True)
class AdbDevice:
    serial: str
    state: str


class AdbBridge:
    """Manages ADB USB port forwards, mDNS Wireless ADB discovery, and Turbo screen/input controls."""

    def __init__(self, adb_path: str | None = None) -> None:
        self._adb_path = adb_path or self._discover_adb()
        self._cached_screen_size: dict[str, tuple[int, int]] = {}

    @staticmethod
    def _discover_adb() -> str | None:
        # 1. Bundled adb.exe next to frozen MultiDock.exe ({app}\adb\adb.exe)
        if getattr(sys, "frozen", False):
            bundled = Path(sys.executable).resolve().parent / "adb" / "adb.exe"
            if bundled.is_file():
                return str(bundled)
        # 2. System PATH
        found = shutil.which("adb")
        if found:
            return found
        # 3. Local Android SDK Platform-Tools
        local_app_data = os.environ.get("LOCALAPPDATA")
        if local_app_data:
            candidate = Path(local_app_data) / "Android" / "Sdk" / "platform-tools" / "adb.exe"
            if candidate.is_file():
                return str(candidate)
        return None

    @property
    def is_available(self) -> bool:
        return bool(self._adb_path)

    @property
    def adb_path(self) -> str:
        if not self._adb_path:
            raise AdbError(
                "adb not found in bundled tools, PATH, or %LOCALAPPDATA%\\Android\\Sdk\\platform-tools."
            )
        return self._adb_path

    async def _run(self, *args: str, timeout: float = 10.0, check: bool = True) -> tuple[int, str, str]:
        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        proc = await asyncio.create_subprocess_exec(
            self.adb_path,
            *args,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            creationflags=creationflags,
        )
        try:
            stdout, stderr = await asyncio.wait_for(proc.communicate(), timeout=timeout)
        except asyncio.TimeoutError as exc:
            proc.kill()
            await proc.wait()
            raise AdbError(f"adb command timed out: {' '.join(args)}") from exc
        out = stdout.decode("utf-8", errors="replace").strip()
        err = stderr.decode("utf-8", errors="replace").strip()
        rc = proc.returncode or 0
        if check and rc != 0:
            raise AdbError(f"adb failed ({rc}): {err or out}")
        return rc, out, err

    async def list_devices(self) -> list[AdbDevice]:
        _, out, _ = await self._run("devices", timeout=4.0)
        devices: list[AdbDevice] = []
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2:
                devices.append(AdbDevice(serial=parts[0], state=parts[1]))
        return devices

    async def discover_mdns_wireless_adb(self) -> list[str]:
        """Auto-discover Android 11+ Wireless Debugging endpoints via mDNS and connect."""
        if not self.is_available:
            return []
        try:
            _, out, _ = await self._run("mdns", "services", timeout=3.0, check=False)
        except Exception:
            return []
        connected: list[str] = []
        for line in out.splitlines():
            if "_adb-tls-connect._tcp" not in line:
                continue
            m = _MDNS_ENDPOINT_RE.search(line)
            if not m:
                continue
            endpoint = m.group(1)
            try:
                _, conn_out, _ = await self._run("connect", endpoint, timeout=3.5, check=False)
                if "connected" in conn_out.lower():
                    connected.append(endpoint)
                    log.info("Auto-connected Wireless ADB via mDNS: %s", endpoint)
            except Exception:
                pass
        return connected

    async def find_online_serial(self, *, try_mdns: bool = True) -> str | None:
        """Return best online ADB serial (prefers USB over Wi-Fi; tries mDNS auto-discovery if none)."""
        if not self.is_available:
            return None
        try:
            online = [d.serial for d in await self.list_devices() if d.state == "device"]
        except Exception:
            online = []
        if not online and try_mdns:
            await self.discover_mdns_wireless_adb()
            try:
                online = [d.serial for d in await self.list_devices() if d.state == "device"]
            except Exception:
                online = []
        if not online:
            return None
        # Prefer direct USB serial (no ':' IP:port) over Wi-Fi ADB
        usb_only = [s for s in online if ":" not in s]
        return usb_only[0] if usb_only else online[0]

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

    async def set_screen_power(self, turn_off: bool, serial: str | None = None) -> bool:
        """Power off/on the physical OLED/LCD panel (POWER_MODE_OFF/NORMAL) while mirroring stays live."""
        target = serial or await self.find_online_serial(try_mdns=True)
        if not target:
            return False
        mode = "off" if turn_off else "on"
        cmd_inner = (
            "APK=$(pm path com.multidock.app | head -n1 | cut -d: -f2); "
            f'CLASSPATH="$APK" app_process / com.multidock.app.modules.ScreenPowerHelper {mode}'
        )
        try:
            _, out, err = await self._run("-s", target, "shell", cmd_inner, timeout=5.0, check=False)
            ok = "OK:" in out
            if ok:
                log.info("ADB ScreenPowerHelper(%s) on %s -> OK", mode, target)
            else:
                log.warning("ADB ScreenPowerHelper(%s) failed on %s: %s", mode, target, err or out)
            return ok
        except Exception as exc:
            log.warning("ADB ScreenPowerHelper(%s) exception: %s", mode, exc)
            return False

    async def set_stay_on(self, enable: bool, serial: str | None = None) -> bool:
        target = serial or await self.find_online_serial(try_mdns=False)
        if not target:
            return False
        try:
            await self._run(
                "-s", target, "shell", "svc", "power", "stayon", "true" if enable else "false",
                timeout=3.0, check=False,
            )
            return True
        except Exception:
            return False

    async def get_physical_screen_size(self, serial: str) -> tuple[int, int] | None:
        if serial in self._cached_screen_size:
            return self._cached_screen_size[serial]
        try:
            _, out, _ = await self._run("-s", serial, "shell", "wm", "size", timeout=3.0, check=False)
            m = re.search(r"(\d+)x(\d+)", out)
            if m:
                sz = (int(m.group(1)), int(m.group(2)))
                self._cached_screen_size[serial] = sz
                return sz
        except Exception:
            pass
        return None

    async def inject_touch(
        self,
        nx: float,
        ny: float,
        *,
        end_nx: float | None = None,
        end_ny: float | None = None,
        duration_ms: int = 120,
        mirror_w: int = 0,
        mirror_h: int = 0,
        serial: str | None = None,
    ) -> bool:
        """Inject tap or swipe from PC Modo Jogo canvas into Android via ADB."""
        target = serial or await self.find_online_serial(try_mdns=False)
        if not target:
            return False
        phys = await self.get_physical_screen_size(target)
        if not phys:
            return False
        pw, ph = phys
        # Match current landscape/portrait orientation reported by the live mirror stream
        landscape = mirror_w > mirror_h > 0
        eff_w, eff_h = (max(pw, ph), min(pw, ph)) if landscape else (min(pw, ph), max(pw, ph))
        x1 = int(max(0.0, min(1.0, nx)) * eff_w)
        y1 = int(max(0.0, min(1.0, ny)) * eff_h)
        try:
            if end_nx is not None and end_ny is not None:
                x2 = int(max(0.0, min(1.0, end_nx)) * eff_w)
                y2 = int(max(0.0, min(1.0, end_ny)) * eff_h)
                if abs(x2 - x1) + abs(y2 - y1) >= 12:
                    await self._run(
                        "-s", target, "shell", "input", "swipe",
                        str(x1), str(y1), str(x2), str(y2), str(max(40, min(1500, duration_ms))),
                        timeout=3.0, check=False,
                    )
                    return True
            await self._run("-s", target, "shell", "input", "tap", str(x1), str(y1), timeout=3.0, check=False)
            return True
        except Exception:
            return False
