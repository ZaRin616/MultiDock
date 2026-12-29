"""Versioned JSON envelope protocol (v1) with strict trust-boundary validation."""

from __future__ import annotations

from dataclasses import dataclass, field
import json
import re
from typing import Any
import uuid

PROTOCOL_VERSION = 1
MAX_MESSAGE_BYTES = 262_144  # 256 KiB (supports clipboard text & camera thumbnails)
ALLOWED_MODULES = frozenset({
    "auth",
    "core",
    "network",
    "bluetooth",
    "input",
    "audio",
    "gamepad",
    "screen",
})
_ACTION_RE = re.compile(r"^[a-z0-9_.-]{1,64}$")
_ID_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")


class ProtocolError(ValueError):
    """Raised when an incoming or outgoing protocol message violates the v1 schema."""


@dataclass(frozen=True)
class Envelope:
    module: str
    action: str
    payload: dict[str, Any] = field(default_factory=dict)
    id: str = field(default_factory=lambda: uuid.uuid4().hex[:16])
    v: int = PROTOCOL_VERSION
    ok: bool | None = None
    error: str | None = None

    def to_dict(self) -> dict[str, Any]:
        data: dict[str, Any] = {
            "v": self.v,
            "id": self.id,
            "module": self.module,
            "action": self.action,
            "payload": self.payload,
        }
        if self.ok is not None:
            data["ok"] = self.ok
        if self.error is not None:
            data["error"] = self.error
        return data


def _validate_envelope_fields(
    *,
    v: Any,
    msg_id: Any,
    module: Any,
    action: Any,
    payload: Any,
    ok: Any = None,
    error: Any = None,
) -> Envelope:
    if v != PROTOCOL_VERSION:
        raise ProtocolError(f"Unsupported protocol version: {v!r}")
    if not isinstance(msg_id, str) or not _ID_RE.match(msg_id):
        raise ProtocolError(f"Invalid message id: {msg_id!r}")
    if not isinstance(module, str) or module not in ALLOWED_MODULES:
        raise ProtocolError(f"Disallowed or unknown module: {module!r}")
    if not isinstance(action, str) or not _ACTION_RE.match(action):
        raise ProtocolError(f"Invalid action name: {action!r}")
    if not isinstance(payload, dict):
        raise ProtocolError("payload must be a JSON object")
    if ok is not None and not isinstance(ok, bool):
        raise ProtocolError("ok must be a boolean when present")
    if error is not None and not isinstance(error, str):
        raise ProtocolError("error must be a string when present")
    return Envelope(
        v=v,
        id=msg_id,
        module=module,
        action=action,
        payload=payload,
        ok=ok,
        error=error,
    )


def encode_envelope(envelope: Envelope) -> str:
    validated = _validate_envelope_fields(
        v=envelope.v,
        msg_id=envelope.id,
        module=envelope.module,
        action=envelope.action,
        payload=envelope.payload,
        ok=envelope.ok,
        error=envelope.error,
    )
    encoded = json.dumps(validated.to_dict(), separators=(",", ":"), ensure_ascii=False)
    if len(encoded.encode("utf-8")) > MAX_MESSAGE_BYTES:
        raise ProtocolError(f"Encoded message exceeds {MAX_MESSAGE_BYTES} byte limit")
    return encoded


def decode_envelope(raw: str | bytes) -> Envelope:
    raw_bytes = raw.encode("utf-8") if isinstance(raw, str) else raw
    if len(raw_bytes) > MAX_MESSAGE_BYTES:
        raise ProtocolError(f"Incoming message exceeds {MAX_MESSAGE_BYTES} byte limit")
    try:
        parsed = json.loads(raw_bytes.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ProtocolError(f"Invalid JSON payload: {exc}") from exc
    if not isinstance(parsed, dict):
        raise ProtocolError("Envelope root must be a JSON object")
    return _validate_envelope_fields(
        v=parsed.get("v"),
        msg_id=parsed.get("id"),
        module=parsed.get("module"),
        action=parsed.get("action"),
        payload=parsed.get("payload", {}),
        ok=parsed.get("ok"),
        error=parsed.get("error"),
    )
