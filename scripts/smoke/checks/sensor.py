"""Smoke checks for SensorDriver (/sensor)."""

from __future__ import annotations

from smoke.core import ProviderSuite, SmokeContext

EXPECTED_SENSOR_MAX_COUNTS = {
    "light": 1,
    "proximity": 1,
    "accelerometer": 3,
    "gyroscope": 3,
    "magnetic_field": 3,
    "gravity": 3,
    "linear_acceleration": 3,
    "rotation_vector": 4,
    "pressure": 1,
    "ambient_temperature": 1,
    "humidity": 1,
    "step_counter": 1,
}


def _check_sensor_instance(ctx: SmokeContext, sensor_type: str, instance: str, present: bool) -> None:
    base = f"/sensor/{sensor_type}/{instance}"
    if not present:
        ctx.assert_node_unsupported(f"{base}/value")
        ctx.assert_node_unsupported(f"{base}/name")
        return

    raw_value = ctx.read_node(f"{base}/value")
    parts = raw_value.split()
    max_count = EXPECTED_SENSOR_MAX_COUNTS.get(sensor_type, 4)
    ctx.assert_true(
        1 <= len(parts) <= max_count,
        f"{base}/value expected 1..{max_count} floats, got {raw_value!r}",
    )
    for part in parts:
        ctx.assert_float(part, context=f"{base}/value")

    ctx.assert_true(bool(ctx.read_node(f"{base}/name")), f"{base}/name non-empty")
    ctx.assert_true(bool(ctx.read_node(f"{base}/vendor")), f"{base}/vendor non-empty")
    ctx.assert_int(ctx.read_node(f"{base}/version"), min_val=0, context=f"{base}/version")
    ctx.assert_float(ctx.read_node(f"{base}/max_range"), context=f"{base}/max_range")
    ctx.assert_float(ctx.read_node(f"{base}/resolution"), context=f"{base}/resolution")
    ctx.assert_bool(ctx.read_node(f"{base}/wakeup"), context=f"{base}/wakeup")

    if instance == "default":
        ctx.assert_watch_bounded(f"{base}/value", duration=0.5)


def _check_adb_sensor_trigger(ctx: SmokeContext, discovered: list[tuple[str, bool, list[str]]]) -> None:
    adb = ctx.require_adb_triggers("sensor watch trigger")
    present_types = {st for st, present, _ in discovered if present}
    if "light" not in present_types:
        ctx.skip("light sensor not present on device")

    probe = adb.emu(["sensor", "get", "light"])
    if probe.exit_code != 0:
        ctx.skip(f"adb emu sensor unavailable: {probe.stderr.strip() or probe.stdout.strip()}")

    orig_val = ctx.read_node("/sensor/light/default/value").split()[0]
    target_val = "123.0" if abs(float(orig_val) - 123.0) > 5.0 else "234.0"
    ctx.defer(lambda: adb.emu(["sensor", "set", "light", orig_val]))

    def trigger() -> None:
        res = adb.emu(["sensor", "set", "light", target_val])
        ctx.assert_eq(res.exit_code, 0, "adb emu sensor set light")

    ctx.assert_watch_triggered(
        "/sensor/light/default/value",
        trigger,
        lambda v: abs(float(v.split()[0]) - float(target_val)) < 1.0,
        timeout=5.0,
    )


def run(ctx: SmokeContext) -> None:
    discovered: list[tuple[str, bool, list[str]]] = []

    def discover() -> None:
        sensor_types = [e[:-1] for e in ctx.ls("/sensor") if e.endswith("/")]
        ctx.assert_true(bool(sensor_types), "expected sensor directories under /sensor")
        for sensor_type in sensor_types:
            raw_present = ctx.read_node(f"/sensor/{sensor_type}/present")
            ctx.assert_bool(raw_present, f"/sensor/{sensor_type}/present")
            present = raw_present == "true"
            instances = [e[:-1] for e in ctx.ls(f"/sensor/{sensor_type}") if e.endswith("/")]
            ctx.assert_in("default", instances, f"/sensor/{sensor_type}")
            if present:
                ctx.assert_in("0", instances, f"/sensor/{sensor_type}")
            discovered.append((sensor_type, present, instances))

    ctx.check("sensor", "discover sensor tree", discover)
    for sensor_type, present, instances in discovered:
        for instance in instances:
            ctx.check(
                "sensor",
                f"{sensor_type}/{instance}",
                lambda st=sensor_type, inst=instance, p=present: _check_sensor_instance(ctx, st, inst, p),
            )
    ctx.check("sensor", "adb emulator sensor watch trigger", lambda: _check_adb_sensor_trigger(ctx, discovered))


SUITE = ProviderSuite(
    name="sensor",
    description="SensorDriver (/sensor/*)",
    run=run,
)
