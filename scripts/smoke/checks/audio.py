"""Smoke checks for AudioProvider (/audio)."""

from __future__ import annotations

import re

from smoke.core import ProviderSuite, SmokeContext

VALID_RINGER_MODES = {"normal", "vibrate", "silent"}
VALID_AUDIO_MODES = {"normal", "ringtone", "in_call", "in_communication", "call_screening"}
STREAMS = ("music", "ring", "notification", "alarm", "voice_call", "system", "dtmf", "accessibility")


def _check_root_reads(ctx: SmokeContext) -> None:
    ctx.assert_enum(ctx.read_node("/audio/ringer_mode"), VALID_RINGER_MODES, context="/audio/ringer_mode")
    ctx.assert_enum(ctx.read_node("/audio/mode"), VALID_AUDIO_MODES, context="/audio/mode")
    ctx.assert_bool(ctx.read_node("/audio/microphone_mute"), context="/audio/microphone_mute")
    ctx.assert_bool(ctx.read_node("/audio/music_active"), context="/audio/music_active")
    outputs = ctx.read_node("/audio/outputs")
    if outputs:
        for line in outputs.splitlines():
            parts = line.split("\t")
            ctx.assert_true(len(parts) == 3, f"/audio/outputs row has 3 columns: {line!r}")
    ctx.assert_watch_bounded("/audio/mode", duration=0.5)
    ctx.assert_watch_bounded("/audio/outputs", duration=0.5)


def _check_stream_reads(ctx: SmokeContext) -> None:
    for stream in STREAMS:
        base = f"/audio/stream/{stream}"
        min_v = ctx.assert_int(ctx.read_node(f"{base}/min_volume"), min_val=0, context=f"{base}/min_volume")
        max_v = ctx.assert_int(ctx.read_node(f"{base}/max_volume"), min_val=min_v, context=f"{base}/max_volume")
        ctx.assert_int(
            ctx.read_node(f"{base}/volume"),
            min_val=min_v,
            max_val=max_v,
            context=f"{base}/volume",
        )
        ctx.assert_bool(ctx.read_node(f"{base}/muted"), context=f"{base}/muted")


def _check_write_and_watch(ctx: SmokeContext) -> None:
    ctx.require_writable("/audio write+watch")

    orig_ringer = ctx.read_node("/audio/ringer_mode")
    orig_mic_mute = ctx.read_node("/audio/microphone_mute")
    orig_music_vol = ctx.read_node("/audio/stream/music/volume")
    orig_music_muted = ctx.read_node("/audio/stream/music/muted")
    min_music = int(ctx.read_node("/audio/stream/music/min_volume"))
    max_music = int(ctx.read_node("/audio/stream/music/max_volume"))

    ctx.defer(lambda: ctx.write_node("/audio/ringer_mode", orig_ringer))
    ctx.defer(lambda: ctx.write_node("/audio/microphone_mute", orig_mic_mute))
    ctx.defer(lambda: ctx.write_node("/audio/stream/music/muted", orig_music_muted))
    ctx.defer(lambda: ctx.write_node("/audio/stream/music/volume", orig_music_vol))

    target_vol = str(min_music + 1 if int(orig_music_vol) != min_music + 1 and min_music + 1 <= max_music else min_music)
    ctx.assert_watch_triggered(
        "/audio/stream/music/volume",
        lambda: ctx.write_node("/audio/stream/music/volume", target_vol),
        target_vol,
    )
    ctx.assert_eq(ctx.read_node("/audio/stream/music/volume"), target_vol, "music volume readback")

    target_muted = "true" if orig_music_muted == "false" else "false"
    ctx.assert_watch_triggered(
        "/audio/stream/music/muted",
        lambda: ctx.write_node("/audio/stream/music/muted", target_muted),
        target_muted,
    )
    ctx.action_node("/audio/stream/music/adjust", "direction=toggle")
    ctx.assert_eq(ctx.read_node("/audio/stream/music/muted"), orig_music_muted, "music muted after toggle")

    target_mic = "true" if orig_mic_mute == "false" else "false"
    ctx.write_node("/audio/microphone_mute", target_mic)
    ctx.assert_eq(ctx.read_node("/audio/microphone_mute"), target_mic, "microphone_mute readback")

    target_ringer = "vibrate" if orig_ringer != "vibrate" else "normal"
    ctx.assert_watch_triggered(
        "/audio/ringer_mode",
        lambda: ctx.write_node("/audio/ringer_mode", target_ringer),
        target_ringer,
    )

    adb = ctx.optional_adb()
    if adb is not None:
        vol_out = adb.shell(["cmd", "media_session", "volume", "--get", "--stream", "3"])
        if vol_out.exit_code == 0 and "volume is" in vol_out.stdout:
            ctx.assert_true(
                re.search(rf"\bvolume is {re.escape(target_vol)}\b", vol_out.stdout) is not None,
                f"adb media_session music volume expected {target_vol}, got {vol_out.stdout.strip()!r}",
            )


def _check_invalid_writes(ctx: SmokeContext) -> None:
    ctx.require_writable("/audio invalid write checks")
    max_music = int(ctx.read_node("/audio/stream/music/max_volume"))
    ctx.assert_write_rejected("/audio/ringer_mode", "loud", expected_exit=1)
    ctx.assert_write_rejected("/audio/microphone_mute", "maybe", expected_exit=1)
    ctx.assert_write_rejected("/audio/stream/music/volume", str(max_music + 1), expected_exit=1)
    ctx.assert_write_rejected("/audio/stream/music/muted", "maybe", expected_exit=1)
    ctx.assert_write_rejected("/audio/mode", "normal", expected_exit=1)


def run(ctx: SmokeContext) -> None:
    ctx.check("audio", "root reads and watches", lambda: _check_root_reads(ctx))
    ctx.check("audio", "stream reads", lambda: _check_stream_reads(ctx))
    ctx.check("audio", "write, action, readback, and watch", lambda: _check_write_and_watch(ctx))
    ctx.check("audio", "invalid value rejection", lambda: _check_invalid_writes(ctx))


SUITE = ProviderSuite(
    name="audio",
    description="AudioProvider (/audio/*)",
    run=run,
)
