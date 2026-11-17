"""USB serial input for the Milo motion controller.

* parse_line()  : turns one text line from the ESP32 into a Sample / Event / None.
                  Supports the JSON-lines protocol and the legacy
                  "Roll: 12.3 | Pitch: -4.5" text format. Never raises.
* find_esp32_port(): picks the most likely ESP32 USB-UART port (skips Bluetooth COM ports).
* SerialReader  : background thread that opens the port, reads lines, auto-reconnects
                  after a USB unplug, sends latency pings and posts messages to a queue.
"""
from __future__ import annotations

import json
import math
import queue
import re
import threading
import time
from dataclasses import dataclass, field
from typing import Callable, Optional

try:
    import serial
    from serial.tools import list_ports
except ImportError:  # the game still runs in --sim mode without pyserial
    serial = None
    list_ports = None

BAUD = 115200
MAX_LINE = 512

# USB vendor IDs of common ESP32 USB-UART bridges.
KNOWN_VIDS = {
    0x10C4: "Silicon Labs CP210x",
    0x1A86: "WCH CH340/CH9102",
    0x0403: "FTDI",
    0x303A: "Espressif native USB",
}

_NUM = r"([+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?)"
LEGACY_ROLL_RE = re.compile(r"Roll\s*[:=]\s*" + _NUM, re.I)
LEGACY_PITCH_RE = re.compile(r"Pitch\s*[:=]\s*" + _NUM, re.I)


@dataclass
class Sample:
    roll: float
    pitch: float
    gyro: Optional[float] = None
    accel: Optional[float] = None
    seq: Optional[int] = None
    t_ms: Optional[int] = None
    extra: dict = field(default_factory=dict)


@dataclass
class Event:
    kind: str          # "status" | "err" | "pong"
    data: dict


def _finite(v) -> Optional[float]:
    if isinstance(v, bool):
        return None
    try:
        f = float(v)
    except (TypeError, ValueError):
        return None
    return f if math.isfinite(f) else None


def _valid_angles(roll, pitch) -> bool:
    return roll is not None and pitch is not None and -180.5 <= roll <= 180.5 and -90.5 <= pitch <= 90.5


def parse_line(line) -> "Sample | Event | None":
    """Parse one line. Returns None for anything incomplete or invalid."""
    if isinstance(line, (bytes, bytearray)):
        line = line.decode("utf-8", "replace")
    if not isinstance(line, str):
        return None
    line = line.strip()
    if not line or len(line) > MAX_LINE:
        return None

    if line.startswith("{"):
        try:
            obj = json.loads(line)
        except (ValueError, RecursionError):
            return None
        if not isinstance(obj, dict):
            return None
        if "roll" in obj and "pitch" in obj:
            roll, pitch = _finite(obj.get("roll")), _finite(obj.get("pitch"))
            if not _valid_angles(roll, pitch):
                return None
            seq = obj.get("seq")
            t_ms = obj.get("t")
            known = {"roll", "pitch", "gyro", "accel", "seq", "t"}
            return Sample(
                roll=roll,
                pitch=pitch,
                gyro=_finite(obj.get("gyro")),
                accel=_finite(obj.get("accel")),
                seq=seq if isinstance(seq, int) and not isinstance(seq, bool) else None,
                t_ms=t_ms if isinstance(t_ms, int) and not isinstance(t_ms, bool) else None,
                extra={k: v for k, v in obj.items() if k not in known},
            )
        for kind in ("pong", "err", "status"):
            if kind in obj:
                return Event(kind, obj)
        return None

    m_roll, m_pitch = LEGACY_ROLL_RE.search(line), LEGACY_PITCH_RE.search(line)
    if m_roll and m_pitch:
        roll, pitch = _finite(m_roll.group(1)), _finite(m_pitch.group(1))
        if _valid_angles(roll, pitch):
            return Sample(roll=roll, pitch=pitch)
    return None


def list_serial_ports():
    """Return [(device, description, vid)] for all COM ports."""
    if list_ports is None:
        return []
    return [(p.device, p.description or "", p.vid) for p in list_ports.comports()]


def find_esp32_port(ports=None) -> Optional[str]:
    """Pick the most likely ESP32 port: known USB-UART VID first, never Bluetooth."""
    ports = list_serial_ports() if ports is None else ports
    candidates = [p for p in ports if "bluetooth" not in (p[1] or "").lower()]
    for dev, _desc, vid in candidates:
        if vid in KNOWN_VIDS:
            return dev
    for dev, desc, _vid in candidates:
        if any(k in desc.upper() for k in ("CP210", "CH340", "CH910", "UART", "USB SERIAL", "USB-SERIAL")):
            return dev
    return None


# Reader states shown in the game HUD
DISCONNECTED = "DISCONNECTED"
CONNECTING = "CONNECTING"
WAITING = "WAITING_DATA"
STREAMING = "STREAMING"
STALE = "NO_DATA"
SENSOR_ERROR = "SENSOR_ERROR"


def _default_opener(port: str, baud: int):
    if serial is None:
        raise RuntimeError("pyserial not installed: pip install -r requirements.txt")
    if "://" in port:  # e.g. loop:// for tests
        return serial.serial_for_url(port, baudrate=baud, timeout=0.1)
    conn = serial.Serial()
    conn.port = port
    conn.baudrate = baud
    conn.timeout = 0.1
    conn.write_timeout = 0.5
    # Keep DTR/RTS released so opening the port does not reset the ESP32.
    conn.dtr = False
    conn.rts = False
    conn.open()
    return conn


class SerialReader(threading.Thread):
    """Reads the ESP32 in the background and posts messages to `out`:

    ("sample", Sample, t_recv)     t_recv = time.perf_counter() when the line arrived
    ("event", Event, t_recv)
    ("state", state_str, detail)
    ("latency", rtt_ms, None)
    """

    def __init__(self, out: queue.Queue, port: Optional[str] = None, baud: int = BAUD,
                 reconnect: bool = True, opener: Callable = _default_opener,
                 stale_after: float = 1.0, ping_every: float = 1.0, retry_delay: float = 1.0):
        super().__init__(daemon=True, name="SerialReader")
        self.out = out
        self.port = port          # None = auto-detect
        self.baud = baud
        self.reconnect = reconnect
        self.opener = opener
        self.stale_after = stale_after
        self.ping_every = ping_every
        self.retry_delay = retry_delay
        self._stop = threading.Event()
        self.state = DISCONNECTED
        self.active_port: Optional[str] = None
        self.stats = {"lines": 0, "samples": 0, "invalid": 0, "events": 0, "reconnects": 0, "gaps": 0}
        self._pings: dict[int, float] = {}
        self._ping_id = 0
        self._last_seq: Optional[int] = None

    def stop(self):
        self._stop.set()

    def _set_state(self, state: str, detail: str = ""):
        if (state, detail) != (self.state, getattr(self, "_detail", None)):
            self.state, self._detail = state, detail
            self.out.put(("state", state, detail))

    def run(self):
        first = True
        while not self._stop.is_set():
            if not first:
                if not self.reconnect:
                    break
                self._stop.wait(self.retry_delay)
                if self._stop.is_set():
                    break
                self.stats["reconnects"] += 1
            first = False

            port = self.port or find_esp32_port()
            if not port:
                self._set_state(DISCONNECTED, "ESP32 port not found (driver installed? cable plugged?)")
                continue
            self._set_state(CONNECTING, port)
            try:
                conn = self.opener(port, self.baud)
            except Exception as exc:  # SerialException, PermissionError, OSError...
                msg = str(exc)
                if "denied" in msg.lower() or "PermissionError" in msg:
                    msg += " | Close Arduino Serial Monitor / other programs using this port"
                self._set_state(DISCONNECTED, f"{port}: {msg}")
                continue
            self.active_port = port
            try:
                self._read_loop(conn, port)
            finally:
                try:
                    conn.close()
                except Exception:
                    pass
                self.active_port = None
            if not self._stop.is_set():
                self._set_state(DISCONNECTED, f"{port}: connection lost, retrying...")
        self._set_state(DISCONNECTED, "stopped")

    def _read_loop(self, conn, port: str):
        try:
            conn.reset_input_buffer()
        except Exception:
            pass
        self._set_state(WAITING, port)
        last_data = time.perf_counter()
        last_ping = 0.0
        buf = b""
        while not self._stop.is_set():
            try:
                chunk = conn.read(conn.in_waiting or 1)
            except Exception as exc:  # USB unplugged -> SerialException / OSError
                self.out.put(("state", DISCONNECTED, f"{port}: {exc}"))
                return
            now = time.perf_counter()
            if chunk:
                buf += chunk
                while b"\n" in buf:
                    raw, buf = buf.split(b"\n", 1)
                    if self._handle_line(raw, time.perf_counter()):
                        last_data = time.perf_counter()
                if len(buf) > MAX_LINE:   # garbage without newline
                    buf = b""
                    self.stats["invalid"] += 1
            if now - last_data > self.stale_after and self.state == STREAMING:
                self._set_state(STALE, "no valid data for %.1fs" % (now - last_data))
            if self.ping_every and self.state == STREAMING and now - last_ping >= self.ping_every:
                last_ping = now
                self._send_ping(conn, now)

    def _send_ping(self, conn, now: float):
        self._ping_id += 1
        self._pings[self._ping_id] = now
        if len(self._pings) > 20:
            self._pings.pop(min(self._pings))
        try:
            conn.write(b"p%d\n" % self._ping_id)
        except Exception:
            pass

    def _handle_line(self, raw: bytes, t_recv: float) -> bool:
        self.stats["lines"] += 1
        msg = parse_line(raw)
        if msg is None:
            if raw.strip():
                self.stats["invalid"] += 1
            return False
        if isinstance(msg, Sample):
            self.stats["samples"] += 1
            if msg.seq is not None and self._last_seq is not None and msg.seq != self._last_seq + 1:
                self.stats["gaps"] += 1
            self._last_seq = msg.seq
            if self.state != STREAMING:
                self._set_state(STREAMING, self.active_port or "")
            self.out.put(("sample", msg, t_recv))
            return True
        self.stats["events"] += 1
        if msg.kind == "pong":
            sent = self._pings.pop(msg.data.get("pong"), None)
            if sent is not None:
                self.out.put(("latency", (t_recv - sent) * 1000.0, None))
        elif msg.kind == "err":
            self._set_state(SENSOR_ERROR, str(msg.data.get("err")))
        self.out.put(("event", msg, t_recv))
        return msg.kind != "err"
