"""Smoke checks for FlashlightProvider (/flashlight)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext


def _check_unit(ctx: SmokeContext, unit: str) -> None:
    base = f"/flashlight/{unit}"
    available = ctx.read_node(f"{base}/available")
    ctx.assert_bool(available, context=f"{base}/available")

    enabled = ctx.read_node(f"{base}/enabled")
    ctx.assert_bool(enabled, context=f"{base}/enabled")

    if not ctx.readonly and unit == "default" and available == "true":
        orig = enabled
        target = "true" if orig == "false" else "false"
        ctx.defer(lambda: ctx.write_node(f"{base}/enabled", orig))
        ctx.assert_watch_triggered(
            f"{base}/enabled",
            lambda: ctx.write_node(f"{base}/enabled", target),
            target,
        )
        ctx.assert_eq(ctx.read_node(f"{base}/enabled"), target, f"{base}/enabled readback")


def _check_strength(ctx: SmokeContext) -> None:
    base = "/flashlight/default"
    max_strength = ctx.assert_int(ctx.read_node(f"{base}/max_strength"), min_val=2, context=f"{base}/max_strength")
    strength = ctx.assert_int(
        ctx.read_node(f"{base}/strength"),
        min_val=0,
        max_val=max_strength,
        context=f"{base}/strength",
    )
    ctx.assert_true(strength <= max_strength, "strength <= max_strength")


def run(ctx: SmokeContext) -> None:
    units: list[str] = []

    def discover() -> None:
        nonlocal units
        units = [e[:-1] for e in ctx.ls("/flashlight") if e.endswith("/")]
        ctx.assert_in("default", units, "/flashlight")

    ctx.check("flashlight", "discover flashlight units", discover)
    for unit in units:
        ctx.check("flashlight", f"unit {unit} state", lambda u=unit: _check_unit(ctx, u))
    ctx.check("flashlight", "default unit strength", lambda: _check_strength(ctx))


SUITE = ProviderSuite(
    name="flashlight",
    description="FlashlightProvider (/flashlight/*)",
    run=run,
)
