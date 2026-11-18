"""PC bridge for the web panel: sensor on USB -> the same /events + /cmd API the ESP32 serves.

Use it to develop/test web/index.html with the real sensor, or to play from a PC/TV browser on the
home network without re-flashing the sensor.

Usage:  .venv\\Scripts\\python.exe tools\\web_bridge.py [COM3] [--port 8000]
Then open http://localhost:8000 (or http://<this PC's IP>:8000 from the TV).
Opens the serial port without toggling DTR/RTS, so the ESP32 is not reset.
"""
import argparse
import json
import os
import queue
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

import serial

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PAGE = os.path.join(ROOT, "web", "index.html")

clients = []            # one queue per open /events stream
clients_lock = threading.Lock()
ser = None
last_status = "event: status\ndata: ready,0x68,1,1\n\n"


def broadcast(msg):
    with clients_lock:
        for q in list(clients):
            try:
                q.put_nowait(msg)
            except queue.Full:
                pass          # slow browser: drop this sample


def serial_reader():
    global last_status
    buf = b""
    while True:
        try:
            chunk = ser.read(512)
        except serial.SerialException:
            time.sleep(0.5)
            continue
        if not chunk:
            continue
        buf += chunk
        while b"\n" in buf:
            line, buf = buf.split(b"\n", 1)
            line = line.strip()
            if not line.startswith(b"{"):
                continue
            try:
                d = json.loads(line)
            except ValueError:
                continue
            if "seq" in d:
                broadcast("data: %d,%d,%.2f,%.2f,%.1f,%.1f,%.1f,%.3f,%.3f,%.3f\n\n" % (
                    d["seq"], d["t"], d["roll"], d["pitch"], d["gx"], d["gy"], d["gz"], d["ax"], d["ay"], d["az"]))
            elif "status" in d:
                last_status = "event: status\ndata: %s,%s,%d,1\n\n" % (d["status"], d.get("who", "0x00"), d.get("still", 0))
                broadcast(last_status)
            elif d.get("err") == "mpu_read":
                broadcast("event: err\ndata: %d\n\n" % d.get("count", 0))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def send_text(self, body, ctype="text/plain", code=200):
        data = body if isinstance(body, bytes) else body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        u = urlparse(self.path)
        if u.path in ("/", "/index.html"):
            self.send_text(open(PAGE, "rb").read(), "text/html; charset=utf-8")
        elif u.path == "/events":
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            q = queue.Queue(maxsize=200)
            with clients_lock:
                clients.append(q)
            try:
                self.wfile.write(("retry: 1000\n\n" + last_status).encode())
                self.wfile.flush()
                while True:
                    try:
                        msg = q.get(timeout=2)
                    except queue.Empty:
                        msg = ":\n\n"
                    self.wfile.write(msg.encode())
                    self.wfile.flush()
            except (ConnectionError, OSError):
                pass
            finally:
                with clients_lock:
                    clients.remove(q)
        elif u.path == "/cmd":
            c = parse_qs(u.query).get("c", [""])[0]
            if c.startswith("p"):
                self.send_text("pong " + c[1:])
            elif c == "c":
                ser.write(b"c\n")
                self.send_text("calibrating")
            else:
                ser.write(b"i\n")
                self.send_text("ready")
        else:
            self.send_text("not found", code=404)


def main():
    global ser
    ap = argparse.ArgumentParser()
    ap.add_argument("port", nargs="?", default="COM3")
    ap.add_argument("--port", dest="http_port", type=int, default=8000)
    a = ap.parse_args()
    ser = serial.Serial()
    ser.port, ser.baudrate, ser.timeout = a.port, 115200, 0.05
    ser.dtr = False
    ser.rts = False
    ser.open()
    threading.Thread(target=serial_reader, daemon=True).start()
    srv = ThreadingHTTPServer(("0.0.0.0", a.http_port), Handler)
    srv.daemon_threads = True
    print("Milo web bridge: %s -> http://localhost:%d" % (a.port, a.http_port), flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
