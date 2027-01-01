"""Centralized core testing infrastructure for phonefs SSH smoke tests."""

from __future__ import annotations

from dataclasses import dataclass
from enum import Enum
import os
import re
import subprocess
import sys
import tempfile
import time
from typing import Callable, Iterable, Sequence


class Status(Enum):
    PASS = "PASS"
    FAIL = "FAIL"
    SKIP = "SKIP"


class CheckAbort(Exception):
    """Base internal control-flow exception for individual check outcomes."""


class SkipCheck(CheckAbort):
    """Raised when a check cannot run on the current device/configuration."""


class FailCheck(CheckAbort):
    """Raised when an assertion fails inside a check."""


@dataclass(frozen=True)
class CommandOutput:
    exit_code: int
    stdout: str
    stderr: str


@dataclass(frozen=True)
class CheckRecord:
    suite: str
    name: str
    status: Status
    detail: str
    duration_ms: float


def quote_vfs_arg(value: str) -> str:
    """Quotes an argument for CommandRunner's shell-like lexer."""
    if value == "":
        return "''"
    if "'" not in value:
        return f"'{value}'"
    parts: list[str] = []
    for chunk in value.split("'"):
        if chunk:
            parts.append(f"'{chunk}'")
        parts.append("\\'")
    parts.pop()
    return "".join(parts)


class WatchHandle:
    """Manages an asynchronous `ssh ... watch ...` process and cleans it up on exit."""

    def __init__(self, proc: subprocess.Popen[str], command: str) -> None:
        self._proc = proc
        self.command = command
        self._finished = False

    def __enter__(self) -> WatchHandle:
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.terminate()

    def wait(self, timeout: float = 10.0) -> CommandOutput:
        try:
            stdout, stderr = self._proc.communicate(timeout=timeout)
            self._finished = True
            return CommandOutput(self._proc.returncode, stdout, stderr)
        except subprocess.TimeoutExpired as exc:
            self.terminate()
            raise FailCheck(f"Watch command timed out after {timeout}s: {self.command}") from exc

    def terminate(self) -> None:
        if self._finished or self._proc.poll() is not None:
            self._finished = True
            return
        self._proc.terminate()
        try:
            self._proc.wait(timeout=2.0)
        except subprocess.TimeoutExpired:
            self._proc.kill()
            self._proc.wait(timeout=2.0)
        self._finished = True


class SshClient:
    """OpenSSH wrapper reusing a temporary ControlMaster socket and known_hosts file."""

    def __init__(
        self,
        host: str = "127.0.0.1",
        port: int = 2222,
        user: str = "phonefs",
        identity: str | None = None,
        connect_timeout: float = 5.0,
    ) -> None:
        self.host = host
        self.port = port
        self.user = user
        self.identity = identity
        self.connect_timeout = connect_timeout
        self._temp_dir: tempfile.TemporaryDirectory[str] | None = None
        self._control_path: str | None = None
        self._known_hosts: str | None = None

    def __enter__(self) -> SshClient:
        self.open()
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()

    def open(self) -> None:
        if self._temp_dir is not None:
            return
        self._temp_dir = tempfile.TemporaryDirectory(prefix="phonefs-smoke-")
        self._control_path = os.path.join(self._temp_dir.name, "ctrl.sock")
        self._known_hosts = os.path.join(self._temp_dir.name, "known_hosts")

    def close(self) -> None:
        if self._control_path and os.path.exists(self._control_path):
            try:
                subprocess.run(
                    self._base_args(with_control=False)
                    + ["-o", f"ControlPath={self._control_path}", "-O", "exit", self._target()],
                    capture_output=True,
                    text=True,
                    timeout=5.0,
                )
            except (subprocess.SubprocessError, OSError):
                pass
        if self._temp_dir is not None:
            self._temp_dir.cleanup()
            self._temp_dir = None
            self._control_path = None
            self._known_hosts = None

    def _target(self) -> str:
        return f"{self.user}@{self.host}"

    def _base_args(self, with_control: bool = True) -> list[str]:
        if self._known_hosts is None:
            self.open()
        args = [
            "ssh",
            "-p",
            str(self.port),
            "-o",
            "BatchMode=yes",
            "-o",
            f"ConnectTimeout={int(self.connect_timeout)}",
            "-o",
            "ServerAliveInterval=5",
            "-o",
            "StrictHostKeyChecking=accept-new",
            "-o",
            f"UserKnownHostsFile={self._known_hosts}",
        ]
        if self.identity:
            args.extend(["-i", self.identity, "-o", "IdentitiesOnly=yes"])
        if with_control and self._control_path:
            args.extend(
                [
                    "-o",
                    "ControlMaster=auto",
                    "-o",
                    f"ControlPath={self._control_path}",
                    "-o",
                    "ControlPersist=60",
                ]
            )
        return args

    def exec(self, command: str, timeout: float = 15.0) -> CommandOutput:
        proc = subprocess.run(
            self._base_args() + [self._target(), command],
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        return CommandOutput(proc.returncode, proc.stdout, proc.stderr)

    def exec_shell(self, lines: Sequence[str], timeout: float = 15.0) -> CommandOutput:
        payload = "\n".join(lines) + "\n"
        proc = subprocess.run(
            self._base_args() + ["-T", self._target()],
            input=payload,
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        return CommandOutput(proc.returncode, proc.stdout, proc.stderr)

    def spawn_watch(self, command: str, settle_seconds: float = 0.35) -> WatchHandle:
        proc = subprocess.Popen(
            self._base_args() + [self._target(), command],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        time.sleep(settle_seconds)
        return WatchHandle(proc, command)


class AdbClient:
    """Thin wrapper around `adb` for optional forwarding setup and emulator triggers."""

    def __init__(self, serial: str | None = None) -> None:
        self.serial = serial

    def _base_args(self) -> list[str]:
        args = ["adb"]
        if self.serial:
            args.extend(["-s", self.serial])
        return args

    def run(
        self,
        args: Sequence[str],
        timeout: float = 10.0,
        input: str | None = None,
    ) -> CommandOutput:
        proc = subprocess.run(
            self._base_args() + list(args),
            input=input,
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        return CommandOutput(proc.returncode, proc.stdout, proc.stderr)

    def shell(
        self,
        args: Sequence[str],
        timeout: float = 10.0,
        input: str | None = None,
    ) -> CommandOutput:
        return self.run(["shell", *args], timeout=timeout, input=input)

    def emu(self, args: Sequence[str], timeout: float = 10.0) -> CommandOutput:
        return self.run(["emu", *args], timeout=timeout)

    def getprop(self, key: str) -> str | None:
        out = self.shell(["getprop", key])
        if out.exit_code != 0:
            return None
        val = out.stdout.strip()
        return val if val else None

    def settings_get(self, namespace: str, key: str) -> str | None:
        out = self.shell(["settings", "get", namespace, key])
        if out.exit_code != 0:
            return None
        val = out.stdout.strip()
        return None if not val or val == "null" else val

    def setup_forward(self, local_port: int, remote_port: int | None = None) -> None:
        target_port = remote_port if remote_port is not None else local_port
        out = self.run(["forward", f"tcp:{local_port}", f"tcp:{target_port}"])
        if out.exit_code != 0:
            raise RuntimeError(
                f"Failed to configure adb forward tcp:{local_port} -> tcp:{target_port}: "
                f"{out.stderr.strip() or out.stdout.strip()}"
            )


class SmokeContext:
    """Centralized test context, assertion helpers, and LIFO cleanup manager."""

    def __init__(
        self,
        ssh: SshClient,
        adb: AdbClient | None = None,
        *,
        readonly: bool = False,
        strict_hardware: bool = False,
        adb_triggers: bool = False,
        verbose: bool = False,
        quiet: bool = False,
        scoped_ssh: SshClient | None = None,
    ) -> None:
        self.ssh = ssh
        self.scoped_ssh = scoped_ssh
        self.adb = adb
        self.readonly = readonly
        self.strict_hardware = strict_hardware
        self.adb_triggers = adb_triggers
        self.verbose = verbose
        self.quiet = quiet
        self.records: list[CheckRecord] = []
        self._cleanup_stack: list[Callable[[], None]] = []

    def defer(self, fn: Callable[[], None]) -> None:
        """Registers a cleanup callback executed in LIFO order when the check ends."""
        self._cleanup_stack.append(fn)

    def skip(self, reason: str) -> None:
        raise SkipCheck(reason)

    def fail(self, reason: str) -> None:
        raise FailCheck(reason)

    def require_writable(self, suite_label: str = "write check") -> None:
        if self.readonly:
            self.skip(f"{suite_label} skipped in --readonly mode")

    def require_adb_triggers(self, feature: str) -> AdbClient:
        if not self.adb_triggers:
            self.skip(f"{feature} requires --adb-triggers")
        if self.adb is None:
            self.skip(f"{feature} requires adb client")
        return self.adb

    def optional_adb(self) -> AdbClient | None:
        return self.adb

    def check(self, suite: str, name: str, fn: Callable[[], None]) -> CheckRecord:
        start = time.monotonic()
        status = Status.PASS
        detail = ""
        self._cleanup_stack = []
        try:
            fn()
        except SkipCheck as exc:
            status = Status.SKIP
            detail = str(exc)
        except FailCheck as exc:
            status = Status.FAIL
            detail = str(exc)
        except Exception as exc:
            status = Status.FAIL
            detail = f"Unexpected {type(exc).__name__}: {exc}"
        finally:
            cleanup_errors: list[str] = []
            while self._cleanup_stack:
                cb = self._cleanup_stack.pop()
                try:
                    cb()
                except Exception as exc:
                    cleanup_errors.append(f"{type(exc).__name__}: {exc}")
            if cleanup_errors:
                cleanup_msg = "Cleanup failed: " + "; ".join(cleanup_errors)
                detail = f"{detail} | {cleanup_msg}" if detail else cleanup_msg
                if status == Status.PASS:
                    status = Status.FAIL

        duration_ms = (time.monotonic() - start) * 1000.0
        record = CheckRecord(suite=suite, name=name, status=status, detail=detail, duration_ms=duration_ms)
        self.records.append(record)
        self._print_record(record)
        return record

    def _print_record(self, record: CheckRecord) -> None:
        if self.quiet and record.status != Status.FAIL:
            return
        suffix = f" — {record.detail}" if (record.detail and (record.status != Status.PASS or self.verbose)) else ""
        print(f"[{record.status.value:4s}] {record.suite}: {record.name} ({record.duration_ms:.0f} ms){suffix}")

    def exec(self, command: str, timeout: float = 15.0) -> CommandOutput:
        out = self.ssh.exec(command, timeout=timeout)
        if self.verbose and not self.quiet:
            print(f"       $ {command} -> exit={out.exit_code}")
        return out

    def _check_common_errors(self, path: str, out: CommandOutput) -> None:
        err = out.stderr.strip()
        if "Permission denied" in err:
            self.fail(f"Permission denied on {path}: {err}")
        if "Node is not supported by this device" in err:
            if self.strict_hardware:
                self.fail(f"Unsupported hardware node under --strict-hardware: {path}")
            self.skip(f"Device/emulator does not support {path}")

    def read_node(self, path: str) -> str:
        out = self.exec(f"cat {quote_vfs_arg(path)}")
        if out.exit_code != 0:
            self._check_common_errors(path, out)
            self.fail(f"cat {path} failed (exit={out.exit_code}): {out.stderr.strip()}")
        return out.stdout.rstrip("\r\n")

    def write_node(self, path: str, value: str) -> str:
        out = self.exec(f"write {quote_vfs_arg(path)} {quote_vfs_arg(value)}")
        if out.exit_code != 0:
            self._check_common_errors(path, out)
            self.fail(f"write to {path} failed (exit={out.exit_code}): {out.stderr.strip()}")
        return out.stdout.rstrip("\r\n")

    def action_node(self, path: str, *args: str) -> str:
        command = " ".join(["action", quote_vfs_arg(path), *(quote_vfs_arg(arg) for arg in args)])
        out = self.exec(command)
        if out.exit_code != 0:
            self._check_common_errors(path, out)
            self.fail(f"action {path} failed (exit={out.exit_code}): {out.stderr.strip()}")
        return out.stdout.rstrip("\r\n")

    def ls(self, path: str) -> list[str]:
        out = self.exec(f"ls {quote_vfs_arg(path)}")
        if out.exit_code != 0:
            self._check_common_errors(path, out)
            self.fail(f"ls {path} failed (exit={out.exit_code}): {out.stderr.strip()}")
        return [line.strip() for line in out.stdout.splitlines() if line.strip()]

    def assert_eq(self, actual, expected, context: str = "") -> None:
        if actual != expected:
            prefix = f"{context}: " if context else ""
            self.fail(f"{prefix}expected {expected!r}, got {actual!r}")

    def assert_true(self, condition: bool, message: str) -> None:
        if not condition:
            self.fail(message)

    def assert_in(self, item, container, context: str = "") -> None:
        if item not in container:
            prefix = f"{context}: " if context else ""
            self.fail(f"{prefix}{item!r} not in {container!r}")

    def assert_regex(self, value: str, pattern: str, context: str = "") -> re.Match[str]:
        match = re.fullmatch(pattern, value)
        if not match:
            prefix = f"{context}: " if context else ""
            self.fail(f"{prefix}{value!r} did not match /{pattern}/")
        return match

    def assert_bool(self, value: str, context: str = "") -> bool:
        if value == "true":
            return True
        if value == "false":
            return False
        prefix = f"{context}: " if context else ""
        self.fail(f"{prefix}expected 'true' or 'false', got {value!r}")
        return False

    def assert_int(
        self,
        value: str,
        *,
        min_val: int | None = None,
        max_val: int | None = None,
        context: str = "",
    ) -> int:
        try:
            parsed = int(value)
        except ValueError as exc:
            prefix = f"{context}: " if context else ""
            self.fail(f"{prefix}expected integer, got {value!r}")
            raise exc
        if min_val is not None and parsed < min_val:
            self.fail(f"{context or 'value'}={parsed} < {min_val}")
        if max_val is not None and parsed > max_val:
            self.fail(f"{context or 'value'}={parsed} > {max_val}")
        return parsed

    def assert_float(
        self,
        value: str,
        *,
        min_val: float | None = None,
        max_val: float | None = None,
        context: str = "",
    ) -> float:
        try:
            parsed = float(value)
        except ValueError as exc:
            prefix = f"{context}: " if context else ""
            self.fail(f"{prefix}expected float, got {value!r}")
            raise exc
        if min_val is not None and parsed < min_val:
            self.fail(f"{context or 'value'}={parsed} < {min_val}")
        if max_val is not None and parsed > max_val:
            self.fail(f"{context or 'value'}={parsed} > {max_val}")
        return parsed

    def assert_enum(self, value: str, allowed: Iterable[str], context: str = "") -> str:
        allowed_set = set(allowed)
        if value not in allowed_set:
            prefix = f"{context}: " if context else ""
            self.fail(f"{prefix}expected one of {sorted(allowed_set)}, got {value!r}")
        return value

    def assert_ip_list(self, value: str, context: str = "") -> list[str]:
        if value == "none":
            return []
        if "\n" in value or "\r" in value:
            self.fail(f"{context or 'ip list'}: expected single-line space-separated list, got {value!r}")
        addrs = [part for part in value.split(" ") if part]
        if not addrs:
            self.fail(f"{context or 'ip list'}: unexpected empty output")
        for addr in addrs:
            if "." not in addr and ":" not in addr:
                self.fail(f"{context or 'ip'}: invalid address {addr!r}")
        return addrs

    def assert_read_unsupported(self, path: str) -> None:
        out = self.exec(f"cat {quote_vfs_arg(path)}")
        self.assert_eq(out.exit_code, 1, f"cat {path} exit code")
        self.assert_true(
            "does not support read" in out.stderr,
            f"cat {path} expected unsupported read error, got {out.stderr.strip()!r}",
        )

    def assert_node_unsupported(self, path: str) -> None:
        out = self.exec(f"cat {quote_vfs_arg(path)}")
        self.assert_eq(out.exit_code, 1, f"cat {path} exit code")
        self.assert_true(
            "Node is not supported by this device" in out.stderr,
            f"cat {path} expected unsupported node error, got {out.stderr.strip()!r}",
        )

    def assert_write_unsupported(self, path: str, value: str = "50") -> None:
        out = self.exec(f"write {quote_vfs_arg(path)} {quote_vfs_arg(value)}")
        self.assert_eq(out.exit_code, 1, f"write {path} exit code")
        self.assert_true(
            "does not support write" in out.stderr,
            f"write {path} expected unsupported write error, got {out.stderr.strip()!r}",
        )

    def assert_write_rejected(self, path: str, value: str, expected_exit: int = 1) -> None:
        out = self.exec(f"write {quote_vfs_arg(path)} {quote_vfs_arg(value)}")
        self.assert_eq(out.exit_code, expected_exit, f"rejected write to {path}")

    def assert_action_rejected(self, path: str, *args: str, expected_exit: int = 1) -> None:
        command = " ".join(["action", quote_vfs_arg(path), *(quote_vfs_arg(arg) for arg in args)])
        out = self.exec(command)
        self.assert_eq(out.exit_code, expected_exit, f"rejected action on {path}")

    def assert_watch_unsupported(self, path: str) -> None:
        out = self.exec(f"watch -d 0.5 {quote_vfs_arg(path)}")
        self.assert_eq(out.exit_code, 1, f"watch {path} exit code")
        self.assert_true(
            "does not support watch" in out.stderr,
            f"watch {path} expected unsupported watch error, got {out.stderr.strip()!r}",
        )

    def assert_watch_bounded(self, path: str, duration: float = 0.5) -> CommandOutput:
        out = self.exec(
            f"watch -d {duration} {quote_vfs_arg(path)}",
            timeout=max(10.0, duration + 5.0),
        )
        if out.exit_code != 0:
            self._check_common_errors(path, out)
            self.fail(f"watch -d {duration} {path} failed (exit={out.exit_code}): {out.stderr.strip()}")
        return out

    def assert_watch_triggered(
        self,
        path: str,
        trigger_fn: Callable[[], None],
        matcher: str | Callable[[str], bool],
        *,
        timeout: float = 5.0,
    ) -> str:
        cmd = f"watch -1 -t {timeout} {quote_vfs_arg(path)}"
        with self.ssh.spawn_watch(cmd) as handle:
            trigger_fn()
            out = handle.wait(timeout=timeout + 5.0)
        if out.exit_code != 0:
            self._check_common_errors(path, out)
            self.fail(
                f"watch trigger on {path} exited {out.exit_code} "
                f"(stdout={out.stdout.strip()!r}, stderr={out.stderr.strip()!r})"
            )
        received = out.stdout.rstrip("\r\n")
        if callable(matcher):
            self.assert_true(
                matcher(received),
                f"watch on {path} emitted unexpected value {received!r}",
            )
        else:
            self.assert_eq(received, matcher, f"watch on {path}")
        return received


@dataclass(frozen=True)
class ProviderSuite:
    name: str
    description: str
    run: Callable[[SmokeContext], None]


def print_summary(records: Sequence[CheckRecord], total_seconds: float, *, quiet: bool = False) -> int:
    passed = sum(1 for r in records if r.status == Status.PASS)
    failed = sum(1 for r in records if r.status == Status.FAIL)
    skipped = sum(1 for r in records if r.status == Status.SKIP)
    if quiet and failed == 0:
        return 0
    print("\n=== Smoke Test Summary ===")
    print(f"Total: {len(records)}  PASS: {passed}  FAIL: {failed}  SKIP: {skipped}  Time: {total_seconds:.2f}s")
    if failed:
        print("\nFailures:")
        for r in records:
            if r.status == Status.FAIL:
                print(f"  - {r.suite}: {r.name}: {r.detail}")
    return 0 if failed == 0 else 1


def exit_with_preflight_error(message: str) -> None:
    print(f"[ERROR] {message}", file=sys.stderr)
    raise SystemExit(2)
