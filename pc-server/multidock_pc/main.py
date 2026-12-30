"""CLI entrypoint and local loopback web dashboard for MultiDock PC."""

from __future__ import annotations

import argparse
import asyncio
import logging
import threading
from pathlib import Path
from typing import Any

from aiohttp import web

from .config import MultiDockConfig
from .modules import (
    AudioModule,
    BluetoothModule,
    GamepadModule,
    InputModule,
    ModuleRegistry,
    NetworkModule,
    ScreenModule,
)
from .modules.screen import open_windows_display_settings
from .security import TokenStore, constant_time_equals, generate_token
from .transport import AdbBridge, AuthError, LanDiscovery, MultiDockClient
from .transport.qr_pair import QrPairingServer
from .transport.usb_net import discover_usb_tethering_gateway

log = logging.getLogger("multidock_pc")
_DASHBOARD_PATH = Path(__file__).parent / "web" / "dashboard.html"
_LOGO_PATH = Path(__file__).parent / "web" / "logo.png"
_FONTS_DIR = Path(__file__).parent / "web" / "fonts"


def create_web_app(
    client: MultiDockClient,
    registry: ModuleRegistry,
    *,
    session_token: str | None = None,
    token_store: TokenStore | None = None,
    discovery: LanDiscovery | None = None,
    transport: str = "wifi",
) -> tuple[web.Application, str]:
    """Create the local HTTP dashboard & control API with CSRF session-token protection."""
    csrf_token = session_token or generate_token(24)
    dashboard_html = _DASHBOARD_PATH.read_text(encoding="utf-8").replace(
        "__MULTIDOCK_SESSION__", csrf_token
    )

    @web.middleware
    async def csrf_middleware(request: web.Request, handler):
        if request.method == "POST":
            provided = request.headers.get("X-MultiDock-Session", "")
            if not provided or not constant_time_equals(provided, csrf_token):
                return web.json_response({"error": "Sessão inválida"}, status=403)
        return await handler(request)

    app = web.Application(middlewares=[csrf_middleware])

    def _err(exc: Exception, status: int = 400) -> web.Response:
        return web.json_response({"error": str(exc)}, status=status)

    async def index(_: web.Request) -> web.Response:
        return web.Response(text=dashboard_html, content_type="text/html")

    async def logo(_: web.Request) -> web.StreamResponse:
        return web.FileResponse(_LOGO_PATH)

    current_transport = transport
    qr_server: QrPairingServer | None = None

    async def api_status(_: web.Request) -> web.Response:
        return web.json_response(
            {
                "connected": client.connected,
                "transport": current_transport,
                "host": client.host,
                "device": client.device_info,
                "discovered_phones": discovery.active_peers() if discovery else [],
                "qr_generation": qr_server.generation if qr_server is not None else 0,
                "modules": registry.snapshot(),
            }
        )

    async def api_transport(request: web.Request) -> web.Response:
        nonlocal current_transport
        body: dict[str, Any] = await request.json()
        mode = str(body.get("mode", "")).lower()
        if mode not in ("usb", "wifi"):
            return web.json_response({"error": "Modo deve ser 'usb' ou 'wifi'."}, status=400)

        if mode == "usb":
            # 1. Preferred zero-developer-mode path: USB Tethering (RNDIS) network interface
            usb_ip = await discover_usb_tethering_gateway()
            if usb_ip:
                try:
                    existing_token = client._token
                    await client.close()
                    client.host = usb_ip
                    current_transport = "usb"
                    net = registry.get("network")
                    if isinstance(net, NetworkModule):
                        net.proxy_host = usb_ip
                    scr = registry.get("screen")
                    if isinstance(scr, ScreenModule):
                        scr.transport = "usb"
                    if not existing_token and token_store is not None:
                        existing_token = token_store.get(usb_ip) or ""
                    if existing_token:
                        client._token = existing_token
                        await client.connect()
                        if token_store is not None:
                            token_store.save(usb_ip, existing_token)
                    return web.json_response(
                        {"ok": True, "transport": "usb", "host": usb_ip, "connected": client.connected}
                    )
                except Exception as exc:
                    return _err(exc)

            # 2. Silent fallback: ADB if already authorized over USB
            try:
                adb = AdbBridge()
                serial = await adb.setup_forward(client.port, client.port)
                net = registry.get("network")
                if isinstance(net, NetworkModule):
                    await adb.setup_forward(net.proxy_port, net.proxy_port, serial=serial)
                    net.proxy_host = "127.0.0.1"
                scr = registry.get("screen")
                if isinstance(scr, ScreenModule):
                    await adb.setup_reverse(scr.stream_port, scr.stream_port, serial=serial)
                    scr.transport = "usb"
                await client.close()
                client.host = "127.0.0.1"
                current_transport = "usb"
                if token_store is not None and not client._token:
                    saved = token_store.get("127.0.0.1")
                    if saved:
                        client._token = saved
                if client._token:
                    await client.connect()
                return web.json_response({"ok": True, "transport": "usb", "serial": serial, "connected": client.connected})
            except Exception:
                return web.json_response(
                    {
                        "error": "Nenhum celular detectado no cabo USB. Plugue um cabo de dados e ative o Vínculo USB no celular."
                    },
                    status=400,
                )
        else:
            host = str(body.get("host", "")).strip() or client.host
            current_transport = "wifi"
            scr = registry.get("screen")
            if isinstance(scr, ScreenModule):
                scr.transport = "wifi"
            net = registry.get("network")
            if isinstance(net, NetworkModule) and host != "127.0.0.1":
                net.proxy_host = host
            if host and host != "127.0.0.1":
                await client.close()
                client.host = host
                if token_store is not None and not client._token:
                    saved = token_store.get(host)
                    if saved:
                        client._token = saved
                if client._token:
                    try:
                        await client.connect()
                    except Exception:
                        pass
            return web.json_response({"ok": True, "transport": "wifi", "connected": client.connected})

    async def _complete_qr_pair(phone_ip: str, phone_port: int, token: str) -> dict[str, Any]:
        await client.close()
        client.host = phone_ip
        client.port = phone_port
        client._token = token
        net = registry.get("network")
        if isinstance(net, NetworkModule):
            net.proxy_host = phone_ip
        info = await client.connect()
        if token_store is not None:
            token_store.save(phone_ip, token)
        for mod_name in ("network", "bluetooth"):
            try:
                mod = registry.get(mod_name)
                if hasattr(mod, "get_status"):
                    await mod.get_status()
            except Exception:
                pass
        return info

    async def api_pair_qr(request: web.Request) -> web.Response:
        nonlocal qr_server
        if qr_server is None:
            qr_server = QrPairingServer(_complete_qr_pair)
        force = request.query.get("force", "0") == "1"
        data = await qr_server.start_session(force=force)
        return web.json_response({"ok": True, **data})

    async def api_pair(request: web.Request) -> web.Response:
        body: dict[str, Any] = await request.json()
        code = str(body.get("code", ""))
        new_host = str(body.get("host", "")).strip()
        if new_host:
            client.host = new_host
            net = registry.get("network")
            if isinstance(net, NetworkModule):
                net.proxy_host = new_host
        try:
            issued_token, info = await client.pair_with_code(code)
            if token_store is not None:
                token_store.save(client.host, issued_token)
            # Refresh initial module states right after pairing
            for mod_name in ("network", "bluetooth"):
                mod = registry.get(mod_name)
                if hasattr(mod, "get_status"):
                    try:
                        await mod.get_status()
                    except Exception:
                        pass
        except (ValueError, AuthError, ConnectionError, OSError, asyncio.TimeoutError) as exc:
            return _err(exc)
        return web.json_response({"ok": True, "device": info})

    async def api_network_proxy(request: web.Request) -> web.Response:
        body: dict[str, Any] = await request.json()
        action = body.get("action")
        net = registry.get("network")
        assert isinstance(net, NetworkModule)
        try:
            if action == "start":
                res = await net.start_proxy()
            elif action == "stop":
                res = await net.stop_proxy()
            elif action == "refresh":
                res = await net.get_status()
            elif action == "win_on":
                res = net.set_system_proxy(True)
            elif action == "win_off":
                res = net.set_system_proxy(False)
            else:
                return web.json_response({"error": "Ação inválida"}, status=400)
        except Exception as exc:
            return _err(exc)
        return web.json_response({"ok": True, "result": res})

    async def api_network_tethering(_: web.Request) -> web.Response:
        net = registry.get("network")
        assert isinstance(net, NetworkModule)
        try:
            res = await net.open_tethering_settings()
        except Exception as exc:
            return _err(exc)
        return web.json_response({"ok": True, "result": res})

    async def api_bt_scan(request: web.Request) -> web.Response:
        body: dict[str, Any] = await request.json()
        duration_ms = int(body.get("duration_ms", 5000))
        bt = registry.get("bluetooth")
        assert isinstance(bt, BluetoothModule)
        try:
            res = await bt.start_scan(duration_ms=duration_ms)
        except Exception as exc:
            return _err(exc)
        return web.json_response({"ok": True, "result": res})

    async def api_bt_connect(request: web.Request) -> web.Response:
        body: dict[str, Any] = await request.json()
        address = str(body.get("address", ""))
        disconnect = bool(body.get("disconnect", False))
        bt = registry.get("bluetooth")
        assert isinstance(bt, BluetoothModule)
        try:
            res = await (bt.disconnect_gatt(address) if disconnect else bt.connect_gatt(address))
        except Exception as exc:
            return _err(exc)
        return web.json_response({"ok": True, "result": res})

    async def api_audio(request: web.Request) -> web.Response:
        body: dict[str, Any] = await request.json()
        action = body.get("action")
        audio = registry.get("audio")
        assert isinstance(audio, AudioModule)
        try:
            if action == "start":
                if current_transport == "wifi":
                    try:
                        scr = registry.get("screen")
                        if isinstance(scr, ScreenModule) and scr.running:
                            return web.json_response(
                                {
                                    "error": "No modo Wi-Fi, Áudio e Tela não podem rodar juntos para evitar travamentos no Bluetooth. Pare a Tela ou conecte via cabo USB."
                                },
                                status=409,
                            )
                    except KeyError:
                        pass
                dev_idx = body.get("device_index")
                quality = str(body.get("quality", "balanced"))
                latency = str(body.get("latency", "balanced"))
                res = await audio.start_desktop_stream(
                    client.host,
                    client._token,
                    device_index=int(dev_idx) if dev_idx is not None and str(dev_idx) != "" else None,
                    quality=quality,
                    latency=latency,
                )
            elif action == "stop":
                res = await audio.stop_sink()
            elif action == "test":
                res = await audio.send_test_tone(client.host, client._token)
            else:
                return web.json_response({"error": "Ação de áudio inválida"}, status=400)
        except Exception as exc:
            return _err(exc)
        return web.json_response({"ok": True, "result": res})

    async def api_input_toggle(request: web.Request) -> web.Response:
        body: dict[str, Any] = await request.json()
        inp = registry.get("input")
        assert isinstance(inp, InputModule)
        inp.enabled = bool(body.get("enabled", True))
        return web.json_response({"ok": True, "enabled": inp.enabled})

    async def api_screen(request: web.Request) -> web.Response:
        body: dict[str, Any] = await request.json()
        action = body.get("action")
        scr = registry.get("screen")
        assert isinstance(scr, ScreenModule)
        try:
            if action == "start":
                if current_transport == "wifi":
                    try:
                        aud = registry.get("audio")
                        if isinstance(aud, AudioModule) and aud.streaming:
                            return web.json_response(
                                {
                                    "error": "No modo Wi-Fi, Tela e Áudio não podem rodar juntos para evitar travamentos no Bluetooth. Pare o Áudio ou conecte via cabo USB."
                                },
                                status=409,
                            )
                    except KeyError:
                        pass
                res = await scr.start_stream(
                    monitor_index=int(body.get("monitor_index", 0)),
                    resolution=str(body.get("resolution", "720p")),
                    quality=str(body.get("quality", "balanced")),
                    fps=int(body.get("fps", 20)),
                )
            elif action == "configure":
                res = scr.configure(
                    quality=body.get("quality"),
                    fps=body.get("fps"),
                )
            elif action == "disconnect":
                res = await scr.stop_stream(restore_single_display=True)
            elif action == "mirror_stop":
                res = await scr.stop_mirror_receiver(notify_phone=True)
            elif action == "mirror_wake":
                res = await scr.wake_phone_screen()
            elif action == "mirror_touch":
                res = await scr.inject_mirror_touch(
                    float(body.get("nx", 0.5)),
                    float(body.get("ny", 0.5)),
                    end_nx=float(body["end_nx"]) if body.get("end_nx") is not None else None,
                    end_ny=float(body["end_ny"]) if body.get("end_ny") is not None else None,
                    duration_ms=int(body.get("duration_ms", 120)),
                )
            elif action == "stop":
                res = await scr.stop_stream()
            elif action == "display_settings":
                res = {"opened": open_windows_display_settings()}
            else:
                return web.json_response({"error": "Ação inválida"}, status=400)
        except Exception as exc:
            return _err(exc)
        return web.json_response({"ok": True, "result": res})

    async def api_gamepad(request: web.Request) -> web.Response:
        body: dict[str, Any] = await request.json()
        action = body.get("action")
        gp = registry.get("gamepad")
        assert isinstance(gp, GamepadModule)
        try:
            if action == "start":
                res = gp.activate()
            elif action == "stop":
                res = gp.deactivate()
            elif action == "configure":
                res = gp.configure(body)
            elif action == "reset_map":
                res = gp.reset_mapping()
            elif action == "test_rumble":
                res = await gp.test_rumble(motor=str(body.get("motor", "both")))
            else:
                return web.json_response({"error": "Ação inválida"}, status=400)
        except Exception as exc:
            return _err(exc)
        return web.json_response({"ok": True, "result": res})

    async def ws_mirror(request: web.Request) -> web.WebSocketResponse:
        ws = web.WebSocketResponse(max_msg_size=0)
        await ws.prepare(request)
        scr = registry.get("screen")
        assert isinstance(scr, ScreenModule)
        scr.register_mirror_ws(ws)
        try:
            async for _ in ws:
                pass
        finally:
            scr.unregister_mirror_ws(ws)
        return ws

    app.router.add_get("/", index)
    app.router.add_get("/logo.png", logo)
    app.router.add_static("/fonts", _FONTS_DIR)
    app.router.add_get("/ws/mirror", ws_mirror)
    app.router.add_get("/api/status", api_status)
    app.router.add_post("/api/transport", api_transport)
    app.router.add_get("/api/pair/qr", api_pair_qr)
    app.router.add_post("/api/pair", api_pair)
    app.router.add_post("/api/network/proxy", api_network_proxy)
    app.router.add_post("/api/network/tethering", api_network_tethering)
    app.router.add_post("/api/bluetooth/scan", api_bt_scan)
    app.router.add_post("/api/bluetooth/connect", api_bt_connect)
    app.router.add_post("/api/audio", api_audio)
    app.router.add_post("/api/input", api_input_toggle)
    app.router.add_post("/api/screen", api_screen)
    app.router.add_post("/api/gamepad", api_gamepad)
    return app, csrf_token


async def run_hub(
    config: MultiDockConfig,
    *,
    ready_event: threading.Event | None = None,
    stop_event: asyncio.Event | None = None,
) -> None:
    config.validate()
    target_host = "127.0.0.1" if config.transport == "usb" else config.host

    adb: AdbBridge | None = None
    resolved_serial: str | None = None
    if config.transport == "usb":
        try:
            adb = AdbBridge()
            resolved_serial = await adb.setup_forward(
                config.control_port, config.control_port, serial=config.adb_serial
            )
            await adb.setup_forward(config.proxy_port, config.proxy_port, serial=resolved_serial)
            await adb.setup_forward(8767, 8767, serial=resolved_serial)
            log.info("ADB USB forwarding active for device %s", resolved_serial)
        except Exception as exc:
            log.warning("USB ADB forward skipped at startup: %s", exc)

    discovery = LanDiscovery()
    await discovery.start()

    token_store = TokenStore()
    effective_token = config.token or token_store.get(target_host) or ""

    client = MultiDockClient(
        host=target_host,
        port=config.control_port,
        token=effective_token,
        request_timeout=config.request_timeout,
    )
    registry = ModuleRegistry()
    net = NetworkModule(client, proxy_host=target_host, proxy_port=config.proxy_port)
    registry.register(net)
    registry.register(BluetoothModule(client))
    audio_mod = AudioModule(client)
    registry.register(audio_mod)
    registry.register(InputModule(client))
    gamepad_mod = GamepadModule(client)
    registry.register(gamepad_mod)
    screen_mod = ScreenModule(client, transport=config.transport)
    screen_mod._audio_busy_check = lambda: audio_mod.streaming
    screen_mod._stop_pc_audio_cb = audio_mod.stop_sink
    registry.register(screen_mod)
    client.on_event(registry.dispatch_event)
    client.on_binary(gamepad_mod.handle_binary)
    client.on_binary(screen_mod.handle_binary)

    if effective_token:
        try:
            await client.connect()
            log.info("Connected and authenticated to Android device: %s", client.device_info)
            try:
                await net.get_status()
            except Exception:
                pass
        except Exception as exc:
            log.warning("Auto-connect failed (%s). Pair via dashboard at http://%s:%d", exc, config.web_host, config.web_port)
    else:
        log.info("No saved pairing token for %s. Pair using the 6-digit code in the dashboard.", target_host)

    app, _ = create_web_app(
        client, registry, token_store=token_store, discovery=discovery, transport=config.transport
    )
    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, config.web_host, config.web_port)
    await site.start()
    log.info("Dashboard ready at http://%s:%d", config.web_host, config.web_port)
    if ready_event is not None:
        ready_event.set()

    try:
        if stop_event is not None:
            await stop_event.wait()
        else:
            while True:
                await asyncio.sleep(1.0)
    finally:
        await screen_mod.stop_mirror_receiver(notify_phone=False)
        await screen_mod.stop_stream()
        discovery.close()
        await runner.cleanup()
        await client.close()
        if adb is not None and resolved_serial is not None:
            for port in (config.control_port, config.proxy_port, 8767):
                try:
                    await adb.remove_forward(port, serial=resolved_serial)
                except Exception:
                    log.debug("Failed to remove adb forward on port %d", port)


def parse_args(argv: list[str] | None = None) -> MultiDockConfig:
    parser = argparse.ArgumentParser(
        prog="multidock",
        description="MultiDock — use your Android phone as a modular connectivity & peripheral hub.",
    )
    parser.add_argument("--transport", choices=("usb", "wifi"), default="wifi")
    parser.add_argument("--host", default="127.0.0.1", help="Phone LAN IP (for --transport wifi)")
    parser.add_argument("--control-port", type=int, default=8765)
    parser.add_argument("--proxy-port", type=int, default=8766)
    parser.add_argument("--web-host", default="127.0.0.1")
    parser.add_argument("--web-port", type=int, default=8080)
    parser.add_argument("--token", default="", help="Optional pairing token (if omitted, pair via 6-digit code)")
    parser.add_argument("--adb-serial", default=None, help="Optional ADB device serial")
    parser.add_argument("--headless", action="store_true", help="Run background HTTP server without desktop window")
    ns = parser.parse_args(argv)
    return MultiDockConfig(
        transport=ns.transport,
        host=ns.host,
        control_port=ns.control_port,
        proxy_port=ns.proxy_port,
        web_host=ns.web_host,
        web_port=ns.web_port,
        token=ns.token,
        adb_serial=ns.adb_serial,
        headless=ns.headless,
    )


def cli_main(argv: list[str] | None = None) -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(name)s: %(message)s")
    config = parse_args(argv)
    try:
        if config.headless:
            asyncio.run(run_hub(config))
        else:
            from .desktop_app import run_desktop_app

            run_desktop_app(config)
    except KeyboardInterrupt:
        log.info("MultiDock stopped by user.")
