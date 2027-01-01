"""Smoke checks for SystemProvider (/system)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext


def _check_build_info(ctx: SmokeContext) -> None:
    prop_map = {
        "model": "ro.product.model",
        "manufacturer": "ro.product.manufacturer",
        "brand": "ro.product.brand",
        "device": "ro.product.device",
        "android_version": "ro.build.version.release",
    }
    adb = ctx.optional_adb()
    for field, prop in prop_map.items():
        path = f"/system/build/{field}"
        val = ctx.read_node(path)
        ctx.assert_true(bool(val), f"{path} must be non-empty")
        if adb is not None:
            expected = adb.getprop(prop)
            if expected is not None:
                ctx.assert_eq(val, expected, f"adb getprop {prop}")

    sdk = ctx.read_node("/system/build/sdk_int")
    ctx.assert_int(sdk, min_val=24, context="/system/build/sdk_int")
    if adb is not None:
        expected_sdk = adb.getprop("ro.build.version.sdk")
        if expected_sdk is not None:
            ctx.assert_eq(sdk, expected_sdk, "adb getprop ro.build.version.sdk")


def _check_metrics(ctx: SmokeContext) -> None:
    ctx.assert_int(ctx.read_node("/system/uptime"), min_val=0, context="/system/uptime")

    mem_total = ctx.assert_int(ctx.read_node("/system/memory/total"), min_val=1, context="/system/memory/total")
    mem_avail = ctx.assert_int(
        ctx.read_node("/system/memory/available"),
        min_val=0,
        max_val=mem_total,
        context="/system/memory/available",
    )
    ctx.assert_true(mem_avail <= mem_total, "available memory <= total memory")

    storage_total = ctx.assert_int(
        ctx.read_node("/system/storage/total"),
        min_val=1,
        context="/system/storage/total",
    )
    storage_free = ctx.assert_int(
        ctx.read_node("/system/storage/free"),
        min_val=0,
        max_val=storage_total,
        context="/system/storage/free",
    )
    ctx.assert_true(storage_free <= storage_total, "free storage <= total storage")


def _check_timezone(ctx: SmokeContext) -> None:
    tz_id = ctx.read_node("/system/timezone/id")
    tz_name = ctx.read_node("/system/timezone/display_name")
    ctx.assert_true(bool(tz_id), "/system/timezone/id must be non-empty")
    ctx.assert_true(bool(tz_name), "/system/timezone/display_name must be non-empty")
    adb = ctx.optional_adb()
    if adb is not None:
        prop_tz = adb.getprop("persist.sys.timezone")
        if prop_tz is not None:
            ctx.assert_eq(tz_id, prop_tz, "adb getprop persist.sys.timezone")
    ctx.assert_watch_bounded("/system/timezone/id", duration=0.5)
    ctx.assert_watch_bounded("/system/timezone/display_name", duration=0.5)


def _check_adb_timezone_trigger(ctx: SmokeContext) -> None:
    ctx.require_writable("/system/timezone adb trigger")
    adb = ctx.require_adb_triggers("timezone watch trigger")
    orig_tz = ctx.read_node("/system/timezone/id")
    target_tz = "UTC" if orig_tz != "UTC" else "America/New_York"

    probe = adb.shell(["service", "call", "alarm", "3", "s16", orig_tz])
    if probe.exit_code != 0 or "Error" in probe.stderr or "SecurityException" in probe.stdout:
        ctx.skip(f"adb timezone change unavailable: {probe.stderr.strip() or probe.stdout.strip()}")

    ctx.defer(lambda: adb.shell(["service", "call", "alarm", "3", "s16", orig_tz]))

    def trigger() -> None:
        res = adb.shell(["service", "call", "alarm", "3", "s16", target_tz])
        ctx.assert_eq(res.exit_code, 0, "adb service call alarm timezone")

    ctx.assert_watch_triggered("/system/timezone/id", trigger, target_tz, timeout=5.0)


def run(ctx: SmokeContext) -> None:
    ctx.check("system", "build metadata", lambda: _check_build_info(ctx))
    ctx.check("system", "uptime, memory, and storage", lambda: _check_metrics(ctx))
    ctx.check("system", "timezone read and watch", lambda: _check_timezone(ctx))
    ctx.check("system", "adb timezone watch trigger", lambda: _check_adb_timezone_trigger(ctx))


SUITE = ProviderSuite(
    name="system",
    description="SystemProvider (/system/*)",
    run=run,
)
