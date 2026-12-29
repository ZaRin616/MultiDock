"""End-to-end integration tests: HMAC WebSocket handshake, modules, and CSRF-protected dashboard."""

from __future__ import annotations

import asyncio
import secrets

from aiohttp import web
import aiohttp
import pytest

from multidock_pc.main import create_web_app
from multidock_pc.modules import BluetoothModule, ModuleRegistry, NetworkModule
from multidock_pc.protocol import Envelope, decode_envelope, encode_envelope
from multidock_pc.security import TokenStore, generate_token, verify_hmac_proof
from multidock_pc.transport.client import AuthError, MultiDockClient


async def _start_test_android_ws(token: str, *, pair_code: str = "482917"):
    """In-process test double implementing the exact MultiDock Android v1 WS protocol."""
    proxy_running = False

    async def ws_handler(request: web.Request) -> web.WebSocketResponse:
        nonlocal proxy_running
        ws = web.WebSocketResponse()
        await ws.prepare(request)

        nonce = secrets.token_hex(32)
        await ws.send_str(
            encode_envelope(Envelope(id="auth-1", module="auth", action="challenge", payload={"nonce": nonce}))
        )
        msg = await ws.receive()
        env = decode_envelope(msg.data)
        if env.module == "auth" and env.action == "pair_request":
            if env.payload.get("code") != pair_code:
                await ws.send_str(
                    encode_envelope(
                        Envelope(id=env.id, module="auth", action="pair_error", ok=False, error="Invalid code")
                    )
                )
                await ws.close(code=4001, message=b"Invalid code")
                return ws
            await ws.send_str(
                encode_envelope(
                    Envelope(
                        id=env.id,
                        module="auth",
                        action="pair_ok",
                        ok=True,
                        payload={"device": "TestPixel", "token": token, "modules": ["network", "bluetooth"]},
                    )
                )
            )
        else:
            proof = env.payload.get("proof", "")
            if env.module != "auth" or env.action != "response" or not verify_hmac_proof(token, nonce, proof):
                await ws.close(code=4001, message=b"Unauthorized")
                return ws

            await ws.send_str(
                encode_envelope(
                    Envelope(
                        id=env.id,
                        module="auth",
                        action="ok",
                        ok=True,
                        payload={"device": "TestPixel", "modules": ["network", "bluetooth"]},
                    )
                )
            )

        async for frame in ws:
            if frame.type != aiohttp.WSMsgType.TEXT:
                continue
            req = decode_envelope(frame.data)
            if req.module == "network" and req.action == "status":
                reply_payload = {"transport": "wifi", "proxy_running": proxy_running, "proxy_port": 8766}
            elif req.module == "network" and req.action == "proxy.start":
                proxy_running = True
                reply_payload = {"transport": "wifi", "proxy_running": True, "proxy_port": 8766}
            elif req.module == "network" and req.action == "proxy.stop":
                proxy_running = False
                reply_payload = {"transport": "wifi", "proxy_running": False, "proxy_port": 8766}
            elif req.module == "bluetooth" and req.action == "scan.start":
                await ws.send_str(
                    encode_envelope(
                        Envelope(
                            module="bluetooth",
                            action="scan.device",
                            payload={"address": "AA:BB:CC:DD:EE:01", "name": "BT-Headset", "rssi": -54},
                        )
                    )
                )
                reply_payload = {"scanning": True, "devices": []}
            elif req.module == "bluetooth" and req.action == "gatt.connect":
                reply_payload = {"address": req.payload["address"], "connecting": True}
            else:
                reply_payload = {}

            await ws.send_str(
                encode_envelope(
                    Envelope(
                        id=req.id,
                        module=req.module,
                        action=f"{req.action}.result",
                        ok=True,
                        payload=reply_payload,
                    )
                )
            )
        return ws

    app = web.Application()
    app.router.add_get("/", ws_handler)
    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    port = site._server.sockets[0].getsockname()[1]
    return runner, port


def test_full_handshake_modules_and_dashboard_csrf():
    async def scenario():
        token = generate_token()
        runner, port = await _start_test_android_ws(token)
        try:
            # 1. Wrong token must fail authentication
            bad_client = MultiDockClient("127.0.0.1", port, generate_token())
            with pytest.raises(AuthError):
                await bad_client.connect()

            # 2. Valid token connects and drives Network + Bluetooth modules
            client = MultiDockClient("127.0.0.1", port, token)
            registry = ModuleRegistry()
            net = NetworkModule(client)
            bt = BluetoothModule(client)
            registry.register(net)
            registry.register(bt)
            client.on_event(registry.dispatch_event)

            info = await client.connect()
            assert info["device"] == "TestPixel"

            status = await net.get_status()
            assert status["transport"] == "wifi"
            assert status["proxy_running"] is False

            started = await net.start_proxy()
            assert started["proxy_running"] is True

            await bt.start_scan(duration_ms=2000)
            await asyncio.sleep(0.05)
            assert "AA:BB:CC:DD:EE:01" in bt.discovered

            # 3. Dashboard CSRF middleware blocks unauthenticated POST and accepts valid session header
            dash_app, csrf_token = create_web_app(client, registry)
            dash_runner = web.AppRunner(dash_app)
            await dash_runner.setup()
            dash_site = web.TCPSite(dash_runner, "127.0.0.1", 0)
            await dash_site.start()
            dash_port = dash_site._server.sockets[0].getsockname()[1]

            async with aiohttp.ClientSession() as http:
                async with http.get(f"http://127.0.0.1:{dash_port}/api/status") as r:
                    assert r.status == 200
                    body = await r.json()
                    assert body["connected"] is True

                async with http.post(
                    f"http://127.0.0.1:{dash_port}/api/network/proxy",
                    json={"action": "stop"},
                ) as r:
                    assert r.status == 403

                async with http.post(
                    f"http://127.0.0.1:{dash_port}/api/network/proxy",
                    headers={"X-MultiDock-Session": csrf_token},
                    json={"action": "stop"},
                ) as r:
                    assert r.status == 200
                    body = await r.json()
                    assert body["result"]["proxy_running"] is False

            await dash_runner.cleanup()
            await client.close()
        finally:
            await runner.cleanup()

    asyncio.run(scenario())


def test_six_digit_pairing_flow_and_persistence(tmp_path):
    async def scenario():
        token = generate_token()
        runner, port = await _start_test_android_ws(token, pair_code="654321")
        try:
            client = MultiDockClient("127.0.0.1", port)
            with pytest.raises(AuthError):
                await client.pair_with_code("000000")

            store = TokenStore(tmp_path / "tokens.json")
            issued, info = await client.pair_with_code("654 321")
            assert issued == token
            assert info["device"] == "TestPixel"
            assert client.connected is True
            store.save("127.0.0.1", issued)
            assert store.get("127.0.0.1") == token
            await client.close()
        finally:
            await runner.cleanup()

    asyncio.run(scenario())
