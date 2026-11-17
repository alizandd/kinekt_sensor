"""Milo Motion Game — ESP32 + MPU6050 over USB Serial -> Tkinter. Offline, no network.

Run:
  python game/game.py                 # auto-detect ESP32 port
  python game/game.py --port COM7     # fixed port
  python game/game.py --sim           # Simulation Mode (no ESP32): W/A/S/D = tilt
  python game/game.py --sim --demo    # automatic tilt pattern

Keys: Arrows = keyboard control (comparison) | C = recenter | X / Y = invert axes
      W/A/S/D = simulated tilt (sim mode) | U = simulate USB unplug (sim mode)
"""
from __future__ import annotations

import argparse
import os
import queue
import sys
import time
import tkinter as tk
from tkinter import ttk

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from motion_processor import MotionConfig, MotionProcessor, limit_speed  # noqa: E402
from serial_reader import (BAUD, DISCONNECTED, SENSOR_ERROR, STALE, STREAMING,  # noqa: E402
                           SerialReader, find_esp32_port, list_serial_ports)
from sim_source import SimReader, SimulatedSensor  # noqa: E402
from world import CAT_RADIUS, HEIGHT, STAR_RADIUS, WIDTH, World  # noqa: E402

AUTO = "Auto"
STATE_COLORS = {STREAMING: "#5fd38d", STALE: "#f4c95d", SENSOR_ERROR: "#ff7b72", DISCONNECTED: "#ff7b72"}


class MiloGame:
    def __init__(self, root: tk.Tk, args):
        self.root = root
        self.args = args
        self.sim_mode = args.sim
        root.title("Milo Motion Game | ESP32 USB Serial" + (" | SIMULATION" if self.sim_mode else ""))
        root.resizable(False, False)

        self.queue: queue.Queue = queue.Queue()
        self.reader = None
        self.sensor = SimulatedSensor() if self.sim_mode else None
        if self.sensor:
            self.sensor.demo = args.demo
        self.proc = MotionProcessor(MotionConfig())
        self.world = World()
        self.state, self.state_detail = DISCONNECTED, "Not connected"
        self.last_sample = None
        self.last_recv = 0.0
        self.rtt_ms = None
        self.rate_hz = 0.0
        self._rate_count, self._rate_t0 = 0, time.perf_counter()
        self.fps = 0.0
        self._fps_count, self._fps_t0 = 0, time.perf_counter()
        self.keys: set[str] = set()
        self.last_frame = time.perf_counter()
        self.start_time = time.perf_counter()
        self.need_autocal = True

        self._build_ui()
        root.bind_all("<KeyPress>", self.key_down)
        root.bind_all("<KeyRelease>", self.key_up)
        root.protocol("WM_DELETE_WINDOW", self.close)
        self.refresh_ports()
        if self.sim_mode or args.port or args.autoconnect:
            self.connect()
        self.tick()

    # ---------------- UI ----------------
    def _build_ui(self):
        bar = ttk.Frame(self.root, padding=(8, 6))
        bar.pack(fill="x")
        ttk.Label(bar, text="Port:").pack(side="left")
        self.port_var = tk.StringVar(value=self.args.port or AUTO)
        self.port_box = ttk.Combobox(bar, textvariable=self.port_var, width=26)
        self.port_box.pack(side="left", padx=4)
        ttk.Button(bar, text="Refresh", command=self.refresh_ports).pack(side="left")
        self.connect_btn = ttk.Button(bar, text="Connect", command=self.toggle_connection)
        self.connect_btn.pack(side="left", padx=(6, 2))
        ttk.Button(bar, text="Recenter (C)", command=self.recenter).pack(side="left", padx=2)
        self.inv_x = tk.BooleanVar(value=False)
        self.inv_y = tk.BooleanVar(value=False)
        ttk.Checkbutton(bar, text="Invert X", variable=self.inv_x).pack(side="left", padx=4)
        ttk.Checkbutton(bar, text="Invert Y", variable=self.inv_y).pack(side="left")

        tune = ttk.Frame(self.root, padding=(8, 0, 8, 4))
        tune.pack(fill="x")
        self.sens_var = tk.DoubleVar(value=1.0)
        self.speed_var = tk.DoubleVar(value=320.0)
        self.dz_var = tk.DoubleVar(value=4.0)
        for label, var, lo, hi in (("Sensitivity", self.sens_var, 0.5, 3.0),
                                   ("Max speed", self.speed_var, 80, 700),
                                   ("Dead zone°", self.dz_var, 0, 12)):
            ttk.Label(tune, text=label).pack(side="left", padx=(6, 2))
            ttk.Scale(tune, from_=lo, to=hi, variable=var, length=130).pack(side="left")
        self.tune_lbl = ttk.Label(tune, width=28)
        self.tune_lbl.pack(side="left", padx=8)

        self.canvas = tk.Canvas(self.root, width=WIDTH, height=HEIGHT, bg="#101d2c", highlightthickness=0)
        self.canvas.pack()
        self.status_lbl = ttk.Label(self.root, padding=6)
        self.status_lbl.pack(fill="x")

    def refresh_ports(self):
        ports = list_serial_ports()
        values = [AUTO] + [f"{dev}  ({desc})" for dev, desc, _ in ports]
        self.port_box["values"] = values
        guess = find_esp32_port(ports)
        hint = f"ESP32 guess: {guess}" if guess else "No ESP32 USB-UART port found"
        self.state_detail = hint if self.state == DISCONNECTED else self.state_detail

    def _selected_port(self):
        v = self.port_var.get().strip()
        return None if not v or v == AUTO else v.split()[0]

    # ---------------- connection ----------------
    def toggle_connection(self):
        if self.reader:
            self.disconnect()
        else:
            self.connect()

    def connect(self):
        self.disconnect()
        if self.sim_mode:
            self.reader = SimReader(self.queue, self.sensor)
        else:
            self.reader = SerialReader(self.queue, port=self._selected_port(), baud=BAUD)
        self.need_autocal = True
        self.reader.start()
        self.connect_btn.configure(text="Disconnect")

    def disconnect(self):
        if self.reader:
            self.reader.stop()
            self.reader = None
        self.state, self.state_detail = DISCONNECTED, "Disconnected"
        self.connect_btn.configure(text="Connect")

    def recenter(self):
        if self.proc.last_t is None:
            self.state_detail = "No sensor data yet — arrow keys still work"
            return
        self.proc.start_calibration(time.perf_counter())

    # ---------------- input ----------------
    def key_down(self, e):
        k = e.keysym.lower()
        if k == "c":
            self.recenter()
        elif k == "x":
            self.inv_x.set(not self.inv_x.get())
        elif k == "y":
            self.inv_y.set(not self.inv_y.get())
        elif k == "u" and self.sensor:
            self.sensor.connected = not self.sensor.connected
        self.keys.add(k)

    def key_up(self, e):
        self.keys.discard(e.keysym.lower())

    # ---------------- main loop ----------------
    def _drain_queue(self):
        while True:
            try:
                kind, a, b = self.queue.get_nowait()
            except queue.Empty:
                return
            if kind == "sample":
                self.last_sample, self.last_recv = a, b
                self.proc.update(a.roll, a.pitch, b)
                self._rate_count += 1
                if self.need_autocal and not self.proc.calibrating:
                    self.need_autocal = False
                    self.proc.start_calibration(b)
            elif kind == "state":
                self.state, self.state_detail = a, b
            elif kind == "latency":
                self.rtt_ms = a if self.rtt_ms is None else 0.8 * self.rtt_ms + 0.2 * a
            elif kind == "event" and a.kind == "status" and a.data.get("status") == "ready":
                self.need_autocal = True   # board rebooted / recalibrated gyro

    def tick(self):
        now = time.perf_counter()
        dt = now - self.last_frame
        self.last_frame = now
        self._drain_queue()

        cfg = self.proc.cfg
        cfg.sensitivity = self.sens_var.get()
        cfg.max_speed = self.speed_var.get()
        cfg.deadzone_deg = self.dz_var.get()
        cfg.invert_x, cfg.invert_y = self.inv_x.get(), self.inv_y.get()
        self.tune_lbl.configure(text=f"sens {cfg.sensitivity:.2f}  max {cfg.max_speed:.0f}px/s  dz {cfg.deadzone_deg:.1f}°")

        if self.sensor:
            k = self.keys
            self.sensor.set_input("a" in k, "d" in k, "w" in k, "s" in k)
            if self.sensor.demo and not (self.proc.calibrated and not self.proc.calibrating):
                self.sensor.demo_target = (0.0, 0.0)   # hold still until center is calibrated
            elif self.sensor.demo:   # autopilot: tilt the simulated sensor toward the star
                dx, dy = self.world.star[0] - self.world.x, self.world.star[1] - self.world.y
                d = max(1.0, (dx * dx + dy * dy) ** 0.5)
                g = min(1.0, d / 60.0) * 30.0
                self.sensor.demo_target = (dx / d * g, dy / d * g)

        vx, vy = self.proc.compute(now)
        source = "SENSOR" if (vx or vy) else "-"
        kx = ("right" in self.keys) - ("left" in self.keys)
        ky = ("down" in self.keys) - ("up" in self.keys)
        if kx or ky:
            vx, vy = limit_speed(vx + kx * cfg.max_speed, vy + ky * cfg.max_speed, cfg.max_speed)
            source = "KEYBOARD"
        self.world.step(vx, vy, dt)

        self._count_rates(now)
        self._draw(now, vx, vy, source)
        if self.args.autoquit and now - self.start_time > self.args.autoquit:
            self._report_and_quit()
            return
        self.root.after(16, self.tick)

    def _count_rates(self, now):
        self._fps_count += 1
        if now - self._fps_t0 >= 1.0:
            self.fps = self._fps_count / (now - self._fps_t0)
            self.rate_hz = self._rate_count / (now - self._fps_t0)
            self._fps_count = self._rate_count = 0
            self._fps_t0 = now

    def latency_estimate_ms(self, now):
        """Estimated tilt->screen latency: USB one-way + avg sample age + filter + half frame."""
        if self.rtt_ms is None and not self.sim_mode:
            return None
        usb = (self.rtt_ms or 0.0) / 2.0
        period = 1000.0 / self.rate_hz if self.rate_hz > 1 else 20.0
        return usb + period / 2.0 + self.proc.filter_delay_ms() + 8.0

    # ---------------- drawing ----------------
    def _draw(self, now, vx, vy, source):
        c = self.canvas
        c.delete("all")
        for i in range(0, WIDTH, 40):
            c.create_line(i, 0, i, HEIGHT, fill="#1b2a3a")
        for i in range(0, HEIGHT, 40):
            c.create_line(0, i, WIDTH, i, fill="#1b2a3a")
        c.create_text(16, 22, anchor="w", text="MILO", font=("Segoe UI", 20, "bold"), fill="#e9f0fd")
        c.create_text(WIDTH - 16, 22, anchor="e", text=f"★ {self.world.score}", font=("Segoe UI", 18, "bold"), fill="#f4c95d")
        c.create_text(WIDTH - 16, 46, anchor="e", text=f"FPS {self.fps:4.0f}", font=("Consolas", 10), fill="#a4c0de")

        sx, sy = self.world.star
        r = STAR_RADIUS
        c.create_oval(sx - r, sy - r, sx + r, sy + r, fill="#ffdc64", outline="#f8a720", width=3)
        c.create_text(sx, sy, text="★", font=("Segoe UI", 17, "bold"), fill="#80560d")
        self._draw_cat(self.world.x, self.world.y)

        # HUD panel
        state = self.state
        if state == STREAMING and self.proc.is_stale(now):
            state = STALE
        color = STATE_COLORS.get(state, "#a4c0de")
        port = getattr(self.reader, "active_port", None) or "-"
        c.create_text(110, 22, anchor="w", text=f"● {state}  {port}", font=("Consolas", 11, "bold"), fill=color)
        lines = []
        if self.last_sample:
            s = self.last_sample
            lines.append(f"Roll {s.roll:+7.1f}°   Pitch {s.pitch:+6.1f}°")
            lines.append(f"Gyro {s.gyro if s.gyro is not None else 0:6.1f}°/s  Accel {s.accel if s.accel is not None else 0:5.2f}g")
            ox, oy = self.proc.offset
            lines.append(f"Offset X {ox:+5.1f}°  Y {oy:+5.1f}°")
        lines.append(f"Move {self.proc.direction if source != 'KEYBOARD' else 'KEYBOARD':10s} {abs(complex(vx, vy)):4.0f}px/s")
        lat = self.latency_estimate_ms(now)
        rtt = f"{self.rtt_ms:.0f}" if self.rtt_ms is not None else "-"
        lines.append(f"Rate {self.rate_hz:4.0f}Hz  RTT {rtt}ms  est.lat {lat:.0f}ms" if lat is not None else f"Rate {self.rate_hz:4.0f}Hz  RTT -")
        if self.reader:
            st = self.reader.stats
            lines.append(f"invalid {st['invalid']}  gaps {st['gaps']}  reconnect {st['reconnects']}")
        c.create_rectangle(8, HEIGHT - 18 - 16 * len(lines), 330, HEIGHT - 8, fill="#0b1520", outline="#22364a")
        for i, t in enumerate(lines):
            c.create_text(16, HEIGHT - 12 - 16 * (len(lines) - i), anchor="w", text=t, font=("Consolas", 10), fill="#cfe0f5")

        msg = ""
        if self.proc.calibrating:
            msg = "Calibrating center... hold the controller still"
        elif self.proc.last_calibration and not self.proc.last_calibration[3] and now - self.proc.calib_time < 3:
            msg = "Moved during calibration — press C again while holding still"
        elif not self.reader:
            msg = "Press Connect (ESP32) — arrow keys work without sensor"
        elif state != STREAMING:
            msg = self.state_detail
        if msg:
            c.create_text(WIDTH // 2, 74, text=msg, fill="#f4c95d", font=("Segoe UI", 12, "bold"))
        help_txt = "Arrows: keyboard | C: recenter | X/Y: invert"
        if self.sim_mode:
            help_txt += " | WASD: tilt | U: unplug"
        self.status_lbl.configure(text=f"{help_txt}    [{self.state_detail}]")

    def _draw_cat(self, x, y):
        c = self.canvas
        c.create_oval(x - CAT_RADIUS, y - 15, x + CAT_RADIUS, y + 18, fill="#e4a67e", outline="#a86a50", width=2)
        c.create_polygon(x - 15, y - 7, x - 15, y - 28, x - 1, y - 15, fill="#e4a67e", outline="#a86a50")
        c.create_polygon(x + 15, y - 7, x + 15, y - 28, x + 1, y - 15, fill="#e4a67e", outline="#a86a50")
        c.create_oval(x - 9, y - 5, x - 5, y - 1, fill="#213341")
        c.create_oval(x + 5, y - 5, x + 9, y - 1, fill="#213341")
        c.create_polygon(x - 3, y + 3, x + 3, y + 3, x, y + 7, fill="#91504b")
        for sgn in (-1, 1):
            c.create_line(x + 6 * sgn, y + 5, x + 22 * sgn, y + 2, fill="#6b4a3a")
            c.create_line(x + 6 * sgn, y + 7, x + 22 * sgn, y + 9, fill="#6b4a3a")

    def _report_and_quit(self):
        st = self.reader.stats if self.reader else {}
        print(f"AUTOQUIT fps={self.fps:.1f} rate={self.rate_hz:.1f}Hz state={self.state} "
              f"score={self.world.score} pos=({self.world.x:.0f},{self.world.y:.0f}) "
              f"stats={st} calib={self.proc.last_calibration}", flush=True)
        self.close()

    def close(self):
        self.disconnect()
        self.root.destroy()


def main(argv=None):
    ap = argparse.ArgumentParser(description="Milo Motion Game (ESP32 + MPU6050 over USB serial)")
    ap.add_argument("--port", help="COM port, e.g. COM7 (default: auto-detect)")
    ap.add_argument("--sim", action="store_true", help="Simulation Mode, no ESP32 needed")
    ap.add_argument("--demo", action="store_true", help="with --sim: automatic tilt pattern")
    ap.add_argument("--autoconnect", action="store_true", help="connect at start (auto-detect port)")
    ap.add_argument("--autoquit", type=float, default=0, help="quit after N seconds and print stats")
    args = ap.parse_args(argv)
    if sys.platform == "win32":
        try:  # 1 ms timer resolution: otherwise Tk timers round to 15.6 ms (~32 FPS)
            import ctypes
            ctypes.windll.winmm.timeBeginPeriod(1)
        except Exception:
            pass
    root = tk.Tk()
    MiloGame(root, args)
    root.mainloop()


if __name__ == "__main__":
    main()
