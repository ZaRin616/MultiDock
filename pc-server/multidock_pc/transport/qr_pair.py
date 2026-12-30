"""Offline QR Code pairing (WhatsApp-Web style: PC shows QR -> Android scans -> auto-connects).

Security:
- Ephemeral 192-bit single-use secret valid for 120 seconds.
- Constant-time comparison; secret is burned immediately on first valid exchange.
- Uses request.remote (real TCP peer IP) so the phone cannot spoof another host.
"""

from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable
import io
import logging
import socket
import time
from typing import Any
from urllib.parse import urlencode

from aiohttp import web
import qrcode
from qrcode.image.svg import SvgPathImage

from ..security import constant_time_equals, generate_token, validate_token

log = logging.getLogger(__name__)

PairCompleteCallback = Callable[[str, int, str], Awaitable[dict[str, Any]]]


def detect_lan_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def render_qr_svg(data: str) -> str:
    qr = qrcode.QRCode(
        version=None,
        error_correction=qrcode.constants.ERROR_CORRECT_M,
        box_size=8,
        border=2,
    )
    qr.add_data(data)
    qr.make(fit=True)
    img = qr.make_image(image_factory=SvgPathImage)
    buf = io.BytesIO()
    img.save(buf)
    return buf.getvalue().decode("utf-8")


class QrPairingServer:
    """Temporary LAN HTTP endpoint (:8769) that accepts a single authenticated QR pairing handshake."""

    def __init__(
        self,
        on_complete: PairCompleteCallback,
        *,
        port: int = 8769,
        ttl_seconds: float = 120.0,
    ) -> None:
        self.on_complete = on_complete
        self.port = port
        self.ttl_seconds = ttl_seconds
        self._secret: str = ""
        self._expires_at: float = 0.0
        self._runner: web.AppRunner | None = None
        self._bound_port: int = port
        self.generation: int = 0

    @property
    def bound_port(self) -> int:
        return self._bound_port

    def _rotate_secret(self) -> None:
        self._secret = generate_token(24)
        self._expires_at = time.monotonic() + self.ttl_seconds
        self.generation += 1

    async def start_session(self, *, pc_ip: str | None = None, force: bool = True) -> dict[str, Any]:
        if self._runner is None:
            app = web.Application()
            app.router.add_post("/complete", self._handle_complete)
            self._runner = web.AppRunner(app)
            await self._runner.setup()
            site = web.TCPSite(self._runner, "0.0.0.0", self.port)
            await site.start()
            self._bound_port = site._server.sockets[0].getsockname()[1]

        if force or not self._secret or time.monotonic() >= self._expires_at:
            self._rotate_secret()
        lan_ip = pc_ip or detect_lan_ip()
        uri = "multidock://pair?" + urlencode(
            {"pc_ip": lan_ip, "pair_port": self._bound_port, "secret": self._secret}
        )
        return {
            "uri": uri,
            "svg": render_qr_svg(uri),
            "expires_in": max(1, int(self._expires_at - time.monotonic())),
            "generation": self.generation,
            "pc_ip": lan_ip,
        }

    async def stop(self) -> None:
        self._secret = ""
        self._expires_at = 0.0
        if self._runner is not None:
            await self._runner.cleanup()
            self._runner = None

    async def _handle_complete(self, request: web.Request) -> web.Response:
        if not self._secret or time.monotonic() > self._expires_at:
            self._rotate_secret()
            return web.json_response({"error": "QR renovado no PC. Escaneie novamente."}, status=403)
        try:
            body: dict[str, Any] = await request.json()
        except Exception:
            return web.json_response({"error": "JSON inválido"}, status=400)

        provided = str(body.get("secret", ""))
        if not provided or not constant_time_equals(provided, self._secret):
            self.generation += 1
            return web.json_response({"error": "QR atualizado no PC. Escaneie novamente."}, status=403)

        try:
            token = validate_token(str(body.get("token", "")))
        except ValueError as exc:
            return web.json_response({"error": str(exc)}, status=400)

        phone_port = int(body.get("phone_port", 8765))
        if not (1 <= phone_port <= 65535):
            return web.json_response({"error": "Porta inválida"}, status=400)

        # Single-use: burn secret immediately before connecting
        self._secret = ""
        self._expires_at = 0.0

        phone_ip = request.remote or "127.0.0.1"
        try:
            info = await self.on_complete(phone_ip, phone_port, token)
        except Exception as exc:
            log.warning("QR pairing connect failed for %s: %s", phone_ip, exc)
            self._rotate_secret()
            return web.json_response({"error": str(exc)}, status=502)

        asyncio.create_task(self.stop())
        return web.json_response({"ok": True, "device": info})
