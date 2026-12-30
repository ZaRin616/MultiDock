"""Native Windows desktop window and system tray host for MultiDock."""

from __future__ import annotations

import asyncio
import ctypes
import logging
import sys
import threading
from pathlib import Path

from .config import MultiDockConfig
from .main import run_hub

log = logging.getLogger("multidock_pc.desktop")

_APP_TITLE = "MultiDock"
_APP_ID = "MultiDock.Desktop.App"
_WEB_DIR = Path(__file__).parent / "web"
_ICO_PATH = _WEB_DIR / "multidock.ico"
_LOGO_PATH = _WEB_DIR / "logo.png"


def _set_app_user_model_id() -> None:
    if sys.platform != "win32":
        return
    try:
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(_APP_ID)
    except Exception:
        pass


def _apply_windows_chrome(title: str, ico_path: Path) -> None:
    """Apply MultiDock .ico to titlebar/taskbar and dark obsidian caption bar on Windows."""
    if sys.platform != "win32":
        return
    try:
        user32 = ctypes.windll.user32
        hwnd = user32.FindWindowW(None, title)
        if not hwnd:
            return

        if ico_path.is_file():
            IMAGE_ICON = 1
            LR_LOADFROMFILE = 0x0010
            WM_SETICON = 0x0080
            ICON_SMALL = 0
            ICON_BIG = 1
            user32.LoadImageW.restype = ctypes.c_void_p
            user32.SendMessageW.argtypes = [
                ctypes.c_void_p,
                ctypes.c_uint,
                ctypes.c_size_t,
                ctypes.c_void_p,
            ]
            small_ico = user32.LoadImageW(None, str(ico_path), IMAGE_ICON, 16, 16, LR_LOADFROMFILE)
            big_ico = user32.LoadImageW(None, str(ico_path), IMAGE_ICON, 48, 48, LR_LOADFROMFILE)
            if small_ico:
                user32.SendMessageW(hwnd, WM_SETICON, ICON_SMALL, small_ico)
            if big_ico:
                user32.SendMessageW(hwnd, WM_SETICON, ICON_BIG, big_ico)

        # Immersive dark title bar (Win10 1903+ / Win11) + obsidian caption tint (Win11)
        dwmapi = ctypes.windll.dwmapi
        dark_val = ctypes.c_int(1)
        dwmapi.DwmSetWindowAttribute(hwnd, 20, ctypes.byref(dark_val), ctypes.sizeof(dark_val))
        caption_bgr = ctypes.c_int(0x00130A07)  # #070A13 in COLORREF (0x00BBGGRR)
        dwmapi.DwmSetWindowAttribute(hwnd, 35, ctypes.byref(caption_bgr), ctypes.sizeof(caption_bgr))
    except Exception as exc:
        log.debug("Could not apply Windows chrome styling: %s", exc)


def run_desktop_app(config: MultiDockConfig) -> None:
    """Launch the local MultiDock hub in background and open the native desktop window + system tray."""
    import pystray
    import webview
    from PIL import Image

    _set_app_user_model_id()

    ready_event = threading.Event()
    quitting = threading.Event()
    hub_state: dict[str, object] = {}

    def _hub_worker() -> None:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        stop_event = asyncio.Event()
        hub_state["loop"] = loop
        hub_state["stop_event"] = stop_event
        try:
            loop.run_until_complete(
                run_hub(config, ready_event=ready_event, stop_event=stop_event)
            )
        except Exception as exc:
            log.exception("MultiDock background hub error: %s", exc)
            ready_event.set()
        finally:
            loop.close()

    hub_thread = threading.Thread(target=_hub_worker, name="MultiDock-Hub", daemon=True)
    hub_thread.start()
    ready_event.wait(timeout=10.0)

    url = f"http://{config.web_host}:{config.web_port}/"
    win_holder: dict[str, Any] = {"fullscreen": False}

    class _DesktopApi:
        def toggle_fullscreen(self) -> bool:
            w = win_holder.get("window")
            if w is not None:
                w.toggle_fullscreen()
                win_holder["fullscreen"] = not win_holder["fullscreen"]
            return bool(win_holder["fullscreen"])

        def exit_fullscreen(self) -> bool:
            w = win_holder.get("window")
            if w is not None and win_holder.get("fullscreen"):
                w.toggle_fullscreen()
                win_holder["fullscreen"] = False
            return False

    window = webview.create_window(
        _APP_TITLE,
        url=url,
        width=1080,
        height=720,
        min_size=(860, 580),
        background_color="#070A13",
        js_api=_DesktopApi(),
    )
    win_holder["window"] = window

    tray_icon_holder: dict[str, pystray.Icon] = {}

    def _show_window(_icon=None, _item=None) -> None:
        try:
            window.show()
            window.restore()
            _apply_windows_chrome(_APP_TITLE, _ICO_PATH)
        except Exception:
            pass

    def _quit_app(_icon=None, _item=None) -> None:
        if quitting.is_set():
            return
        quitting.set()
        tray = tray_icon_holder.get("icon")
        if tray is not None:
            try:
                tray.stop()
            except Exception:
                pass
        try:
            window.destroy()
        except Exception:
            pass
        loop = hub_state.get("loop")
        stop_event = hub_state.get("stop_event")
        if isinstance(loop, asyncio.AbstractEventLoop) and isinstance(stop_event, asyncio.Event):
            try:
                loop.call_soon_threadsafe(stop_event.set)
            except Exception:
                pass

    def _on_closing() -> bool:
        if quitting.is_set():
            return True
        # Hide to system tray instead of terminating active audio/gamepad/screen sessions
        window.hide()
        return False

    def _on_shown() -> None:
        _apply_windows_chrome(_APP_TITLE, _ICO_PATH)

    window.events.closing += _on_closing
    window.events.shown += _on_shown
    window.events.loaded += _on_shown

    icon_img_path = _ICO_PATH if _ICO_PATH.is_file() else _LOGO_PATH
    try:
        tray_image = Image.open(icon_img_path)
        tray = pystray.Icon(
            "MultiDock",
            tray_image,
            _APP_TITLE,
            menu=pystray.Menu(
                pystray.MenuItem("Abrir MultiDock", _show_window, default=True),
                pystray.Menu.SEPARATOR,
                pystray.MenuItem("Sair", _quit_app),
            ),
        )
        tray_icon_holder["icon"] = tray
        tray.run_detached()
    except Exception as exc:
        log.warning("System tray unavailable: %s", exc)

    try:
        webview.start(gui="edgechromium", debug=False)
    finally:
        _quit_app()
        hub_thread.join(timeout=4.0)
