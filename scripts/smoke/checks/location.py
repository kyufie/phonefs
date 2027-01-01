"""Smoke checks for LocationProvider (/location)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext

STANDARD_PROVIDERS = ("fused", "gps", "network", "passive")


def _validate_fix_row(ctx: SmokeContext, raw_fix: str, context: str) -> None:
    if raw_fix == "none":
        return
    parts = raw_fix.split("\t")
    ctx.assert_eq(len(parts), 9, f"{context} TSV column count")
    lat, lon, alt, acc, speed, bearing, provider, ts, mock = parts
    ctx.assert_float(lat, min_val=-90.0, max_val=90.0, context=f"{context}.lat")
    ctx.assert_float(lon, min_val=-180.0, max_val=180.0, context=f"{context}.lon")
    if alt != "none":
        ctx.assert_float(alt, context=f"{context}.alt")
    if acc != "none":
        ctx.assert_float(acc, min_val=0.0, context=f"{context}.acc")
    if speed != "none":
        ctx.assert_float(speed, min_val=0.0, context=f"{context}.speed")
    if bearing != "none":
        ctx.assert_float(bearing, min_val=0.0, max_val=360.0, context=f"{context}.bearing")
    ctx.assert_true(bool(provider), f"{context}.provider must be non-empty")
    ctx.assert_int(ts, min_val=0, context=f"{context}.timestamp")
    ctx.assert_bool(mock, context=f"{context}.mock")


def _check_provider_dir(ctx: SmokeContext, provider_name: str, expected_present: bool) -> None:
    base = f"/location/{provider_name}"
    raw_present = ctx.read_node(f"{base}/present")
    ctx.assert_bool(raw_present, f"{base}/present")
    ctx.assert_eq(raw_present == "true", expected_present, f"{base}/present")

    if not expected_present:
        ctx.assert_node_unsupported(f"{base}/enabled")
        ctx.assert_node_unsupported(f"{base}/fix")
        ctx.assert_action_rejected(f"{base}/locate")
        return

    ctx.assert_bool(ctx.read_node(f"{base}/enabled"), f"{base}/enabled")
    ctx.assert_watch_bounded(f"{base}/enabled", duration=0.5)

    fix_raw = ctx.read_node(f"{base}/fix")
    _validate_fix_row(ctx, fix_raw, f"{base}/fix")

    ctx.assert_write_unsupported(f"{base}/fix", "0")
    ctx.assert_action_rejected(f"{base}/locate", "timeout_ms=10")
    ctx.assert_action_rejected(f"{base}/locate", "timeout_ms=999999")
    ctx.assert_action_rejected(f"{base}/locate", "bogus=1")


def _check_watch_and_locate(ctx: SmokeContext, location_present: bool, default_enabled: bool) -> None:
    if not location_present:
        ctx.skip("Device/emulator does not support location")
    ctx.assert_watch_bounded("/location/default/fix", duration=0.5)
    if not default_enabled:
        ctx.skip("Default location provider is disabled")
    out = ctx.exec("action /location/default/locate timeout_ms=5000", timeout=10.0)
    if out.exit_code == 0:
        _validate_fix_row(ctx, out.stdout.rstrip("\r\n"), "/location/default/locate")
    else:
        err = out.stderr.strip()
        if "Permission denied" in err:
            ctx.fail(f"Permission denied on /location/default/locate: {err}")
        if "Timed out" in err or "returned no fix" in err:
            ctx.skip(f"No live location fix available in test environment: {err}")
        ctx.fail(f"action /location/default/locate failed unexpectedly: {err}")


def _check_adb_location_triggers(ctx: SmokeContext, location_present: bool, gps_present: bool) -> None:
    ctx.require_writable("/location adb trigger")
    adb = ctx.require_adb_triggers("location watch/fix trigger")
    if not location_present:
        ctx.skip("Device/emulator does not support location")

    orig_enabled = ctx.read_node("/location/enabled")
    target_enabled = "false" if orig_enabled == "true" else "true"
    probe = adb.shell(["cmd", "location", "set-location-enabled", orig_enabled])
    if probe.exit_code == 0:
        ctx.defer(lambda: adb.shell(["cmd", "location", "set-location-enabled", orig_enabled]))
        ctx.assert_watch_triggered(
            "/location/enabled",
            lambda: adb.shell(["cmd", "location", "set-location-enabled", target_enabled]),
            target_enabled,
            timeout=5.0,
        )
        if orig_enabled == "true":
            adb.shell(["cmd", "location", "set-location-enabled", "true"])

    if not gps_present or ctx.read_node("/location/enabled") != "true":
        return

    probe_emu = adb.emu(["geo", "fix", "-122.0840", "37.4220"])
    if probe_emu.exit_code != 0:
        ctx.skip(f"adb emu geo fix unavailable: {probe_emu.stderr.strip() or probe_emu.stdout.strip()}")

    def _matches_fix(row: str) -> bool:
        parts = row.split("\t")
        if len(parts) != 9:
            return False
        try:
            lat = float(parts[0])
            lon = float(parts[1])
        except ValueError:
            return False
        return abs(lat - 37.4220) < 0.01 and abs(lon - (-122.0840)) < 0.01

    ctx.assert_watch_triggered(
        "/location/gps/fix",
        lambda: adb.emu(["geo", "fix", "-122.0840", "37.4220"]),
        _matches_fix,
        timeout=8.0,
    )


def run(ctx: SmokeContext) -> None:
    location_present = False
    provider_present: dict[str, bool] = {}
    default_enabled = False

    def discover() -> None:
        nonlocal location_present, default_enabled
        raw_present = ctx.read_node("/location/present")
        ctx.assert_bool(raw_present, "/location/present")
        location_present = raw_present == "true"

        entries = [e[:-1] for e in ctx.ls("/location") if e.endswith("/")]
        for expected in ("default", *STANDARD_PROVIDERS):
            ctx.assert_in(expected, entries, "/location")

        if not location_present:
            ctx.assert_node_unsupported("/location/enabled")
            return

        ctx.assert_bool(ctx.read_node("/location/enabled"), "/location/enabled")
        ctx.assert_watch_bounded("/location/enabled", duration=0.5)

        for entry in entries:
            if entry == "default":
                continue
            provider_present[entry] = ctx.read_node(f"/location/{entry}/present") == "true"

        if any(provider_present.values()):
            default_enabled = ctx.read_node("/location/default/enabled") == "true"

    ctx.check("location", "discover location tree and root nodes", discover)
    ctx.check(
        "location",
        "default provider nodes and validation",
        lambda: _check_provider_dir(ctx, "default", location_present and any(provider_present.values())),
    )
    for provider_name, is_present in provider_present.items():
        ctx.check(
            "location",
            f"{provider_name} provider nodes and validation",
            lambda p=provider_name, pres=is_present: _check_provider_dir(ctx, p, pres),
        )
    ctx.check(
        "location",
        "watch and locate on /location/default",
        lambda: _check_watch_and_locate(ctx, location_present, default_enabled),
    )
    ctx.check(
        "location",
        "adb location enabled and geo fix triggers",
        lambda: _check_adb_location_triggers(ctx, location_present, provider_present.get("gps", False)),
    )


SUITE = ProviderSuite(
    name="location",
    description="LocationProvider (/location/*)",
    run=run,
)
