"""Smoke checks for TileProvider (/tile)."""

from __future__ import annotations

import time

from smoke.core import ProviderSuite, SmokeContext

_SLOTS = ("1", "2", "3", "4")
_STATES = ("active", "inactive", "unavailable")
_ICONS = ("default", "play", "pause", "power", "home", "star", "bell", "lightbulb")
_PACKAGE = "com.kyufie.phonefs"
_COMPONENT = f"{_PACKAGE}/{_PACKAGE}.providers.PhoneFsTileService1"


def _check_layout(ctx: SmokeContext) -> None:
    entries = ctx.ls("/tile")
    for entry in ("README", "events", *(f"{slot}/" for slot in _SLOTS)):
        ctx.assert_in(entry, entries, "ls /tile")
    ctx.assert_read_unsupported("/tile/events")
    for slot in _SLOTS:
        base = f"/tile/{slot}"
        ctx.assert_true(bool(ctx.read_node(f"{base}/label")), f"{base}/label is empty")
        ctx.assert_enum(ctx.read_node(f"{base}/state"), _STATES, f"{base}/state")
        ctx.assert_enum(ctx.read_node(f"{base}/icon"), _ICONS, f"{base}/icon")
        ctx.assert_read_unsupported(f"{base}/events")


def _restore_later(ctx: SmokeContext, path: str) -> None:
    original = ctx.read_node(path)
    ctx.defer(lambda: ctx.write_node(path, original))


def _check_write_and_watch(ctx: SmokeContext) -> None:
    ctx.require_writable("/tile writes")
    for node, before, after in (
        ("label", "Smoke before", "Smoke tile"),
        ("state", "inactive", "active"),
        ("icon", "default", "star"),
    ):
        path = f"/tile/1/{node}"
        _restore_later(ctx, path)
        ctx.write_node(path, before)
        ctx.assert_watch_triggered(path, lambda: ctx.write_node(path, after), after)
        ctx.assert_eq(ctx.read_node(path), after, path)

    adb = ctx.optional_adb()
    if adb is not None:
        dump = adb.shell(["dumpsys", "statusbar"])
        if dump.exit_code == 0 and "PhoneFsTileService1" in dump.stdout:
            ctx.assert_in("Smoke tile", dump.stdout, "adb dumpsys statusbar tile label")


def _check_subtitle(ctx: SmokeContext) -> None:
    ctx.require_writable("/tile subtitle")
    path = "/tile/1/subtitle"
    _restore_later(ctx, path)
    for value in ("Smoke subtitle", ""):
        ctx.write_node(path, value)
        ctx.assert_eq(ctx.read_node(path), value, path)


def _check_invalid_writes(ctx: SmokeContext) -> None:
    ctx.require_writable("/tile invalid write checks")
    ctx.assert_write_rejected("/tile/1/label", "   ")
    ctx.assert_write_rejected("/tile/1/state", "on")
    ctx.assert_write_rejected("/tile/1/icon", "rocket")


def _check_click(ctx: SmokeContext) -> None:
    ctx.require_writable("/tile click")
    adb = ctx.require_adb_triggers("tile click")

    current = adb.shell(["settings", "get", "secure", "sysui_qs_tiles"]).stdout
    already_added = "PhoneFsTileService1" in current

    _restore_later(ctx, "/tile/1/state")
    ctx.write_node("/tile/1/state", "inactive")

    adb.shell(["input", "keyevent", "KEYCODE_WAKEUP"])
    adb.shell(["wm", "dismiss-keyguard"])
    if not already_added:
        added = adb.shell(["cmd", "statusbar", "add-tile", _COMPONENT])
        if added.exit_code != 0:
            ctx.skip(f"cmd statusbar add-tile is unavailable: {added.stderr.strip()}")
        ctx.defer(lambda: adb.shell(["cmd", "statusbar", "remove-tile", _COMPONENT]))
    ctx.defer(lambda: adb.shell(["cmd", "statusbar", "collapse"]))
    adb.shell(["cmd", "statusbar", "expand-settings"])
    time.sleep(1.0)

    with ctx.ssh.spawn_watch("watch -1 -t 8 /tile/1/events") as one:
        with ctx.ssh.spawn_watch("watch -1 -t 8 /tile/events") as every:
            adb.shell(["cmd", "statusbar", "click-tile", _COMPONENT])
            one_out = one.wait(timeout=12.0)
            every_out = every.wait(timeout=12.0)

    ctx.assert_eq(one_out.exit_code, 0, "/tile/1/events watch exit")
    ctx.assert_regex(one_out.stdout.rstrip("\n"), r"click\t\d+", "/tile/1/events")
    ctx.assert_eq(every_out.exit_code, 0, "/tile/events watch exit")
    ctx.assert_regex(every_out.stdout.rstrip("\n"), r"click\t1\t\d+", "/tile/events")
    ctx.assert_eq(ctx.read_node("/tile/1/state"), "inactive", "state after tap")


def run(ctx: SmokeContext) -> None:
    ctx.check("tile", "layout and watch-only read rejections", lambda: _check_layout(ctx))
    ctx.check("tile", "label, state, and icon write/watch", lambda: _check_write_and_watch(ctx))
    ctx.check("tile", "subtitle write", lambda: _check_subtitle(ctx))
    ctx.check("tile", "invalid write rejections", lambda: _check_invalid_writes(ctx))
    ctx.check("tile", "tap reaches events nodes", lambda: _check_click(ctx))


SUITE = ProviderSuite(
    name="tile",
    description="TileProvider (/tile/*)",
    run=run,
)
