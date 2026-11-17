"""Guided air-mouse motion recorder: a big on-top window tells the user what to do, with a beep at every step.

Usage:  .venv\\Scripts\\python.exe tools\\record_moves.py [COM3]
Writes reports/air_moves_<time>.csv (phase label + every JSON sample).
Opens the port without toggling DTR/RTS so the ESP32 is NOT reset (TV link keeps running).
"""
import csv
import json
import os
import sys
import threading
import time
import tkinter as tk
import winsound

import serial

PORT = sys.argv[1] if len(sys.argv) > 1 else "COM3"
# (label, seconds, big text, colour)
PHASES = [
    ("ready", 6, "Sensor ro mesl-e mogheye bazi\ntoo dast begirid", "#555555"),
    ("still", 3, "SAKEN", "#555555"),
    ("right", 3, "RAST  >>>\nva bargardid", "#1565c0"),
    ("rest", 2, "saken", "#555555"),
    ("right", 3, "Dobare: RAST  >>>\nva bargardid", "#1565c0"),
    ("rest", 2, "saken", "#555555"),
    ("up", 3, "BALA  ^^^\nva bargardid", "#2e7d32"),
    ("rest", 2, "saken", "#555555"),
    ("up", 3, "Dobare: BALA  ^^^\nva bargardid", "#2e7d32"),
    ("rest", 2, "saken", "#555555"),
    ("left", 3, "<<<  CHAP\nva bargardid", "#6a1b9a"),
    ("rest", 2, "saken", "#555555"),
    ("down", 3, "PAEEN  vvv\nva bargardid", "#c62828"),
    ("rest", 2, "saken", "#555555"),
    ("circle", 6, "Ye DAYERE-ye bozorg\ntoo hava bekeshid", "#ef6c00"),
    ("still", 2, "SAKEN", "#555555"),
]
KEYS = ["phase", "pc_t", "seq", "t", "roll", "pitch", "gx", "gy", "gz", "ax", "ay", "az"]


class Recorder:
    def __init__(self):
        self.phase = "ready"
        self.running = True
        self.n = 0
        root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        self.out = os.path.join(root, "reports", time.strftime("air_moves_%Y%m%d_%H%M%S.csv"))
        self.s = serial.Serial()
        self.s.port, self.s.baudrate, self.s.timeout = PORT, 115200, 0.05
        self.s.dtr = False
        self.s.rts = False
        self.s.open()
        self.s.reset_input_buffer()
        self.thread = threading.Thread(target=self.read_loop, daemon=True)
        self.thread.start()

    def read_loop(self):
        with open(self.out, "w", newline="") as f:
            w = csv.writer(f)
            w.writerow(KEYS)
            while self.running:
                line = self.s.readline().decode(errors="ignore").strip()
                if not line.startswith("{"):
                    continue
                try:
                    d = json.loads(line)
                except ValueError:
                    continue
                if "seq" not in d:
                    continue
                w.writerow([self.phase, "%.3f" % time.time()] + [d.get(k) for k in KEYS[2:]])
                self.n += 1
        self.s.close()


def main():
    rec = Recorder()
    win = tk.Tk()
    win.title("Milo air-mouse recorder")
    win.geometry("900x500+100+100")
    win.attributes("-topmost", True)
    big = tk.Label(win, font=("Segoe UI", 54, "bold"), fg="white", justify="center")
    big.pack(expand=True, fill="both")
    small = tk.Label(win, font=("Segoe UI", 20), fg="white", bg="#222222")
    small.pack(fill="x")

    steps = list(PHASES)

    def next_phase():
        if not steps:
            rec.running = False
            rec.thread.join(2)
            big.config(text="TAMAM\nBe Claude begid 'tamam'", bg="#222222")
            small.config(text="%d sample -> %s" % (rec.n, rec.out))
            print("Tamam. %d sample zakhire shod -> %s" % (rec.n, rec.out), flush=True)
            winsound.Beep(1200, 400)
            win.after(4000, win.destroy)
            return
        label, secs, text, colour = steps.pop(0)
        rec.phase = label
        big.config(text=text, bg=colour)
        win.config(bg=colour)
        print("[%s] %s" % (label, text.replace("\n", " ")), flush=True)
        if label not in ("rest", "ready"):
            winsound.Beep(1000 if label != "still" else 600, 150)
        end = time.time() + secs

        def tick():
            left = end - time.time()
            if left <= 0:
                next_phase()
                return
            small.config(text="%.0f ..." % (left + 0.49))
            win.after(100, tick)

        tick()

    win.after(300, next_phase)
    win.mainloop()
    rec.running = False


if __name__ == "__main__":
    main()
