"""Smoke checks for per-key scoping (phonefs-allow)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext

SUITE_NAME = "scope"
SCOPE = 'phonefs-allow="r:/battery"'


def _check_scoped_key(ctx: SmokeContext) -> None:
    ssh = ctx.scoped_ssh
    if ssh is None:
        ctx.skip("requires --scoped-identity")

    allowed = ssh.exec("cat /battery/capacity")
    ctx.assert_true(allowed.exit_code == 0, f"granted read failed: {allowed.stderr.strip()}")

    listing = ssh.exec("ls /")
    ctx.assert_true(listing.stdout.split() == ["battery/"], f"unexpected root listing: {listing.stdout!r}")

    for command in ("cat /system/build/model", "action /battery/capacity"):
        denied = ssh.exec(command)
        ctx.assert_true(denied.exit_code == 1, f"{command!r} must fail, got exit {denied.exit_code}")


def run(ctx: SmokeContext) -> None:
    ctx.check(SUITE_NAME, "scoped key is limited to its grants", lambda: _check_scoped_key(ctx))


SUITE = ProviderSuite(SUITE_NAME, "Per-key scoping (needs --scoped-identity)", run)
