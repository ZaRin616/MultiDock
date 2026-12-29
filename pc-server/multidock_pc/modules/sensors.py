"""Phone sensors (GPS, NFC, Biometric approval), Camera snapshot, and Audio bridge modules."""

from __future__ import annotations

import asyncio
import logging
import math
import socket
import struct
import threading
from typing import Any

from ..protocol import Envelope
from ..win_native import set_clipboard_text
from .base import MultiDockModule

log = logging.getLogger(__name__)


class SensorsModule(MultiDockModule):
    name = "sensors"

    def __init__(self, client) -> None:
        super().__init__(client)
        self.last_gps: dict[str, Any] | None = None
        self.last_nfc: dict[str, Any] | None = None
        self.last_motion: dict[str, Any] | None = None

    async def get_gps(self) -> dict[str, Any]:
        resp = await self.client.request(self.name, "gps.get")
        if resp.ok is False:
            raise RuntimeError(resp.error or "GPS unavailable")
        self.last_gps = dict(resp.payload)
        return self.last_gps

    async def request_biometric(self, reason: str = "Confirmar ação no PC") -> dict[str, Any]:
        resp = await self.client.request(
            self.name, "biometric.verify", {"reason": reason[:120]}, timeout=45.0
        )
        if resp.ok is False:
            raise RuntimeError(resp.error or "Biometric verification failed")
        return dict(resp.payload)

    async def handle_event(self, envelope: Envelope) -> None:
        if envelope.action == "nfc.tag":
            self.last_nfc = dict(envelope.payload)
            text = str(envelope.payload.get("text") or envelope.payload.get("uid") or "")
            if text:
                set_clipboard_text(text)
        elif envelope.action == "gps.update":
            self.last_gps = dict(envelope.payload)
        elif envelope.action == "motion.update":
            self.last_motion = dict(envelope.payload)

    def summary(self) -> dict[str, Any]:
        return {
            "gps": self.last_gps,
            "nfc": self.last_nfc,
            "motion": self.last_motion,
        }


class CameraModule(MultiDockModule):
    name = "camera"

    def __init__(self, client) -> None:
        super().__init__(client)
        self.last_frame_b64: str = ""

    async def capture_snapshot(self, facing: str = "back") -> dict[str, Any]:
        resp = await self.client.request(
            self.name, "snapshot", {"facing": "front" if facing == "front" else "back"}, timeout=15.0
        )
        if resp.ok is False:
            raise RuntimeError(resp.error or "Camera snapshot failed")
        self.last_frame_b64 = str(resp.payload.get("jpeg_base64", ""))
        return {"has_frame": bool(self.last_frame_b64), "jpeg_base64": self.last_frame_b64}

    def summary(self) -> dict[str, Any]:
        return {"has_frame": bool(self.last_frame_b64)}


def encode_ulaw(pcm16_samples) -> bytes:
    """Vectorized G.711 u-law 16-bit PCM -> 8-bit encoder (2:1 bandwidth compression)."""
    import numpy as np

    BIAS = 0x84
    CLIP = 32635
    x = np.asarray(pcm16_samples, dtype=np.int32)
    sign = np.where(x < 0, 0x80, 0x00)
    mag = np.minimum(np.abs(x), CLIP) + BIAS
    exp = np.clip(np.floor(np.log2(mag)).astype(np.int32) - 7, 0, 7)
    mant = (mag >> (exp + 3)) & 0x0F
    ulaw = (~(sign | (exp << 4) | mant)) & 0xFF
    return ulaw.astype(np.uint8).tobytes()


# (channels, codec, frame_ms) — always streams at the Windows device's NATIVE sample rate (zero resampling!)
# Every UDP packet stays <= 972 bytes (well below 1400B Wi-Fi MTU -> zero IP fragmentation).
AUDIO_QUALITY_PRESETS: dict[str, tuple[int, str, int]] = {
    "light": (1, "ulaw", 10),     # Mono u-law (~48 KB/s @ 48kHz) — ultra-resilient on weak Wi-Fi
    "balanced": (2, "ulaw", 10),  # Stereo u-law (~96 KB/s @ 48kHz) — crisp stereo, 2:1 compressed
    "high": (1, "pcm16", 10),     # Mono PCM16 (~96 KB/s @ 48kHz) — uncompressed
    "max": (2, "pcm16", 5),       # Stereo PCM16 (~192 KB/s @ 48kHz) — studio uncompressed, 5ms frames
}

AUDIO_LATENCY_PRESETS: dict[str, int] = {
    "ultra": 25,     # ~25ms jitter buffer (USB or 5 GHz Wi-Fi)
    "balanced": 55,  # ~55ms jitter buffer (smooth YouTube/video sync on Wi-Fi)
    "stable": 110,   # ~110ms jitter buffer (congested Wi-Fi)
}


class AudioModule(MultiDockModule):
    """Low-latency UDP audio bridge (PC WASAPI loopback -> Android speaker or Bluetooth headset)."""

    name = "audio"

    def __init__(self, client, *, audio_port: int = 8767) -> None:
        super().__init__(client)
        self.audio_port = audio_port
        self.sink_running: bool = False
        self.streaming: bool = False
        self.output_route: str = "unknown"
        self.active_quality: str = "balanced"
        self.active_latency: str = "balanced"
        self._cached_devices: list[dict[str, Any]] | None = None
        self._stop_event: threading.Event | None = None
        self._stream_thread: threading.Thread | None = None

    async def start_sink(
        self,
        *,
        sample_rate: int = 48_000,
        channels: int = 2,
        codec: str = "ulaw",
        buffer_ms: int = 55,
    ) -> dict[str, Any]:
        resp = await self.client.request(
            self.name,
            "sink.start",
            {
                "sample_rate": sample_rate,
                "channels": channels,
                "codec": codec,
                "buffer_ms": buffer_ms,
            },
        )
        if resp.ok is False:
            raise RuntimeError(resp.error or "Failed to start Android audio receiver")
        self.sink_running = bool(resp.payload.get("running", True))
        self.output_route = str(resp.payload.get("route", "speaker"))
        return dict(resp.payload)

    async def stop_sink(self) -> dict[str, Any]:
        self.stop_desktop_stream()
        resp = await self.client.request(self.name, "sink.stop")
        if resp.ok is False:
            raise RuntimeError(resp.error or "Failed to stop Android audio receiver")
        self.sink_running = False
        return dict(resp.payload)

    def list_loopback_devices(self, *, refresh: bool = False) -> list[dict[str, Any]]:
        # Never call Pa_Initialize/Pa_Terminate while a PortAudio stream is open (not thread-safe in C).
        if self._cached_devices is not None and (not refresh or self.streaming):
            return self._cached_devices
        if self.streaming:
            return []
        try:
            import pyaudiowpatch as pyaudio
        except ImportError:
            return []
        pa = pyaudio.PyAudio()
        try:
            default_lb = pa.get_default_wasapi_loopback()
            default_idx = default_lb["index"]
            items: list[dict[str, Any]] = []
            for i in range(pa.get_device_count()):
                info = pa.get_device_info_by_index(i)
                if info.get("isLoopbackDevice"):
                    items.append(
                        {
                            "index": i,
                            "name": str(info["name"]).replace(" [Loopback]", ""),
                            "default": i == default_idx,
                            "sample_rate": int(info["defaultSampleRate"]),
                            "channels": max(1, int(info["maxInputChannels"])),
                        }
                    )
            self._cached_devices = items
            return items
        except Exception:
            return self._cached_devices or []
        finally:
            pa.terminate()

    async def start_desktop_stream(
        self,
        host: str,
        token: str,
        *,
        device_index: int | None = None,
        quality: str = "balanced",
        latency: str = "balanced",
    ) -> dict[str, Any]:
        """Capture native-rate Windows WASAPI loopback via non-blocking callback and stream over UDP."""
        if quality not in AUDIO_QUALITY_PRESETS:
            raise ValueError(f"Unsupported audio quality preset: {quality!r}")
        if latency not in AUDIO_LATENCY_PRESETS:
            raise ValueError(f"Unsupported audio latency preset: {latency!r}")

        self.stop_desktop_stream()
        out_channels, codec, frame_ms = AUDIO_QUALITY_PRESETS[quality]
        buffer_ms = AUDIO_LATENCY_PRESETS[latency]
        self.active_quality = quality
        self.active_latency = latency

        try:
            import numpy as np  # noqa: F401
            import pyaudiowpatch as pyaudio  # noqa: F401
        except ImportError as exc:
            raise RuntimeError(
                "Captura de áudio do Windows requer 'pyaudiowpatch' e 'numpy' (pip install pyaudiowpatch numpy)."
            ) from exc

        # Discover native sample rate; downsample integer multiples > 48kHz (e.g. 96/192kHz Realtek) cleanly to 48kHz
        devices = self.list_loopback_devices(refresh=True)
        chosen = None
        if device_index is not None:
            chosen = next((d for d in devices if d["index"] == device_index), None)
        if chosen is None:
            chosen = next((d for d in devices if d.get("default")), devices[0] if devices else None)
        native_rate = int(chosen["sample_rate"]) if chosen else 48_000
        target_rate = 48_000 if native_rate > 48_000 else native_rate
        src_channels_hint = int(chosen["channels"]) if chosen else 2
        effective_channels = 1 if (out_channels == 1 or src_channels_hint == 1) else 2

        sink_info = await self.start_sink(
            sample_rate=target_rate,
            channels=effective_channels,
            codec=codec,
            buffer_ms=buffer_ms,
        )
        stream_id_hex = str(sink_info.get("stream_id", ""))
        if len(stream_id_hex) != 16:
            raise RuntimeError("Android não retornou stream_id válido para áudio UDP.")
        stream_id_bytes = bytes.fromhex(stream_id_hex)

        stop_ev = threading.Event()
        err_holder: list[str] = []
        ready_ev = threading.Event()

        def _worker() -> None:
            import numpy as np
            import pyaudiowpatch as pyaudio

            pa = pyaudio.PyAudio()
            stream = None
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            try:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 65_536)
                loopback = (
                    pa.get_device_info_by_index(device_index)
                    if device_index is not None
                    else pa.get_default_wasapi_loopback()
                )
                src_rate = int(loopback["defaultSampleRate"])
                src_channels = max(1, int(loopback["maxInputChannels"]))
                downsample_factor = max(1, int(round(src_rate / target_rate))) if src_rate > target_rate else 1
                chunk_frames = max(128, int(round(src_rate * (frame_ms / 1000.0))))
                # Ensure chunk_frames is an exact multiple of downsample_factor for click-free box averaging
                if downsample_factor > 1:
                    chunk_frames = max(downsample_factor, (chunk_frames // downsample_factor) * downsample_factor)
                target_addr = (host, self.audio_port)
                seq_counter = [0]

                def _callback(in_data, _frame_count, _time_info, _status):
                    if stop_ev.is_set():
                        return (None, pyaudio.paComplete)
                    try:
                        frames = np.frombuffer(in_data, dtype=np.int16).reshape(-1, src_channels)
                        if effective_channels == 1 and src_channels > 1:
                            frames = frames[:, :2].mean(axis=1, keepdims=True)
                        elif effective_channels == 2 and src_channels > 2:
                            frames = frames[:, :2]

                        if downsample_factor > 1:
                            usable = (frames.shape[0] // downsample_factor) * downsample_factor
                            frames = frames[:usable].reshape(-1, downsample_factor, effective_channels).mean(axis=1)

                        samples = np.clip(frames.reshape(-1), -32768, 32767).astype(np.int16)
                        payload = encode_ulaw(samples) if codec == "ulaw" else samples.tobytes()
                        hdr = stream_id_bytes + struct.pack(">I", seq_counter[0] & 0xFFFFFFFF)
                        seq_counter[0] += 1
                        sock.sendto(hdr + payload, target_addr)
                    except OSError:
                        pass
                    return (None, pyaudio.paContinue)

                stream = pa.open(
                    format=pyaudio.paInt16,
                    channels=src_channels,
                    rate=src_rate,
                    input=True,
                    input_device_index=loopback["index"],
                    frames_per_buffer=chunk_frames,
                    stream_callback=_callback,
                )
                stream.start_stream()
                self.streaming = True
                ready_ev.set()

                while not stop_ev.is_set() and stream.is_active():
                    stop_ev.wait(0.1)
            except Exception as exc:
                log.warning("Desktop UDP audio stream stopped: %s", exc)
                err_holder.append(str(exc))
                ready_ev.set()
            finally:
                self.streaming = False
                if stream is not None:
                    try:
                        stream.stop_stream()
                        stream.close()
                    except Exception:
                        pass
                pa.terminate()
                try:
                    sock.close()
                except Exception:
                    pass

        self._stop_event = stop_ev
        self._stream_thread = threading.Thread(target=_worker, name="multidock-audio-udp", daemon=True)
        self._stream_thread.start()
        await asyncio.to_thread(ready_ev.wait, 5.0)
        if err_holder:
            raise RuntimeError(err_holder[0])
        return {
            "streaming": True,
            "route": self.output_route,
            "quality": quality,
            "latency": latency,
            "sample_rate": native_rate,
            "channels": effective_channels,
            "codec": codec,
        }

    def stop_desktop_stream(self) -> dict[str, Any]:
        if self._stop_event is not None:
            self._stop_event.set()
        if self._stream_thread is not None and self._stream_thread.is_alive():
            self._stream_thread.join(timeout=2.0)
        self._stop_event = None
        self._stream_thread = None
        self.streaming = False
        return {"streaming": False}

    async def send_test_tone(self, host: str, token: str, duration_s: float = 0.6) -> dict[str, Any]:
        """Send a gentle 440Hz chime over the authenticated UDP audio bridge."""
        self.stop_desktop_stream()
        sample_rate = 48_000
        sink_info = await self.start_sink(sample_rate=sample_rate, channels=1, codec="pcm16", buffer_ms=50)
        stream_id = bytes.fromhex(str(sink_info.get("stream_id", "")))
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            frame_samples = 480  # 10ms @ 48kHz
            total_frames = int((sample_rate * duration_s) / frame_samples)
            for seq in range(total_frames):
                pcm = bytearray()
                for j in range(frame_samples):
                    i = seq * frame_samples + j
                    env = min(1.0, i / 1200.0, ((total_frames * frame_samples) - i) / 2400.0)
                    val = int(12000 * env * math.sin(2.0 * math.pi * 440.0 * i / sample_rate))
                    pcm.extend(struct.pack("<h", val))
                sock.sendto(stream_id + struct.pack(">I", seq) + bytes(pcm), (host, self.audio_port))
                await asyncio.sleep(0.01)
        finally:
            sock.close()
        return {"played": True, "route": self.output_route}

    def summary(self) -> dict[str, Any]:
        return {
            "sink_running": self.sink_running,
            "streaming": self.streaming,
            "audio_port": self.audio_port,
            "route": self.output_route,
            "quality": self.active_quality,
            "latency": self.active_latency,
            "devices": self.list_loopback_devices(),
        }
