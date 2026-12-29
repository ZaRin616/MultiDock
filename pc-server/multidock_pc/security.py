"""Security primitives: pairing tokens, HMAC-SHA256 auth, and strict input validation."""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
from pathlib import Path
import re
import secrets

_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:-]{1,64}$")
_MAC_RE = re.compile(r"^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
_PAIR_CODE_RE = re.compile(r"^\d{6}$")
_MIN_TOKEN_LEN = 16


def generate_token(nbytes: int = 32) -> str:
    """Return a URL-safe cryptographically random token (>= 256 bits by default)."""
    if nbytes < 16:
        raise ValueError("Token entropy must be at least 16 bytes (128 bits)")
    return secrets.token_urlsafe(nbytes)


def validate_token(token: str) -> str:
    if not isinstance(token, str) or len(token) < _MIN_TOKEN_LEN:
        raise ValueError(f"Pairing token must be at least {_MIN_TOKEN_LEN} characters")
    return token


def compute_hmac_proof(token: str, nonce: str) -> str:
    """Compute HMAC-SHA256 hex digest for the WebSocket auth handshake."""
    validate_token(token)
    if not isinstance(nonce, str) or len(nonce) < 16:
        raise ValueError("Challenge nonce must be at least 16 characters")
    return hmac.new(
        token.encode("utf-8"),
        nonce.encode("utf-8"),
        hashlib.sha256,
    ).hexdigest()


def verify_hmac_proof(token: str, nonce: str, proof: str) -> bool:
    """Verify HMAC-SHA256 proof using constant-time comparison."""
    if not isinstance(proof, str) or len(proof) != 64:
        return False
    expected = compute_hmac_proof(token, nonce)
    return hmac.compare_digest(expected, proof.lower())


def constant_time_equals(a: str, b: str) -> bool:
    return hmac.compare_digest(a.encode("utf-8"), b.encode("utf-8"))


def build_proxy_auth_header(token: str, username: str = "multidock") -> str:
    """Build Proxy-Authorization header value for the authenticated Android HTTP proxy."""
    validate_token(token)
    raw = f"{username}:{token}".encode("utf-8")
    return "Basic " + base64.b64encode(raw).decode("ascii")


def validate_device_serial(serial: str) -> str:
    if not isinstance(serial, str) or not _SERIAL_RE.match(serial):
        raise ValueError(f"Invalid ADB device serial: {serial!r}")
    return serial


def validate_ble_address(address: str) -> str:
    if not isinstance(address, str) or not _MAC_RE.match(address):
        raise ValueError(f"Invalid Bluetooth MAC address: {address!r}")
    return address.upper()


def validate_pairing_code(code: str) -> str:
    if not isinstance(code, str):
        raise ValueError("Pairing code must be a 6-digit string")
    normalized = re.sub(r"[\s-]", "", code)
    if not _PAIR_CODE_RE.match(normalized):
        raise ValueError("Pairing code must contain exactly 6 digits")
    return normalized


class TokenStore:
    """Persists paired device tokens locally in ~/.multidock/tokens.json."""

    def __init__(self, path: Path | None = None) -> None:
        self.path = path or (Path.home() / ".multidock" / "tokens.json")

    def _read_all(self) -> dict[str, str]:
        if not self.path.is_file():
            return {}
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
            return data if isinstance(data, dict) else {}
        except (OSError, json.JSONDecodeError):
            return {}

    def get(self, host: str) -> str | None:
        val = self._read_all().get(host)
        return val if isinstance(val, str) and len(val) >= _MIN_TOKEN_LEN else None

    def save(self, host: str, token: str) -> None:
        validate_token(token)
        data = self._read_all()
        data[host] = token
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.path.write_text(json.dumps(data, indent=2), encoding="utf-8")
