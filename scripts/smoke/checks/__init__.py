"""Registry of provider-modularized smoke-test suites."""

from __future__ import annotations

from smoke.core import ProviderSuite
from smoke.checks import (
    app,
    audio,
    battery,
    biometric,
    bluetooth,
    button,
    cellular,
    clipboard,
    commands,
    connectivity,
    intent,
    location,
    media,
    camera,
    notification,
    scope,
    screen,
    sensor,
    system,
    tile,
    vibrator,
    wifi,
)

ALL_SUITES: list[ProviderSuite] = [
    commands.SUITE,
    scope.SUITE,
    audio.SUITE,
    battery.SUITE,
    system.SUITE,
    screen.SUITE,
    camera.SUITE,
    notification.SUITE,
    tile.SUITE,
    vibrator.SUITE,
    clipboard.SUITE,
    biometric.SUITE,
    intent.SUITE,
    app.SUITE,
    button.SUITE,
    media.SUITE,
    sensor.SUITE,
    connectivity.SUITE,
    wifi.SUITE,
    bluetooth.SUITE,
    cellular.SUITE,
    location.SUITE,
]
