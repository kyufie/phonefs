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

        adb = ctx.optional_adb()
        if adb is not None:
            res = adb.shell(
                [
                    "cmd",
                    "package",
                    "query-activities",
                    "--brief",
                    "-a",
                    "android.intent.action.MAIN",
                    "-c",
                    "android.intent.category.HOME",
                ]
            )
            if res.exit_code == 0 and "/" in res.stdout:
                home_pkg = home.split("/", 1)[0]
                ctx.assert_in(home_pkg, res.stdout, "adb query-activities HOME package")

        missing = ctx.action_node("/intent/resolve", "action=com.kyufie.phonefs.NON_EXISTENT_ACTION")
        ctx.assert_eq(missing, "none", "/intent/resolve missing action")

    ctx.check("intent", "resolve activity", check_resolve)

    def check_validation_errors() -> None:
        ctx.assert_action_rejected("/intent/start_activity")
        ctx.assert_action_rejected("/intent/start_activity", "action=VIEW", 'extras=["bad"]')
        ctx.assert_action_rejected("/intent/send_broadcast", "action=com.example.TEST", "flags=invalid_flag")
        ctx.assert_action_rejected("/intent/open_uri", "uri=not_a_uri")

    ctx.check("intent", "validation errors", check_validation_errors)

    def check_broadcast() -> None:
        ctx.require_writable("/intent send_broadcast")
        out = ctx.action_node(
            "/intent/send_broadcast",
            "action=com.kyufie.phonefs.SMOKE_PING",
            "package=com.kyufie.phonefs",
            'extras={"ping":true,"count":1}',
        )
        ctx.assert_eq(out, "ok", "/intent/send_broadcast")

    ctx.check("intent", "send_broadcast", check_broadcast)

    def check_launch_app() -> None:
        ctx.require_writable("/intent launch_app")
        adb = ctx.require_adb_triggers("intent launch_app")
        adb.shell(["input", "keyevent", "KEYCODE_WAKEUP"])
        adb.shell(["wm", "dismiss-keyguard"])
        ctx.defer(lambda: adb.shell(["am", "force-stop", "com.android.settings"]))
        ctx.defer(lambda: adb.shell(["input", "keyevent", "KEYCODE_HOME"]))

        out = ctx.action_node("/intent/launch_app", "package=com.android.settings")
        ctx.assert_eq(out, "ok", "/intent/launch_app")

        top = adb.shell(["dumpsys", "activity", "activities"])
        if top.exit_code == 0 and "ResumedActivity" in top.stdout:
            ctx.assert_in("com.android.settings", top.stdout, "dumpsys activity activities after launch_app")

    ctx.check("intent", "launch_app and adb verification", check_launch_app)


SUITE = ProviderSuite(
    name="intent",
    description="IntentProvider (/intent/*)",
    run=run,
)
