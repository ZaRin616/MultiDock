"""Unit tests for the PC Screen streaming module and monitor presets."""

import pytest

from multidock_pc.modules.screen import SCREEN_QUALITY_PRESETS, SCREEN_RES_PRESETS, ScreenModule


def test_screen_presets_and_summary():
    assert set(SCREEN_RES_PRESETS) == {"720p", "900p", "1080p"}
    assert set(SCREEN_QUALITY_PRESETS) == {"light", "balanced", "high"}
    mod = ScreenModule(client=None)
    snap = mod.summary()
    assert snap["running"] is False
    assert isinstance(snap["monitors"], list) and len(snap["monitors"]) >= 1
    assert mod.select_preferred_extended_monitor([{"index": 0}, {"index": 1}]) == 1
    assert mod.select_preferred_extended_monitor([{"index": 0}]) == 0


def test_screen_rejects_invalid_preset():
    import asyncio

    mod = ScreenModule(client=None)
    with pytest.raises(ValueError):
        asyncio.run(mod.start_stream(resolution="8k"))
    with pytest.raises(ValueError):
        asyncio.run(mod.start_stream(quality="ultra-invalid"))


def test_wifi_coexistence_guardrail_blocks_audio_and_screen_together():
    import asyncio
    import aiohttp
    from aiohttp import web
    from multidock_pc.main import create_web_app
    from multidock_pc.modules import AudioModule, ModuleRegistry, ScreenModule
    from multidock_pc.transport.client import MultiDockClient

    async def scenario():
        client = MultiDockClient("127.0.0.1", 8765)
        reg = ModuleRegistry()
        aud = AudioModule(client)
        scr = ScreenModule(client)
        reg.register(aud)
        reg.register(scr)

        app, csrf = create_web_app(client, reg, transport="wifi")
        runner = web.AppRunner(app)
        await runner.setup()
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        port = site._server.sockets[0].getsockname()[1]

        try:
            async with aiohttp.ClientSession() as http:
                headers = {"X-MultiDock-Session": csrf}
                aud.streaming = True
                async with http.post(f"http://127.0.0.1:{port}/api/screen", headers=headers, json={"action": "start"}) as r:
                    assert r.status == 409
                aud.streaming = False

                scr.running = True
                async with http.post(f"http://127.0.0.1:{port}/api/audio", headers=headers, json={"action": "start"}) as r:
                    assert r.status == 409
                scr.running = False
        finally:
            await runner.cleanup()

    asyncio.run(scenario())


def test_mirror_binary_h264_and_config_cache():
    import struct
    from multidock_pc.modules.screen import MIRROR_VIDEO_MAGIC, ScreenModule

    mod = ScreenModule(client=None)
    sps_pkt = struct.pack("<4sBBHHq", MIRROR_VIDEO_MAGIC, 1, 0, 1280, 576, 0) + b"\x00\x00\x00\x01\x67\x42"
    mod.handle_binary(sps_pkt)
    assert mod.mirror_active is True
    assert mod.mirror_width == 1280
    assert mod.mirror_height == 576
    assert mod._mirror_sps_pps == sps_pkt
    assert mod.summary()["mirror"]["frames"] == 1
