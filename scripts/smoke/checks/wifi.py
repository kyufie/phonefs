"""Smoke checks for WifiProvider (/net/wifi)."""

from __future__ import annotations

import re

from smoke.core import ProviderSuite, SmokeContext

VALID_WIFI_STATES = {"connected", "disconnected", "disabled", "enabling", "disabling", "unknown"}
VALID_SECURITY = {"open", "wep", "wpa2", "wpa3", "owe", "eap", "unknown", "none"}
BSSID_RE = re.compile(r"^([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$")


def _check_wifi_nodes(ctx: SmokeContext) -> None:
    raw_present = ctx.read_node("/net/wifi/present")
    ctx.assert_bool(raw_present, context="/net/wifi/present")
    if raw_present == "false":
        ctx.assert_node_unsupported("/net/wifi/enabled")
        return

    wifi_enabled = ctx.read_node("/net/wifi/enabled")
    ctx.assert_bool(wifi_enabled, context="/net/wifi/enabled")
    adb = ctx.optional_adb()
    if adb is not None:
        wifi_status = adb.shell(["cmd", "wifi", "status"])
        if wifi_status.exit_code == 0:
            if "Wifi is enabled" in wifi_status.stdout:
                ctx.assert_eq(wifi_enabled, "true", "adb cmd wifi status")
            elif "Wifi is disabled" in wifi_status.stdout:
                ctx.assert_eq(wifi_enabled, "false", "adb cmd wifi status")
    ctx.assert_enum(ctx.read_node("/net/wifi/state"), VALID_WIFI_STATES, context="/net/wifi/state")

    ssid = ctx.read_node("/net/wifi/ssid")
    ctx.assert_true(bool(ssid), "/net/wifi/ssid must be non-empty")

    bssid = ctx.read_node("/net/wifi/bssid")
    if bssid != "none":
        ctx.assert_true(BSSID_RE.match(bssid) is not None, f"invalid /net/wifi/bssid: {bssid!r}")

    rssi = ctx.read_node("/net/wifi/rssi")
    if rssi != "none":
        ctx.assert_int(rssi, min_val=-127, max_val=0, context="/net/wifi/rssi")

    link_speed = ctx.read_node("/net/wifi/link_speed")
    if link_speed != "none":
        ctx.assert_int(link_speed, min_val=0, context="/net/wifi/link_speed")

    freq = ctx.read_node("/net/wifi/frequency")
    if freq != "none":
        ctx.assert_int(freq, min_val=1, context="/net/wifi/frequency")

    ctx.assert_enum(ctx.read_node("/net/wifi/security"), VALID_SECURITY, context="/net/wifi/security")
    ctx.assert_ip_list(ctx.read_node("/net/wifi/ip"), context="/net/wifi/ip")
    ctx.assert_watch_bounded("/net/wifi/state", duration=0.5)


def _check_adb_wifi_trigger(ctx: SmokeContext) -> None:
    ctx.require_writable("/net/wifi adb trigger")
    adb = ctx.require_adb_triggers("wifi state watch trigger")
    if ctx.read_node("/net/wifi/present") != "true":
        ctx.skip("/net/wifi not present on device")

    orig_enabled = ctx.read_node("/net/wifi/enabled")
    orig_arg = "enabled" if orig_enabled == "true" else "disabled"
    target_enabled = "false" if orig_enabled == "true" else "true"
    target_arg = "disabled" if orig_enabled == "true" else "enabled"

    probe = adb.shell(["cmd", "wifi", "set-wifi-enabled", orig_arg])
    if probe.exit_code != 0:
        ctx.skip(f"adb cmd wifi set-wifi-enabled unavailable: {probe.stderr.strip() or probe.stdout.strip()}")

    ctx.defer(lambda: adb.shell(["cmd", "wifi", "set-wifi-enabled", orig_arg]))

    def trigger() -> None:
        res = adb.shell(["cmd", "wifi", "set-wifi-enabled", target_arg])
        ctx.assert_eq(res.exit_code, 0, "adb cmd wifi set-wifi-enabled")

    expected_states = {"disabled", "disabling"} if target_enabled == "false" else {"enabling", "disconnected", "connected"}
    ctx.assert_watch_triggered(
        "/net/wifi/state",
        trigger,
        lambda val: val in expected_states,
        timeout=8.0,
    )
    ctx.assert_eq(ctx.read_node("/net/wifi/enabled"), target_enabled, "/net/wifi/enabled after adb trigger")


def run(ctx: SmokeContext) -> None:
    ctx.check("wifi", "wifi nodes and watch", lambda: _check_wifi_nodes(ctx))
    ctx.check("wifi", "adb wifi state watch trigger", lambda: _check_adb_wifi_trigger(ctx))


SUITE = ProviderSuite(
    name="wifi",
    description="WifiProvider (/net/wifi/*)",
    run=run,
)
