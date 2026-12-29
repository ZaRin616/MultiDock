"""Zero-dependency Windows native helpers (Win32 SendInput HID, Clipboard, System Proxy)."""

from __future__ import annotations

import ctypes
from ctypes import wintypes
import logging
import sys

log = logging.getLogger(__name__)

IS_WINDOWS = sys.platform == "win32"

# Virtual key codes for media and shortcuts
MEDIA_KEYS: dict[str, int] = {
    "play_pause": 0xB3,
    "next": 0xB0,
    "prev": 0xB1,
    "stop": 0xB2,
    "vol_up": 0xAF,
    "vol_down": 0xAE,
    "vol_mute": 0xAD,
}

SPECIAL_KEYS: dict[str, int] = {
    "enter": 0x0D,
    "backspace": 0x08,
    "tab": 0x09,
    "escape": 0x1B,
    "space": 0x20,
    "left": 0x25,
    "up": 0x26,
    "right": 0x27,
    "down": 0x28,
    "ctrl": 0x11,
    "alt": 0x12,
    "win": 0x5B,
    "delete": 0x2E,
}

if IS_WINDOWS:
    import winreg

    _user32 = ctypes.windll.user32
    _kernel32 = ctypes.windll.kernel32
    _wininet = ctypes.windll.wininet

    _INPUT_MOUSE = 0
    _INPUT_KEYBOARD = 1
    _MOUSEEVENTF_MOVE = 0x0001
    _MOUSEEVENTF_LEFTDOWN = 0x0002
    _MOUSEEVENTF_LEFTUP = 0x0004
    _MOUSEEVENTF_RIGHTDOWN = 0x0008
    _MOUSEEVENTF_RIGHTUP = 0x0010
    _MOUSEEVENTF_WHEEL = 0x0800
    _KEYEVENTF_KEYUP = 0x0002
    _KEYEVENTF_UNICODE = 0x0004
    _CF_UNICODETEXT = 13
    _GMEM_MOVEABLE = 0x0002

    _ULONG_PTR = ctypes.c_ulonglong if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_ulong

    class _MOUSEINPUT(ctypes.Structure):
        _fields_ = [
            ("dx", wintypes.LONG),
            ("dy", wintypes.LONG),
            ("mouseData", wintypes.DWORD),
            ("dwFlags", wintypes.DWORD),
            ("time", wintypes.DWORD),
            ("dwExtraInfo", _ULONG_PTR),
        ]

    class _KEYBDINPUT(ctypes.Structure):
        _fields_ = [
            ("wVk", wintypes.WORD),
            ("wScan", wintypes.WORD),
            ("dwFlags", wintypes.DWORD),
            ("time", wintypes.DWORD),
            ("dwExtraInfo", _ULONG_PTR),
        ]

    class _INPUT_UNION(ctypes.Union):
        _fields_ = [("mi", _MOUSEINPUT), ("ki", _KEYBDINPUT)]

    class _INPUT(ctypes.Structure):
        _anonymous_ = ("u",)
        _fields_ = [("type", wintypes.DWORD), ("u", _INPUT_UNION)]

    _user32.SendInput.argtypes = [wintypes.UINT, ctypes.c_void_p, ctypes.c_int]
    _user32.SendInput.restype = wintypes.UINT

    def _send_inputs(*inputs: _INPUT) -> None:
        arr = (_INPUT * len(inputs))(*inputs)
        _user32.SendInput(len(inputs), ctypes.byref(arr), ctypes.sizeof(_INPUT))


def move_mouse(dx: int, dy: int) -> None:
    if not IS_WINDOWS:
        return
    dx = max(-2000, min(2000, int(dx)))
    dy = max(-2000, min(2000, int(dy)))
    inp = _INPUT(type=_INPUT_MOUSE, mi=_MOUSEINPUT(dx=dx, dy=dy, dwFlags=_MOUSEEVENTF_MOVE))
    _send_inputs(inp)


def move_mouse_abs(x: int, y: int) -> None:
    if not IS_WINDOWS:
        return
    _user32.SetCursorPos(int(x), int(y))


def get_cursor_pos() -> tuple[int, int] | None:
    if not IS_WINDOWS:
        return None
    pt = wintypes.POINT()
    if _user32.GetCursorPos(ctypes.byref(pt)):
        return (int(pt.x), int(pt.y))
    return None


def list_monitors() -> list[dict[str, int | str]]:
    """Enumerate all physical and virtual Windows displays via EnumDisplayMonitors."""
    if not IS_WINDOWS:
        return [{"index": 0, "name": "Monitor 1", "left": 0, "top": 0, "right": 1920, "bottom": 1080, "width": 1920, "height": 1080}]

    monitors: list[dict[str, int | str]] = []

    class _RECT(ctypes.Structure):
        _fields_ = [("left", wintypes.LONG), ("top", wintypes.LONG), ("right", wintypes.LONG), ("bottom", wintypes.LONG)]

    MonitorEnumProc = ctypes.WINFUNCTYPE(
        wintypes.BOOL, wintypes.HMONITOR, wintypes.HDC, ctypes.POINTER(_RECT), wintypes.LPARAM
    )

    def _cb(_hmon, _hdc, rect_ptr, _lparam):
        r = rect_ptr.contents
        idx = len(monitors)
        w = r.right - r.left
        h = r.bottom - r.top
        monitors.append(
            {
                "index": idx,
                "name": f"Monitor {idx + 1} ({w}x{h})",
                "left": r.left,
                "top": r.top,
                "right": r.right,
                "bottom": r.bottom,
                "width": w,
                "height": h,
            }
        )
        return True

    _user32.EnumDisplayMonitors(0, 0, MonitorEnumProc(_cb), 0)
    return monitors or [{"index": 0, "name": "Monitor 1", "left": 0, "top": 0, "right": 1920, "bottom": 1080, "width": 1920, "height": 1080}]


def set_monitor_best_resolution(monitor_index: int, target_w: int, target_h: int) -> tuple[int, int] | None:
    """Switch a secondary Windows display to the closest supported resolution matching the phone's aspect ratio."""
    if not IS_WINDOWS or monitor_index <= 0 or target_w <= 0 or target_h <= 0:
        return None

    class _MONITORINFOEXW(ctypes.Structure):
        _fields_ = [
            ("cbSize", wintypes.DWORD),
            ("rcMonitor", wintypes.RECT),
            ("rcWork", wintypes.RECT),
            ("dwFlags", wintypes.DWORD),
            ("szDevice", wintypes.WCHAR * 32),
        ]

    class _DEVMODEW(ctypes.Structure):
        _fields_ = [
            ("dmDeviceName", wintypes.WCHAR * 32),
            ("dmSpecVersion", wintypes.WORD),
            ("dmDriverVersion", wintypes.WORD),
            ("dmSize", wintypes.WORD),
            ("dmDriverExtra", wintypes.WORD),
            ("dmFields", wintypes.DWORD),
            ("dmPositionX", wintypes.LONG),
            ("dmPositionY", wintypes.LONG),
            ("dmDisplayOrientation", wintypes.DWORD),
            ("dmDisplayFixedOutput", wintypes.DWORD),
            ("dmColor", ctypes.c_short),
            ("dmDuplex", ctypes.c_short),
            ("dmYResolution", ctypes.c_short),
            ("dmTTOption", ctypes.c_short),
            ("dmCollate", ctypes.c_short),
            ("dmFormName", wintypes.WCHAR * 32),
            ("dmLogPixels", wintypes.WORD),
            ("dmBitsPerPel", wintypes.DWORD),
            ("dmPelsWidth", wintypes.DWORD),
            ("dmPelsHeight", wintypes.DWORD),
            ("dmDisplayFlags", wintypes.DWORD),
            ("dmDisplayFrequency", wintypes.DWORD),
            ("dmICMMethod", wintypes.DWORD),
            ("dmICMIntent", wintypes.DWORD),
            ("dmMediaType", wintypes.DWORD),
            ("dmDitherType", wintypes.DWORD),
            ("dmReserved1", wintypes.DWORD),
            ("dmReserved2", wintypes.DWORD),
            ("dmPanningWidth", wintypes.DWORD),
            ("dmPanningHeight", wintypes.DWORD),
        ]

    # Resolve Win32 device name (e.g. \\.\DISPLAY2) for monitor_index
    device_names: list[str] = []
    MonitorEnumProc = ctypes.WINFUNCTYPE(
        wintypes.BOOL, wintypes.HMONITOR, wintypes.HDC, ctypes.POINTER(wintypes.RECT), wintypes.LPARAM
    )

    def _cb(hmon, _hdc, _rect, _lparam):
        info = _MONITORINFOEXW()
        info.cbSize = ctypes.sizeof(_MONITORINFOEXW)
        if _user32.GetMonitorInfoW(hmon, ctypes.byref(info)):
            device_names.append(info.szDevice)
        return True

    _user32.EnumDisplayMonitors(0, 0, MonitorEnumProc(_cb), 0)
    if monitor_index >= len(device_names):
        return None
    dev_name = device_names[monitor_index]

    # Cap target width to <= 1920 for smooth wireless streaming while preserving phone aspect ratio
    desired_ratio = target_w / float(target_h)
    desired_w = min(target_w, 1920)
    desired_h = max(360, int(round(desired_w / desired_ratio)))

    best_mode: _DEVMODEW | None = None
    best_score = float("inf")
    idx = 0
    while True:
        dm = _DEVMODEW()
        dm.dmSize = ctypes.sizeof(_DEVMODEW)
        if not _user32.EnumDisplaySettingsW(dev_name, idx, ctypes.byref(dm)):
            break
        idx += 1
        w, h = int(dm.dmPelsWidth), int(dm.dmPelsHeight)
        if w < 800 or h < 480 or w > 1920:
            continue
        ratio_diff = abs((w / float(h)) - desired_ratio)
        size_diff = (abs(w - desired_w) + abs(h - desired_h)) / 2000.0
        score = ratio_diff * 5.0 + size_diff
        if score < best_score:
            best_score = score
            best_mode = dm

    if best_mode is None:
        return None

    # Apply resolution (DM_PELSWIDTH | DM_PELSHEIGHT = 0x180000)
    best_mode.dmFields = 0x180000
    res = _user32.ChangeDisplaySettingsExW(dev_name, ctypes.byref(best_mode), 0, 0, 0)
    if res == 0:
        return (int(best_mode.dmPelsWidth), int(best_mode.dmPelsHeight))
    return None


def click_mouse(button: str = "left", double: bool = False) -> None:
    if not IS_WINDOWS:
        return
    down = _MOUSEEVENTF_RIGHTDOWN if button == "right" else _MOUSEEVENTF_LEFTDOWN
    up = _MOUSEEVENTF_RIGHTUP if button == "right" else _MOUSEEVENTF_LEFTUP
    count = 2 if double else 1
    for _ in range(count):
        _send_inputs(
            _INPUT(type=_INPUT_MOUSE, mi=_MOUSEINPUT(dwFlags=down)),
            _INPUT(type=_INPUT_MOUSE, mi=_MOUSEINPUT(dwFlags=up)),
        )


def scroll_mouse(delta: int) -> None:
    if not IS_WINDOWS:
        return
    delta = max(-1200, min(1200, int(delta)))
    inp = _INPUT(
        type=_INPUT_MOUSE,
        mi=_MOUSEINPUT(mouseData=ctypes.c_uint32(delta).value, dwFlags=_MOUSEEVENTF_WHEEL),
    )
    _send_inputs(inp)


def press_vk(vk: int) -> None:
    if not IS_WINDOWS:
        return
    _send_inputs(
        _INPUT(type=_INPUT_KEYBOARD, ki=_KEYBDINPUT(wVk=vk, dwFlags=0)),
        _INPUT(type=_INPUT_KEYBOARD, ki=_KEYBDINPUT(wVk=vk, dwFlags=_KEYEVENTF_KEYUP)),
    )


def type_unicode_text(text: str) -> None:
    if not IS_WINDOWS or not text:
        return
    for ch in text[:500]:
        code = ord(ch)
        if ch == "\n":
            press_vk(0x0D)
            continue
        _send_inputs(
            _INPUT(type=_INPUT_KEYBOARD, ki=_KEYBDINPUT(wScan=code, dwFlags=_KEYEVENTF_UNICODE)),
            _INPUT(
                type=_INPUT_KEYBOARD,
                ki=_KEYBDINPUT(wScan=code, dwFlags=_KEYEVENTF_UNICODE | _KEYEVENTF_KEYUP),
            ),
        )


def lock_workstation() -> None:
    if IS_WINDOWS:
        _user32.LockWorkStation()


def get_clipboard_text() -> str:
    if not IS_WINDOWS:
        return ""
    if not _user32.OpenClipboard(0):
        return ""
    try:
        handle = _user32.GetClipboardData(_CF_UNICODETEXT)
        if not handle:
            return ""
        _kernel32.GlobalLock.restype = ctypes.c_void_p
        ptr = _kernel32.GlobalLock(handle)
        if not ptr:
            return ""
        try:
            return ctypes.wstring_at(ptr)
        finally:
            _kernel32.GlobalUnlock(handle)
    finally:
        _user32.CloseClipboard()


def set_clipboard_text(text: str) -> bool:
    if not IS_WINDOWS:
        return False
    encoded = (text + "\0").encode("utf-16-le")
    if not _user32.OpenClipboard(0):
        return False
    try:
        _user32.EmptyClipboard()
        _kernel32.GlobalAlloc.restype = ctypes.c_void_p
        _kernel32.GlobalLock.restype = ctypes.c_void_p
        hmem = _kernel32.GlobalAlloc(_GMEM_MOVEABLE, len(encoded))
        if not hmem:
            return False
        ptr = _kernel32.GlobalLock(hmem)
        ctypes.memmove(ptr, encoded, len(encoded))
        _kernel32.GlobalUnlock(hmem)
        _user32.SetClipboardData(_CF_UNICODETEXT, hmem)
        return True
    finally:
        _user32.CloseClipboard()


_PROXY_REG_PATH = r"Software\Microsoft\Windows\CurrentVersion\Internet Settings"


def set_windows_proxy(enabled: bool, server: str = "") -> dict[str, object]:
    """Enable or disable the current user's Windows HTTP/HTTPS proxy cleanly."""
    if not IS_WINDOWS:
        return {"enabled": False, "server": ""}
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, _PROXY_REG_PATH, 0, winreg.KEY_SET_VALUE) as key:
        winreg.SetValueEx(key, "ProxyEnable", 0, winreg.REG_DWORD, 1 if enabled else 0)
        if enabled and server:
            winreg.SetValueEx(key, "ProxyServer", 0, winreg.REG_SZ, server)
    # Notify Windows Internet/WinINet clients of settings change
    _wininet.InternetSetOptionW(0, 39, 0, 0)  # INTERNET_OPTION_SETTINGS_CHANGED
    _wininet.InternetSetOptionW(0, 37, 0, 0)  # INTERNET_OPTION_REFRESH
    return {"enabled": enabled, "server": server if enabled else ""}


def get_windows_proxy() -> dict[str, object]:
    if not IS_WINDOWS:
        return {"enabled": False, "server": ""}
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, _PROXY_REG_PATH, 0, winreg.KEY_READ) as key:
            enabled = bool(winreg.QueryValueEx(key, "ProxyEnable")[0])
            try:
                server = str(winreg.QueryValueEx(key, "ProxyServer")[0])
            except FileNotFoundError:
                server = ""
            return {"enabled": enabled, "server": server}
    except OSError:
        return {"enabled": False, "server": ""}
