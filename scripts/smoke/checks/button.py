"""Smoke checks for ButtonProvider (/button)."""

from __future__ import annotations

import json

from smoke.core import ProviderSuite, SmokeContext

_BUTTONS = ("volume_up", "volume_down", "camera")
_KEY_VOLUMEDOWN = 114  # Linux input event code
_EV_SYN = 0
_EV_KEY = 1


def _check_layout(ctx: SmokeContext) -> None:
    entries = ctx.ls("/button")
    for entry in ("README", "events", *(f"{button}/" for button in _BUTTONS)):
        ctx.assert_in(entry, entries, "ls /button")
    ctx.assert_read_unsupported("/button/events")
    for button in _BUTTONS[:2]:
        ctx.assert_read_unsupported(f"/button/{button}/events")
        ctx.assert_bool(ctx.read_node(f"/button/{button}/grab"), f"{button}/grab")


def _check_grab(ctx: SmokeContext) -> None:
    ctx.require_writable("/button grab")
    path = "/button/volume_down/grab"
    original = ctx.read_node(path)
    ctx.defer(lambda: ctx.write_node(path, original))
    ctx.write_node(path, "false")
    ctx.assert_watch_triggered(path, lambda: ctx.write_node(path, "true"), "true")
    ctx.assert_eq(ctx.read_node(path), "true", path)
    ctx.assert_write_rejected(path, "yes")


def _check_press(ctx: SmokeContext) -> None:
    ctx.require_writable("/button press")
    adb = ctx.require_adb_triggers("button press")

    path = "/button/volume_down/grab"
    original = ctx.read_node(path)
    ctx.defer(lambda: ctx.write_node(path, original))
    ctx.write_node(path, "true")

    # `input keyevent` bypasses accessibility key filters, and `adb emu event send`
    # silently drops EV_KEY on newer emulators, so inject via `/system/bin/uinput`.
    uinput_script = "\n".join(
        json.dumps(cmd)
        for cmd in (
            {
                "id": 1,
                "type": "uinput",
                "command": "register",
                "name": "phonefs-smoke",
                "vid": 1,
                "pid": 1,
                "bus": "usb",
                "configuration": [
                    {"type": 100, "data": [_EV_KEY]},
                    {"type": 101, "data": [_KEY_VOLUMEDOWN]},
                ],
            },
            {"id": 1, "type": "uinput", "command": "delay", "duration": 300},
            {"id": 1, "type": "uinput", "command": "inject", "events": [_EV_KEY, _KEY_VOLUMEDOWN, 1, _EV_SYN, 0, 0]},
            {"id": 1, "type": "uinput", "command": "inject", "events": [_EV_KEY, _KEY_VOLUMEDOWN, 0, _EV_SYN, 0, 0]},
            {"id": 1, "type": "uinput", "command": "delay", "duration": 100},
        )
    ) + "\n"

    with ctx.ssh.spawn_watch("watch -d 3 /button/volume_down/events", settle_seconds=0.7) as watch:
        out = adb.shell(["uinput", "-"], input=uinput_script)
        if out.exit_code != 0:
            ctx.skip(f"adb shell uinput is unavailable: {out.stderr.strip()}")
        out = watch.wait(timeout=10.0)

    ctx.assert_eq(out.exit_code, 0, "/button/volume_down/events watch exit")
    ctx.assert_regex(
        out.stdout.rstrip("\n"),
        r"down\t\d+\t0\nup\t\d+\t\d+",
        "/button/volume_down/events",
    )


def run(ctx: SmokeContext) -> None:
    ctx.check("button", "layout and watch-only read rejections", lambda: _check_layout(ctx))
    ctx.check("button", "grab write/watch and rejection", lambda: _check_grab(ctx))
    ctx.check("button", "key press reaches events node", lambda: _check_press(ctx))


SUITE = ProviderSuite(
    name="button",
    description="ButtonProvider (/button/*)",
    run=run,
)
