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

    ctx.assert_bool(ctx.read_node("/net/wifi/enabled"), context="/net/wifi/enabled")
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
    ctx.assert_ip_lines(ctx.read_node("/net/wifi/ip"), context="/net/wifi/ip")
    ctx.assert_watch_bounded("/net/wifi/state", duration=0.5)


def run(ctx: SmokeContext) -> None:
    ctx.check("wifi", "wifi nodes and watch", lambda: _check_wifi_nodes(ctx))


SUITE = ProviderSuite(
    name="wifi",
    description="WifiProvider (/net/wifi/*)",
    run=run,
)
