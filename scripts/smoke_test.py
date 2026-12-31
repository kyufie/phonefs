#!/usr/bin/env python3
"""Automated SSH smoke-test runner for phonefs against a live emulator/device."""

from __future__ import annotations

import argparse
import os
import sys
import time

# Allow running directly as `python3 scripts/smoke_test.py` from any working directory.
_SCRIPTS_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

from smoke.checks import ALL_SUITES  # noqa: E402
from smoke.core import (  # noqa: E402
    AdbClient,
    SmokeContext,
    SshClient,
    exit_with_preflight_error,
    print_summary,
)


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Run modular SSH smoke tests against a running phonefs instance."
    )
    parser.add_argument("--host", default="127.0.0.1", help="SSH host (default: 127.0.0.1)")
    parser.add_argument("--port", type=int, default=2222, help="SSH port (default: 2222)")
    parser.add_argument("--user", default="phonefs", help="SSH username (default: phonefs)")
    parser.add_argument("-i", "--identity", default=None, help="Path to SSH private key")
    parser.add_argument(
        "--scoped-identity",
        default=None,
        help='Private key authorized with phonefs-allow="r:/battery", for the scope suite',
    )
    parser.add_argument("--adb-serial", default=None, help="Target adb device/emulator serial")
    parser.add_argument(
        "--setup-adb",
        action="store_true",
        help="Run `adb forward tcp:<port> tcp:<port>` before starting SSH checks",
    )
    parser.add_argument(
        "--adb-triggers",
        action="store_true",
        help="Also run emulator-side adb triggers for read-only watch nodes",
    )
    parser.add_argument(
        "--readonly",
        action="store_true",
        help="Skip checks that mutate device/emulator state (/screen, /flashlight, /notification, /tile, /button)",
    )
    parser.add_argument(
        "--strict-hardware",
        action="store_true",
        help="Fail instead of skipping when hardware/HAL nodes are unsupported",
    )
    parser.add_argument(
        "--filter",
        dest="filters",
        action="append",
        default=[],
        help="Run only suites matching the given name (repeatable)",
    )
    parser.add_argument("--list-suites", action="store_true", help="List available suites and exit")
    parser.add_argument("-v", "--verbose", action="store_true", help="Print executed SSH commands")
    parser.add_argument("-q", "--quiet", action="store_true", help="Only print errors and failures")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)

    if args.list_suites:
        for suite in ALL_SUITES:
            print(f"{suite.name:14s} {suite.description}")
        return 0

    selected = ALL_SUITES
    if args.filters:
        wanted = set(args.filters)
        known = {s.name for s in ALL_SUITES}
        unknown = wanted - known
        if unknown:
            exit_with_preflight_error(
                f"Unknown suite filter(s): {', '.join(sorted(unknown))}. "
                f"Valid suites: {', '.join(s.name for s in ALL_SUITES)}"
            )
        selected = [s for s in ALL_SUITES if s.name in wanted]

    adb = AdbClient(serial=args.adb_serial) if (args.setup_adb or args.adb_triggers or args.adb_serial) else None
    if args.setup_adb and adb is not None:
        try:
            adb.setup_forward(args.port)
        except Exception as exc:
            exit_with_preflight_error(str(exc))

    start = time.monotonic()
    with SshClient(
        host=args.host,
        port=args.port,
        user=args.user,
        identity=args.identity,
    ) as ssh:
        preflight = ssh.exec("help")
        if preflight.exit_code != 0:
            detail = preflight.stderr.strip() or preflight.stdout.strip() or f"exit {preflight.exit_code}"
            exit_with_preflight_error(
                f"SSH preflight failed for {args.host}:{args.port} ({detail}). "
                "Ensure the emulator is running phonefs with its SSH server started, "
                f"authorized key configured, and `adb forward tcp:{args.port} tcp:{args.port}` enabled."
            )

        scoped_ssh = None
        if args.scoped_identity:
            scoped_ssh = SshClient(host=args.host, port=args.port, user=args.user, identity=args.scoped_identity)
            scoped_ssh.open()

        ctx = SmokeContext(
            scoped_ssh=scoped_ssh,
            ssh=ssh,
            adb=adb,
            readonly=args.readonly,
            strict_hardware=args.strict_hardware,
            adb_triggers=args.adb_triggers,
            verbose=args.verbose,
            quiet=args.quiet,
        )

        for suite in selected:
            suite.run(ctx)

        if scoped_ssh is not None:
            scoped_ssh.close()

        return print_summary(ctx.records, time.monotonic() - start, quiet=args.quiet)


if __name__ == "__main__":
    raise SystemExit(main())
