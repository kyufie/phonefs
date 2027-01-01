"""Smoke checks for NotificationProvider (/notification)."""

from __future__ import annotations

import time

from smoke.core import ProviderSuite, SmokeContext


def _parse_list_rows(content: str) -> list[list[str]]:
    if not content:
        return []
    return [line.split("\t") for line in content.splitlines() if line]


def _check_negative_reads(ctx: SmokeContext) -> None:
    for node in ("events", "dismiss", "post"):
        ctx.assert_read_unsupported(f"/notification/{node}")


def _check_list_read(ctx: SmokeContext) -> None:
    rows = _parse_list_rows(ctx.read_node("/notification/list"))
    for row in rows:
        ctx.assert_eq(len(row), 6, f"/notification/list TSV columns: {row!r}")
        ctx.assert_int(row[2], min_val=0, context="/notification/list time_ms")
        ctx.assert_bool(row[3], context="/notification/list ongoing")


def _wait_for_id_in_list(ctx: SmokeContext, target_id: str, *, present: bool, timeout: float = 5.0) -> list[str] | None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        rows = _parse_list_rows(ctx.read_node("/notification/list"))
        matched = next((r for r in rows if r and r[0] == target_id), None)
        if present and matched is not None:
            return matched
        if not present and matched is None:
            return None
        time.sleep(0.15)
    ctx.fail(
        f"Timed out waiting for notification {target_id!r} "
        f"to {'appear in' if present else 'disappear from'} /notification/list"
    )
    return None


def _check_post_watch_dismiss(ctx: SmokeContext) -> None:
    ctx.require_writable("/notification post/events/dismiss")
    posted_ids: list[str] = []

    def cleanup_posted() -> None:
        for notif_id in posted_ids:
            ctx.action_node("/notification/dismiss", notif_id)

    ctx.defer(cleanup_posted)

    with ctx.ssh.spawn_watch("watch -d 4 /notification/events") as events_watch:
        plain_id = ctx.action_node("/notification/post", "Smoke test plain notification")
        ctx.assert_true(bool(plain_id), "/notification/post returned empty id")
        posted_ids.append(plain_id)

        plain_row = _wait_for_id_in_list(ctx, plain_id, present=True)
        assert plain_row is not None
        ctx.assert_eq(plain_row[4], "PhoneFS", "plain notification default title")
        ctx.assert_eq(plain_row[5], "Smoke test plain notification", "plain notification text")

        adb = ctx.optional_adb()
        if adb is not None:
            dump = adb.shell(["dumpsys", "notification", "--noredact"])
            if dump.exit_code == 0 and "com.kyufie.phonefs" in dump.stdout:
                ctx.assert_in("Smoke test plain notification", dump.stdout, "adb dumpsys notification after post")

        kv_id = ctx.action_node("/notification/post", "text=Line1\nLine2", "title=SmokeKV", "priority=high")
        ctx.assert_true(bool(kv_id), "/notification/post returned empty id")
        posted_ids.append(kv_id)

        kv_row = _wait_for_id_in_list(ctx, kv_id, present=True)
        assert kv_row is not None
        ctx.assert_eq(kv_row[4], "SmokeKV", "kv notification title")
        ctx.assert_eq(kv_row[5], r"Line1\nLine2", "named notification text (TSV-escaped)")

        ongoing_id = ctx.action_node("/notification/post", "text=Smoke ongoing notification", "ongoing=true")
        ctx.assert_true(bool(ongoing_id), "/notification/post ongoing returned empty id")
        posted_ids.append(ongoing_id)

        ongoing_row = _wait_for_id_in_list(ctx, ongoing_id, present=True)
        assert ongoing_row is not None
        ctx.assert_eq(ongoing_row[3], "true", "ongoing notification flag")

        ctx.assert_eq(ctx.action_node("/notification/dismiss", plain_id), "ok", "dismiss plain")
        _wait_for_id_in_list(ctx, plain_id, present=False)
        posted_ids.remove(plain_id)
        if adb is not None:
            dump_after = adb.shell(["dumpsys", "notification", "--noredact"])
            if dump_after.exit_code == 0:
                ctx.assert_true(
                    "Smoke test plain notification" not in dump_after.stdout,
                    "adb dumpsys notification should not retain dismissed notification",
                )

        ctx.assert_eq(ctx.action_node("/notification/dismiss", kv_id), "ok", "dismiss kv")
        _wait_for_id_in_list(ctx, kv_id, present=False)
        posted_ids.remove(kv_id)

        ctx.assert_eq(ctx.action_node("/notification/dismiss", ongoing_id), "ok", "dismiss ongoing")
        _wait_for_id_in_list(ctx, ongoing_id, present=False)
        posted_ids.remove(ongoing_id)

        events_out = events_watch.wait(timeout=8.0)

    ctx.assert_eq(events_out.exit_code, 0, f"/notification/events watch exit (stderr={events_out.stderr.strip()!r})")
    event_rows = [line.split("\t") for line in events_out.stdout.splitlines() if line]
    for row in event_rows:
        ctx.assert_eq(len(row), 7, f"/notification/events TSV columns: {row!r}")
        ctx.assert_in(row[0], {"posted", "removed"}, "notification event type")

    observed = {(row[0], row[1]) for row in event_rows}
    for expected_pair in (
        ("posted", plain_id),
        ("posted", kv_id),
        ("posted", ongoing_id),
        ("removed", plain_id),
        ("removed", kv_id),
        ("removed", ongoing_id),
    ):
        ctx.assert_in(expected_pair, observed, "notification lifecycle events")


def _check_post_and_immediate_dismiss_without_list(ctx: SmokeContext) -> None:
    ctx.require_writable("/notification post and immediate dismiss")
    posted_id = ctx.action_node("/notification/post", "Smoke test immediate dismiss")
    ctx.assert_true(bool(posted_id), "/notification/post returned empty id")

    def cleanup() -> None:
        if posted_id:
            try:
                ctx.action_node("/notification/dismiss", posted_id)
            except Exception:
                pass

    ctx.defer(cleanup)
    ctx.assert_eq(ctx.action_node("/notification/dismiss", posted_id), "ok", "immediate dismiss")
    _wait_for_id_in_list(ctx, posted_id, present=False)
    posted_id = ""


def _check_invalid_writes(ctx: SmokeContext) -> None:
    ctx.require_writable("/notification invalid write checks")
    ctx.assert_action_rejected("/notification/post", "   ", expected_exit=1)
    ctx.assert_action_rejected("/notification/post", "text=Hi", "priority=urgent", expected_exit=1)
    ctx.assert_action_rejected("/notification/dismiss", "nonexistent-smoke-id-99999", expected_exit=1)
    rows = _parse_list_rows(ctx.read_node("/notification/list"))
    fg_rows = [row for row in rows if row[1] == "com.kyufie.phonefs" and row[3] == "true"]
    if fg_rows:
        ctx.assert_action_rejected("/notification/dismiss", fg_rows[0][0], expected_exit=1)


def run(ctx: SmokeContext) -> None:
    ctx.check("notification", "write/watch-only read rejections", lambda: _check_negative_reads(ctx))
    ctx.check("notification", "list TSV read", lambda: _check_list_read(ctx))
    ctx.check("notification", "post and immediate dismiss without list", lambda: _check_post_and_immediate_dismiss_without_list(ctx))
    ctx.check("notification", "post, events, list, and dismiss", lambda: _check_post_watch_dismiss(ctx))
    ctx.check("notification", "invalid action input rejections", lambda: _check_invalid_writes(ctx))


SUITE = ProviderSuite(
    name="notification",
    description="NotificationProvider (/notification/*)",
    run=run,
)
