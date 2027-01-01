"""Smoke checks for AppProvider (/app)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext

SETTINGS = "com.android.settings"


def run(ctx: SmokeContext) -> None:
    def inspect_layout() -> None:
        entries = ctx.ls("/app")
        for node in ("launch", "foreground", "launchable_packages", "README"):
            ctx.assert_in(node, entries, "/app")
        ctx.assert_read_unsupported("/app/launch")
        ctx.assert_watch_unsupported("/app/launch")
        ctx.assert_watch_unsupported("/app/launchable_packages")
        readme = ctx.read_node("/app/README")
        ctx.assert_in("system_alert_window", readme, "/app/README")
        ctx.assert_in("usage_access", readme, "/app/README")

    ctx.check("app", "layout and capabilities", inspect_layout)

    def check_packages() -> None:
        rows = ctx.read_node("/app/launchable_packages").splitlines()
        ctx.assert_true(all(len(row.split("\t")) == 2 for row in rows), f"bad rows: {rows!r}")
        ctx.assert_in(SETTINGS, [row.split("\t")[0] for row in rows], "/app/launchable_packages")

    ctx.check("app", "launchable_packages", check_packages)

    def check_foreground_watch() -> None:
        ctx.read_node("/app/foreground")
        ctx.assert_watch_bounded("/app/foreground")

    ctx.check("app", "foreground read and bounded watch", check_foreground_watch)

    def check_launch() -> None:
        ctx.require_writable("/app launch")
        adb = ctx.require_adb_triggers("app launch")
        adb.shell(["input", "keyevent", "KEYCODE_WAKEUP"])
        adb.shell(["wm", "dismiss-keyguard"])
        ctx.defer(lambda: adb.shell(["am", "force-stop", SETTINGS]))
        ctx.defer(lambda: adb.shell(["input", "keyevent", "KEYCODE_HOME"]))
        adb.shell(["input", "keyevent", "KEYCODE_HOME"])

        # Give the usage events time to arrive before reading.
        out = ctx.action_node("/app/launch", f"package={SETTINGS}")
        ctx.assert_eq(out, "ok", "/app/launch")
        seen = ctx.exec("watch -d 3 /app/foreground")
        current = ctx.read_node("/app/foreground")
        ctx.assert_eq(current, SETTINGS, f"/app/foreground after launch (watch: {seen.stdout!r})")

    ctx.check("app", "launch and foreground verification", check_launch)


SUITE = ProviderSuite(
    name="app",
    description="AppProvider (/app/*)",
    run=run,
)
