"""Smoke checks for BiometricProvider (/biometric)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext


VALID_STATUSES = {
    "ready",
    "none_enrolled",
    "no_hardware",
    "hw_unavailable",
    "security_update_required",
    "unknown",
}
VALID_AUTHENTICATORS = {"strong", "weak", "device_credential"}


def run(ctx: SmokeContext) -> None:
    def inspect_layout_and_status() -> None:
        entries = ctx.ls("/biometric")
        for node in ("present", "available", "enrolled", "status", "authenticators", "authenticate", "README"):
            ctx.assert_in(node, entries, "/biometric")

        readme = ctx.read_node("/biometric/README")
        ctx.assert_in("system_alert_window", readme, "/biometric/README")

        present = ctx.read_node("/biometric/present")
        ctx.assert_in(present, {"true", "false"}, "/biometric/present")

        available = ctx.read_node("/biometric/available")
        ctx.assert_in(available, {"true", "false"}, "/biometric/available")

        enrolled = ctx.read_node("/biometric/enrolled")
        ctx.assert_in(enrolled, {"true", "false"}, "/biometric/enrolled")

        status = ctx.read_node("/biometric/status")
        ctx.assert_in(status, VALID_STATUSES, "/biometric/status")
        ctx.assert_eq(available == "true", status == "ready", "/biometric/available vs status")

        authenticators = ctx.read_node("/biometric/authenticators")
        if authenticators != "none":
            tokens = authenticators.split(" ")
            ctx.assert_true(
                all(tok in VALID_AUTHENTICATORS for tok in tokens),
                f"unexpected authenticator tokens: {authenticators}",
            )

        ctx.assert_write_unsupported("/biometric/status")
        ctx.assert_watch_unsupported("/biometric/status")

    ctx.check("biometric", "layout and status reads", inspect_layout_and_status)

    def check_authenticate_validation() -> None:
        if ctx.readonly:
            return
        res = ctx.ssh.run(["action", "/biometric/authenticate", "strength=invalid"])
        ctx.assert_true(res.exit_code != 0, "invalid strength should fail")
        res = ctx.ssh.run(["action", "/biometric/authenticate", "timeout=0"])
        ctx.assert_true(res.exit_code != 0, "timeout=0 should fail")

    ctx.check("biometric", "authenticate argument validation", check_authenticate_validation)

    def check_authenticate_times_out() -> None:
        if ctx.readonly:
            return
        # Nobody answers the prompt. Without usable biometrics it is never shown.
        res = ctx.ssh.run(["action", "/biometric/authenticate", "timeout=1"])
        ctx.assert_eq(res.exit_code, 0, "authenticate timeout=1 exit code")
        ctx.assert_in(res.stdout.strip(), {"timeout", "unavailable"}, "authenticate timeout=1")

    ctx.check("biometric", "unanswered prompt times out", check_authenticate_times_out)


SUITE = ProviderSuite(
    name="biometric",
    description="BiometricProvider (/biometric/*)",
    run=run,
)
