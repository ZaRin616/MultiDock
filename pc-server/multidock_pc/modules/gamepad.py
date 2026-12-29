"""Virtual Xbox 360 gamepad bridge module (up to 4 Android gamepads -> Windows XInput + rumble + remap)."""

from __future__ import annotations

import asyncio
import json
import logging
import struct
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from ..protocol import Envelope
from .base import MultiDockModule

log = logging.getLogger(__name__)

MAX_PLAYERS = 4
MIN_BUTTON_HOLD_SEC = 0.016  # 16ms min pulse so 60Hz games never miss rapid taps/bursts
BINARY_MAGIC = b"GP"
_BINARY_STRUCT = struct.Struct("<2sIiH6h")  # 24 bytes: magic, seq, dev_id, buttons, 6x int16

# Bitmask shared with Android MainActivity gamepad capture
BTN_A = 1 << 0
BTN_B = 1 << 1
BTN_X = 1 << 2
BTN_Y = 1 << 3
BTN_LB = 1 << 4
BTN_RB = 1 << 5
BTN_BACK = 1 << 6
BTN_START = 1 << 7
BTN_L3 = 1 << 8
BTN_R3 = 1 << 9
BTN_UP = 1 << 10
BTN_DOWN = 1 << 11
BTN_LEFT = 1 << 12
BTN_RIGHT = 1 << 13
BTN_GUIDE = 1 << 14

BUTTON_DEFS: list[tuple[str, int, str]] = [
    ("A", BTN_A, "XUSB_GAMEPAD_A"),
    ("B", BTN_B, "XUSB_GAMEPAD_B"),
    ("X", BTN_X, "XUSB_GAMEPAD_X"),
    ("Y", BTN_Y, "XUSB_GAMEPAD_Y"),
    ("LB", BTN_LB, "XUSB_GAMEPAD_LEFT_SHOULDER"),
    ("RB", BTN_RB, "XUSB_GAMEPAD_RIGHT_SHOULDER"),
    ("BACK", BTN_BACK, "XUSB_GAMEPAD_BACK"),
    ("START", BTN_START, "XUSB_GAMEPAD_START"),
    ("L3", BTN_L3, "XUSB_GAMEPAD_LEFT_THUMB"),
    ("R3", BTN_R3, "XUSB_GAMEPAD_RIGHT_THUMB"),
    ("UP", BTN_UP, "XUSB_GAMEPAD_DPAD_UP"),
    ("DOWN", BTN_DOWN, "XUSB_GAMEPAD_DPAD_DOWN"),
    ("LEFT", BTN_LEFT, "XUSB_GAMEPAD_DPAD_LEFT"),
    ("RIGHT", BTN_RIGHT, "XUSB_GAMEPAD_DPAD_RIGHT"),
    ("GUIDE", BTN_GUIDE, "XUSB_GAMEPAD_GUIDE"),
]

BUTTON_NAMES: list[str] = [name for name, _, _ in BUTTON_DEFS]
_NAME_TO_XUSB: dict[str, str] = {name: attr for name, _, attr in BUTTON_DEFS}
_NAME_TO_BIT: dict[str, int] = {name: bit for name, bit, _ in BUTTON_DEFS}
_DEFAULT_BUTTON_MAP: dict[str, str] = {name: name for name in BUTTON_NAMES}
_VALID_AXIS_TARGETS = {"lx", "-lx", "ly", "-ly", "rx", "-rx", "ry", "-ry"}
_DEFAULT_AXIS_MAP: dict[str, str] = {"lx": "lx", "ly": "ly", "rx": "rx", "ry": "ry"}
_DEFAULT_TRIGGER_MAP: dict[str, str] = {"lt": "lt", "rt": "rt"}

_CONFIG_PATH = Path.home() / ".multidock" / "gamepad_config.json"


def clamp_axis(val: Any) -> float:
    try:
        f = float(val)
    except (TypeError, ValueError):
        return 0.0
    return max(-1.0, min(1.0, f))


def clamp_trigger(val: Any) -> float:
    try:
        f = float(val)
    except (TypeError, ValueError):
        return 0.0
    return max(0.0, min(1.0, f))


@dataclass
class _GamepadSlot:
    slot: int  # 1..4
    device_id: int
    name: str = ""
    pad: Any = None
    events_received: int = 0
    last_rumble_ts: float = 0.0
    active_mask: int = 0
    desired_mask: int = 0
    pressed_at: dict[int, float] = field(default_factory=dict)
    release_handle: Any = None
    last_state: dict[str, Any] = field(
        default_factory=lambda: {
            "buttons": 0,
            "lx": 0.0,
            "ly": 0.0,
            "rx": 0.0,
            "ry": 0.0,
            "lt": 0.0,
            "rt": 0.0,
        }
    )


class GamepadModule(MultiDockModule):
    """Bridges up to 4 Android gamepads into Windows Xbox 360 virtual controllers with rumble & remapping."""

    name = "gamepad"

    def __init__(self, client, *, config_path: Path | None = _CONFIG_PATH) -> None:
        super().__init__(client)
        self._config_path = config_path
        self.enabled: bool = False
        self.driver_error: str = ""
        self.controller_name: str = ""
        self.events_received: int = 0
        self.last_state: dict[str, Any] = {
            "buttons": 0,
            "lx": 0.0,
            "ly": 0.0,
            "rx": 0.0,
            "ry": 0.0,
            "lt": 0.0,
            "rt": 0.0,
        }
        self._vg: Any = None
        self._slots: dict[int, _GamepadSlot] = {}
        self._loop: asyncio.AbstractEventLoop | None = None

        # PC-side calibration & remapping
        self.sensitivity: float = 1.0
        self.deadzone: float = 0.0
        self.invert_ry: bool = False
        self.hair_trigger: bool = False
        self.rumble_enabled: bool = True
        self.button_map: dict[str, str] = dict(_DEFAULT_BUTTON_MAP)
        self.axis_map: dict[str, str] = dict(_DEFAULT_AXIS_MAP)
        self.trigger_map: dict[str, str] = dict(_DEFAULT_TRIGGER_MAP)
        self._load_config()

    def _load_config(self) -> None:
        if self._config_path is None or not self._config_path.is_file():
            return
        try:
            data = json.loads(self._config_path.read_text(encoding="utf-8"))
            self.configure(data, persist=False)
        except Exception:
            pass

    def _save_config(self) -> None:
        if self._config_path is None:
            return
        try:
            self._config_path.parent.mkdir(parents=True, exist_ok=True)
            self._config_path.write_text(
                json.dumps(self.get_config(), indent=2),
                encoding="utf-8",
            )
        except Exception as exc:
            log.debug("Could not persist gamepad config: %s", exc)

    def get_config(self) -> dict[str, Any]:
        return {
            "sensitivity": round(self.sensitivity, 2),
            "deadzone": round(self.deadzone, 3),
            "invert_ry": self.invert_ry,
            "hair_trigger": self.hair_trigger,
            "rumble_enabled": self.rumble_enabled,
            "button_map": dict(self.button_map),
            "axis_map": dict(self.axis_map),
            "trigger_map": dict(self.trigger_map),
            "buttons_list": list(BUTTON_NAMES),
        }

    def configure(self, payload: dict[str, Any], *, persist: bool = True) -> dict[str, Any]:
        if "sensitivity" in payload:
            try:
                self.sensitivity = max(0.5, min(2.0, float(payload["sensitivity"])))
            except (TypeError, ValueError):
                pass
        if "deadzone" in payload:
            try:
                self.deadzone = max(0.0, min(0.35, float(payload["deadzone"])))
            except (TypeError, ValueError):
                pass
        if "invert_ry" in payload:
            self.invert_ry = bool(payload["invert_ry"])
        if "hair_trigger" in payload:
            self.hair_trigger = bool(payload["hair_trigger"])
        if "rumble_enabled" in payload:
            self.rumble_enabled = bool(payload["rumble_enabled"])
        raw_map = payload.get("button_map")
        if isinstance(raw_map, dict):
            for src, dst in raw_map.items():
                s = str(src).upper()
                d = str(dst).upper()
                if s in _NAME_TO_BIT and d in _NAME_TO_BIT:
                    self.button_map[s] = d
        raw_axis = payload.get("axis_map")
        if isinstance(raw_axis, dict):
            for src, dst in raw_axis.items():
                s = str(src).lower()
                d = str(dst).lower()
                if s in _DEFAULT_AXIS_MAP and d in _VALID_AXIS_TARGETS:
                    self.axis_map[s] = d
        raw_trig = payload.get("trigger_map")
        if isinstance(raw_trig, dict):
            for src, dst in raw_trig.items():
                s = str(src).lower()
                d = str(dst).lower()
                if s in _DEFAULT_TRIGGER_MAP and d in _DEFAULT_TRIGGER_MAP:
                    self.trigger_map[s] = d
        if persist:
            self._save_config()
        return self.get_config()

    def reset_mapping(self) -> dict[str, Any]:
        self.button_map = dict(_DEFAULT_BUTTON_MAP)
        self.axis_map = dict(_DEFAULT_AXIS_MAP)
        self.trigger_map = dict(_DEFAULT_TRIGGER_MAP)
        self._save_config()
        return self.get_config()

    def _ensure_vgamepad(self) -> Any:
        if self._vg is not None:
            return self._vg
        try:
            import vgamepad as vg

            self._vg = vg
            self.driver_error = ""
            return vg
        except Exception as exc:
            self.enabled = False
            self.driver_error = (
                f"Driver ViGEmBus necessário para emular Xbox 360 no Windows ({exc})."
            )
            raise RuntimeError(self.driver_error) from exc

    def _create_pad_for_slot(self, slot: _GamepadSlot) -> None:
        if slot.pad is not None:
            return
        vg = self._ensure_vgamepad()
        pad = vg.VX360Gamepad()
        slot.pad = pad
        try:
            dev_id = slot.device_id

            def _on_feedback(_client, _target, large_motor, small_motor, _led, _user_data):
                self._schedule_rumble(dev_id, int(large_motor), int(small_motor))

            pad.register_notification(callback_function=_on_feedback)
        except Exception as exc:
            log.debug("Could not register rumble feedback callback: %s", exc)

    def _schedule_rumble(self, device_id: int, large: int, small: int) -> None:
        if not self.rumble_enabled or self.client is None or not getattr(self.client, "connected", False):
            return
        slot = self._slots.get(device_id)
        now = time.monotonic()
        if slot is not None and (large > 0 or small > 0) and (now - slot.last_rumble_ts) < 0.04:
            return
        if slot is not None:
            slot.last_rumble_ts = now
        loop = self._loop
        if loop is None or loop.is_closed():
            return
        asyncio.run_coroutine_threadsafe(self.send_rumble(device_id, large, small), loop)

    async def send_rumble(self, device_id: int, large: int, small: int) -> dict[str, Any]:
        if self.client is None or not getattr(self.client, "connected", False):
            return {"sent": False}
        try:
            await self.client.request(
                "gamepad",
                "rumble",
                {
                    "device_id": int(device_id),
                    "large": max(0, min(255, int(large))),
                    "small": max(0, min(255, int(small))),
                },
            )
            return {"sent": True}
        except Exception:
            return {"sent": False}

    async def test_rumble(self, motor: str = "both") -> dict[str, Any]:
        targets = list(self._slots.keys()) or [0]
        mode = motor.lower()
        if mode == "stop":
            for dev_id in targets:
                await self.send_rumble(dev_id, 0, 0)
            return {"sent": True, "motor": "stop", "targets": targets}
        large = 200 if mode in ("left", "both") else 0
        small = 200 if mode in ("right", "both") else 0
        sent = False
        for dev_id in targets:
            res = await self.send_rumble(dev_id, large, small)
            sent = sent or bool(res.get("sent"))
        if sent:
            await asyncio.sleep(0.35)
            for dev_id in targets:
                await self.send_rumble(dev_id, 0, 0)
        return {"sent": sent, "motor": mode, "targets": targets}

    def _get_or_create_slot(self, device_id: int, name: str = "") -> _GamepadSlot | None:
        slot = self._slots.get(device_id)
        if slot is not None:
            if name:
                slot.name = name[:64]
            return slot
        if len(self._slots) >= MAX_PLAYERS:
            # Reuse first slot if already at XInput 4-player max
            return next(iter(self._slots.values()))
        used = {s.slot for s in self._slots.values()}
        next_num = next(i for i in range(1, MAX_PLAYERS + 1) if i not in used)
        slot = _GamepadSlot(slot=next_num, device_id=device_id, name=name[:64] if name else f"Controle {next_num}")
        self._slots[device_id] = slot
        return slot

    def activate(self) -> dict[str, Any]:
        self._ensure_vgamepad()
        if not self._slots:
            self._get_or_create_slot(0, "Controle 1")
        for slot in self._slots.values():
            self._create_pad_for_slot(slot)
        self.enabled = True
        self.driver_error = ""
        return {"active": True, "players": len(self._slots)}

    def deactivate(self) -> dict[str, Any]:
        self.enabled = False
        for slot in self._slots.values():
            if slot.pad is not None:
                try:
                    slot.pad.reset()
                    slot.pad.update()
                except Exception:
                    pass
                slot.pad = None
        self._slots.clear()
        return {"active": False}

    def _process_axis(self, val: float) -> float:
        if abs(val) < self.deadzone:
            return 0.0
        return max(-1.0, min(1.0, val * self.sensitivity))

    def _remap_buttons(self, raw_mask: int) -> int:
        out_mask = 0
        for src_name, src_bit, _ in BUTTON_DEFS:
            if raw_mask & src_bit:
                dst_name = self.button_map.get(src_name, src_name)
                out_mask |= _NAME_TO_BIT.get(dst_name, src_bit)
        return out_mask

    def apply_state(self, payload: dict[str, Any]) -> None:
        try:
            device_id = int(payload.get("device_id", 0))
        except (TypeError, ValueError):
            device_id = 0

        raw_mask = int(payload.get("buttons", 0))
        mask = self._remap_buttons(raw_mask)

        raw_axes = {
            "lx": self._process_axis(clamp_axis(payload.get("lx", 0.0))),
            # Android Y axis is -1=up, +1=down; XInput Y axis is +1=up, -1=down
            "ly": self._process_axis(-clamp_axis(payload.get("ly", 0.0))),
            "rx": self._process_axis(clamp_axis(payload.get("rx", 0.0))),
            "ry": self._process_axis(
                clamp_axis(payload.get("ry", 0.0)) if self.invert_ry else -clamp_axis(payload.get("ry", 0.0))
            ),
        }

        def _pick_axis(target: str) -> float:
            spec = self.axis_map.get(target, target)
            neg = spec.startswith("-")
            key = spec[1:] if neg else spec
            val = raw_axes.get(key, 0.0)
            return -val if neg else val

        lx = _pick_axis("lx")
        ly = _pick_axis("ly")
        rx = _pick_axis("rx")
        ry = _pick_axis("ry")

        raw_lt = clamp_trigger(payload.get("lt", 0.0))
        raw_rt = clamp_trigger(payload.get("rt", 0.0))
        if self.hair_trigger:
            if raw_lt > 0.15:
                raw_lt = 1.0
            if raw_rt > 0.15:
                raw_rt = 1.0
        raw_trigs = {"lt": raw_lt, "rt": raw_rt}
        lt = raw_trigs.get(self.trigger_map.get("lt", "lt"), raw_lt)
        rt = raw_trigs.get(self.trigger_map.get("rt", "rt"), raw_rt)

        name = payload.get("device")
        clean_name = name[:64] if isinstance(name, str) and name else ""

        # If placeholder slot 0 exists and a real device_id arrives, migrate slot 0 -> real device_id
        if device_id != 0 and 0 in self._slots and self._slots[0].events_received == 0 and device_id not in self._slots:
            migrated = self._slots.pop(0)
            migrated.device_id = device_id
            if clean_name:
                migrated.name = clean_name
            self._slots[device_id] = migrated

        slot = self._get_or_create_slot(device_id, clean_name)
        assert slot is not None

        effective_mask = self._apply_min_pulse_hold(slot, mask)

        state = {
            "buttons": effective_mask,
            "lx": round(lx, 3),
            "ly": round(ly, 3),
            "rx": round(rx, 3),
            "ry": round(ry, 3),
            "lt": round(lt, 3),
            "rt": round(rt, 3),
        }
        slot.last_state = state
        slot.events_received += 1

        if clean_name:
            self.controller_name = clean_name
        self.last_state = state
        self.events_received += 1

        self._push_to_vgamepad(slot, effective_mask, lx, ly, rx, ry, lt, rt)

    def _apply_min_pulse_hold(self, slot: _GamepadSlot, mask: int) -> int:
        now = time.monotonic()
        slot.desired_mask = mask
        effective = mask
        min_wait: float | None = None

        for _, bit, _ in BUTTON_DEFS:
            was_down = bool(slot.active_mask & bit)
            now_down = bool(mask & bit)
            if now_down and not was_down:
                slot.pressed_at[bit] = now
            elif was_down and not now_down and self._loop is not None and not self._loop.is_closed():
                elapsed = now - slot.pressed_at.get(bit, 0.0)
                if elapsed < MIN_BUTTON_HOLD_SEC:
                    effective |= bit
                    rem = MIN_BUTTON_HOLD_SEC - elapsed
                    if min_wait is None or rem < min_wait:
                        min_wait = rem

        slot.active_mask = effective
        if min_wait is not None and self._loop is not None and not self._loop.is_closed():
            if slot.release_handle is not None:
                slot.release_handle.cancel()
            slot.release_handle = self._loop.call_later(
                min_wait, self._flush_pending_releases, slot.device_id
            )
        return effective

    def _flush_pending_releases(self, device_id: int) -> None:
        slot = self._slots.get(device_id)
        if slot is None:
            return
        slot.release_handle = None
        effective = self._apply_min_pulse_hold(slot, slot.desired_mask)
        st = slot.last_state
        st["buttons"] = effective
        self.last_state = st
        self._push_to_vgamepad(
            slot, effective, st["lx"], st["ly"], st["rx"], st["ry"], st["lt"], st["rt"]
        )

    def _push_to_vgamepad(
        self,
        slot: _GamepadSlot,
        mask: int,
        lx: float,
        ly: float,
        rx: float,
        ry: float,
        lt: float,
        rt: float,
    ) -> None:
        if not self.enabled or self._vg is None:
            return
        if slot.pad is None:
            try:
                self._create_pad_for_slot(slot)
            except Exception:
                return

        xusb = self._vg.XUSB_BUTTON
        for _, bit, attr in BUTTON_DEFS:
            btn = getattr(xusb, attr)
            if mask & bit:
                slot.pad.press_button(button=btn)
            else:
                slot.pad.release_button(button=btn)

        slot.pad.left_joystick_float(x_value_float=lx, y_value_float=ly)
        slot.pad.right_joystick_float(x_value_float=rx, y_value_float=ry)
        slot.pad.left_trigger_float(value_float=lt)
        slot.pad.right_trigger_float(value_float=rt)
        slot.pad.update()

    def handle_binary(self, data: bytes) -> None:
        """Zero-JSON 24-byte fast-path for ultra-low-latency gamepad state frames."""
        if len(data) != _BINARY_STRUCT.size:
            return
        magic, _seq, device_id, buttons, lx_i, ly_i, rx_i, ry_i, lt_i, rt_i = _BINARY_STRUCT.unpack(data)
        if magic != BINARY_MAGIC:
            return
        try:
            self._loop = asyncio.get_running_loop()
        except RuntimeError:
            pass
        if not self.enabled and not self.driver_error:
            try:
                self.activate()
            except Exception:
                pass
        self.apply_state(
            {
                "device_id": device_id,
                "buttons": buttons,
                "lx": lx_i / 32767.0,
                "ly": ly_i / 32767.0,
                "rx": rx_i / 32767.0,
                "ry": ry_i / 32767.0,
                "lt": lt_i / 32767.0,
                "rt": rt_i / 32767.0,
            }
        )

    async def handle_event(self, envelope: Envelope) -> None:
        if envelope.action == "hello":
            dev_id = int(envelope.payload.get("device_id", 0))
            name = str(envelope.payload.get("device", ""))[:64]
            if name:
                self._get_or_create_slot(dev_id, name)
                self.controller_name = name
        elif envelope.action == "state":
            try:
                self._loop = asyncio.get_running_loop()
            except RuntimeError:
                pass
            if not self.enabled and not self.driver_error:
                try:
                    self.activate()
                except Exception:
                    pass
            self.apply_state(envelope.payload)

    def summary(self) -> dict[str, Any]:
        players = [
            {
                "slot": s.slot,
                "device_id": s.device_id,
                "name": s.name or f"Controle {s.slot}",
                "events": s.events_received,
                "active": s.pad is not None,
                "state": s.last_state,
            }
            for s in sorted(self._slots.values(), key=lambda x: x.slot)
        ]
        return {
            "active": self.enabled and any(s.pad is not None for s in self._slots.values()),
            "controller_name": self.controller_name,
            "events_received": self.events_received,
            "driver_error": self.driver_error,
            "state": self.last_state,
            "players": players,
            "max_players": MAX_PLAYERS,
            "config": self.get_config(),
        }
