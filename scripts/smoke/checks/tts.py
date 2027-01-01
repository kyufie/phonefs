"""Smoke checks for TtsProvider (/tts)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext


def run(ctx: SmokeContext) -> None:
    available = False

    def inspect_root() -> None:
        nonlocal available
        entries = ctx.ls("/tts")
        for node in ("available", "engine", "voices", "speak", "stop"):
            ctx.assert_in(node, entries, "/tts")
        available = ctx.assert_bool(ctx.read_node("/tts/available"), "/tts/available")

    ctx.check("tts", "nodes and availability", inspect_root)

    def inspect_voices() -> None:
        if not available:
            ctx.skip("no text-to-speech engine or voice")
        ctx.assert_true(bool(ctx.read_node("/tts/engine")), "engine must not be empty")
        for row in ctx.read_node("/tts/voices").splitlines():
            fields = row.split("\t")
            ctx.assert_eq(len(fields), 3, f"voice row {row!r}")
            ctx.assert_bool(fields[2], "needs_network")

    ctx.check("tts", "engine and voices", inspect_voices)

    def exercise_speak() -> None:
        if not available:
            ctx.skip("no text-to-speech engine or voice")
        if ctx.readonly:
            ctx.skip("readonly mode")
        voice = ctx.action_node("/tts/speak", "test")
        ctx.assert_true(bool(voice), "speak must return the voice id")
        ctx.action_node("/tts/speak", "test", f"voice={voice}", "wait=false")
        ctx.assert_eq(ctx.action_node("/tts/stop"), "ok", "stop")
        ctx.assert_action_rejected("/tts/speak", "test", f"voice={voice}", "lang=en")
        ctx.assert_action_rejected("/tts/speak", "test", "voice=no-such-voice")

    ctx.check("tts", "speak, stop, and rejected arguments", exercise_speak)


SUITE = ProviderSuite(name="tts", description="TtsProvider (/tts/*)", run=run)
