"""Core SSH command, shell, README, and VFS error-handling smoke checks."""

from __future__ import annotations

import re

from smoke.core import ProviderSuite, SmokeContext

EXPECTED_ROOT_DIRS = {
    "battery/",
    "camera/",
    "net/",
    "notification/",
    "screen/",
    "sensor/",
    "system/",
    "tile/",
}

README_ENTRY_RE = re.compile(r"^([a-zA-Z0-9_.-]+)\s+([r-][w-][o-][x-])\s+(.+)$")


def _check_help_and_root(ctx: SmokeContext) -> None:
    help_out = ctx.exec("help")
    ctx.assert_eq(help_out.exit_code, 0, "exec help exit code")
    for cmd in ("ls", "cat", "write", "watch", "action", "help"):
        ctx.assert_in(cmd, help_out.stdout, "exec help output")
    for shell_only in ("cd ", "clear ", "exit "):
        ctx.assert_true(
            shell_only not in help_out.stdout,
            f"exec help unexpectedly listed shell-only command {shell_only.strip()!r}",
        )

    root_entries = set(ctx.ls("/"))
    for expected in EXPECTED_ROOT_DIRS:
        ctx.assert_in(expected, root_entries, "ls /")


def _check_interactive_shell(ctx: SmokeContext) -> None:
    out = ctx.ssh.exec_shell(["help", "cd /battery", "ls", "exit"])
    ctx.assert_eq(out.exit_code, 0, "interactive shell exit code")
    for token in ("phonefs restricted shell", "cd", "clear", "exit", "capacity"):
        ctx.assert_in(token, out.stdout, "interactive shell stdout")


def _check_readmes_recursive(ctx: SmokeContext) -> None:
    queue = ["/"]
    visited: set[str] = set()
    readme_count = 0

    while queue:
        current = queue.pop(0)
        if current in visited:
            continue
        visited.add(current)

        entries = ctx.ls(current)
        files = {e for e in entries if not e.endswith("/")}
        dirs = [e[:-1] for e in entries if e.endswith("/")]

        for d in dirs:
            child = f"/{d}" if current == "/" else f"{current}/{d}"
            queue.append(child)

        if "README" not in files:
            continue

        readme_count += 1
        readme_path = "/README" if current == "/" else f"{current}/README"
        content = ctx.read_node(readme_path)
        ctx.assert_in("Capabilities: r = read, w = write, o = watch", content, readme_path)

        documented_names: set[str] = set()
        format_names: set[str] = set()
        section: str | None = None
        for raw_line in content.splitlines():
            line = raw_line.strip()
            if not line:
                continue
            if line == "Permissions:":
                section = "permissions"
                continue
            if line == "Formats:":
                section = "formats"
                continue
            if line == "Actions:":
                section = "actions"
                continue
            if section == "formats":
                format_names.add(line.split()[0])
                continue
            if section is not None or line.startswith(("phonefs ", "Commands:", "Capabilities:", "Permissions:")):
                continue
            match = README_ENTRY_RE.match(line)
            ctx.assert_true(match is not None, f"Malformed README line in {readme_path}: {line!r}")
            assert match is not None
            documented_names.add(match.group(1))

        ctx.assert_true(bool(documented_names), f"No documented nodes in {readme_path}")
        ctx.assert_eq(format_names, documented_names, f"{readme_path} Formats entries mismatch")
        for name in documented_names:
            ctx.assert_in(name, files, f"{readme_path} entry missing from ls {current}")

    ctx.assert_true(readme_count >= 5, f"Expected at least 5 README files, found {readme_count}")


def _check_negative_commands(ctx: SmokeContext) -> None:
    unknown = ctx.exec("nonexistent_cmd")
    ctx.assert_eq(unknown.exit_code, 127, "unknown command")

    missing = ctx.exec("cat /does/not/exist")
    ctx.assert_eq(missing.exit_code, 1, "missing node")

    cat_dir = ctx.exec("cat /battery")
    ctx.assert_eq(cat_dir.exit_code, 1, "cat directory")

    ls_file = ctx.exec("ls /battery/capacity")
    ctx.assert_eq(ls_file.exit_code, 1, "ls file")

    ctx.assert_write_unsupported("/battery/capacity", "50")

    operator_text = ctx.exec("nonexistent_cmd >>")
    ctx.assert_eq(operator_text.exit_code, 127, "greater-than text is parsed as an ordinary argument")

    bad_watch_flag = ctx.exec("watch --bogus /battery/capacity")
    ctx.assert_eq(bad_watch_flag.exit_code, 2, "invalid watch flag")

    bad_watch_zero = ctx.exec("watch -t 0 /battery/capacity")
    ctx.assert_eq(bad_watch_zero.exit_code, 2, "zero watch timeout")

    ctx.assert_watch_unsupported("/system/build/model")


def run(ctx: SmokeContext) -> None:
    ctx.check("commands", "help and root tree", lambda: _check_help_and_root(ctx))
    ctx.check("commands", "interactive shell cd/ls/exit", lambda: _check_interactive_shell(ctx))
    ctx.check("commands", "recursive README validation", lambda: _check_readmes_recursive(ctx))
    ctx.check("commands", "error codes and invalid syntax", lambda: _check_negative_commands(ctx))


SUITE = ProviderSuite(
    name="commands",
    description="CLI commands, interactive shell, README integrity, and VFS errors",
    run=run,
)
