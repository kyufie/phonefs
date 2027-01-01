"""Smoke checks for BluetoothProvider (/net/bluetooth)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext

VALID_BT_STATES = {"off", "turning_on", "on", "turning_off", "unknown"}
VALID_SCAN_MODES = {"none", "connectable", "connectable_discoverable"}
VALID_DEV_TYPES = {"classic", "le", "dual", "unknown"}


def _check_bluetooth_nodes(ctx: SmokeContext) -> None:
    raw_present = ctx.read_node("/net/bluetooth/present")
    ctx.assert_bool(raw_present, context="/net/bluetooth/present")
    if raw_present == "false":
        ctx.assert_node_unsupported("/net/bluetooth/enabled")
        return

    ctx.assert_bool(ctx.read_node("/net/bluetooth/enabled"), context="/net/bluetooth/enabled")
    ctx.assert_enum(ctx.read_node("/net/bluetooth/state"), VALID_BT_STATES, context="/net/bluetooth/state")

    name = ctx.read_node("/net/bluetooth/name")
    ctx.assert_true(bool(name), "/net/bluetooth/name must be non-empty")

    ctx.assert_enum(ctx.read_node("/net/bluetooth/scan_mode"), VALID_SCAN_MODES, context="/net/bluetooth/scan_mode")
    ctx.assert_bool(ctx.read_node("/net/bluetooth/connected"), context="/net/bluetooth/connected")

    bonded = ctx.read_node("/net/bluetooth/bonded")
    if bonded != "none":
        for line in bonded.splitlines():
            parts = line.split("  ")
            ctx.assert_true(len(parts) >= 3, f"malformed /net/bluetooth/bonded row: {line!r}")
            ctx.assert_in(parts[1], VALID_DEV_TYPES, "bonded device type")

    ctx.assert_ip_list(ctx.read_node("/net/bluetooth/ip"), context="/net/bluetooth/ip")
    ctx.assert_watch_bounded("/net/bluetooth/state", duration=0.5)
    ctx.assert_watch_unsupported("/net/bluetooth/bonded")


def _check_adb_bluetooth_trigger(ctx: SmokeContext) -> None:
    ctx.require_writable("/net/bluetooth adb trigger")
    adb = ctx.require_adb_triggers("bluetooth state watch trigger")
    if ctx.read_node("/net/bluetooth/present") != "true":
        ctx.skip("/net/bluetooth not present on device")

    orig_enabled = ctx.read_node("/net/bluetooth/enabled")
    orig_cmd = "enable" if orig_enabled == "true" else "disable"
    target_enabled = "false" if orig_enabled == "true" else "true"
    target_cmd = "disable" if orig_enabled == "true" else "enable"

    probe = adb.shell(["cmd", "bluetooth_manager", orig_cmd])
    if probe.exit_code != 0:
        ctx.skip(f"adb cmd bluetooth_manager unavailable: {probe.stderr.strip() or probe.stdout.strip()}")

    ctx.defer(lambda: adb.shell(["cmd", "bluetooth_manager", orig_cmd]))

    def trigger() -> None:
        res = adb.shell(["cmd", "bluetooth_manager", target_cmd])
        ctx.assert_eq(res.exit_code, 0, "adb cmd bluetooth_manager")

    expected_states = {"off", "turning_off"} if target_enabled == "false" else {"on", "turning_on"}
    ctx.assert_watch_triggered(
        "/net/bluetooth/state",
        trigger,
        lambda val: val in expected_states,
        timeout=8.0,
    )


def run(ctx: SmokeContext) -> None:
    ctx.check("bluetooth", "bluetooth nodes and watch", lambda: _check_bluetooth_nodes(ctx))
    ctx.check("bluetooth", "adb bluetooth state watch trigger", lambda: _check_adb_bluetooth_trigger(ctx))


SUITE = ProviderSuite(
    name="bluetooth",
    description="BluetoothProvider (/net/bluetooth/*)",
    run=run,
)
