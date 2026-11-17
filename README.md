# Milo Motion Controller

`ESP32 + MPU6050 → USB Serial (JSON lines, 115200) → Windows → Python/Tkinter game → Milo the cat`

Fully offline: no Wi-Fi, no network, no external Arduino libraries.

## Layout
```
firmware/motion_controller/motion_controller.ino   ESP32 firmware (Wire.h only)
game/game.py             Tkinter game (stars, FPS, status, Roll/Pitch, Recenter, Invert X/Y)
game/serial_reader.py    parser (JSON + legacy "Roll: | Pitch:"), port auto-detect, auto-reconnect
game/motion_processor.py LPF, calibration, dead zone, sensitivity, max speed, normalization, wrap-around
game/world.py            game state (testable without GUI)
game/sim_source.py       Simulation Mode (fake ESP32 producing the same JSON lines)
game/serial_check.py     CLI: list ports, stream stats, guided hardware test with PASS/FAIL report
tests/                   pytest unit + integration tests
legacy/game_v1.py        previous single-file version (kept for reference)
```

## Protocol (ESP32 → PC), one JSON object per line, 50 Hz
```json
{"seq":12,"t":4567,"roll":12.50,"pitch":-8.20,"gx":0.12,"gy":-0.30,"gz":0.05,"gyro":0.33,"ax":0.010,"ay":0.215,"az":0.976,"accel":1.000}
{"status":"ready","who":"0x68","gbias":[-1.20,0.80,0.10],"still":1}
{"err":"mpu_read","count":5}
{"pong":42,"t":4567}
```
PC → ESP32 commands: `p<id>` ping (latency), `c` re-calibrate gyro, `i` info.
Roll/pitch are degrees from a complementary filter (gyro + accelerometer, no drift); gyro in °/s, accel in g.

## Quick start (PowerShell)
```powershell
py -3 -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe -m pytest -q
.\.venv\Scripts\python.exe game\game.py --sim          # no hardware
.\.venv\Scripts\python.exe game\game.py                # ESP32, auto-detect port
.\.venv\Scripts\python.exe game\serial_check.py --guided
```
See `README_FA.md` for the full Persian guide (Arduino IDE, driver, hardware tests).
