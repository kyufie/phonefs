"""Smoke checks for BatteryProvider (/battery)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext

VALID_STATUSES = {"charging", "discharging", "full", "not_charging", "unknown"}
VALID_PLUGGED = {"ac", "usb", "wireless", "dock"}
VALID_HEALTH = {
    "good",
    "overheat",
    "dead",
    "over_voltage",
    "unspecified_failure",
    "cold",
    "unknown",
}


def _check_core_nodes(ctx: SmokeContext) -> None:
    ctx.assert_int(ctx.read_node("/battery/capacity"), min_val=0, max_val=100, context="/battery/capacity")
    ctx.assert_enum(ctx.read_node("/battery/status"), VALID_STATUSES, context="/battery/status")

    plugged = ctx.read_node("/battery/plugged")
    if plugged not in ("none", "unknown"):
        parts = plugged.split(",")
        for part in parts:
            ctx.assert_in(part, VALID_PLUGGED, "/battery/plugged")

    ctx.assert_enum(ctx.read_node("/battery/health"), VALID_HEALTH, context="/battery/health")
    ctx.assert_bool(ctx.read_node("/battery/present"), context="/battery/present")
    ctx.assert_float(ctx.read_node("/battery/temperature"), context="/battery/temperature")
    ctx.assert_int(ctx.read_node("/battery/voltage"), min_val=0, context="/battery/voltage")
    tech = ctx.read_node("/battery/technology")
    ctx.assert_true(bool(tech), "/battery/technology must be non-empty")


def _check_optional_hal_node(ctx: SmokeContext, path: str) -> None:
    ctx.assert_int(ctx.read_node(path), context=path)


def _check_watch(ctx: SmokeContext) -> None:
    ctx.assert_watch_bounded("/battery/capacity", duration=0.5)
    ctx.assert_watch_unsupported("/battery/technology")


def _check_adb_battery_trigger(ctx: SmokeContext) -> None:
    adb = ctx.require_adb_triggers("battery status watch trigger")
    current = ctx.read_node("/battery/status")
    target_code, target_str = ("3", "discharging") if current != "discharging" else ("2", "charging")

    # Prefer `cmd battery` (Android 9+), falling back to `dumpsys battery`.
    tool = "cmd"
    probe = adb.shell(["cmd", "battery", "get", "status"])
    if probe.exit_code != 0:
        tool = "dumpsys"
        probe = adb.shell(["dumpsys", "battery", "set", "status", target_code])
        if probe.exit_code != 0:
            ctx.skip(f"adb battery spoofing unavailable: {probe.stderr.strip() or probe.stdout.strip()}")

    ctx.defer(lambda: adb.shell([tool, "battery", "reset"]))

    def trigger() -> None:
        res = adb.shell([tool, "battery", "set", "status", target_code])
        ctx.assert_eq(res.exit_code, 0, f"adb {tool} battery set status")

    ctx.assert_watch_triggered("/battery/status", trigger, target_str, timeout=5.0)


def run(ctx: SmokeContext) -> None:
    ctx.check("battery", "core battery nodes", lambda: _check_core_nodes(ctx))
    for node in ("current_now", "current_average", "charge_counter"):
        path = f"/battery/{node}"
        ctx.check("battery", f"hal node {node}", lambda p=path: _check_optional_hal_node(ctx, p))
    ctx.check("battery", "watch behavior", lambda: _check_watch(ctx))
    ctx.check("battery", "adb battery status watch trigger", lambda: _check_adb_battery_trigger(ctx))


SUITE = ProviderSuite(
    name="battery",
    description="BatteryProvider (/battery/*)",
    run=run,
)
