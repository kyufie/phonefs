"""Smoke checks for CellularProvider (/net/cellular)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext

VALID_NETWORK_TYPES = {
    "nr",
    "lte",
    "hspa",
    "umts",
    "edge",
    "gprs",
    "cdma",
    "evdo",
    "1xrtt",
    "none",
    "unknown",
}
VALID_DATA_STATES = {"connected", "connecting", "disconnected", "suspended", "disconnecting", "unknown"}
VALID_SIM_STATES = {
    "ready",
    "absent",
    "pin_required",
    "puk_required",
    "network_locked",
    "not_ready",
    "perm_disabled",
    "card_io_error",
    "card_restricted",
    "unknown",
}
VALID_CALL_STATES = {"idle", "ringing", "offhook", "unknown"}


def _check_slot(ctx: SmokeContext, slot: str, cellular_present: bool) -> None:
    base = f"/net/cellular/sim/{slot}"
    if not cellular_present:
        ctx.assert_node_unsupported(f"{base}/carrier")
        return

    carrier = ctx.read_node(f"{base}/carrier")
    ctx.assert_true(bool(carrier), f"{base}/carrier must be non-empty")
    ctx.assert_enum(ctx.read_node(f"{base}/network_type"), VALID_NETWORK_TYPES, context=f"{base}/network_type")
    ctx.assert_bool(ctx.read_node(f"{base}/data_enabled"), context=f"{base}/data_enabled")
    ctx.assert_enum(ctx.read_node(f"{base}/data_state"), VALID_DATA_STATES, context=f"{base}/data_state")

    signal = ctx.read_node(f"{base}/signal_level")
    if signal != "none":
        ctx.assert_int(signal, min_val=0, max_val=4, context=f"{base}/signal_level")

    ctx.assert_bool(ctx.read_node(f"{base}/roaming"), context=f"{base}/roaming")
    ctx.assert_enum(ctx.read_node(f"{base}/sim_state"), VALID_SIM_STATES, context=f"{base}/sim_state")
    ctx.assert_enum(ctx.read_node(f"{base}/call_state"), VALID_CALL_STATES, context=f"{base}/call_state")

    ctx.assert_watch_bounded(f"{base}/data_state", duration=0.5)


def _check_adb_cellular_trigger(ctx: SmokeContext) -> None:
    ctx.require_writable("/net/cellular adb trigger")
    adb = ctx.require_adb_triggers("cellular data trigger")
    if ctx.read_node("/net/cellular/present") != "true" or ctx.read_node("/net/cellular/sim/present") != "true":
        ctx.skip("/net/cellular sim not present on device")

    orig_enabled = ctx.read_node("/net/cellular/sim/default/data_enabled")
    orig_cmd = "enable" if orig_enabled == "true" else "disable"
    target_enabled = "false" if orig_enabled == "true" else "true"
    target_cmd = "disable" if orig_enabled == "true" else "enable"

    probe = adb.shell(["cmd", "phone", "data", orig_cmd])
    tool_prefix = ["cmd", "phone", "data"]
    if probe.exit_code != 0:
        tool_prefix = ["svc", "data"]
        probe = adb.shell([*tool_prefix, orig_cmd])
        if probe.exit_code != 0:
            ctx.skip(f"adb cellular data command unavailable: {probe.stderr.strip() or probe.stdout.strip()}")

    ctx.defer(lambda: adb.shell([*tool_prefix, orig_cmd]))

    def trigger() -> None:
        res = adb.shell([*tool_prefix, target_cmd])
        ctx.assert_eq(res.exit_code, 0, f"adb {' '.join(tool_prefix)} {target_cmd}")

    ctx.assert_watch_triggered("/net/cellular/sim/default/data_enabled", trigger, target_enabled, timeout=8.0)


def run(ctx: SmokeContext) -> None:
    cellular_present = False
    slots: list[str] = []

    def discover() -> None:
        nonlocal cellular_present, slots
        raw_present = ctx.read_node("/net/cellular/present")
        ctx.assert_bool(raw_present, "/net/cellular/present")
        cellular_present = raw_present == "true"

        if cellular_present:
            ctx.assert_ip_list(ctx.read_node("/net/cellular/ip"), context="/net/cellular/ip")
        else:
            ctx.assert_node_unsupported("/net/cellular/ip")

        ctx.assert_bool(ctx.read_node("/net/cellular/sim/present"), "/net/cellular/sim/present")
        slots = [e[:-1] for e in ctx.ls("/net/cellular/sim") if e.endswith("/")]
        ctx.assert_in("default", slots, "/net/cellular/sim")

    ctx.check("cellular", "discover cellular tree and sim slots", discover)
    for slot in slots:
        ctx.check("cellular", f"sim/{slot}", lambda s=slot: _check_slot(ctx, s, cellular_present))
    ctx.check("cellular", "adb cellular data watch trigger", lambda: _check_adb_cellular_trigger(ctx))


SUITE = ProviderSuite(
    name="cellular",
    description="CellularProvider (/net/cellular/*)",
    run=run,
)
