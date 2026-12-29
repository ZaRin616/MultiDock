"""Unit tests for the v1 JSON envelope protocol and boundary limits."""

import pytest

from multidock_pc.protocol import (
    Envelope,
    MAX_MESSAGE_BYTES,
    ProtocolError,
    decode_envelope,
    encode_envelope,
)


def test_envelope_roundtrip():
    env = Envelope(id="req-1", module="network", action="status", payload={"detail": True})
    raw = encode_envelope(env)
    decoded = decode_envelope(raw)
    assert decoded == env


def test_rejects_oversized_payload():
    big = "x" * (MAX_MESSAGE_BYTES + 100)
    with pytest.raises(ProtocolError):
        decode_envelope(big)
    with pytest.raises(ProtocolError):
        encode_envelope(Envelope(module="core", action="ping", payload={"blob": big}))


def test_rejects_disallowed_module_and_version():
    with pytest.raises(ProtocolError):
        decode_envelope('{"v":2,"id":"1","module":"core","action":"ping","payload":{}}')
    with pytest.raises(ProtocolError):
        decode_envelope('{"v":1,"id":"1","module":"shell","action":"exec","payload":{}}')
    with pytest.raises(ProtocolError):
        decode_envelope('{"v":1,"id":"1","module":"core","action":"BAD ACTION!","payload":{}}')
