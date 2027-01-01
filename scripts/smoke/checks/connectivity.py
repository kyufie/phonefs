"""Smoke checks for ConnectivityProvider (/net)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext

VALID_NET_TYPES = {"wifi", "cellular", "ethernet", "bluetooth", "vpn", "none", "unknown"}


def _check_connectivity_nodes(ctx: SmokeContext) -> None:
    ctx.assert_bool(ctx.read_node("/net/connected"), context="/net/connected")
    ctx.assert_bool(ctx.read_node("/net/validated"), context="/net/validated")
    ctx.assert_enum(ctx.read_node("/net/type"), VALID_NET_TYPES, context="/net/type")
    ctx.assert_bool(ctx.read_node("/net/metered"), context="/net/metered")
    ctx.assert_bool(ctx.read_node("/net/vpn"), context="/net/vpn")
    airplane = ctx.read_node("/net/airplane_mode")
    ctx.assert_bool(airplane, context="/net/airplane_mode")

    adb = ctx.optional_adb()
    if adb is not None:
        ap_setting = adb.settings_get("global", "airplane_mode_on")
        if ap_setting in ("0", "1"):
            ctx.assert_eq(airplane, "true" if ap_setting == "1" else "false", "adb airplane_mode_on")

    iface = ctx.read_node("/net/interface")
    ctx.assert_true(bool(iface), "/net/interface must be non-empty")
    ctx.assert_ip_list(ctx.read_node("/net/ip"), context="/net/ip")
    ctx.assert_ip_list(ctx.read_node("/net/dns"), context="/net/dns")


def _check_watch(ctx: SmokeContext) -> None:
    ctx.assert_watch_bounded("/net/connected", duration=0.5)
    ctx.assert_watch_bounded("/net/airplane_mode", duration=0.5)


def _check_adb_airplane_trigger(ctx: SmokeContext) -> None:
    adb = ctx.require_adb_triggers("airplane_mode watch trigger")
    orig = ctx.read_node("/net/airplane_mode")
    orig_cmd = "enable" if orig == "true" else "disable"
    target_bool = "false" if orig == "true" else "true"
    target_cmd = "disable" if orig == "true" else "enable"

    probe = adb.shell(["cmd", "connectivity", "airplane-mode", orig_cmd])
    if probe.exit_code != 0:
        ctx.skip(f"adb airplane-mode command unavailable: {probe.stderr.strip() or probe.stdout.strip()}")

    ctx.defer(lambda: adb.shell(["cmd", "connectivity", "airplane-mode", orig_cmd]))

    def trigger() -> None:
        res = adb.shell(["cmd", "connectivity", "airplane-mode", target_cmd])
        ctx.assert_eq(res.exit_code, 0, "adb cmd connectivity airplane-mode")

    ctx.assert_watch_triggered("/net/airplane_mode", trigger, target_bool, timeout=5.0)
    ap_setting = adb.settings_get("global", "airplane_mode_on")
    if ap_setting in ("0", "1"):
        ctx.assert_eq(ap_setting, "1" if target_bool == "true" else "0", "adb airplane_mode_on after trigger")


def run(ctx: SmokeContext) -> None:
    ctx.check("connectivity", "connectivity nodes", lambda: _check_connectivity_nodes(ctx))
    ctx.check("connectivity", "bounded watch", lambda: _check_watch(ctx))
    ctx.check("connectivity", "adb airplane_mode watch trigger", lambda: _check_adb_airplane_trigger(ctx))


SUITE = ProviderSuite(
    name="connectivity",
    description="ConnectivityProvider (/net/*)",
    run=run,
)
