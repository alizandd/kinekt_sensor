"""Serial protocol, parser robustness and SerialReader integration tests."""
import os
import queue
import re
import time

import pytest
import serial

from conftest import ROOT
from serial_reader import (DISCONNECTED, STREAMING, Event, Sample, SerialReader,
                           find_esp32_port, parse_line)

FIRMWARE = os.path.join(ROOT, "firmware", "motion_controller", "motion_controller.ino")


# ---------------- parse_line: valid ----------------
def test_parse_json_sample():
    s = parse_line('{"roll":12.5,"pitch":-8.2,"gyro":2.1,"accel":1.0}')
    assert isinstance(s, Sample)
    assert (s.roll, s.pitch, s.gyro, s.accel) == (12.5, -8.2, 2.1, 1.0)


def test_parse_full_firmware_line_with_extras():
    s = parse_line(b'{"seq":7,"t":1234,"roll":-1.25,"pitch":3.5,"gx":0.1,"gy":0.2,"gz":0.0,'
                   b'"gyro":0.22,"ax":0.01,"ay":0.02,"az":0.99,"accel":0.99}\r\n')
    assert s.seq == 7 and s.t_ms == 1234
    assert s.extra["az"] == 0.99


def test_parse_legacy_text_format():
    s = parse_line("Roll: +12.34 | Pitch: -5.6")
    assert isinstance(s, Sample) and s.roll == 12.34 and s.pitch == -5.6
    assert parse_line("roll=1.5 pitch=2") is not None


def test_parse_events():
    assert isinstance(parse_line('{"pong":3,"t":10}'), Event)
    e = parse_line('{"err":"mpu_read","count":2}')
    assert e.kind == "err"
    assert parse_line('{"status":"ready","who":"0x68"}').kind == "status"


# ---------------- parse_line: invalid must not crash ----------------
@pytest.mark.parametrize("line", [
    "", "   ", "\x00\xff\xfe", b"\xff\xfe\x00garbage", "{", '{"roll":12.5,"pitch":',
    '{"roll":12.5}', '{"pitch":3}', "[1,2,3]", "42", "null", '{"roll":"abc","pitch":1}',
    '{"roll":NaN,"pitch":0}', '{"roll":Infinity,"pitch":0}', '{"roll":1e999,"pitch":0}',
    '{"roll":500,"pitch":0}', '{"roll":0,"pitch":120}', '{"roll":true,"pitch":false}',
    '{"roll":null,"pitch":null}', "Roll: abc | Pitch: 1", "Roll: 10", "random text",
    '{"a":' * 5000, "x" * 2000, None, 123,
])
def test_parse_invalid_returns_none(line):
    assert parse_line(line) is None


def test_bad_seq_type_ignored_but_sample_kept():
    s = parse_line('{"seq":"x","t":true,"roll":1,"pitch":2}')
    assert s.seq is None and s.t_ms is None and s.roll == 1


# ---------------- firmware contract ----------------
def _firmware_formats():
    src = open(FIRMWARE, encoding="utf-8").read()
    # concatenate adjacent C string literals inside snprintf(..., "fmt", ...)
    fmts = []
    for m in re.finditer(r'snprintf\(\s*line\s*,\s*sizeof\(line\)\s*,\s*((?:"(?:[^"\\]|\\.)*"\s*)+)', src):
        lits = re.findall(r'"((?:[^"\\]|\\.)*)"', m.group(1))
        fmts.append("".join(lits).replace('\\"', '"'))
    return fmts


def test_firmware_sample_format_parses():
    """Render the firmware's printf format in Python and parse it (Firmware -> Serial contract)."""
    fmt = next(f for f in _firmware_formats() if '"roll"' in f)
    fmt = fmt.replace("%lu", "%d")
    line = fmt % (12, 3456, -179.99, 45.5, 1.0, -2.0, 0.5, 2.3, 0.01, 0.7, 0.71, 1.0)
    s = parse_line(line)
    assert isinstance(s, Sample)
    assert s.roll == -179.99 and s.pitch == 45.5 and s.seq == 12 and s.gyro == 2.3


def test_firmware_status_and_pong_formats_parse():
    fmts = _firmware_formats()
    status = next(f for f in fmts if '"status"' in f).replace("%02X", "%02X")
    assert parse_line(status % ("ready", 0x68, 0.1, -0.2, 0.3, 1)).kind == "status"
    pong = next(f for f in fmts if '"pong"' in f).replace("%ld", "%d").replace("%lu", "%d")
    assert parse_line(pong % (5, 100)).data["pong"] == 5


def test_firmware_line_fits_serial_bandwidth():
    """Worst-case sample line at 50 Hz must use < 80% of 115200 baud (11520 B/s)."""
    fmt = next(f for f in _firmware_formats() if '"roll"' in f).replace("%lu", "%d")
    line = fmt % (4294967295, 4294967295, -179.99, -89.99, -250.0, -250.0, -250.0, 433.0,
                  -1.999, -1.999, -1.999, 3.464) + "\r\n"
    assert len(line) * 50 < 0.8 * 11520


# ---------------- port detection ----------------
def test_find_port_prefers_usb_uart_and_skips_bluetooth():
    ports = [("COM4", "Standard Serial over Bluetooth link (COM4)", None),
             ("COM5", "Standard Serial over Bluetooth link (COM5)", None),
             ("COM7", "Silicon Labs CP210x USB to UART Bridge (COM7)", 0x10C4)]
    assert find_esp32_port(ports) == "COM7"
    assert find_esp32_port(ports[:2]) is None
    assert find_esp32_port([("COM9", "USB-SERIAL CH340 (COM9)", 0x1A86)]) == "COM9"


# ---------------- integration: Serial -> Python (real pyserial loop://) ----------------
def _drain(q, until, timeout=3.0):
    msgs = []
    end = time.time() + timeout
    while time.time() < end:
        try:
            msgs.append(q.get(timeout=0.05))
        except queue.Empty:
            pass
        if until(msgs):
            break
    return msgs


def test_reader_over_pyserial_loopback():
    loop = serial.serial_for_url("loop://", timeout=0.1)
    q = queue.Queue()
    r = SerialReader(q, port="loop://", reconnect=False, opener=lambda p, b: loop, ping_every=0)
    r.start()
    time.sleep(0.2)
    payload = (b'{"seq":1,"roll":10.0,"pitch":-5.0}\n'
               b'garbage line\n'
               b'{"seq":2,"roll":11.0,"pi'           # split across writes
               )
    loop.write(payload)
    time.sleep(0.05)
    loop.write(b'tch":-4.0}\n{"roll":NaN,"pitch":0}\nRoll: 1.0 | Pitch: 2.0\n')
    msgs = _drain(q, lambda m: sum(1 for k in m if k[0] == "sample") >= 3)
    r.stop()
    r.join(2)
    samples = [m[1] for m in msgs if m[0] == "sample"]
    assert [(s.roll, s.pitch) for s in samples] == [(10.0, -5.0), (11.0, -4.0), (1.0, 2.0)]
    assert r.stats["invalid"] == 2
    assert any(m[0] == "state" and m[1] == STREAMING for m in msgs)
    assert not r.is_alive()


class FlakyPort:
    """Fake serial port: delivers lines, then raises like an unplugged USB device."""

    def __init__(self, lines, fail_after):
        self.data = b"".join(lines)
        self.fail_after = fail_after
        self.reads = 0
        self.written = b""

    @property
    def in_waiting(self):
        return len(self.data)

    def read(self, n):
        self.reads += 1
        if not self.data:
            if self.reads > self.fail_after:
                raise serial.SerialException("ClearCommError failed (device unplugged)")
            time.sleep(0.01)
            return b""
        chunk, self.data = self.data[:n], self.data[n:]
        return chunk

    def write(self, b):
        self.written += b

    def reset_input_buffer(self):
        pass

    def close(self):
        pass


def test_reader_reconnects_after_usb_unplug():
    attempts = []

    def opener(port, baud):
        attempts.append(port)
        if len(attempts) == 1:
            return FlakyPort([b'{"roll":1,"pitch":1}\n'], fail_after=3)
        if len(attempts) == 2:
            raise serial.SerialException("could not open port 'COM7': FileNotFoundError")
        return FlakyPort([b'{"roll":2,"pitch":2}\n'] * 3, fail_after=10_000)

    q = queue.Queue()
    r = SerialReader(q, port="COM7", opener=opener, retry_delay=0.05, ping_every=0)
    r.start()
    msgs = _drain(q, lambda m: any(k[0] == "sample" and k[1].roll == 2 for k in m), timeout=5)
    r.stop()
    r.join(2)
    states = [m[1] for m in msgs if m[0] == "state"]
    assert DISCONNECTED in states and states.index(DISCONNECTED) < len(states) - 1
    assert any(m[0] == "sample" and m[1].roll == 2 for m in msgs)
    assert len(attempts) >= 3 and r.stats["reconnects"] >= 2


def test_reader_permission_denied_message():
    def opener(port, baud):
        raise serial.SerialException("could not open port 'COM7': PermissionError(13, 'Access is denied.')")
    q = queue.Queue()
    r = SerialReader(q, port="COM7", opener=opener, reconnect=False)
    r.start()
    r.join(2)
    details = [m[2] for m in list(q.queue) if m[0] == "state"]
    assert any("Serial Monitor" in d for d in details)


def test_reader_ping_pong_latency():
    loop = serial.serial_for_url("loop://", timeout=0.1)

    class Echo:
        """Acts like firmware: answers 'p<id>' with a pong and streams samples."""
        in_waiting = 0

        def read(self, n):
            data = loop.read(loop.in_waiting or 1)
            out = b""
            for tok in data.split(b"\n"):
                if tok.startswith(b"p"):
                    out += b'{"pong":%s,"t":1}\n' % tok[1:]
            return b'{"roll":0,"pitch":0}\n' + out

        def write(self, b):
            loop.write(b)

        def reset_input_buffer(self):
            pass

        def close(self):
            pass

    q = queue.Queue()
    r = SerialReader(q, port="X", opener=lambda p, b: Echo(), reconnect=False, ping_every=0.05)
    r.start()
    msgs = _drain(q, lambda m: any(k[0] == "latency" for k in m))
    r.stop()
    r.join(2)
    lat = [m[1] for m in msgs if m[0] == "latency"]
    assert lat and 0 <= lat[0] < 1000
