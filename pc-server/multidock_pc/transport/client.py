"""Authenticated async WebSocket client for the MultiDock control channel."""

from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable
import logging
import socket
from typing import Any

import aiohttp

from ..protocol import Envelope, MAX_MESSAGE_BYTES, ProtocolError, decode_envelope, encode_envelope
from ..security import compute_hmac_proof, validate_pairing_code, validate_token

log = logging.getLogger(__name__)

EventCallback = Callable[[Envelope], Awaitable[None]]
BinaryCallback = Callable[[bytes], None]


class AuthError(PermissionError):
    """Raised when the HMAC-SHA256 pairing handshake fails."""


class MultiDockClient:
    """Connects to the Android MultiDock WebSocket server with mandatory HMAC auth."""

    def __init__(
        self,
        host: str,
        port: int,
        token: str = "",
        *,
        request_timeout: float = 10.0,
    ) -> None:
        self.host = host
        self.port = port
        self._token = validate_token(token) if token else ""
        self.request_timeout = request_timeout

        self._session: aiohttp.ClientSession | None = None
        self._ws: aiohttp.ClientWebSocketResponse | None = None
        self._reader_task: asyncio.Task[None] | None = None
        self._pending: dict[str, asyncio.Future[Envelope]] = {}
        self._event_callbacks: list[EventCallback] = []
        self._binary_callbacks: list[BinaryCallback] = []
        self._authenticated = False
        self.device_info: dict[str, Any] = {}

    @property
    def connected(self) -> bool:
        return self._ws is not None and not self._ws.closed and self._authenticated

    def on_event(self, callback: EventCallback) -> None:
        self._event_callbacks.append(callback)

    def on_binary(self, callback: BinaryCallback) -> None:
        self._binary_callbacks.append(callback)

    @staticmethod
    def _enable_tcp_nodelay(ws: aiohttp.ClientWebSocketResponse) -> None:
        try:
            conn = getattr(ws, "_conn", None)
            transport = getattr(conn, "transport", None) if conn else None
            sock = transport.get_extra_info("socket") if transport else None
            if sock is not None:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except Exception:
            pass

    async def connect(self) -> dict[str, Any]:
        if self.connected:
            return self.device_info
        if not self._token:
            raise AuthError("No pairing token configured; pair with 6-digit code first.")

        url = f"ws://{self.host}:{self.port}"
        self._session = aiohttp.ClientSession()
        try:
            self._ws = await self._session.ws_connect(
                url,
                max_msg_size=4 * 1024 * 1024,  # Allows H.264 keyframes; JSON envelopes stay capped at 64 KiB
                heartbeat=20.0,
                timeout=aiohttp.ClientWSTimeout(ws_close=self.request_timeout),
            )
            self._enable_tcp_nodelay(self._ws)
            await self._perform_handshake()
        except Exception:
            await self.close()
            raise

        self._reader_task = asyncio.create_task(self._read_loop(), name="multidock-ws-reader")
        return self.device_info

    async def pair_with_code(
        self,
        code: str,
        *,
        client_name: str | None = None,
        approval_timeout: float = 60.0,
    ) -> tuple[str, dict[str, Any]]:
        """Pair with the Android device using the 6-digit code and user confirmation."""
        normalized_code = validate_pairing_code(code)
        await self.close()

        url = f"ws://{self.host}:{self.port}"
        self._session = aiohttp.ClientSession()
        try:
            self._ws = await self._session.ws_connect(
                url,
                max_msg_size=4 * 1024 * 1024,  # Allows H.264 keyframes; JSON envelopes stay capped at 64 KiB
                heartbeat=20.0,
                timeout=aiohttp.ClientWSTimeout(ws_close=self.request_timeout),
            )
            raw_challenge = await asyncio.wait_for(self._ws.receive(), timeout=self.request_timeout)
            if raw_challenge.type != aiohttp.WSMsgType.TEXT:
                raise AuthError("Expected auth challenge before pairing")
            challenge = decode_envelope(raw_challenge.data)
            if challenge.module != "auth" or challenge.action != "challenge":
                raise AuthError("Unexpected handshake message during pairing")

            req = Envelope(
                id="pair-1",
                module="auth",
                action="pair_request",
                payload={
                    "code": normalized_code,
                    "client_name": (client_name or socket.gethostname())[:64],
                },
            )
            await self._ws.send_str(encode_envelope(req))

            raw_result = await asyncio.wait_for(self._ws.receive(), timeout=approval_timeout)
            if raw_result.type != aiohttp.WSMsgType.TEXT:
                raise AuthError("Conexão encerrada antes da confirmação no celular")
            result = decode_envelope(raw_result.data)
            if result.module != "auth" or result.action != "pair_ok" or result.ok is not True:
                raise AuthError(result.error or "Pareamento recusado ou código inválido")

            issued_token = validate_token(str(result.payload.get("token", "")))
            self._token = issued_token
            self._authenticated = True
            self.device_info = {k: v for k, v in result.payload.items() if k != "token"}
        except Exception:
            await self.close()
            raise

        self._reader_task = asyncio.create_task(self._read_loop(), name="multidock-ws-reader")
        return issued_token, self.device_info

    async def _perform_handshake(self) -> None:
        assert self._ws is not None
        raw_challenge = await asyncio.wait_for(self._ws.receive(), timeout=self.request_timeout)
        if raw_challenge.type != aiohttp.WSMsgType.TEXT:
            raise AuthError(f"Expected auth challenge text frame, got {raw_challenge.type}")

        challenge = decode_envelope(raw_challenge.data)
        if challenge.module != "auth" or challenge.action != "challenge":
            raise AuthError(f"Unexpected handshake message: {challenge.module}.{challenge.action}")

        nonce = challenge.payload.get("nonce", "")
        proof = compute_hmac_proof(self._token, nonce)
        response = Envelope(
            id=challenge.id,
            module="auth",
            action="response",
            payload={"proof": proof},
        )
        await self._ws.send_str(encode_envelope(response))

        raw_result = await asyncio.wait_for(self._ws.receive(), timeout=self.request_timeout)
        if raw_result.type != aiohttp.WSMsgType.TEXT:
            raise AuthError("Connection closed before auth confirmation (check pairing token)")

        result = decode_envelope(raw_result.data)
        if result.module != "auth" or result.action != "ok" or result.ok is not True:
            raise AuthError(result.error or "Authentication rejected by Android device")

        self._authenticated = True
        self.device_info = dict(result.payload)

    async def request(
        self,
        module: str,
        action: str,
        payload: dict[str, Any] | None = None,
        *,
        timeout: float | None = None,
    ) -> Envelope:
        if not self.connected or self._ws is None:
            raise ConnectionError("Not connected to Android MultiDock service")

        env = Envelope(module=module, action=action, payload=payload or {})
        loop = asyncio.get_running_loop()
        fut: asyncio.Future[Envelope] = loop.create_future()
        self._pending[env.id] = fut
        try:
            await self._ws.send_str(encode_envelope(env))
            return await asyncio.wait_for(fut, timeout=timeout or self.request_timeout)
        finally:
            self._pending.pop(env.id, None)

    async def _read_loop(self) -> None:
        assert self._ws is not None
        try:
            async for msg in self._ws:
                if msg.type == aiohttp.WSMsgType.BINARY:
                    data = msg.data
                    for bcb in self._binary_callbacks:
                        try:
                            bcb(data)
                        except Exception:
                            log.exception("Binary frame callback failed")
                elif msg.type == aiohttp.WSMsgType.TEXT:
                    try:
                        env = decode_envelope(msg.data)
                    except ProtocolError as exc:
                        log.warning("Dropped invalid protocol message: %s", exc)
                        continue
                    fut = self._pending.get(env.id)
                    if fut is not None and not fut.done():
                        fut.set_result(env)
                    else:
                        for cb in self._event_callbacks:
                            try:
                                await cb(env)
                            except Exception:
                                log.exception("Event callback failed for %s.%s", env.module, env.action)
                elif msg.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.ERROR):
                    break
        finally:
            self._authenticated = False
            for fut in self._pending.values():
                if not fut.done():
                    fut.set_exception(ConnectionError("MultiDock WebSocket disconnected"))
            self._pending.clear()

    async def close(self) -> None:
        self._authenticated = False
        if self._reader_task is not None:
            self._reader_task.cancel()
            try:
                await self._reader_task
            except asyncio.CancelledError:
                pass
            self._reader_task = None
        if self._ws is not None and not self._ws.closed:
            await self._ws.close()
        self._ws = None
        if self._session is not None and not self._session.closed:
            await self._session.close()
        self._session = None
