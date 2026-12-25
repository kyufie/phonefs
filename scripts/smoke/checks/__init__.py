"""Registry of provider-modularized smoke-test suites."""

from __future__ import annotations

from smoke.core import ProviderSuite
from smoke.checks import (
    battery,
    bluetooth,
    button,
    cellular,
    commands,
    connectivity,
    media,
    camera,
    notification,
    scope,
    screen,
    sensors,
    system,
    tile,
    vibrator,
    wifi,
)

ALL_SUITES: list[ProviderSuite] = [
    commands.SUITE,
    scope.SUITE,
    battery.SUITE,
    system.SUITE,
    screen.SUITE,
    camera.SUITE,
    notification.SUITE,
    tile.SUITE,
    vibrator.SUITE,
    button.SUITE,
    media.SUITE,
    sensors.SUITE,
    connectivity.SUITE,
    wifi.SUITE,
    bluetooth.SUITE,
    cellular.SUITE,
]
