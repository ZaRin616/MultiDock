"""Unit tests for the virtual Xbox 360 gamepad bridge module."""

from multidock_pc.modules.gamepad import (
    BTN_A,
    BTN_B,
    BTN_RB,
    GamepadModule,
    clamp_axis,
    clamp_trigger,
)


def test_axis_and_trigger_clamping():
    assert clamp_axis(1.5) == 1.0
    assert clamp_axis(-2.0) == -1.0
    assert clamp_axis("bad") == 0.0
    assert clamp_trigger(-0.5) == 0.0
    assert clamp_trigger(1.8) == 1.0


def test_gamepad_state_inversion_and_tracking():
    gp = GamepadModule(client=None, config_path=None)
    gp.apply_state(
        {
            "device": "EasySMX-M15-Set34",
            "buttons": BTN_A | BTN_RB,
            "lx": 0.5,
            "ly": -0.75,  # Android up (-0.75) -> XInput up (+0.75)
            "rx": -0.25,
            "ry": 1.0,    # Android down (+1.0) -> XInput down (-1.0)
            "lt": 0.4,
            "rt": 1.0,
        }
    )
    assert gp.controller_name == "EasySMX-M15-Set34"
    assert gp.events_received == 1
    assert gp.last_state["buttons"] == (BTN_A | BTN_RB)
    assert gp.last_state["ly"] == 0.75
    assert gp.last_state["ry"] == -1.0
    assert gp.last_state["rt"] == 1.0


def test_multi_player_slots_up_to_four():
    gp = GamepadModule(client=None, config_path=None)
    for dev_id in (11, 22, 33, 44):
        gp.apply_state({"device_id": dev_id, "device": f"Pad-{dev_id}", "buttons": BTN_A})
    snap = gp.summary()
    assert len(snap["players"]) == 4
    assert [p["slot"] for p in snap["players"]] == [1, 2, 3, 4]
    assert [p["name"] for p in snap["players"]] == ["Pad-11", "Pad-22", "Pad-33", "Pad-44"]


def test_button_remapping_and_calibration():
    gp = GamepadModule(client=None, config_path=None)
    gp.configure(
        {
            "sensitivity": 1.5,
            "deadzone": 0.1,
            "invert_ry": True,
            "hair_trigger": True,
            "button_map": {"A": "B", "B": "A"},
        }
    )
    gp.apply_state(
        {
            "device_id": 7,
            "device": "CustomPad",
            "buttons": BTN_A,
            "lx": 0.05,   # within deadzone -> 0
            "ly": -0.5,   # inverted -> +0.5 * 1.5 = +0.75
            "ry": 0.5,    # inverted twice -> +0.5 * 1.5 = +0.75
            "lt": 0.2,    # hair-trigger -> 1.0
            "rt": 0.05,
        }
    )
    assert gp.last_state["buttons"] == BTN_B
    assert gp.last_state["lx"] == 0.0
    assert gp.last_state["ly"] == 0.75
    assert gp.last_state["ry"] == 0.75
    assert gp.last_state["lt"] == 1.0
    assert gp.last_state["rt"] == 0.05

    gp.reset_mapping()
    gp.apply_state({"device_id": 7, "buttons": BTN_A})
    assert gp.last_state["buttons"] == BTN_A


def test_binary_fast_path_and_rapid_tap_pulse_hold():
    import asyncio
    import struct

    gp = GamepadModule(client=None, config_path=None)
    # Disable auto-activate in unit test (no ViGEm needed)
    gp.driver_error = "test-skip-vigem"
    pkt = struct.pack("<2sIiH6h", b"GP", 1, 99, BTN_A | BTN_RB, 16383, -32767, 0, 0, 0, 32767)
    gp.handle_binary(pkt)
    assert gp.events_received == 1
    assert gp.last_state["buttons"] == (BTN_A | BTN_RB)
    assert gp.last_state["ly"] == 1.0
    assert gp.last_state["rt"] == 1.0

    # Verify rapid DOWN + immediate UP holds the button for >= 16ms so 60Hz games never drop a click
    async def _run_rapid_tap():
        gp._loop = asyncio.get_running_loop()
        gp.apply_state({"device_id": 100, "buttons": BTN_B})
        assert gp.last_state["buttons"] == BTN_B
        # Immediate release (<1ms later) must keep BTN_B asserted until the 16ms pulse expires
        gp.apply_state({"device_id": 100, "buttons": 0})
        assert gp.last_state["buttons"] == BTN_B
        await asyncio.sleep(0.03)
        assert gp.last_state["buttons"] == 0

    asyncio.run(_run_rapid_tap())
