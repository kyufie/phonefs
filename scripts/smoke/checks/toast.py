"""Smoke checks for ToastProvider (/toast)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext


def run(ctx: SmokeContext) -> None:
    def inspect_layout() -> None:
        entries = ctx.ls("/toast")
        for node in ("show", "README"):
            ctx.assert_in(node, entries, "/toast")
        readme = ctx.read_node("/toast/README")
        ctx.assert_in("show", readme, "/toast/README")
        ctx.assert_read_unsupported("/toast/show")
        ctx.assert_write_unsupported("/toast/show", "hello")
        ctx.assert_watch_unsupported("/toast/show")

    ctx.check("toast", "layout and unsupported read/write/watch", inspect_layout)

    def exercise_show() -> None:
        if ctx.readonly:
            return
        ctx.assert_eq(ctx.action_node("/toast/show", "phonefs smoke test"), "ok", "/toast/show")
        ctx.assert_eq(
            ctx.action_node("/toast/show", "phonefs long toast", "duration=long"),
            "ok",
            "/toast/show duration=long",
        )
        ctx.assert_action_rejected("/toast/show")
        ctx.assert_action_rejected("/toast/show", "   ")
        ctx.assert_action_rejected("/toast/show", "hello", "duration=forever")

    ctx.check("toast", "show and rejected arguments", exercise_show)


SUITE = ProviderSuite(
    name="toast",
    description="ToastProvider (/toast/*)",
    run=run,
)
