"""Simulation Mode: a fake ESP32 that produces the same JSON lines as the firmware.

The lines go through parse_line() exactly like real serial data, so the whole
pipeline (parse -> filter -> dead zone -> movement) is exercised without hardware.
Tilt is controlled with W/A/S/D (or the automatic demo pattern) and noise is added.
"""
from __future__ import annotations

import json
import math
import queue
import random
import threading
import time

from serial_reader import STREAMING, DISCONNECTED, parse_line


class SimulatedSensor:
    def __init__(self, noise_deg: float = 0.4, tilt_deg: float = 30.0, rate_hz: float = 50.0, seed=None):
        self.noise = noise_deg
        self.tilt = tilt_deg
        self.rate = rate_hz
        self.rng = random.Random(seed)
        self.target = [0.0, 0.0]    # roll, pitch target
        self.angle = [0.0, 0.0]
        self.seq = 0
        self.demo = False
        self.demo_target = None     # set by the game's autopilot; None = fixed pose pattern
        self.connected = True       # toggle to simulate USB unplug
        self._t0 = time.perf_counter()

    def set_input(self, left: bool, right: bool, fwd: bool, back: bool):
        self.target[0] = (self.tilt if right else 0.0) - (self.tilt if left else 0.0)
        self.target[1] = (self.tilt if back else 0.0) - (self.tilt if fwd else 0.0)

    def _demo_target(self, t: float):
        # 2 s per pose: still, left, right, forward, back, diagonal
        poses = [(0, 0), (-30, 0), (30, 0), (0, -30), (0, 30), (25, 25)]
        return poses[int(t / 2.0) % len(poses)]

    def next_line(self, dt: float) -> str:
        t = time.perf_counter() - self._t0
        if self.demo:
            target = self.demo_target if self.demo_target is not None else self._demo_target(t)
        else:
            target = self.target
        k = min(1.0, dt / 0.12)  # hand moves smoothly, ~120 ms
        prev = list(self.angle)
        for i in range(2):
            self.angle[i] += (target[i] - self.angle[i]) * k
        roll = self.angle[0] + self.rng.gauss(0, self.noise)
        pitch = self.angle[1] + self.rng.gauss(0, self.noise)
        gx = (self.angle[0] - prev[0]) / max(dt, 1e-3)
        gy = (self.angle[1] - prev[1]) / max(dt, 1e-3)
        self.seq += 1
        return json.dumps({
            "seq": self.seq, "t": int(t * 1000), "roll": round(roll, 2), "pitch": round(pitch, 2),
            "gx": round(gx, 2), "gy": round(gy, 2), "gz": 0.0,
            "gyro": round(math.hypot(gx, gy), 2), "accel": round(1.0 + self.rng.gauss(0, 0.005), 3),
        })


class SimReader(threading.Thread):
    """Drop-in replacement for SerialReader (same queue messages)."""

    def __init__(self, out: queue.Queue, sensor: SimulatedSensor):
        super().__init__(daemon=True, name="SimReader")
        self.out = out
        self.sensor = sensor
        self._stop = threading.Event()
        self.state = DISCONNECTED
        self.active_port = "SIMULATION"
        self.stats = {"lines": 0, "samples": 0, "invalid": 0, "events": 0, "reconnects": 0, "gaps": 0}

    def stop(self):
        self._stop.set()

    def run(self):
        period = 1.0 / self.sensor.rate
        next_t = time.perf_counter()
        while not self._stop.is_set():
            self._stop.wait(max(0.0, next_t - time.perf_counter()))
            next_t += period
            if time.perf_counter() - next_t > 0.5:   # fell far behind (sleep/suspend): resync
                next_t = time.perf_counter()
            if not self.sensor.connected:
                if self.state != DISCONNECTED:
                    self.state = DISCONNECTED
                    self.out.put(("state", DISCONNECTED, "SIMULATION: cable unplugged"))
                continue
            line = self.sensor.next_line(period)
            self.stats["lines"] += 1
            msg = parse_line(line)
            if msg is None:
                self.stats["invalid"] += 1
                continue
            self.stats["samples"] += 1
            if self.state != STREAMING:
                self.state = STREAMING
                self.out.put(("state", STREAMING, "SIMULATION"))
            self.out.put(("sample", msg, time.perf_counter()))
