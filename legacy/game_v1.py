"""Milo Tilt Game: direct USB serial -> Tkinter. No Wi-Fi/server."""
import math
import queue
import random
import re
import threading
import time
import tkinter as tk
from tkinter import ttk

try:
    import serial
    from serial.tools import list_ports
except ImportError:
    raise SystemExit("Install pyserial first: py -m pip install pyserial")

WIDTH, HEIGHT = 760, 520
ROLL_RE = re.compile(r"Roll\s*:\s*([+-]?\d+(?:\.\d+)?)", re.I)
PITCH_RE = re.compile(r"Pitch\s*:\s*([+-]?\d+(?:\.\d+)?)", re.I)

class Game:
    def __init__(self, root):
        self.root = root
        root.title("Milo Motion Game | ESP32 USB Serial")
        root.resizable(False, False)
        self.queue = queue.Queue()
        self.stop_signal = threading.Event()
        self.serial_conn = None
        self.thread = None
        self.roll = self.pitch = 0.0
        self.center_roll = self.center_pitch = 0.0
        self.have_data = False
        self.last_data_at = 0
        self.invert_x = tk.BooleanVar(value=False)
        self.invert_y = tk.BooleanVar(value=False)
        self.port_var = tk.StringVar(value="COM5")
        self.status_var = tk.StringVar(value="Not connected")
        self.score = 0
        self.x, self.y = WIDTH / 2, HEIGHT / 2
        self.target_x, self.target_y = 130, 130
        self.keys = set()

        controls = ttk.Frame(root, padding=8)
        controls.pack(fill="x")
        ttk.Label(controls, text="Serial port:").pack(side="left")
        self.port_box = ttk.Combobox(controls, textvariable=self.port_var, width=12)
        self.port_box.pack(side="left", padx=6)
        ttk.Button(controls, text="Refresh", command=self.refresh_ports).pack(side="left")
        self.connect_btn = ttk.Button(controls, text="Connect", command=self.toggle_connection)
        self.connect_btn.pack(side="left", padx=(8, 3))
        ttk.Button(controls, text="Center (C)", command=self.center).pack(side="left", padx=3)
        ttk.Checkbutton(controls, text="Reverse L/R", variable=self.invert_x).pack(side="left", padx=5)
        ttk.Checkbutton(controls, text="Reverse F/B", variable=self.invert_y).pack(side="left")

        self.canvas = tk.Canvas(root, width=WIDTH, height=HEIGHT, bg="#101d2c", highlightthickness=0)
        self.canvas.pack()
        self.info_var = tk.StringVar(value="Connect COM port | Tilt MPU6050 | C = center | Arrows = keyboard test")
        ttk.Label(root, textvariable=self.info_var, padding=8).pack(fill="x")
        ttk.Label(root, textvariable=self.status_var, padding=(8, 0, 8, 8)).pack(fill="x")
        root.bind_all("<KeyPress>", self.key_down)
        root.bind_all("<KeyRelease>", self.key_up)
        root.protocol("WM_DELETE_WINDOW", self.close)
        self.refresh_ports()
        self.tick()

    def refresh_ports(self):
        names = [p.device for p in list_ports.comports()]
        self.port_box["values"] = names
        if names and self.port_var.get() not in names:
            self.port_var.set(names[0])

    def toggle_connection(self):
        if self.serial_conn:
            self.disconnect()
            return
        try:
            conn = serial.Serial(self.port_var.get().strip(), 115200, timeout=0.2)
        except (OSError, serial.SerialException, ValueError) as exc:
            self.status_var.set(f"Connection error: {exc} | Close Arduino Serial Monitor!")
            return
        self.serial_conn = conn
        self.stop_signal.clear()
        self.have_data = False
        self.status_var.set("Connected; waiting for Roll/Pitch data (ESP32 may reboot on connect)...")
        self.connect_btn.configure(text="Disconnect")
        self.thread = threading.Thread(target=self.reader, args=(conn,), daemon=True)
        self.thread.start()

    def reader(self, conn):
        while not self.stop_signal.is_set():
            try:
                line = conn.readline().decode("utf-8", "replace").strip()
            except (OSError, serial.SerialException) as exc:
                self.queue.put(("error", str(exc)))
                break
            m_roll = ROLL_RE.search(line)
            m_pitch = PITCH_RE.search(line)
            if m_roll and m_pitch:
                roll, pitch = float(m_roll.group(1)), float(m_pitch.group(1))
                if math.isfinite(roll) and math.isfinite(pitch):
                    self.queue.put(("data", (roll, pitch)))
        self.queue.put(("stopped", None))

    def disconnect(self):
        self.stop_signal.set()
        conn = self.serial_conn
        self.serial_conn = None
        if conn:
            try:
                conn.close()
            except Exception:
                pass
        self.connect_btn.configure(text="Connect")
        self.status_var.set("Disconnected")
        self.have_data = False

    def center(self):
        if self.have_data:
            self.center_roll, self.center_pitch = self.roll, self.pitch
            self.status_var.set("Center calibrated. Tilt controller to move.")
        else:
            self.status_var.set("No sensor data yet; use arrow keys to test game.")

    def key_down(self, event):
        if event.keysym.lower() == "c":
            self.center()
        self.keys.add(event.keysym)

    def key_up(self, event):
        self.keys.discard(event.keysym)

    def new_target(self):
        for _ in range(100):
            x, y = random.randint(40, WIDTH-40), random.randint(50, HEIGHT-40)
            if math.hypot(x-self.x, y-self.y) > 110:
                self.target_x, self.target_y = x, y
                return

    def tick(self):
        while True:
            try:
                kind, value = self.queue.get_nowait()
            except queue.Empty:
                break
            if kind == "data":
                self.roll, self.pitch = value
                self.have_data = True
                self.last_data_at = time.monotonic()
            elif kind == "error":
                self.status_var.set("Serial read error: " + value)
            elif kind == "stopped" and self.stop_signal.is_set():
                pass

        x_input = y_input = 0.0
        fresh = self.have_data and (time.monotonic() - self.last_data_at < 1.0)
        if fresh:
            dr = (self.roll-self.center_roll + 180) % 360 - 180
            dp = self.pitch-self.center_pitch
            x_input = max(-1, min(1, dr/28)) * (-1 if self.invert_x.get() else 1)
            y_input = max(-1, min(1, dp/28)) * (-1 if self.invert_y.get() else 1)
            if abs(x_input) < 0.1: x_input = 0
            if abs(y_input) < 0.1: y_input = 0
            self.info_var.set(f"Roll: {self.roll:+6.1f}° | Pitch: {self.pitch:+6.1f}° | Offset X: {dr:+5.1f}° Y: {dp:+5.1f}° | Score: {self.score}")
        elif self.serial_conn:
            self.info_var.set("Connected, but no recent Roll/Pitch data. Is the diagnostic sketch running?")
        if "Left" in self.keys: x_input -= 1
        if "Right" in self.keys: x_input += 1
        if "Up" in self.keys: y_input -= 1
        if "Down" in self.keys: y_input += 1
        self.x = max(20, min(WIDTH-20, self.x + x_input*5.0))
        self.y = max(20, min(HEIGHT-20, self.y + y_input*5.0))
        if math.hypot(self.x-self.target_x, self.y-self.target_y) < 29:
            self.score += 1
            self.new_target()

        c = self.canvas
        c.delete("all")
        for i in range(0, WIDTH, 38):
            c.create_line(i, 0, i, HEIGHT, fill="#1b2a3a")
        for i in range(0, HEIGHT, 38):
            c.create_line(0, i, WIDTH, i, fill="#1b2a3a")
        c.create_text(20, 24, anchor="w", text="MILO TILT GAME", font=("Segoe UI", 20, "bold"), fill="#e9f0fd")
        c.create_text(WIDTH-20, 24, anchor="e", text=f"STARS: {self.score}", font=("Segoe UI", 17, "bold"), fill="#f4c95d")
        x,y = self.target_x,self.target_y
        c.create_oval(x-18,y-18,x+18,y+18,fill="#ffdc64", outline="#f8a720", width=3)
        c.create_text(x,y,text="★",font=("Segoe UI",18,"bold"),fill="#80560d")
        x,y = self.x,self.y
        c.create_oval(x-18,y-14,x+18,y+17,fill="#e4a67e",outline="#a86a50",width=2)
        c.create_polygon(x-14,y-7,x-14,y-26,x-1,y-14, fill="#e4a67e", outline="#a86a50")
        c.create_polygon(x+14,y-7,x+14,y-26,x+1,y-14, fill="#e4a67e", outline="#a86a50")
        c.create_oval(x-9,y-5,x-5,y-1,fill="#213341")
        c.create_oval(x+5,y-5,x+9,y-1,fill="#213341")
        c.create_polygon(x-3,y+3,x+3,y+3,x,y+7, fill="#91504b")
        if not self.serial_conn:
            c.create_text(WIDTH//2,HEIGHT-28,text="Connect USB serial. You can also try arrow keys!", fill="#a4c0de", font=("Segoe UI",12))
        self.root.after(33, self.tick)

    def close(self):
        self.disconnect()
        self.root.destroy()

if __name__ == "__main__":
    main_root = tk.Tk()
    Game(main_root)
    main_root.mainloop()
