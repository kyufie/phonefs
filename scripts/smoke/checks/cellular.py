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
    base = f"/net/cellular/sims/{slot}"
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


def run(ctx: SmokeContext) -> None:
    cellular_present = False
    slots: list[str] = []

    def discover() -> None:
        nonlocal cellular_present, slots
        raw_present = ctx.read_node("/net/cellular/present")
        ctx.assert_bool(raw_present, "/net/cellular/present")
        cellular_present = raw_present == "true"

        if cellular_present:
            ctx.assert_ip_lines(ctx.read_node("/net/cellular/ip"), context="/net/cellular/ip")
        else:
            ctx.assert_node_unsupported("/net/cellular/ip")

        ctx.assert_bool(ctx.read_node("/net/cellular/sims/present"), "/net/cellular/sims/present")
        slots = [e[:-1] for e in ctx.ls("/net/cellular/sims") if e.endswith("/")]
        ctx.assert_in("default", slots, "/net/cellular/sims")

    ctx.check("cellular", "discover cellular tree and sims", discover)
    for slot in slots:
        ctx.check("cellular", f"sims/{slot}", lambda s=slot: _check_slot(ctx, s, cellular_present))


SUITE = ProviderSuite(
    name="cellular",
    description="CellularProvider (/net/cellular/*)",
    run=run,
)
