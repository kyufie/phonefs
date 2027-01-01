"""Smoke checks for VibratorProvider (/vibrator)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext


def run(ctx: SmokeContext) -> None:
    has_vibrator = False

    def inspect_root() -> None:
        nonlocal has_vibrator
        raw = ctx.read_node("/vibrator/present")
        ctx.assert_bool(raw, "/vibrator/present")
        has_vibrator = raw == "true"
        entries = ctx.ls("/vibrator")
        ctx.assert_in("default/", entries, "/vibrator")

    ctx.check("vibrator", "root present and default slot", inspect_root)

    def inspect_default() -> None:
        if not has_vibrator:
            ctx.assert_read_unsupported("/vibrator/default/has_amplitude_control")
            return
        ctx.assert_bool(
            ctx.read_node("/vibrator/default/has_amplitude_control"),
            "/vibrator/default/has_amplitude_control",
        )
        entries = ctx.ls("/vibrator/default")
        for node in ("vibrate", "pattern", "cancel"):
            ctx.assert_in(node, entries, "/vibrator/default")

    ctx.check("vibrator", "default slot metadata and actions", inspect_default)

    def exercise_vibrate() -> None:
        if not has_vibrator or ctx.readonly:
            return
        ctx.assert_eq(
            ctx.action_node("/vibrator/default/vibrate", "duration_ms=50"),
            "ok",
            "vibrate",
        )
        ctx.assert_eq(
            ctx.action_node("/vibrator/default/pattern", "timings_ms=0,50,50,50"),
            "ok",
            "pattern",
        )
        ctx.assert_eq(
            ctx.action_node("/vibrator/default/cancel"),
            "ok",
            "cancel",
        )
        ctx.assert_action_rejected("/vibrator/default/vibrate", "duration_ms=0")

        adb = ctx.optional_adb()
        if adb is not None:
            dump = adb.shell(["dumpsys", "vibrator_manager"])
            if dump.exit_code != 0:
                dump = adb.shell(["dumpsys", "vibrator"])
            if dump.exit_code == 0 and dump.stdout.strip():
                ctx.assert_in("com.kyufie.phonefs", dump.stdout, "adb dumpsys vibrator")

    ctx.check("vibrator", "vibrate and cancel", exercise_vibrate)


SUITE = ProviderSuite(name="vibrator", description="VibratorProvider (/vibrator/*)", run=run)
