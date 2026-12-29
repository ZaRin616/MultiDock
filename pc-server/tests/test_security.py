"""Unit tests for cryptographic auth, proxy headers, and trust-boundary validators."""

import pytest

from multidock_pc.security import (
    TokenStore,
    build_proxy_auth_header,
    compute_hmac_proof,
    generate_token,
    validate_ble_address,
    validate_device_serial,
    validate_pairing_code,
    verify_hmac_proof,
)


def test_hmac_challenge_response_roundtrip():
    token = generate_token()
    nonce = "0123456789abcdef0123456789abcdef"
    proof = compute_hmac_proof(token, nonce)
    assert verify_hmac_proof(token, nonce, proof) is True
    assert verify_hmac_proof(token, nonce, proof.upper()) is True
    assert verify_hmac_proof(generate_token(), nonce, proof) is False
    assert verify_hmac_proof(token, nonce, "0" * 64) is False
    assert verify_hmac_proof(token, nonce, "short") is False


def test_short_token_rejected():
    with pytest.raises(ValueError):
        compute_hmac_proof("too-short", "0123456789abcdef")


def test_proxy_auth_header_format():
    token = generate_token()
    header = build_proxy_auth_header(token)
    assert header.startswith("Basic ")


def test_device_serial_blocks_shell_injection():
    assert validate_device_serial("emulator-5554") == "emulator-5554"
    assert validate_device_serial("192.168.1.5:5555") == "192.168.1.5:5555"
    for bad in ("abc; rm -rf /", "serial && calc", "", "../evil", "space serial"):
        with pytest.raises(ValueError):
            validate_device_serial(bad)


def test_ble_address_validation():
    assert validate_ble_address("aa:bb:cc:dd:ee:ff") == "AA:BB:CC:DD:EE:FF"
    for bad in ("AA:BB:CC", "ZZ:BB:CC:DD:EE:FF", "not-a-mac"):
        with pytest.raises(ValueError):
            validate_ble_address(bad)


def test_pairing_code_validation_and_token_store(tmp_path):
    assert validate_pairing_code("482 917") == "482917"
    assert validate_pairing_code("123-456") == "123456"
    for bad in ("12345", "1234567", "abcdef", ""):
        with pytest.raises(ValueError):
            validate_pairing_code(bad)

    store = TokenStore(tmp_path / "tokens.json")
    assert store.get("192.0.2.10") is None
    tok = generate_token()
    store.save("192.0.2.10", tok)
    assert store.get("192.0.2.10") == tok
