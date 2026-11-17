"""Turns roll/pitch angles into a smooth, normalized 2-D movement vector.

Pipeline per sample:
  raw roll/pitch -> low-pass filter (wrap-aware) -> subtract calibrated center
  -> clamp angle -> dead zone -> sensitivity scaling -> normalize (diagonals)
  -> invert axes -> velocity = vector * max_speed

Note: drift-free angles come from the firmware's complementary filter
(gyro + accelerometer). This module never integrates raw gyro rate.
"""
from __future__ import annotations

import math
from dataclasses import dataclass
from typing import Iterable, Optional


def wrap180(angle: float) -> float:
    """Wrap any angle to [-180, 180)."""
    return (angle + 180.0) % 360.0 - 180.0


def clamp(v: float, lo: float, hi: float) -> float:
    return lo if v < lo else hi if v > hi else v


def circular_mean(angles: Iterable[float]) -> float:
    s = c = 0.0
    n = 0
    for a in angles:
        r = math.radians(a)
        s += math.sin(r)
        c += math.cos(r)
        n += 1
    if n == 0:
        raise ValueError("no angles")
    return math.degrees(math.atan2(s, c))


def apply_deadzone(value: float, deadzone: float) -> float:
    """Zero inside +-deadzone, and shift the rest so output starts at 0 (no jump)."""
    if abs(value) <= deadzone:
        return 0.0
    return math.copysign(abs(value) - deadzone, value)


def tilt_to_vector(dx_deg: float, dy_deg: float, deadzone_deg: float, full_tilt_deg: float):
    """Map angle offsets to a vector with length <= 1.

    Per-axis dead zone (so a pure left tilt has no vertical drift), then scale so
    that `full_tilt_deg` gives full speed, then normalize so diagonals are not faster.
    """
    span = max(full_tilt_deg - deadzone_deg, 1e-6)
    x = apply_deadzone(dx_deg, deadzone_deg) / span
    y = apply_deadzone(dy_deg, deadzone_deg) / span
    mag = math.hypot(x, y)
    if mag > 1.0:
        x, y = x / mag, y / mag
    return x, y


def limit_speed(vx: float, vy: float, max_speed: float):
    mag = math.hypot(vx, vy)
    if mag > max_speed > 0:
        k = max_speed / mag
        return vx * k, vy * k
    if max_speed <= 0:
        return 0.0, 0.0
    return vx, vy


_DIRS = ["RIGHT", "DOWN-RIGHT", "DOWN", "DOWN-LEFT", "LEFT", "UP-LEFT", "UP", "UP-RIGHT"]


def direction_name(x: float, y: float, threshold: float = 0.05) -> str:
    """8-way direction label in screen coordinates (y grows downward)."""
    if math.hypot(x, y) < threshold:
        return "STOP"
    idx = int(round(math.degrees(math.atan2(y, x)) / 45.0)) % 8
    return _DIRS[idx]


def calibrate_center(samples):
    """samples: [(roll, pitch)] -> (center_roll, center_pitch, spread_deg).

    Roll uses a circular mean so a center near +-180 is handled correctly.
    spread = max deviation from center (to warn if the sensor moved).
    """
    samples = list(samples)
    if not samples:
        raise ValueError("no samples for calibration")
    c_roll = circular_mean(r for r, _ in samples)
    c_pitch = sum(p for _, p in samples) / len(samples)
    spread = max(max(abs(wrap180(r - c_roll)), abs(p - c_pitch)) for r, p in samples)
    return c_roll, c_pitch, spread


@dataclass
class MotionConfig:
    deadzone_deg: float = 4.0      # ignore tilt smaller than this
    full_tilt_deg: float = 30.0    # tilt angle that gives full speed
    sensitivity: float = 1.0       # >1 = less tilt needed for full speed
    max_speed: float = 320.0       # px / second
    filter_tau: float = 0.05       # low-pass time constant in seconds (0 = off)
    max_angle_deg: float = 60.0    # clamp offsets beyond this
    invert_x: bool = False
    invert_y: bool = False
    stale_timeout: float = 0.5     # seconds without data => stop
    calib_seconds: float = 0.5
    calib_max_spread: float = 3.0  # deg; more => "move detected during calibration"


class MotionProcessor:
    def __init__(self, config: Optional[MotionConfig] = None):
        self.cfg = config or MotionConfig()
        self.center_roll = 0.0
        self.center_pitch = 0.0
        self.calibrated = False
        self.f_roll: Optional[float] = None
        self.f_pitch: Optional[float] = None
        self.raw_roll = 0.0
        self.raw_pitch = 0.0
        self.last_t: Optional[float] = None
        self._calib_buf: Optional[list] = None
        self._calib_until = 0.0
        self.last_calibration: Optional[tuple] = None   # (roll, pitch, spread, ok)
        self.calib_time: float = 0.0
        self.vector = (0.0, 0.0)
        self.offset = (0.0, 0.0)

    # ---------- input ----------
    def update(self, roll: float, pitch: float, t: float):
        """Feed one sample (t in seconds, monotonic)."""
        if not (math.isfinite(roll) and math.isfinite(pitch)):
            return
        roll = wrap180(roll)
        pitch = clamp(pitch, -90.0, 90.0)
        self.raw_roll, self.raw_pitch = roll, pitch
        if self.f_roll is None or self.last_t is None:
            self.f_roll, self.f_pitch = roll, pitch
        else:
            dt = max(0.0, t - self.last_t)
            tau = self.cfg.filter_tau
            a = 1.0 if tau <= 0 else dt / (tau + dt)
            self.f_roll = wrap180(self.f_roll + a * wrap180(roll - self.f_roll))
            self.f_pitch = self.f_pitch + a * (pitch - self.f_pitch)
        self.last_t = t
        if self._calib_buf is not None:
            self._calib_buf.append((roll, pitch))
            if t >= self._calib_until:
                self._finish_calibration()

    # ---------- calibration ----------
    def start_calibration(self, now: float):
        self._calib_buf = []
        self._calib_until = now + self.cfg.calib_seconds

    @property
    def calibrating(self) -> bool:
        return self._calib_buf is not None

    def _finish_calibration(self):
        buf, self._calib_buf = self._calib_buf, None
        if not buf:
            return
        r, p, spread = calibrate_center(buf)
        self.set_center(r, p)
        self.last_calibration = (r, p, spread, spread <= self.cfg.calib_max_spread)
        self.calib_time = self.last_t

    def set_center(self, roll: float, pitch: float):
        self.center_roll, self.center_pitch = wrap180(roll), pitch
        self.calibrated = True
        # restart the filter at the current raw angle so there is no transient
        self.f_roll, self.f_pitch = self.raw_roll, self.raw_pitch

    def recenter_now(self):
        """Instant recenter on the current filtered angle."""
        if self.f_roll is not None:
            self.set_center(self.f_roll, self.f_pitch)

    # ---------- output ----------
    def is_stale(self, now: float) -> bool:
        return self.last_t is None or (now - self.last_t) > self.cfg.stale_timeout

    def compute(self, now: float):
        """Return (vx, vy) in px/s. Zero when stale, uncalibrated or calibrating."""
        c = self.cfg
        if self.is_stale(now) or self.calibrating or self.f_roll is None:
            self.vector = (0.0, 0.0)
            return 0.0, 0.0
        dx = clamp(wrap180(self.f_roll - self.center_roll), -c.max_angle_deg, c.max_angle_deg)
        dy = clamp(self.f_pitch - self.center_pitch, -c.max_angle_deg, c.max_angle_deg)
        self.offset = (dx, dy)
        full = c.full_tilt_deg / max(c.sensitivity, 0.05)
        full = max(full, c.deadzone_deg + 1.0)
        x, y = tilt_to_vector(dx, dy, c.deadzone_deg, full)
        if c.invert_x:
            x = -x
        if c.invert_y:
            y = -y
        self.vector = (x, y)
        return limit_speed(x * c.max_speed, y * c.max_speed, c.max_speed)

    @property
    def direction(self) -> str:
        return direction_name(*self.vector)

    def filter_delay_ms(self) -> float:
        """Approximate group delay added by the low-pass filter."""
        return self.cfg.filter_tau * 1000.0
