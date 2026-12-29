"""Remote input (Touchpad/Mouse, Keyboard, Media & Shortcut) module for Windows."""

from __future__ import annotations

from typing import Any

from ..protocol import Envelope
from ..win_native import (
    MEDIA_KEYS,
    SPECIAL_KEYS,
    click_mouse,
    lock_workstation,
    move_mouse,
    press_vk,
    scroll_mouse,
    type_unicode_text,
)
from .base import MultiDockModule


class InputModule(MultiDockModule):
    name = "input"

    def __init__(self, client) -> None:
        super().__init__(client)
        self.enabled: bool = True
        self.events_received: int = 0

    async def handle_event(self, envelope: Envelope) -> None:
        if not self.enabled:
            return
        self.events_received += 1
        p = envelope.payload
        if envelope.action == "mouse.move":
            move_mouse(int(p.get("dx", 0)), int(p.get("dy", 0)))
        elif envelope.action == "mouse.click":
            btn = "right" if p.get("button") == "right" else "left"
            click_mouse(btn, double=bool(p.get("double", False)))
        elif envelope.action == "mouse.scroll":
            scroll_mouse(int(p.get("delta", 0)))
        elif envelope.action == "keyboard.text":
            type_unicode_text(str(p.get("text", "")))
        elif envelope.action == "keyboard.key":
            key_name = str(p.get("key", "")).lower()
            vk = SPECIAL_KEYS.get(key_name) or MEDIA_KEYS.get(key_name)
            if vk is not None:
                press_vk(vk)
        elif envelope.action == "media":
            vk = MEDIA_KEYS.get(str(p.get("command", "")).lower())
            if vk is not None:
                press_vk(vk)
        elif envelope.action == "system.lock":
            lock_workstation()

    def summary(self) -> dict[str, Any]:
        return {"enabled": self.enabled, "events_received": self.events_received}
