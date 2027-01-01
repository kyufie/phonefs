"""Core SSH command, shell, README, and VFS error-handling smoke checks."""

from __future__ import annotations

import re

from smoke.core import ProviderSuite, SmokeContext

EXPECTED_ROOT_DIRS = {
    "battery/",
    "camera/",
    "location/",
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
    for cmd in ("ls", "cat", "write", "watch", "action", "echo", "help"):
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

    inline_shell = ctx.ssh.exec_shell(["cd /battery; cat capacity", "echo done; exit", "echo unreachable"])
    ctx.assert_eq(inline_shell.exit_code, 0, "inline semicolon shell exit code")
    ctx.assert_in("done", inline_shell.stdout, "inline semicolon shell stdout")
    ctx.assert_true("unreachable" not in inline_shell.stdout, "exit short-circuited remaining statements")


def _check_exec_semicolon(ctx: SmokeContext) -> None:
    chained = ctx.exec("echo first; echo second;")
    ctx.assert_eq(chained.exit_code, 0, "exec semicolon exit code")
    ctx.assert_eq(chained.stdout, "first\nsecond\n", "exec semicolon stdout")

    quoted = ctx.exec("""echo 'a;b' "c;d" e\\;f""")
    ctx.assert_eq(quoted.exit_code, 0, "quoted semicolon exit code")
    ctx.assert_eq(quoted.stdout, "a;b c;d e;f\n", "quoted semicolon stdout")

    cont = ctx.exec("cat /does/not/exist; echo recovered")
    ctx.assert_eq(cont.exit_code, 0, "semicolon continues after failure and returns last exit code")
    ctx.assert_eq(cont.stdout, "recovered\n", "semicolon recovery stdout")
    ctx.assert_in("No such file or directory", cont.stderr, "semicolon recovery stderr")

    syntax_err = ctx.exec("echo hi;; echo bye")
    ctx.assert_eq(syntax_err.exit_code, 2, "empty semicolon statement exit code")
    ctx.assert_eq(syntax_err.stdout, "", "empty semicolon statement stdout")
    ctx.assert_in("Syntax error", syntax_err.stderr, "empty semicolon statement stderr")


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
            if line == "Output Formats:":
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
    ctx.assert_eq(ls_file.exit_code, 0, "ls file exit code")
    ctx.assert_eq(ls_file.stdout.strip(), "/battery/capacity", "ls file stdout")

    ls_glob = ctx.exec("ls /battery/[a-z]*")
    ctx.assert_eq(ls_glob.exit_code, 0, "ls glob exit code")
    ctx.assert_in("/battery/capacity", ls_glob.stdout.splitlines(), "ls glob output")

    cat_glob = ctx.exec("cat /battery/cap*")
    ctx.assert_eq(cat_glob.exit_code, 0, "cat glob exit code")
    ctx.assert_true(cat_glob.stdout.strip().isdigit(), "cat glob capacity output")

    no_match = ctx.exec("cat /battery/does_not_exist_*")
    ctx.assert_eq(no_match.exit_code, 1, "unmatched glob exit code")
    ctx.assert_in("No matches found", no_match.stderr, "unmatched glob stderr")

    ctx.assert_write_unsupported("/battery/capacity", "50")

    operator_text = ctx.exec("nonexistent_cmd >>")
    ctx.assert_eq(operator_text.exit_code, 127, "greater-than text is parsed as an ordinary argument")

    bad_watch_flag = ctx.exec("watch --bogus /battery/capacity")
    ctx.assert_eq(bad_watch_flag.exit_code, 2, "invalid watch flag")

    bad_watch_zero = ctx.exec("watch -t 0 /battery/capacity")
    ctx.assert_eq(bad_watch_zero.exit_code, 2, "zero watch timeout")

    ctx.assert_watch_unsupported("/system/build/model")


def _check_globbing(ctx: SmokeContext) -> None:
    # Basic * and README POSIX-consistency vs [a-z]*
    all_battery = ctx.exec("echo /battery/*")
    ctx.assert_eq(all_battery.exit_code, 0, "echo /battery/* exit code")
    all_tokens = all_battery.stdout.strip().split()
    ctx.assert_in("/battery/README", all_tokens, "echo /battery/* includes README")
    ctx.assert_in("/battery/capacity", all_tokens, "echo /battery/* includes capacity")

    lower_battery = ctx.exec("echo /battery/[a-z]*")
    ctx.assert_eq(lower_battery.exit_code, 0, "echo /battery/[a-z]* exit code")
    lower_tokens = lower_battery.stdout.strip().split()
    ctx.assert_in("/battery/capacity", lower_tokens, "echo /battery/[a-z]* includes capacity")
    ctx.assert_true(
        "/battery/README" not in lower_tokens,
        "echo /battery/[a-z]* should skip uppercase README",
    )

    # ?, character ranges, and negation ([!...] / [^...])
    tile_q = ctx.exec("echo /tile/?/label")
    ctx.assert_eq(tile_q.exit_code, 0, "echo /tile/?/label exit code")
    ctx.assert_eq(
        tile_q.stdout.strip(),
        "/tile/1/label /tile/2/label /tile/3/label /tile/4/label",
        "echo /tile/?/label",
    )

    tile_range = ctx.exec("echo /tile/[1-2]/label")
    ctx.assert_eq(tile_range.exit_code, 0, "echo /tile/[1-2]/label exit code")
    ctx.assert_eq(
        tile_range.stdout.strip(),
        "/tile/1/label /tile/2/label",
        "echo /tile/[1-2]/label",
    )

    for neg_pattern in ("/tile/[!1-2]/label", "/tile/[^1-2]/label"):
        tile_neg = ctx.exec(f"echo {neg_pattern}")
        ctx.assert_eq(tile_neg.exit_code, 0, f"echo {neg_pattern} exit code")
        ctx.assert_eq(
            tile_neg.stdout.strip(),
            "/tile/3/label /tile/4/label",
            f"echo {neg_pattern}",
        )

    # Multi-segment globs
    cam_present = ctx.exec("echo /camera/*/present")
    ctx.assert_eq(cam_present.exit_code, 0, "echo /camera/*/present exit code")
    ctx.assert_eq(
        cam_present.stdout.strip(),
        "/camera/back/present /camera/external/present /camera/front/present",
        "echo /camera/*/present",
    )

    sensor_present = ctx.exec("echo /sensor/*/present")
    ctx.assert_eq(sensor_present.exit_code, 0, "echo /sensor/*/present exit code")
    ctx.assert_in("/sensor/accelerometer/present", sensor_present.stdout.strip().split(), "echo /sensor/*/present")

    # Trailing slash restricts to directories only
    cam_dirs = ctx.exec("echo /camera/*/")
    ctx.assert_eq(cam_dirs.exit_code, 0, "echo /camera/*/ exit code")
    ctx.assert_eq(
        cam_dirs.stdout.strip(),
        "/camera/back/ /camera/default/ /camera/external/ /camera/front/",
        "echo /camera/*/",
    )

    # Single-segment only: * must not cross '/'
    cross_seg = ctx.exec("echo /sensor/*present")
    ctx.assert_eq(cross_seg.exit_code, 1, "single-segment * crossing / exit code")
    ctx.assert_in("No matches found", cross_seg.stderr, "single-segment * crossing / stderr")

    # Zsh failglob aborts before printing earlier args
    failglob = ctx.exec("echo /battery/capacity /battery/does_not_exist_*")
    ctx.assert_eq(failglob.exit_code, 1, "echo unmatched glob exit code")
    ctx.assert_eq(failglob.stdout, "", "echo unmatched glob stdout is empty")
    ctx.assert_in("No matches found", failglob.stderr, "echo unmatched glob stderr")

    # Quoting, backslash escaping, and mixed quoted+unquoted tokens
    quoted = ctx.exec("""echo '/battery/*' "/battery/*" /battery/\\* "/battery/"cap*""")
    ctx.assert_eq(quoted.exit_code, 0, "echo quoted/escaped/mixed globs exit code")
    ctx.assert_eq(
        quoted.stdout.strip(),
        "/battery/* /battery/* /battery/* /battery/capacity",
        "echo quoted/escaped/mixed globs stdout",
    )

    # Flag-free echo prints -n literally
    literal_flag = ctx.exec("echo -n literal")
    ctx.assert_eq(literal_flag.exit_code, 0, "echo -n exit code")
    ctx.assert_eq(literal_flag.stdout, "-n literal\n", "echo -n preserves trailing newline")

    # Relative & '..' globs in interactive shell
    shell_glob = ctx.ssh.exec_shell(["cd /battery", "echo cap*", "echo ../tile/[1-2]/label", "exit"])
    ctx.assert_eq(shell_glob.exit_code, 0, "interactive shell glob exit code")
    ctx.assert_in("capacity", shell_glob.stdout, "interactive shell relative glob")
    ctx.assert_in("../tile/1/label ../tile/2/label", shell_glob.stdout, "interactive shell .. glob")

    # Ambiguous globs fail on single-target commands
    ambig_watch = ctx.exec("watch -1 /battery/[a-z]*")
    ctx.assert_eq(ambig_watch.exit_code, 1, "ambiguous watch glob exit code")
    ctx.assert_in("Ambiguous match", ambig_watch.stderr, "ambiguous watch glob stderr")

    ambig_cd = ctx.ssh.exec_shell(["cd /camera/*/", "exit"])
    ctx.assert_eq(ambig_cd.exit_code, 0, "interactive shell session exit code")
    ctx.assert_in("Ambiguous match", ambig_cd.stdout + ambig_cd.stderr, "ambiguous cd glob error")


def run(ctx: SmokeContext) -> None:
    ctx.check("commands", "help and root tree", lambda: _check_help_and_root(ctx))
    ctx.check("commands", "interactive shell cd/ls/exit", lambda: _check_interactive_shell(ctx))
    ctx.check("commands", "inline semicolon statements", lambda: _check_exec_semicolon(ctx))
    ctx.check("commands", "globbing and echo", lambda: _check_globbing(ctx))
    ctx.check("commands", "recursive README validation", lambda: _check_readmes_recursive(ctx))
    ctx.check("commands", "error codes and invalid syntax", lambda: _check_negative_commands(ctx))


SUITE = ProviderSuite(
    name="commands",
    description="CLI commands, interactive shell, README integrity, and VFS errors",
    run=run,
)
