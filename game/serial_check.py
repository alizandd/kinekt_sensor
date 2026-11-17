"""Hardware check tool for the Milo motion controller (no GUI).

  python game/serial_check.py --list                 # list COM ports (VID/PID)
  python game/serial_check.py --seconds 10           # stream stats (auto port)
  python game/serial_check.py --port COM7 --raw      # print raw lines
  python game/serial_check.py --guided               # manual hardware test with PASS/FAIL report

The guided test writes a Markdown report to reports/hardware_test_<time>.md
"""
from __future__ import annotations

import argparse
import datetime as dt
import os
import queue
import statistics
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from motion_processor import MotionConfig, MotionProcessor  # noqa: E402
from serial_reader import (DISCONNECTED, KNOWN_VIDS, STREAMING, SerialReader,  # noqa: E402
                           find_esp32_port, list_ports)

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def cmd_list():
    ports = list(list_ports.comports()) if list_ports else []
    if not ports:
        print("No COM ports found. If the ESP32 is plugged in, the USB driver may be missing (Device Manager).")
    for p in ports:
        vid = f"{p.vid:04X}" if p.vid is not None else "----"
        pid = f"{p.pid:04X}" if p.pid is not None else "----"
        chip = KNOWN_VIDS.get(p.vid, "")
        print(f"{p.device:8s} VID:PID={vid}:{pid}  {p.description}  {chip}")
    print("ESP32 guess:", find_esp32_port() or "none")


class Session:
    def __init__(self, port):
        self.q = queue.Queue()
        self.reader = SerialReader(self.q, port=port, ping_every=0.25)
        self.proc = MotionProcessor(MotionConfig())
        self.state = DISCONNECTED
        self.states = []          # (t, state, detail)
        self.rtts = []
        self.events = []
        self.reader.start()

    def pump(self, seconds, on_sample=None):
        end = time.perf_counter() + seconds
        while time.perf_counter() < end:
            try:
                kind, a, b = self.q.get(timeout=0.05)
            except queue.Empty:
                continue
            if kind == "sample":
                self.proc.update(a.roll, a.pitch, b)
                if on_sample:
                    on_sample(a, b)
            elif kind == "state":
                self.state = a
                self.states.append((time.perf_counter(), a, b))
                print(f"  [state] {a} {b}")
            elif kind == "latency":
                self.rtts.append(a)
            elif kind == "event":
                self.events.append(a.data)
                if a.kind != "pong":
                    print(f"  [esp32] {a.data}")

    def wait_streaming(self, timeout=10):
        end = time.perf_counter() + timeout
        while self.state != STREAMING and time.perf_counter() < end:
            self.pump(0.2)
        return self.state == STREAMING


def cmd_stream(port, seconds, raw):
    if raw:
        import serial
        port = port or find_esp32_port()
        if not port:
            sys.exit("ESP32 port not found. Use --list.")
        with serial.Serial(port, 115200, timeout=0.5) as s:
            end = time.time() + seconds
            while time.time() < end:
                line = s.readline()
                if line:
                    print(line.decode("utf-8", "replace").rstrip())
        return
    s = Session(port)
    if not s.wait_streaming():
        print("FAIL: no valid data. Check port, baud 115200, firmware, and close Serial Monitor.")
        s.reader.stop()
        sys.exit(1)
    rolls, pitches = [], []
    t0 = time.perf_counter()
    s.pump(seconds, lambda smp, t: (rolls.append(smp.roll), pitches.append(smp.pitch)))
    el = time.perf_counter() - t0
    st = s.reader.stats
    print(f"samples={len(rolls)} rate={len(rolls) / el:.1f}Hz invalid={st['invalid']} gaps={st['gaps']}")
    if rolls:
        print(f"roll  mean={statistics.fmean(rolls):+.2f} std={statistics.pstdev(rolls):.2f}")
        print(f"pitch mean={statistics.fmean(pitches):+.2f} std={statistics.pstdev(pitches):.2f}")
    if s.rtts:
        print(f"USB ping RTT: median={statistics.median(s.rtts):.1f}ms max={max(s.rtts):.1f}ms n={len(s.rtts)}")
    s.reader.stop()


# ---------------- guided manual test ----------------
def record(s: Session, seconds):
    rows = []   # (t, roll, pitch, gyro, vx, vy, direction, offx, offy)

    def on(smp, t):
        vx, vy = s.proc.compute(t)
        ox, oy = s.proc.offset
        rows.append((t, smp.roll, smp.pitch, smp.gyro or 0.0, vx, vy, s.proc.direction, ox, oy))
    s.pump(seconds, on)
    return rows


def ask(msg):
    input(f"\n>>> {msg}\n    Press Enter when ready...")


def tilt_step(s, name, expected, axis_idx, sign):
    ask(f"Tilt the sensor about 30° {name} and HOLD it there.")
    rows = record(s, 2.0)
    if not rows:
        return False, "no data"
    rows = rows[len(rows) // 4:]   # skip settling
    dirs = [r[6] for r in rows]
    main = max(set(dirs), key=dirs.count)
    off = statistics.fmean(r[7 + axis_idx] for r in rows)
    frac = dirs.count(expected) / len(dirs)
    ok = main == expected and frac > 0.8 and 15 <= abs(off) <= 50
    hint = ""
    if not ok and main != "STOP" and main != expected:
        hint = f" -> moved {main}; if it is the mirror direction enable Invert {'X' if axis_idx == 0 else 'Y'}"
    return ok, f"direction={main} ({frac:.0%} {expected}), offset={off:+.1f}°{hint}"


def cmd_guided(port):
    s = Session(port)
    results = []
    print("Connecting...")
    if not s.wait_streaming():
        print("FAIL: no data from ESP32. Fix the connection first (see README).")
        s.reader.stop()
        return
    print(f"Streaming from {s.reader.active_port}.")

    ask("Place the sensor in its NEUTRAL position and keep it STILL (calibration).")
    s.proc.start_calibration(time.perf_counter())
    s.pump(1.0)
    cal = s.proc.last_calibration
    results.append(("Calibration", bool(cal and cal[3]), f"center roll={cal[0]:+.1f} pitch={cal[1]:+.1f} spread={cal[2]:.2f}°" if cal else "no data"))

    ask("Keep the sensor completely STILL for 5 seconds.")
    rows = record(s, 5.0)
    moving = sum(1 for r in rows if r[4] or r[5])
    rs, ps = [r[1] for r in rows], [r[2] for r in rows]
    noise = max(statistics.pstdev(rs), statistics.pstdev(ps)) if len(rows) > 2 else 99
    results.append(("Still 5 s", len(rows) > 100 and moving == 0 and noise < 1.0,
                    f"samples={len(rows)} moving_frames={moving} noise_std={noise:.2f}°"))

    for name, exp, ax, sign in (("to the LEFT", "LEFT", 0, -1), ("to the RIGHT", "RIGHT", 0, 1),
                                ("FORWARD", "UP", 1, -1), ("BACKWARD", "DOWN", 1, 1)):
        ok, detail = tilt_step(s, name, exp, ax, sign)
        results.append((f"Tilt 30° {name.split()[-1].lower()}", ok, detail))

    ask("Return to neutral. After Enter: tilt QUICKLY back and forth for ~2 s, then return to neutral and hold still.")
    rows = record(s, 5.0)
    fast = [r for r in rows if r[3] > 40]
    if fast:
        t_last_fast = fast[-1][0]
        after = [r for r in rows if r[0] > t_last_fast]
        stop_t = next((r[0] for r in after if not (r[4] or r[5]) and
                       all(not (q[4] or q[5]) for q in after if q[0] >= r[0])), None)
        stop_ms = (stop_t - t_last_fast) * 1000 if stop_t else None
        ok = stop_ms is not None and stop_ms < 500
        results.append(("Fast move & stop", ok, f"peak gyro={max(r[3] for r in rows):.0f}°/s, stopped {stop_ms:.0f} ms after motion ended" if stop_ms is not None else "did not settle to STOP"))
    else:
        results.append(("Fast move & stop", False, "no fast motion detected (gyro > 40°/s)"))

    print("\nMeasuring USB latency (ping/pong) for 5 s, keep still...")
    s.rtts.clear()
    s.pump(5.0)
    if s.rtts:
        med = statistics.median(s.rtts)
        est = med / 2 + 10 + s.proc.filter_delay_ms() + 8
        results.append(("Latency", est < 100, f"USB RTT median={med:.1f}ms max={max(s.rtts):.1f}ms; est. tilt->screen ≈ {est:.0f}ms (RTT/2 + 10ms sample + {s.proc.filter_delay_ms():.0f}ms filter + 8ms frame)"))
    else:
        results.append(("Latency", False, "no pong replies (old firmware?)"))

    ask("USB test: after Enter, UNPLUG the USB cable, wait 3 s, then PLUG IT BACK (you have 30 s).")
    s.states.clear()
    t0 = time.perf_counter()
    while time.perf_counter() - t0 < 30:
        s.pump(0.5)
        seen = [st for _, st, _ in s.states]
        if DISCONNECTED in seen and seen[-1] == STREAMING:
            break
    seen = [st for _, st, _ in s.states]
    ok = DISCONNECTED in seen and seen and seen[-1] == STREAMING
    results.append(("USB unplug/replug", ok, " -> ".join(seen) or "no state change seen"))

    s.reader.stop()
    print("\n================ RESULTS ================")
    for name, ok, detail in results:
        print(f"{'PASS' if ok else 'FAIL'}  {name:22s} {detail}")
    os.makedirs(os.path.join(ROOT, "reports"), exist_ok=True)
    path = os.path.join(ROOT, "reports", f"hardware_test_{dt.datetime.now():%Y%m%d_%H%M%S}.md")
    with open(path, "w", encoding="utf-8") as f:
        f.write(f"# Hardware test {dt.datetime.now():%Y-%m-%d %H:%M}\n\nPort: {port or 'auto'}\n\n")
        f.write("| Test | Result | Evidence |\n|---|---|---|\n")
        for name, ok, detail in results:
            f.write(f"| {name} | {'PASS' if ok else 'FAIL'} | {detail} |\n")
        f.write(f"\nReader stats: {s.reader.stats}\n")
    print(f"\nReport saved: {path}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--list", action="store_true")
    ap.add_argument("--port")
    ap.add_argument("--seconds", type=float, default=5)
    ap.add_argument("--raw", action="store_true")
    ap.add_argument("--guided", action="store_true")
    a = ap.parse_args()
    if a.list:
        cmd_list()
    elif a.guided:
        cmd_guided(a.port)
    else:
        cmd_stream(a.port, a.seconds, a.raw)


if __name__ == "__main__":
    main()
