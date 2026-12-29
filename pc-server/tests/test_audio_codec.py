"""Unit tests for G.711 u-law audio compression and latency/quality preset validation."""

import pytest

from multidock_pc.modules.sensors import (
    AUDIO_LATENCY_PRESETS,
    AUDIO_QUALITY_PRESETS,
    encode_ulaw,
)


def _decode_ulaw_byte(u_byte: int) -> int:
    u = (~u_byte) & 0xFF
    sign = u & 0x80
    exp = (u >> 4) & 0x07
    mant = u & 0x0F
    sample = (((mant << 3) + 0x84) << exp) - 0x84
    return -sample if sign else sample


def test_ulaw_encode_decode_accuracy():
    np = pytest.importorskip("numpy")
    samples = np.array([0, 500, -500, 4000, -4000, 16000, -16000, 32000, -32000], dtype=np.int16)
    encoded = encode_ulaw(samples)
    assert len(encoded) == len(samples)
    for orig, enc_b in zip(samples, encoded):
        dec = _decode_ulaw_byte(enc_b)
        assert abs(int(orig) - dec) <= max(64, int(abs(int(orig)) * 0.05))


def test_audio_presets_valid():
    assert set(AUDIO_QUALITY_PRESETS) == {"light", "balanced", "high", "max"}
    assert set(AUDIO_LATENCY_PRESETS) == {"ultra", "balanced", "stable"}
