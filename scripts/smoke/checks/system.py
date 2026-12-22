"""Smoke checks for SystemProvider (/system)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext


def _check_build_info(ctx: SmokeContext) -> None:
    for field in ("model", "manufacturer", "brand", "device", "android_version"):
        path = f"/system/build/{field}"
        val = ctx.read_node(path)
        ctx.assert_true(bool(val), f"{path} must be non-empty")

    sdk = ctx.read_node("/system/build/sdk_int")
    ctx.assert_int(sdk, min_val=24, context="/system/build/sdk_int")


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
    ctx.assert_watch_bounded("/system/timezone/id", duration=0.5)
    ctx.assert_watch_bounded("/system/timezone/display_name", duration=0.5)


def run(ctx: SmokeContext) -> None:
    ctx.check("system", "build metadata", lambda: _check_build_info(ctx))
    ctx.check("system", "uptime, memory, and storage", lambda: _check_metrics(ctx))
    ctx.check("system", "timezone read and watch", lambda: _check_timezone(ctx))


SUITE = ProviderSuite(
    name="system",
    description="SystemProvider (/system/*)",
    run=run,
)
