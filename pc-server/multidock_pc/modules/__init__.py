"""Modular peripheral adapters (network, bluetooth, audio, input, gamepad, screen)."""

from .base import ModuleRegistry, MultiDockModule
from .bluetooth import BluetoothModule
from .gamepad import GamepadModule
from .input_hid import InputModule
from .network import NetworkModule
from .screen import ScreenModule
from .sensors import AudioModule

__all__ = [
    "AudioModule",
    "BluetoothModule",
    "GamepadModule",
    "InputModule",
    "ModuleRegistry",
    "NetworkModule",
    "MultiDockModule",
    "ScreenModule",
]
