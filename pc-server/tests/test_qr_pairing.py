"""Tests for offline QR Code pairing (SVG generation, single-use secret, replay rejection)."""

import asyncio
from urllib.parse import parse_qs, urlparse

import aiohttp

from multidock_pc.security import generate_token
from multidock_pc.transport.qr_pair import QrPairingServer


def test_qr_pairing_single_use_and_replay_rejection():
    async def scenario():
        captured = {}

        async def on_complete(ip: str, port: int, token: str):
            captured["ip"] = ip
            captured["port"] = port
            captured["token"] = token
            return {"device": "ScanPhone"}

        srv = QrPairingServer(on_complete, port=0)
        try:
            session = await srv.start_session(pc_ip="127.0.0.1")
            assert "<svg" in session["svg"]
            assert session["uri"].startswith("multidock://pair?")
            qs = parse_qs(urlparse(session["uri"]).query)
            secret = qs["secret"][0]
            port = int(qs["pair_port"][0])
            url = f"http://127.0.0.1:{port}/complete"
            tok = generate_token()

            async with aiohttp.ClientSession() as http:
                # 1. Wrong secret rejected
                async with http.post(url, json={"secret": "wrong", "token": tok, "phone_port": 8765}) as r:
                    assert r.status == 403

                # 2. Valid secret succeeds
                async with http.post(url, json={"secret": secret, "token": tok, "phone_port": 8765}) as r:
                    assert r.status == 200
                    body = await r.json()
                    assert body["ok"] is True
                    assert captured["token"] == tok

                # 3. Replay with same secret rejected (burned)
                await asyncio.sleep(0.05)
                try:
                    async with http.post(url, json={"secret": secret, "token": tok, "phone_port": 8765}) as r:
                        assert r.status == 403
                except aiohttp.ClientError:
                    pass  # Server already closed after single-use completion
        finally:
            await srv.stop()

    asyncio.run(scenario())
