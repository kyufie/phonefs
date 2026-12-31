"""Smoke checks for LocationProvider (/location)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext

STANDARD_PROVIDERS = ("fused", "gps", "network", "passive")
FIX_FIELDS = (
    "latitude",
    "longitude",
    "altitude",
    "accuracy",
    "speed",
    "bearing",
    "provider",
    "timestamp",
    "mock",
)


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
        ctx.assert_node_unsupported(f"{base}/latitude")
        ctx.assert_action_rejected(f"{base}/locate")
        return

    ctx.assert_bool(ctx.read_node(f"{base}/enabled"), f"{base}/enabled")
    ctx.assert_watch_bounded(f"{base}/enabled", duration=0.5)

    fix_raw = ctx.read_node(f"{base}/fix")
    _validate_fix_row(ctx, fix_raw, f"{base}/fix")

    for field in FIX_FIELDS:
        val = ctx.read_node(f"{base}/{field}")
        if val == "none":
            continue
        if field in ("latitude",):
            ctx.assert_float(val, min_val=-90.0, max_val=90.0, context=f"{base}/{field}")
        elif field == "longitude":
            ctx.assert_float(val, min_val=-180.0, max_val=180.0, context=f"{base}/{field}")
        elif field == "altitude":
            ctx.assert_float(val, context=f"{base}/{field}")
        elif field in ("accuracy", "speed"):
            ctx.assert_float(val, min_val=0.0, context=f"{base}/{field}")
        elif field == "bearing":
            ctx.assert_float(val, min_val=0.0, max_val=360.0, context=f"{base}/{field}")
        elif field == "provider":
            ctx.assert_true(bool(val), f"{base}/provider must be non-empty")
        elif field == "timestamp":
            ctx.assert_int(val, min_val=0, context=f"{base}/timestamp")
        elif field == "mock":
            ctx.assert_bool(val, context=f"{base}/mock")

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


SUITE = ProviderSuite(
    name="location",
    description="LocationProvider (/location/*)",
    run=run,
)
