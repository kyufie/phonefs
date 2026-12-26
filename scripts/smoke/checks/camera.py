"""Smoke checks for CameraProvider (/camera)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext


def run(ctx: SmokeContext) -> None:
    slots: list[str] = []

    def discover() -> None:
        nonlocal slots
        slots = [entry[:-1] for entry in ctx.ls("/camera") if entry.endswith("/")]
        for slot in ("default", "back", "front"):
            ctx.assert_in(slot, slots, "/camera")

    ctx.check("camera", "discover stable camera slots", discover)

    for slot in slots:
        base = f"/camera/{slot}"

        def inspect(camera_slot: str = slot, camera_base: str = base) -> None:
            try:
                facing = ctx.read_node(f"{camera_base}/facing")
            except Exception as exc:
                if "Node is not supported" in str(exc):
                    ctx.assert_node_unsupported(f"{camera_base}/id")
                    return
                raise
            ctx.assert_enum(facing, ("back", "front", "external"), f"{camera_base}/facing")
            ctx.assert_eq(ctx.read_node(f"{camera_base}/available"), "true", f"{camera_base}/available")
            entries = ctx.ls(camera_base)
            known_formats = ("jpeg", "png", "heic", "jpeg_r", "heic_ultrahdr", "dng")
            formats = ctx.read_node(f"{camera_base}/formats").splitlines()
            ctx.assert_true(bool(formats), f"{camera_base}/formats is non-empty")
            for fmt in formats:
                ctx.assert_enum(fmt, known_formats, f"{camera_base}/formats")
                resolutions = ctx.read_node(f"{camera_base}/resolutions_{fmt}").splitlines()
                ctx.assert_true(bool(resolutions), f"{camera_base}/resolutions_{fmt} is non-empty")
                for size in resolutions:
                    ctx.assert_regex(size, r"^\d+x\d+$", f"{camera_base}/resolutions_{fmt}")
            for fmt in known_formats:
                ctx.assert_true(f"resolutions_{fmt}" in entries, f"{camera_base}/resolutions_{fmt} is listed")
                ctx.assert_true(f"capture_{fmt}" in entries, f"{camera_base}/capture_{fmt} is listed")
                if fmt not in formats:
                    ctx.assert_node_unsupported(f"{camera_base}/resolutions_{fmt}")
            try:
                torch_available = ctx.read_node(f"{camera_base}/flash/available")
            except Exception as exc:
                if "Node is not supported" in str(exc):
                    return
                raise
            ctx.assert_bool(torch_available, f"{camera_base}/flash/available")
            if torch_available == "true":
                ctx.assert_bool(ctx.read_node(f"{camera_base}/flash/enabled"), f"{camera_base}/flash/enabled")

        ctx.check("camera", f"slot {slot} metadata and flash", inspect)


SUITE = ProviderSuite(name="camera", description="CameraProvider (/camera/*)", run=run)
