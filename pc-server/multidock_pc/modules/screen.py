"""Authenticated MJPEG screen streaming module (PC monitor -> Android Tela tab).

Uses mss (fast Win32 GDI capture) + frame-diff deduplication so static monitors
consume near-zero Wi-Fi bandwidth and never starve Bluetooth audio.
"""

from __future__ import annotations

import asyncio
import hashlib
import io
import logging
import os
import secrets
import socket
import struct
import subprocess
import sys
import threading
import time
from typing import Any

from aiohttp import web

from ..protocol import Envelope
from ..security import constant_time_equals, generate_token
from ..transport.adb import AdbBridge
from ..win_native import (
    click_mouse,
    get_cursor_pos,
    list_monitors,
    move_mouse_abs,
    set_monitor_best_resolution,
)
from .base import MultiDockModule

log = logging.getLogger(__name__)

SCREEN_RES_PRESETS: dict[str, int] = {
    "720p": 1280,
    "900p": 1600,
    "1080p": 1920,
}

SCREEN_QUALITY_PRESETS: dict[str, int] = {
    "light": 48,
    "balanced": 66,
    "high": 82,
}

MIRROR_VIDEO_MAGIC = b"MDV1"
_MIRROR_VIDEO_HDR = struct.Struct("<4sBBHHq")  # 18 bytes: magic, flags, rsv, width, height, pts_us
MIRROR_AUDIO_MAGIC = b"MDA1"  # 12-byte UDP header: b"MDA1" + 8-byte token + 48kHz stereo PCM16


def _detect_local_ip_for(peer_host: str) -> str:
    """Return the local LAN IP used to reach peer_host (for Android to connect back to :8768)."""
    if peer_host in ("127.0.0.1", "localhost"):
        return "127.0.0.1"
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((peer_host, 8765))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def open_windows_display_settings() -> bool:
    """Open Windows Display Settings so the user can extend/arrange Monitor 2."""
    if sys.platform != "win32":
        return False
    os.startfile("ms-settings:display")
    return True


def trigger_windows_extend_mode() -> bool:
    """Ask Windows to switch to Extended display mode (DisplaySwitch.exe /extend)."""
    if sys.platform != "win32":
        return False
    try:
        subprocess.Popen(["DisplaySwitch.exe", "/extend"])
        return True
    except OSError:
        return False


def trigger_windows_single_display() -> bool:
    """Switch Windows back to Primary monitor only (DisplaySwitch.exe /internal)."""
    if sys.platform != "win32":
        return False
    try:
        subprocess.Popen(["DisplaySwitch.exe", "/internal"])
        return True
    except OSError:
        return False


class ScreenModule(MultiDockModule):
    """Streams a selected Windows monitor as authenticated MJPEG to the Android phone."""

    name = "screen"

    def __init__(self, client, *, stream_port: int = 8768, transport: str = "wifi") -> None:
        super().__init__(client)
        self.stream_port = stream_port
        self.transport = transport
        self.running: bool = False
        self.monitor_index: int = 0
        self.resolution: str = "720p"
        self.quality: str = "balanced"
        self.fps: int = 30
        self._stream_token: str = ""
        self._runner: web.AppRunner | None = None
        self._active_bbox: tuple[int, int, int, int] = (0, 0, 1920, 1080)
        self._audio_busy_check = None
        self._stop_pc_audio_cb = None
        self._sct = None

        # Phone -> PC Gaming Mirror (Hardware H.264 over WS binary + Internal Game Audio over UDP :8771)
        self.mirror_active: bool = False
        self.mirror_width: int = 0
        self.mirror_height: int = 0
        self.mirror_frames: int = 0
        self.mirror_audio_port: int = 8771
        self.mirror_audio_token: bytes = b""
        self.mirror_audio_packets: int = 0
        self.mirror_screen_off: bool = False
        self.mirror_adb_turbo: bool = False
        self._mirror_adb_serial: str | None = None
        self._adb = AdbBridge()
        self._mirror_sps_pps: bytes | None = None
        self._mirror_ws_clients: set[web.WebSocketResponse] = set()
        self._mirror_audio_stop = threading.Event()
        self._mirror_audio_thread: threading.Thread | None = None
        self._mirror_audio_sock: socket.socket | None = None

    def _capture_jpeg_if_changed(
        self, sct, last_sig: bytes | None, last_cursor: tuple[int, int] | None, force: bool
    ) -> tuple[bytes | None, bytes, tuple[int, int] | None]:
        from PIL import Image, ImageDraw

        left, top, right, bottom = self._active_bbox
        mon_w = max(1, right - left)
        mon_h = max(1, bottom - top)
        if sct is not None:
            raw = sct.grab({"left": left, "top": top, "width": mon_w, "height": mon_h})
            img = Image.frombytes("RGB", raw.size, raw.rgb)
        else:
            from PIL import ImageGrab

            img = ImageGrab.grab(bbox=self._active_bbox, all_screens=True)
            if img.mode != "RGB":
                img = img.convert("RGB")

        max_w = SCREEN_RES_PRESETS.get(self.resolution, 1280)
        if img.width > max_w:
            ratio = max_w / img.width
            img = img.resize((max_w, max(1, int(img.height * ratio))), Image.Resampling.BILINEAR)

        # Draw visible pointer cursor when mouse is on this monitor
        cursor = get_cursor_pos()
        cursor_moved = cursor != last_cursor
        if cursor is not None:
            cx, cy = cursor
            if left <= cx < right and top <= cy < bottom:
                px = int((cx - left) * img.width / mon_w)
                py = int((cy - top) * img.height / mon_h)
                draw = ImageDraw.Draw(img)
                poly = [
                    (px, py),
                    (px, py + 18),
                    (px + 5, py + 13),
                    (px + 9, py + 20),
                    (px + 12, py + 18),
                    (px + 8, py + 12),
                    (px + 14, py + 12),
                ]
                draw.polygon(poly, fill=(255, 255, 255), outline=(0, 0, 0))

        # Fast path: if cursor moved, send immediately without thumbnail hash overhead
        if not force and not cursor_moved:
            sig = hashlib.blake2b(img.resize((48, 27)).tobytes(), digest_size=16).digest()
            if last_sig is not None and sig == last_sig:
                return None, sig, cursor
        else:
            sig = last_sig or b""

        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=SCREEN_QUALITY_PRESETS.get(self.quality, 66), optimize=False)
        return buf.getvalue(), sig, cursor

    async def start_stream(
        self,
        *,
        monitor_index: int = 0,
        resolution: str = "720p",
        quality: str = "balanced",
        fps: int = 20,
    ) -> dict[str, Any]:
        if resolution not in SCREEN_RES_PRESETS:
            raise ValueError(f"Unsupported resolution: {resolution!r}")
        if quality not in SCREEN_QUALITY_PRESETS:
            raise ValueError(f"Unsupported quality: {quality!r}")
        self.fps = max(5, min(30, int(fps)))
        self.resolution = resolution
        self.quality = quality

        monitors = list_monitors()
        chosen = monitors[monitor_index] if 0 <= monitor_index < len(monitors) else monitors[0]
        self.monitor_index = int(chosen["index"])
        self._active_bbox = (
            int(chosen["left"]),
            int(chosen["top"]),
            int(chosen["right"]),
            int(chosen["bottom"]),
        )

        if self._runner is None:
            self._stream_token = generate_token(24)
            app = web.Application()
            app.router.add_get("/stream", self._mjpeg_handler)
            self._runner = web.AppRunner(app)
            await self._runner.setup()
            site = web.TCPSite(self._runner, "0.0.0.0", self.stream_port)
            await site.start()

        self.running = True
        pc_ip = _detect_local_ip_for(self.client.host)
        stream_url = f"http://{pc_ip}:{self.stream_port}/stream?token={self._stream_token}"

        if self.client.connected:
            try:
                await self.client.request(
                    self.name,
                    "stream.ready",
                    {
                        "url": stream_url,
                        "width": int(chosen["width"]),
                        "height": int(chosen["height"]),
                        "monitor": str(chosen["name"]),
                    },
                )
            except Exception as exc:
                log.warning("Could not notify phone of screen stream: %s", exc)

        return {"running": True, "monitor": chosen["name"], "fps": self.fps, "resolution": self.resolution}

    def configure(self, *, quality: str | None = None, fps: int | None = None) -> dict[str, Any]:
        if quality is not None:
            if quality not in SCREEN_QUALITY_PRESETS:
                raise ValueError(f"Unsupported quality: {quality!r}")
            self.quality = quality
        if fps is not None:
            self.fps = max(5, min(30, int(fps)))
        return {"quality": self.quality, "fps": self.fps}

    async def stop_stream(self, *, restore_single_display: bool = False) -> dict[str, Any]:
        self.running = False
        if self._runner is not None:
            await self._runner.cleanup()
            self._runner = None
        self._stream_token = ""
        if self.client.connected:
            try:
                await self.client.request(self.name, "stream.stop")
            except Exception:
                pass
        if restore_single_display:
            trigger_windows_single_display()
        return {"running": False}

    async def _mjpeg_handler(self, request: web.Request) -> web.StreamResponse:
        provided = request.query.get("token", "")
        if not self._stream_token or not provided or not constant_time_equals(provided, self._stream_token):
            return web.Response(status=403, text="Forbidden")

        resp = web.StreamResponse(
            status=200,
            headers={
                "Content-Type": "multipart/x-mixed-replace; boundary=frame",
                "Cache-Control": "no-store",
            },
        )
        await resp.prepare(request)
        interval = 1.0 / max(5, self.fps)
        last_sig: bytes | None = None
        last_cursor: tuple[int, int] | None = None
        last_sent = 0.0
        sct = None
        try:
            import mss

            sct = mss.mss()
        except Exception:
            sct = None
        try:
            while self.running:
                t0 = time.monotonic()
                force = (t0 - last_sent) >= 1.0  # Keepalive frame every 1s when static
                jpeg, last_sig, last_cursor = await asyncio.to_thread(
                    self._capture_jpeg_if_changed, sct, last_sig, last_cursor, force
                )
                if jpeg is not None:
                    part = (
                        b"--frame\r\n"
                        b"Content-Type: image/jpeg\r\n"
                        + f"Content-Length: {len(jpeg)}\r\n\r\n".encode("ascii")
                        + jpeg
                        + b"\r\n"
                    )
                    await resp.write(part)
                    last_sent = time.monotonic()
                sleep_s = interval - (time.monotonic() - t0)
                if sleep_s > 0.002:
                    await asyncio.sleep(sleep_s)
        except (ConnectionResetError, asyncio.CancelledError, OSError):
            pass
        finally:
            if sct is not None:
                try:
                    sct.close()
                except Exception:
                    pass
        return resp

    def register_mirror_ws(self, ws: web.WebSocketResponse) -> None:
        self._mirror_ws_clients.add(ws)
        if self._mirror_sps_pps is not None:
            asyncio.create_task(self._send_ws_safe(ws, self._mirror_sps_pps))

    def unregister_mirror_ws(self, ws: web.WebSocketResponse) -> None:
        self._mirror_ws_clients.discard(ws)

    async def _send_ws_safe(self, ws: web.WebSocketResponse, data: bytes) -> None:
        if ws.closed:
            self._mirror_ws_clients.discard(ws)
            return
        try:
            await ws.send_bytes(data)
        except Exception:
            self._mirror_ws_clients.discard(ws)

    def handle_binary(self, data: bytes) -> None:
        """Zero-copy relay of Android hardware H.264 frames (MDV1) to local WebCodecs canvas."""
        if len(data) < _MIRROR_VIDEO_HDR.size or data[:4] != MIRROR_VIDEO_MAGIC:
            return
        _magic, flags, _rsv, width, height, _pts = _MIRROR_VIDEO_HDR.unpack_from(data, 0)
        self.mirror_active = True
        if width > 0 and height > 0:
            self.mirror_width = width
            self.mirror_height = height
        self.mirror_frames += 1
        if flags & 1:
            self._mirror_sps_pps = data
        for ws in list(self._mirror_ws_clients):
            if not ws.closed:
                asyncio.create_task(self._send_ws_safe(ws, data))

    def _start_mirror_audio_udp(self) -> None:
        self._stop_mirror_audio_udp()
        self.mirror_audio_token = secrets.token_bytes(8)
        self.mirror_audio_packets = 0
        self._mirror_audio_stop.clear()

        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 262144)
        except OSError:
            pass
        sock.bind(("0.0.0.0", self.mirror_audio_port))
        sock.settimeout(0.25)
        self._mirror_audio_sock = sock

        expected_hdr = MIRROR_AUDIO_MAGIC + self.mirror_audio_token

        def _audio_loop() -> None:
            pa = None
            stream = None
            try:
                try:
                    import pyaudiowpatch as pyaudio
                except ImportError:
                    import pyaudio  # type: ignore[no-redef]
                pa = pyaudio.PyAudio()
                stream = pa.open(
                    format=pyaudio.paInt16,
                    channels=2,
                    rate=48000,
                    output=True,
                    frames_per_buffer=480,
                )
            except Exception as exc:
                log.warning("Could not open PC speaker output for game audio: %s", exc)
                return

            try:
                while not self._mirror_audio_stop.is_set():
                    try:
                        pkt, _addr = sock.recvfrom(8192)
                    except socket.timeout:
                        continue
                    except OSError:
                        break
                    if len(pkt) <= 12 or pkt[:12] != expected_hdr:
                        continue
                    self.mirror_audio_packets += 1
                    try:
                        stream.write(pkt[12:])
                    except Exception:
                        pass
            finally:
                if stream is not None:
                    try:
                        stream.stop_stream()
                        stream.close()
                    except Exception:
                        pass
                if pa is not None:
                    try:
                        pa.terminate()
                    except Exception:
                        pass

        self._mirror_audio_thread = threading.Thread(
            target=_audio_loop, name="MultiDock-MirrorAudio", daemon=True
        )
        self._mirror_audio_thread.start()

    def _stop_mirror_audio_udp(self) -> None:
        self._mirror_audio_stop.set()
        if self._mirror_audio_sock is not None:
            try:
                self._mirror_audio_sock.close()
            except OSError:
                pass
            self._mirror_audio_sock = None
        if self._mirror_audio_thread is not None:
            self._mirror_audio_thread.join(timeout=1.5)
            self._mirror_audio_thread = None

    async def start_mirror_receiver(self) -> dict[str, Any]:
        """Priority Mode: pause conflicting streams and prepare PC to receive 60 FPS H.264 + UDP game audio."""
        if self.running:
            await self.stop_stream()
        if self._stop_pc_audio_cb is not None:
            try:
                res = self._stop_pc_audio_cb()
                if asyncio.iscoroutine(res):
                    await res
            except Exception:
                pass
        self._start_mirror_audio_udp()
        self.mirror_active = True
        self.mirror_frames = 0
        self._mirror_sps_pps = None

        # Detect ADB Turbo (USB or mDNS Wireless ADB) and keep device awake during gaming
        serial = await self._adb.find_online_serial(try_mdns=True)
        self._mirror_adb_serial = serial
        self.mirror_adb_turbo = bool(serial)
        if serial:
            await self._adb.set_stay_on(True, serial=serial)

        pc_ip = _detect_local_ip_for(self.client.host)
        is_usb_tunnel = self.transport == "usb" or self.client.host == "127.0.0.1"
        return {
            "pc_ip": pc_ip,
            "audio_port": self.mirror_audio_port,
            "audio_token": self.mirror_audio_token.hex(),
            "max_long_side": 1920 if is_usb_tunnel else 1280,
            "bitrate_bps": 16_000_000 if is_usb_tunnel else 6_000_000,
        }

    async def wake_phone_screen(self) -> dict[str, Any]:
        """Turn the physical phone display back ON from PC dashboard."""
        ok = await self._adb.set_screen_power(False, serial=self._mirror_adb_serial)
        self.mirror_screen_off = False
        if self.client is not None and getattr(self.client, "connected", False):
            try:
                await self.client.request(self.name, "mirror.wake")
            except Exception:
                pass
        return {"screen_off": False, "woke": ok}

    async def inject_mirror_touch(
        self,
        nx: float,
        ny: float,
        *,
        end_nx: float | None = None,
        end_ny: float | None = None,
        duration_ms: int = 120,
    ) -> dict[str, Any]:
        if not self.mirror_active:
            return {"injected": False}
        ok = await self._adb.inject_touch(
            nx,
            ny,
            end_nx=end_nx,
            end_ny=end_ny,
            duration_ms=duration_ms,
            mirror_w=self.mirror_width,
            mirror_h=self.mirror_height,
            serial=self._mirror_adb_serial,
        )
        return {"injected": ok}

    async def stop_mirror_receiver(self, *, notify_phone: bool = False) -> dict[str, Any]:
        self.mirror_active = False
        self._mirror_sps_pps = None
        self._stop_mirror_audio_udp()
        if self.mirror_screen_off:
            await self._adb.set_screen_power(False, serial=self._mirror_adb_serial)
            self.mirror_screen_off = False
        if self._mirror_adb_serial:
            await self._adb.set_stay_on(False, serial=self._mirror_adb_serial)
        if notify_phone and self.client is not None and getattr(self.client, "connected", False):
            try:
                await self.client.request(self.name, "mirror.stop")
            except Exception:
                pass
        return {"active": False}

    def select_preferred_extended_monitor(self, monitors: list[dict[str, Any]] | None = None) -> int:
        """Prefer Monitor 2 (extended display) automatically when present, else Monitor 1."""
        mons = monitors if monitors is not None else list_monitors()
        return int(mons[1]["index"]) if len(mons) >= 2 else int(mons[0]["index"])

    async def handle_event(self, envelope: Envelope) -> None:
        if envelope.action == "connect":
            if self.transport == "wifi" and self._audio_busy_check and self._audio_busy_check():
                log.info("Blocked phone-initiated screen.connect while Wi-Fi audio is streaming")
                return
            # Always ask Windows to extend displays and wait until Monitor 2 actually appears (up to 3.5s)
            trigger_windows_extend_mode()
            monitors = list_monitors()
            for _ in range(18):
                if len(monitors) >= 2:
                    break
                await asyncio.sleep(0.2)
                monitors = list_monitors()
            target_idx = self.select_preferred_extended_monitor(monitors)
            phone_w = int(envelope.payload.get("phone_w", 0) or 0)
            phone_h = int(envelope.payload.get("phone_h", 0) or 0)
            if target_idx > 0 and phone_w > 0 and phone_h > 0:
                changed = set_monitor_best_resolution(target_idx, phone_w, phone_h)
                if changed:
                    log.info("Matched Monitor %d resolution to %dx%d for phone", target_idx + 1, changed[0], changed[1])
                    await asyncio.sleep(0.4)
            await self.start_stream(
                monitor_index=target_idx,
                resolution=str(envelope.payload.get("resolution", self.resolution)),
                quality=self.quality,
                fps=self.fps,
            )
        elif envelope.action == "resize":
            phone_w = int(envelope.payload.get("phone_w", 0) or 0)
            phone_h = int(envelope.payload.get("phone_h", 0) or 0)
            if self.running and self.monitor_index > 0 and phone_w > 0 and phone_h > 0:
                changed = set_monitor_best_resolution(self.monitor_index, phone_w, phone_h)
                if changed:
                    log.info("Auto-rotated Monitor %d to %dx%d", self.monitor_index + 1, changed[0], changed[1])
                    await asyncio.sleep(0.25)
                monitors = list_monitors()
                if 0 <= self.monitor_index < len(monitors):
                    chosen = monitors[self.monitor_index]
                    self._active_bbox = (
                        int(chosen["left"]),
                        int(chosen["top"]),
                        int(chosen["right"]),
                        int(chosen["bottom"]),
                    )
        elif envelope.action == "mirror_request":
            cfg = await self.start_mirror_receiver()
            if self.client is not None and getattr(self.client, "connected", False):
                try:
                    await self.client.request(self.name, "mirror.ready", cfg)
                except Exception as exc:
                    log.warning("Could not send mirror.ready to phone: %s", exc)
        elif envelope.action == "mirror_stopped":
            await self.stop_mirror_receiver(notify_phone=False)
        elif envelope.action == "economy_mode":
            enabled = bool(envelope.payload.get("enabled", False))
            dev_mode = bool(envelope.payload.get("dev_mode", False))
            if enabled and dev_mode:
                ok = await self._adb.set_screen_power(True, serial=self._mirror_adb_serial)
                if ok:
                    self.mirror_screen_off = True
                    self.mirror_adb_turbo = True
            elif not enabled and self.mirror_screen_off:
                await self._adb.set_screen_power(False, serial=self._mirror_adb_serial)
                self.mirror_screen_off = False
        elif envelope.action == "disconnect":
            await self.stop_stream()
            trigger_windows_single_display()
        elif envelope.action == "touch":
            nx = max(0.0, min(1.0, float(envelope.payload.get("nx", 0.5))))
            ny = max(0.0, min(1.0, float(envelope.payload.get("ny", 0.5))))
            left, top, right, bottom = self._active_bbox
            x = int(left + nx * (right - left))
            y = int(top + ny * (bottom - top))
            move_mouse_abs(x, y)
            if envelope.payload.get("click"):
                btn = "right" if envelope.payload.get("button") == "right" else "left"
                click_mouse(btn)

    def summary(self) -> dict[str, Any]:
        return {
            "running": self.running,
            "monitor_index": self.monitor_index,
            "resolution": self.resolution,
            "quality": self.quality,
            "fps": self.fps,
            "monitors": list_monitors(),
            "mirror": {
                "active": self.mirror_active,
                "width": self.mirror_width,
                "height": self.mirror_height,
                "frames": self.mirror_frames,
                "audio_packets": self.mirror_audio_packets,
                "screen_off": self.mirror_screen_off,
                "adb_turbo": self.mirror_adb_turbo,
            },
        }
