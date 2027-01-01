"""Smoke checks for ScreenProvider (/screen)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext

VALID_DISPLAY_STATES = {"on", "off", "doze", "doze_suspend", "vr", "on_suspend", "unknown"}
VALID_BRIGHTNESS_MODES = {"manual", "auto"}
VALID_ROTATIONS = {"0", "90", "180", "270"}


def _check_display_reads(ctx: SmokeContext) -> None:
    ctx.assert_enum(ctx.read_node("/screen/state"), VALID_DISPLAY_STATES, context="/screen/state")
    ctx.assert_float(ctx.read_node("/screen/refresh_rate"), min_val=1.0, context="/screen/refresh_rate")
    resolution = ctx.read_node("/screen/resolution")
    ctx.assert_regex(resolution, r"\d+x\d+", context="/screen/resolution")
    density = ctx.read_node("/screen/density")
    ctx.assert_int(density, min_val=1, context="/screen/density")
    ctx.assert_watch_bounded("/screen/state", duration=0.5)

    adb = ctx.optional_adb()
    if adb is not None:
        wm_size = adb.shell(["wm", "size"])
        if wm_size.exit_code == 0:
            ctx.assert_in(resolution, wm_size.stdout, "adb wm size")
        wm_density = adb.shell(["wm", "density"])
        if wm_density.exit_code == 0:
            ctx.assert_in(density, wm_density.stdout, "adb wm density")


def _check_settings_reads(ctx: SmokeContext) -> None:
    ctx.assert_int(ctx.read_node("/screen/brightness"), min_val=0, max_val=255, context="/screen/brightness")
    ctx.assert_enum(
        ctx.read_node("/screen/brightness_mode"),
        VALID_BRIGHTNESS_MODES,
        context="/screen/brightness_mode",
    )
    ctx.assert_int(ctx.read_node("/screen/timeout"), min_val=1, context="/screen/timeout")
    ctx.assert_bool(ctx.read_node("/screen/auto_rotate"), context="/screen/auto_rotate")
    ctx.assert_enum(ctx.read_node("/screen/rotation"), VALID_ROTATIONS, context="/screen/rotation")


def _check_write_and_watch(ctx: SmokeContext) -> None:
    ctx.require_writable("/screen write+watch")

    orig_mode = ctx.read_node("/screen/brightness_mode")
    orig_brightness = ctx.read_node("/screen/brightness")
    orig_timeout = ctx.read_node("/screen/timeout")
    orig_auto_rotate = ctx.read_node("/screen/auto_rotate")
    orig_rotation = ctx.read_node("/screen/rotation")

    # Restore in reverse dependency order (auto_rotate after rotation).
    ctx.defer(lambda: ctx.write_node("/screen/auto_rotate", orig_auto_rotate))
    if orig_auto_rotate == "false":
        ctx.defer(lambda: ctx.write_node("/screen/rotation", orig_rotation))
    ctx.defer(lambda: ctx.write_node("/screen/timeout", orig_timeout))
    ctx.defer(lambda: ctx.write_node("/screen/brightness_mode", orig_mode))
    ctx.defer(lambda: ctx.write_node("/screen/brightness", orig_brightness))

    if orig_mode != "manual":
        ctx.write_node("/screen/brightness_mode", "manual")
    target_brightness = "80" if orig_brightness != "80" else "120"
    ctx.assert_watch_triggered(
        "/screen/brightness",
        lambda: ctx.write_node("/screen/brightness", target_brightness),
        target_brightness,
    )
    ctx.assert_eq(ctx.read_node("/screen/brightness"), target_brightness, "brightness readback")

    target_mode = "auto" if orig_mode == "manual" else "manual"
    ctx.assert_watch_triggered(
        "/screen/brightness_mode",
        lambda: ctx.write_node("/screen/brightness_mode", target_mode),
        target_mode,
    )
    ctx.assert_eq(ctx.read_node("/screen/brightness_mode"), target_mode, "brightness_mode readback")

    target_timeout = "30000" if orig_timeout != "30000" else "60000"
    ctx.assert_watch_triggered(
        "/screen/timeout",
        lambda: ctx.write_node("/screen/timeout", target_timeout),
        target_timeout,
    )
    ctx.assert_eq(ctx.read_node("/screen/timeout"), target_timeout, "timeout readback")

    if orig_auto_rotate == "true":
        ctx.assert_watch_triggered(
            "/screen/auto_rotate",
            lambda: ctx.write_node("/screen/auto_rotate", "false"),
            "false",
        )
    else:
        ctx.assert_watch_triggered(
            "/screen/auto_rotate",
            lambda: ctx.write_node("/screen/auto_rotate", "true"),
            "true",
        )
        ctx.write_node("/screen/auto_rotate", "false")

    target_rotation = "90" if orig_rotation != "90" else "0"
    ctx.write_node("/screen/rotation", target_rotation)

    adb = ctx.optional_adb()
    if adb is not None:
        ctx.assert_eq(
            adb.settings_get("system", "screen_brightness"),
            target_brightness,
            "adb settings screen_brightness",
        )
        ctx.assert_eq(
            adb.settings_get("system", "screen_brightness_mode"),
            "1" if target_mode == "auto" else "0",
            "adb settings screen_brightness_mode",
        )
        ctx.assert_eq(
            adb.settings_get("system", "screen_off_timeout"),
            target_timeout,
            "adb settings screen_off_timeout",
        )
        rot_map = {"0": "0", "90": "1", "180": "2", "270": "3"}
        ctx.assert_eq(
            adb.settings_get("system", "user_rotation"),
            rot_map[target_rotation],
            "adb settings user_rotation",
        )


def _check_invalid_writes(ctx: SmokeContext) -> None:
    ctx.require_writable("/screen invalid write checks")
    ctx.assert_write_rejected("/screen/brightness", "999", expected_exit=1)
    ctx.assert_write_rejected("/screen/brightness_mode", "invalid", expected_exit=1)
    ctx.assert_write_rejected("/screen/timeout", "0", expected_exit=1)
    ctx.assert_write_rejected("/screen/rotation", "45", expected_exit=1)
    ctx.assert_write_rejected("/screen/auto_rotate", "maybe", expected_exit=1)


def _check_adb_screen_state_trigger(ctx: SmokeContext) -> None:
    ctx.require_writable("/screen state adb trigger")
    adb = ctx.require_adb_triggers("screen state watch trigger")

    if ctx.read_node("/screen/state") != "on":
        adb.shell(["input", "keyevent", "KEYCODE_WAKEUP"])
        adb.shell(["wm", "dismiss-keyguard"])
        if ctx.read_node("/screen/state") != "on":
            ctx.skip("screen could not be woken to 'on' state")

    ctx.defer(lambda: adb.shell(["wm", "dismiss-keyguard"]))
    ctx.defer(lambda: adb.shell(["input", "keyevent", "KEYCODE_WAKEUP"]))

    ctx.assert_watch_triggered(
        "/screen/state",
        lambda: adb.shell(["input", "keyevent", "KEYCODE_SLEEP"]),
        lambda val: val in {"off", "doze", "doze_suspend"},
        timeout=6.0,
    )
    ctx.assert_watch_triggered(
        "/screen/state",
        lambda: adb.shell(["input", "keyevent", "KEYCODE_WAKEUP"]),
        "on",
        timeout=6.0,
    )


def run(ctx: SmokeContext) -> None:
    ctx.check("screen", "display info reads", lambda: _check_display_reads(ctx))
    ctx.check("screen", "settings reads", lambda: _check_settings_reads(ctx))
    ctx.check("screen", "write, readback, and watch", lambda: _check_write_and_watch(ctx))
    ctx.check("screen", "invalid value rejection", lambda: _check_invalid_writes(ctx))
    ctx.check("screen", "adb screen state watch trigger", lambda: _check_adb_screen_state_trigger(ctx))


SUITE = ProviderSuite(
    name="screen",
    description="ScreenProvider (/screen/*)",
    run=run,
)
