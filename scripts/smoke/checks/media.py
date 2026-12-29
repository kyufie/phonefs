"""Smoke checks for MediaProvider (/media).

Playback is never changed: rejection checks that need no session run only when there is none.
"""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext

_STATES = ("playing", "paused", "stopped", "none")
_WATCHABLE = ("state", "title", "artist", "album", "app", "duration_ms", "speed")


def _check_layout(ctx: SmokeContext) -> None:
    entries = ctx.ls("/media")
    for entry in ("README", "position_ms", "control", *_WATCHABLE):
        ctx.assert_in(entry, entries, "ls /media")
    ctx.assert_enum(ctx.read_node("/media/state"), _STATES, "/media/state")
    for name in ("duration_ms", "position_ms"):
        value = ctx.read_node(f"/media/{name}")
        if value != "none":
            ctx.assert_int(value)
    speed = ctx.read_node("/media/speed")
    if speed != "none":
        ctx.assert_float(speed)
    for name in _WATCHABLE:
        ctx.assert_watch_bounded(f"/media/{name}")
    ctx.assert_watch_unsupported("/media/position_ms")
    ctx.assert_read_unsupported("/media/control")


def _check_invalid_input(ctx: SmokeContext) -> None:
    ctx.require_writable("/media invalid input checks")
    ctx.assert_write_rejected("/media/position_ms", "-1")
    ctx.assert_write_rejected("/media/position_ms", "abc")
    ctx.assert_action_rejected("/media/control", "stop")


def _check_no_session(ctx: SmokeContext) -> None:
    ctx.require_writable("/media no-session checks")
    if ctx.read_node("/media/state") != "none":
        ctx.skip("a media session is active")
    ctx.assert_write_rejected("/media/position_ms", "0")
    ctx.assert_action_rejected("/media/control", "pause")


def run(ctx: SmokeContext) -> None:
    ctx.check("media", "layout, formats, and capabilities", lambda: _check_layout(ctx))
    ctx.check("media", "invalid input rejections", lambda: _check_invalid_input(ctx))
    ctx.check("media", "rejections without a session", lambda: _check_no_session(ctx))


SUITE = ProviderSuite(
    name="media",
    description="MediaProvider (/media/*)",
    run=run,
)
