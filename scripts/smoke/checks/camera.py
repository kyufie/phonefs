"""Smoke checks for CameraProvider (/camera)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext


def _inspect_slot(ctx: SmokeContext, camera_base: str, expected_present: bool) -> None:
    if not expected_present:
        ctx.assert_node_unsupported(f"{camera_base}/id")
        ctx.assert_node_unsupported(f"{camera_base}/facing")
        ctx.assert_node_unsupported(f"{camera_base}/formats")
        ctx.assert_eq(ctx.read_node(f"{camera_base}/flash/present"), "false", f"{camera_base}/flash/present")
        return

    facing = ctx.read_node(f"{camera_base}/facing")
    ctx.assert_enum(facing, ("back", "front", "external"), f"{camera_base}/facing")
    ctx.assert_eq(ctx.read_node(f"{camera_base}/available"), "true", f"{camera_base}/available")
    entries = ctx.ls(camera_base)
    known_formats = ("jpeg", "png", "heic", "jpeg_r", "heic_ultrahdr", "dng")
    format_lines = ctx.read_node(f"{camera_base}/formats").splitlines()
    ctx.assert_true(bool(format_lines), f"{camera_base}/formats is non-empty")
    seen_formats: set[str] = set()
    for line in format_lines:
        parts = line.split("\t")
        ctx.assert_eq(len(parts), 2, f"{camera_base}/formats row column count")
        fmt, raw_resolutions = parts
        ctx.assert_enum(fmt, known_formats, f"{camera_base}/formats")
        ctx.assert_true(fmt not in seen_formats, f"{camera_base}/formats duplicate format {fmt}")
        seen_formats.add(fmt)
        resolutions = raw_resolutions.split(" ")
        ctx.assert_true(bool(resolutions), f"{camera_base}/formats resolutions for {fmt} is non-empty")
        for size in resolutions:
            ctx.assert_regex(size, r"^\d+x\d+$", f"{camera_base}/formats ({fmt})")
    for fmt in known_formats:
        ctx.assert_true(f"resolutions_{fmt}" not in entries, f"{camera_base}/resolutions_{fmt} is absent")
        ctx.assert_true(f"capture_{fmt}" in entries, f"{camera_base}/capture_{fmt} is listed")
    raw_flash_present = ctx.read_node(f"{camera_base}/flash/present")
    ctx.assert_bool(raw_flash_present, f"{camera_base}/flash/present")
    if raw_flash_present == "false":
        ctx.assert_node_unsupported(f"{camera_base}/flash/available")
        return
    torch_available = ctx.read_node(f"{camera_base}/flash/available")
    ctx.assert_bool(torch_available, f"{camera_base}/flash/available")
    if torch_available == "true":
        ctx.assert_bool(ctx.read_node(f"{camera_base}/flash/enabled"), f"{camera_base}/flash/enabled")


def run(ctx: SmokeContext) -> None:
    any_present = False
    facing_slots: dict[str, tuple[bool, list[str]]] = {}

    def discover() -> None:
        nonlocal any_present
        raw_any = ctx.read_node("/camera/present")
        ctx.assert_bool(raw_any, "/camera/present")
        any_present = raw_any == "true"

        entries = [entry[:-1] for entry in ctx.ls("/camera") if entry.endswith("/")]
        for entry in ("default", "back", "front", "external"):
            ctx.assert_in(entry, entries, "/camera")

        for facing in ("back", "front", "external"):
            raw_present = ctx.read_node(f"/camera/{facing}/present")
            ctx.assert_bool(raw_present, f"/camera/{facing}/present")
            facing_present = raw_present == "true"
            slots = [e[:-1] for e in ctx.ls(f"/camera/{facing}") if e.endswith("/")]
            ctx.assert_in("default", slots, f"/camera/{facing}")
            if facing_present:
                ctx.assert_in("0", slots, f"/camera/{facing}")
            facing_slots[facing] = (facing_present, slots)

    ctx.check("camera", "discover camera tree and present flags", discover)
    ctx.check("camera", "default slot metadata and flash", lambda: _inspect_slot(ctx, "/camera/default", any_present))

    for facing, (facing_present, slots) in facing_slots.items():
        for slot in slots:
            base = f"/camera/{facing}/{slot}"
            ctx.check(
                "camera",
                f"{facing}/{slot} metadata and flash",
                lambda b=base, p=facing_present: _inspect_slot(ctx, b, p),
            )


SUITE = ProviderSuite(name="camera", description="CameraProvider (/camera/*)", run=run)
