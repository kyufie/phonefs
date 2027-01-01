"""Smoke checks for ClipboardProvider (/clipboard)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext


def run(ctx: SmokeContext) -> None:
    def inspect_layout() -> None:
        entries = ctx.ls("/clipboard")
        for node in ("text", "clear", "README"):
            ctx.assert_in(node, entries, "/clipboard")
        readme = ctx.read_node("/clipboard/README")
        ctx.assert_in("Android 10+", readme, "/clipboard/README")
        ctx.assert_read_unsupported("/clipboard/text")
        ctx.assert_watch_unsupported("/clipboard/text")

    ctx.check("clipboard", "layout and read/watch unsupported", inspect_layout)

    def exercise_write_and_clear() -> None:
        if ctx.readonly:
            return
        ctx.defer(lambda: ctx.action_node("/clipboard/clear"))
        ctx.write_node("/clipboard/text", "phonefs smoke test")
        adb = ctx.optional_adb()
        if adb is not None:
            dump = adb.shell(["dumpsys", "clipboard"])
            if dump.exit_code == 0 and ("Primary clip" in dump.stdout or "ClipData" in dump.stdout):
                ctx.assert_in("phonefs smoke test", dump.stdout, "adb dumpsys clipboard after write")
        ctx.assert_eq(ctx.action_node("/clipboard/clear"), "ok", "/clipboard/clear")
        if adb is not None:
            dump_after = adb.shell(["dumpsys", "clipboard"])
            if dump_after.exit_code == 0 and ("Primary clip" in dump_after.stdout or "ClipData" in dump_after.stdout):
                ctx.assert_true(
                    "phonefs smoke test" not in dump_after.stdout,
                    "adb dumpsys clipboard should not retain cleared text",
                )
        ctx.assert_write_rejected("/clipboard/text", "   ")

    ctx.check("clipboard", "write text and clear", exercise_write_and_clear)


SUITE = ProviderSuite(
    name="clipboard",
    description="ClipboardProvider (/clipboard/*)",
    run=run,
)
