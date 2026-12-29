"""Unit tests for zero-developer-mode USB Tethering (RNDIS) gateway detection."""

from multidock_pc.transport.usb_net import parse_rndis_gateway_from_ipconfig


def test_detects_rndis_gateway_portuguese_windows():
    sample = """
Adaptador Ethernet Ethernet 2:

   Descrição . . . . . . . . . . . . . . . . : Remote NDIS based Internet Sharing Device
   Endereço IPv4. . . . . . . .  . . . . . . : 192.168.42.55(Preferencial)
   Gateway Padrão. . . . . . . . . . . . . . : 192.168.42.129

Adaptador de Rede sem Fio Wi-Fi:

   Descrição . . . . . . . . . . . . . . . . : Intel(R) Wi-Fi 6
   Gateway Padrão. . . . . . . . . . . . . . : 192.168.0.1
"""
    assert parse_rndis_gateway_from_ipconfig(sample) == "192.168.42.129"


def test_detects_rndis_gateway_english_windows_and_ignores_wifi():
    sample = """
Wireless LAN adapter Wi-Fi:
   Description . . . . . . . . . . . : Intel Wi-Fi
   Default Gateway . . . . . . . . . : 192.168.1.1

Ethernet adapter USB Ethernet:
   Description . . . . . . . . . . . : Android USB Ethernet/RNDIS
   Default Gateway . . . . . . . . . : 172.20.10.1
"""
    assert parse_rndis_gateway_from_ipconfig(sample) == "172.20.10.1"


def test_returns_none_when_no_usb_adapter():
    sample = """
Wireless LAN adapter Wi-Fi:
   Description . . . . . . . . . . . : Intel Wi-Fi
   Default Gateway . . . . . . . . . : 192.168.1.1
"""
    assert parse_rndis_gateway_from_ipconfig(sample) is None
