"""Signal processing, controller and game-world tests."""
import math
import queue
import random
import time

import pytest

from motion_processor import (MotionConfig, MotionProcessor, apply_deadzone, calibrate_center,
                              circular_mean, direction_name, limit_speed, tilt_to_vector, wrap180)
from serial_reader import parse_line
from sim_source import SimReader, SimulatedSensor
from world import World


# ---------------- pure functions ----------------
@pytest.mark.parametrize("a,exp", [(0, 0), (180, -180), (-180, -180), (190, -170), (-190, 170), (540, -180), (359, -1)])
def test_wrap180(a, exp):
    assert wrap180(a) == pytest.approx(exp)


def test_circular_mean_across_wraparound():
    assert abs(wrap180(circular_mean([179, -179, 178, -178]) - 180)) < 1e-6


def test_deadzone():
    assert apply_deadzone(3.9, 4) == 0
    assert apply_deadzone(-4, 4) == 0
    assert apply_deadzone(10, 4) == pytest.approx(6)
    assert apply_deadzone(-10, 4) == pytest.approx(-6)
    # continuous at the edge: no jump
    assert apply_deadzone(4.0001, 4) < 0.001


def test_tilt_vector_full_and_diagonal_normalized():
    x, y = tilt_to_vector(-30, 0, 4, 30)
    assert (x, y) == (pytest.approx(-1), 0)
    x, y = tilt_to_vector(30, 30, 4, 30)
    assert math.hypot(x, y) == pytest.approx(1.0)
    assert x == pytest.approx(y)
    x, y = tilt_to_vector(30, 2, 4, 30)      # small cross-axis noise -> no drift
    assert y == 0


@pytest.mark.parametrize("x,y,name", [(0, 0, "STOP"), (0.01, 0.02, "STOP"), (-1, 0, "LEFT"), (1, 0, "RIGHT"),
                                      (0, -1, "UP"), (0, 1, "DOWN"), (0.7, 0.7, "DOWN-RIGHT"), (-0.7, -0.7, "UP-LEFT")])
def test_direction_name(x, y, name):
    assert direction_name(x, y) == name


def test_limit_speed():
    vx, vy = limit_speed(300, 400, 250)
    assert math.hypot(vx, vy) == pytest.approx(250)
    assert vx / vy == pytest.approx(0.75)
    assert limit_speed(10, 0, 250) == (10, 0)
    assert limit_speed(10, 0, 0) == (0, 0)


def test_calibrate_center_near_wraparound():
    r, p, spread = calibrate_center([(179.5, 2), (-179.5, 2.2), (180, 1.8)])
    assert abs(wrap180(r - 180)) < 0.5
    assert p == pytest.approx(2.0)
    assert spread < 1
    with pytest.raises(ValueError):
        calibrate_center([])


# ---------------- MotionProcessor ----------------
def feed(proc, roll, pitch, t0, seconds, hz=50, noise=0.0, rng=None):
    rng = rng or random.Random(1)
    t = t0
    for _ in range(int(seconds * hz)):
        t += 1 / hz
        proc.update(roll + rng.gauss(0, noise) if noise else roll,
                    pitch + rng.gauss(0, noise) if noise else pitch, t)
    return t


def calibrated(roll=0.0, pitch=0.0, **cfg):
    p = MotionProcessor(MotionConfig(**cfg))
    t = feed(p, roll, pitch, 0, 0.2)
    p.start_calibration(t)
    t = feed(p, roll, pitch, t, 0.6)
    assert p.calibrated and not p.calibrating
    return p, t


def test_still_with_noise_never_moves():
    p, t = calibrated()
    rng = random.Random(42)
    for _ in range(250):     # 5 s
        t += 0.02
        p.update(rng.gauss(0, 0.8), rng.gauss(0, 0.8), t)
        assert p.compute(t) == (0.0, 0.0)


@pytest.mark.parametrize("roll,pitch,direction", [(-30, 0, "LEFT"), (30, 0, "RIGHT"), (0, -30, "UP"), (0, 30, "DOWN")])
def test_tilt_directions(roll, pitch, direction):
    p, t = calibrated()
    t = feed(p, roll, pitch, t, 0.5)
    vx, vy = p.compute(t)
    assert p.direction == direction
    assert math.hypot(vx, vy) == pytest.approx(p.cfg.max_speed, rel=0.02)


def test_invert_axes():
    p, t = calibrated(invert_x=True, invert_y=True)
    t = feed(p, -30, -30, t, 0.5)
    vx, vy = p.compute(t)
    assert vx > 0 and vy > 0


def test_calibration_offsets_center():
    p, t = calibrated(roll=10, pitch=-5)       # sensor mounted at an angle
    assert p.compute(t) == (0.0, 0.0)
    t = feed(p, 10 - 30, -5, t, 0.5)
    p.compute(t)
    assert p.direction == "LEFT"


def test_wraparound_center_at_180():
    """Board upside down: roll jumps between +179 and -179 — must not cause wild motion."""
    p, t = calibrated(roll=179.0)
    rng = random.Random(3)
    for _ in range(100):
        t += 0.02
        p.update(wrap180(179.0 + rng.uniform(-2, 2)), 0, t)
        assert p.compute(t) == (0.0, 0.0)
    t = feed(p, wrap180(179 + 30), 0, t, 0.5)   # = -151
    p.compute(t)
    assert p.direction == "RIGHT"
    assert abs(p.offset[0] - 30) < 1


def test_angle_clamp():
    p, t = calibrated()
    t = feed(p, 0, 89, t, 1.0)
    p.compute(t)
    assert p.offset[1] == p.cfg.max_angle_deg


def test_sensitivity_and_max_speed():
    p, t = calibrated(sensitivity=2.0, max_speed=100)
    t = feed(p, 15, 0, t, 0.5)            # 15° is full tilt at sensitivity 2
    vx, vy = p.compute(t)
    assert vx == pytest.approx(100, rel=0.02)
    p.cfg.sensitivity = 1.0
    vx, _ = p.compute(t)
    assert 30 < vx < 60


def test_low_pass_filter_smooths_spike_and_converges():
    p, t = calibrated(filter_tau=0.05)
    t += 0.02
    p.update(40, 0, t)                    # single-sample spike
    p.compute(t)
    assert abs(p.offset[0]) < 40 * 0.4
    t = feed(p, 20, 0, t, 0.5)
    p.compute(t)
    assert p.offset[0] == pytest.approx(20, abs=0.1)


def test_stop_after_return_to_center_is_fast():
    p, t = calibrated()
    t = feed(p, 30, 0, t, 0.5)
    assert p.compute(t)[0] > 0
    stop_t = None
    for i in range(50):
        t += 0.02
        p.update(0, 0, t)
        if p.compute(t) == (0.0, 0.0) and stop_t is None:
            stop_t = i * 20
    assert stop_t is not None and stop_t <= 200   # ms


def test_stale_sensor_stops_movement():
    p, t = calibrated()
    t = feed(p, 30, 0, t, 0.5)
    assert p.compute(t) != (0.0, 0.0)
    assert p.compute(t + 0.6) == (0.0, 0.0)
    assert p.is_stale(t + 0.6)


def test_no_movement_while_calibrating_and_bad_calibration_flagged():
    p = MotionProcessor()
    t = feed(p, 0, 0, 0, 0.1)
    p.start_calibration(t)
    t += 0.02
    p.update(30, 0, t)
    assert p.compute(t) == (0.0, 0.0)
    t = feed(p, -10, 0, t, 0.6)
    assert p.last_calibration[3] is False          # moved during calibration


def test_nonfinite_input_ignored():
    p, t = calibrated()
    p.update(float("nan"), 0, t + 0.02)
    p.update(0, float("inf"), t + 0.04)
    assert p.compute(t + 0.04) == (0.0, 0.0)


# ---------------- Controller -> Cat movement ----------------
def test_world_moves_and_clamps():
    w = World(rng=random.Random(0))
    x0 = w.x
    w.step(-320, 0, 0.05)
    assert w.x == pytest.approx(x0 - 16)
    for _ in range(100):
        w.step(-320, 0, 0.1)
    assert w.x == 20                       # wall
    w.step(0, 0, 0.1)
    assert not w.moving


def test_world_collects_star():
    w = World(rng=random.Random(0))
    w.star = (w.x + 50, w.y)
    for _ in range(10):
        w.step(320, 0, 0.02)
    assert w.score == 1
    assert math.hypot(w.star[0] - w.x, w.star[1] - w.y) > 100


def test_world_dt_guard():
    w = World()
    x0 = w.x
    w.step(300, 0, 5.0)                    # window was frozen for 5 s
    assert w.x - x0 <= 30.0001


# ---------------- end-to-end in simulation ----------------
def test_pipeline_json_line_to_cat_movement():
    """Firmware-format line -> parse -> processor -> world."""
    p, t = calibrated()
    w = World(rng=random.Random(0))
    w.star = (0, 0)
    x0, y0 = w.x, w.y
    sensor = SimulatedSensor(noise_deg=0.3, seed=1)
    sensor.set_input(left=True, right=False, fwd=False, back=False)
    for _ in range(100):                   # 2 s
        t += 0.02
        s = parse_line(sensor.next_line(0.02))
        p.update(s.roll, s.pitch, t)
        w.step(*p.compute(t), 0.02)
    assert w.x < x0 - 300 and abs(w.y - y0) < 1
    sensor.set_input(False, False, False, False)
    for _ in range(25):
        t += 0.02
        s = parse_line(sensor.next_line(0.02))
        p.update(s.roll, s.pitch, t)
        w.step(*p.compute(t), 0.02)
    xs = w.x
    for _ in range(100):                   # held still: no drift
        t += 0.02
        s = parse_line(sensor.next_line(0.02))
        p.update(s.roll, s.pitch, t)
        w.step(*p.compute(t), 0.02)
    assert w.x == xs


def test_sim_reader_thread_and_unplug():
    q = queue.Queue()
    sensor = SimulatedSensor(seed=2)
    r = SimReader(q, sensor)
    r.start()
    time.sleep(0.3)
    sensor.connected = False
    time.sleep(0.15)
    sensor.connected = True
    time.sleep(0.15)
    r.stop()
    r.join(2)
    msgs = list(q.queue)
    states = [m[1] for m in msgs if m[0] == "state"]
    assert states[:3] == ["STREAMING", "DISCONNECTED", "STREAMING"]
    assert sum(1 for m in msgs if m[0] == "sample") >= 10
