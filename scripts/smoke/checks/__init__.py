"""Registry of provider-modularized smoke-test suites."""

from __future__ import annotations

from smoke.core import ProviderSuite
from smoke.checks import (
    battery,
    bluetooth,
    cellular,
    commands,
    connectivity,
    flashlight,
    notification,
    screen,
    sensors,
    system,
    wifi,
)

ALL_SUITES: list[ProviderSuite] = [
    commands.SUITE,
    battery.SUITE,
    system.SUITE,
    screen.SUITE,
    flashlight.SUITE,
    notification.SUITE,
    sensors.SUITE,
    connectivity.SUITE,
    wifi.SUITE,
    bluetooth.SUITE,
    cellular.SUITE,
]
