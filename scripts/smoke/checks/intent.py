"""Smoke checks for IntentProvider (/intent)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext


def run(ctx: SmokeContext) -> None:
    def inspect_layout() -> None:
        entries = ctx.ls("/intent")
        for node in (
            "start_activity",
            "send_broadcast",
            "start_service",
            "resolve",
            "launch_app",
            "open_uri",
            "README",
        ):
            ctx.assert_in(node, entries, "/intent")
            if node != "README":
                ctx.assert_read_unsupported(f"/intent/{node}")
                ctx.assert_watch_unsupported(f"/intent/{node}")
        readme = ctx.read_node("/intent/README")
        ctx.assert_in("system_alert_window", readme, "/intent/README")

    ctx.check("intent", "layout and read/watch unsupported", inspect_layout)

    def check_resolve() -> None:
        home = ctx.action_node(
            "/intent/resolve",
            "action=android.intent.action.MAIN",
            "category=android.intent.category.HOME",
        )
        ctx.assert_true("/" in home and home != "none", f"unexpected /intent/resolve output: {home!r}")

        missing = ctx.action_node("/intent/resolve", "action=com.kyufie.phonefs.NON_EXISTENT_ACTION")
        ctx.assert_eq(missing, "none", "/intent/resolve missing action")

    ctx.check("intent", "resolve activity", check_resolve)

    def check_validation_errors() -> None:
        res = ctx.ssh.run("action /intent/start_activity")
        ctx.assert_true(res.returncode != 0, "expected start_activity with no args to fail")

        res = ctx.ssh.run("action /intent/start_activity action=VIEW extras='[\"bad\"]'")
        ctx.assert_true(res.returncode != 0, "expected invalid JSON extras to fail")

        res = ctx.ssh.run("action /intent/send_broadcast action=com.example.TEST flags=invalid_flag")
        ctx.assert_true(res.returncode != 0, "expected invalid flag to fail")

        res = ctx.ssh.run("action /intent/open_uri uri=not_a_uri")
        ctx.assert_true(res.returncode != 0, "expected schemeless open_uri to fail")

    ctx.check("intent", "validation errors", check_validation_errors)

    def check_broadcast() -> None:
        if ctx.readonly:
            return
        out = ctx.action_node(
            "/intent/send_broadcast",
            "action=com.kyufie.phonefs.SMOKE_PING",
            "package=com.kyufie.phonefs",
            'extras={"ping":true,"count":1}',
        )
        ctx.assert_eq(out, "ok", "/intent/send_broadcast")

    ctx.check("intent", "send_broadcast", check_broadcast)


SUITE = ProviderSuite(
    name="intent",
    description="IntentProvider (/intent/*)",
    run=run,
)
