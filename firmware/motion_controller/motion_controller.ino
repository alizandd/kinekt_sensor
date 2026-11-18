/*
  Milo Motion Controller — ESP32 + MPU6050 -> USB Serial (JSON Lines)
  -------------------------------------------------------------------
  Board  : ESP32 Dev Module (Arduino-ESP32 core 2.x or 3.x)
  Sensor : MPU6050 on I2C   SDA=GPIO21  SCL=GPIO22  VCC=3V3  GND=GND
  Serial : 115200 baud, one JSON object per line, ~50 lines/s
  Links: USB serial + Bluetooth LE + Wi-Fi hotspot "Milo-Motion" (UDP 4210 + web page), all at once.
  Web panel (any TV/phone browser): join Wi-Fi "Milo-Motion" (password milo-motion), open http://192.168.4.1
    GET /          the games page (gzipped, built into the firmware)
    GET /events    Server-Sent Events, 50 Hz:  data: seq,t_ms,roll,pitch,gx,gy,gz,ax,ay,az
                   event: status  data: <status>,<who>,<still>,<sensor ok>   |  event: err  data: <count>
    GET /cmd?c=X   X = p<id> (reply "pong <id>"), c (gyro calibration), i (status)
  No external libraries (Wire.h + the core's built-in BLE/WiFi). Needs the "Huge APP" partition.

  Output lines:
    {"seq":12,"t":4567,"roll":12.50,"pitch":-8.20,"gx":0.12,"gy":-0.30,"gz":0.05,
     "gyro":0.33,"ax":0.010,"ay":0.215,"az":0.976,"accel":1.000}
    {"status":"ready","who":"0x68","gbias":[-1.20,0.80,0.10],"still":1}
    {"err":"mpu_read","count":5}
    {"pong":42,"t":4567}

  Commands (send over serial, end with newline):
    p<id>  -> ping, replies {"pong":<id>,"t":<ms>}  (used for latency test)
    c      -> re-calibrate gyro bias (keep the sensor still)
    i      -> print info/status line

  Roll/Pitch use a complementary filter: the gyro gives smooth short-term
  angle changes and the accelerometer pulls the angle back to gravity, so
  gyro drift cannot accumulate. Roll is wrapped to [-180, 180).

  Bluetooth LE (for the Android TV app; USB serial keeps working in parallel)
  --------------------------------------------------------------------------
  Name "Milo-Motion", custom GATT service (no pairing needed):
    SERVICE  4d494c4f-0000-4a0b-9c1e-6d696c6f6d6f
    DATA     4d494c4f-0001-...  notify, 19 bytes little-endian, 50 Hz:
             u16 seq | i16 roll*100 | i16 pitch*100 | i16 ax mg | i16 ay mg | u8 flags(bit0=sensor ok)
             | i16 gx*10 | i16 gy*10 | i16 gz*10 | i16 az mg
             (gyro: bias-corrected deg/s; accel: g*1000, range +-8 g; all in sensor frame)
    CMD      4d494c4f-0002-...  write: "p<id>" ping, "c" gyro calibration, "i" info
    EVENT    4d494c4f-0003-...  notify: [0x01,u32 id] pong | [0x02,who,still,ok] status | [0x03,u8 count] read error
*/

#include <Wire.h>
#include <math.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLE2902.h>
#include <WiFi.h>
#include <WiFiUdp.h>
#include <lwip/sockets.h>
#include "web_page.h"   // the web panel, gzipped; generated from web/index.html by tools/make_web_header.py

// ---------- Configuration ----------
static const int      PIN_SDA     = 21;
static const int      PIN_SCL     = 22;
static const int      LED_PIN     = 2;        // on-board LED on most ESP32 Dev boards
static const uint32_t BAUD        = 115200;
static const uint32_t I2C_HZ      = 400000;
static const uint8_t  MPU_ADDR    = 0x68;     // AD0 low. Use 0x69 if AD0 is tied to 3V3
static const uint32_t SAMPLE_US   = 10000;    // 100 Hz sensor update
static const uint8_t  OUTPUT_DIV  = 2;        // 100 / 2 = 50 Hz serial output
static const float    CF_ALPHA    = 0.98f;    // complementary filter gyro weight
static const int      CAL_SAMPLES = 300;
static const int      MAX_FAILS   = 5;        // consecutive read failures before re-init

// ---------- MPU6050 registers ----------
static const uint8_t REG_SMPLRT_DIV   = 0x19;
static const uint8_t REG_CONFIG       = 0x1A;
static const uint8_t REG_GYRO_CONFIG  = 0x1B;
static const uint8_t REG_ACCEL_CONFIG = 0x1C;
static const uint8_t REG_ACCEL_XOUT_H = 0x3B;
static const uint8_t REG_PWR_MGMT_1   = 0x6B;
static const uint8_t REG_WHO_AM_I     = 0x75;

static const float ACC_LSB_PER_G   = 4096.0f;   // +-8 g (punches/shakes exceed 2 g)
static const float GYRO_LSB_PER_DPS = 131.0f;   // +-250 deg/s
static const float RAD2DEG = 57.29577951f;

// ---------- State ----------
static bool     mpuOk = false;
static uint8_t  whoAmI = 0;
static float    gBias[3] = {0, 0, 0};
static bool     calStill = false;
static float    roll = 0, pitch = 0;
static bool     anglesInit = false;
static uint32_t lastSampleUs = 0;
static uint32_t seqNo = 0;
static uint8_t  outCounter = 0;
static int      failCount = 0;
static uint32_t lastReinitMs = 0;
static char     cmdBuf[24];
static uint8_t  cmdLen = 0;

struct Imu { float ax, ay, az, gx, gy, gz; };

// ---------- Bluetooth LE ----------
#define BLE_NAME      "Milo-Motion"
#define UUID_SERVICE  "4d494c4f-0000-4a0b-9c1e-6d696c6f6d6f"
#define UUID_DATA     "4d494c4f-0001-4a0b-9c1e-6d696c6f6d6f"
#define UUID_CMD      "4d494c4f-0002-4a0b-9c1e-6d696c6f6d6f"
#define UUID_EVENT    "4d494c4f-0003-4a0b-9c1e-6d696c6f6d6f"

static BLECharacteristic *bleData = nullptr;
static BLECharacteristic *bleEvent = nullptr;
static volatile bool bleConnected = false;
static volatile bool bleRestartAdv = false;
static portMUX_TYPE bleMux = portMUX_INITIALIZER_UNLOCKED;
static char bleCmd[24];             // written by the BLE task, consumed in loop()
static volatile bool bleCmdReady = false;

class MiloServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer *s, esp_ble_gatts_cb_param_t *param) override {
    bleConnected = true;
    // 7.5-15 ms interval, no slave latency, 1 s supervision timeout (units: 1.25 ms / 10 ms).
    // Short timeout => the TV notices a power-cut quickly and can reconnect after reboot.
    s->updateConnParams(param->connect.remote_bda, 6, 12, 0, 100);
  }
  void onDisconnect(BLEServer *) override { bleConnected = false; bleRestartAdv = true; }
};

class MiloCmdCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic *c) override {
    size_t n = c->getLength();
    if (n == 0 || bleCmdReady) return;           // previous command not handled yet: drop
    if (n > sizeof(bleCmd) - 1) n = sizeof(bleCmd) - 1;
    portENTER_CRITICAL(&bleMux);
    memcpy(bleCmd, c->getData(), n);
    bleCmd[n] = '\0';
    bleCmdReady = true;
    portEXIT_CRITICAL(&bleMux);
  }
};

static void bleInit() {
  BLEDevice::init(BLE_NAME);
  BLEServer *server = BLEDevice::createServer();
  server->setCallbacks(new MiloServerCallbacks());
  BLEService *svc = server->createService(UUID_SERVICE);
  bleData = svc->createCharacteristic(UUID_DATA, BLECharacteristic::PROPERTY_NOTIFY);
  bleData->addDescriptor(new BLE2902());
  bleEvent = svc->createCharacteristic(UUID_EVENT, BLECharacteristic::PROPERTY_NOTIFY);
  bleEvent->addDescriptor(new BLE2902());
  BLECharacteristic *cmd = svc->createCharacteristic(
      UUID_CMD, BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_WRITE_NR);
  cmd->setCallbacks(new MiloCmdCallbacks());
  svc->start();

  // 128-bit UUID + name do not fit in one 31-byte packet: name goes in the scan response.
  BLEAdvertising *adv = BLEDevice::getAdvertising();
  BLEAdvertisementData advData;
  advData.setFlags(0x06);  // LE general discoverable, BR/EDR not supported
  advData.setCompleteServices(BLEUUID(UUID_SERVICE));
  BLEAdvertisementData scanData;
  scanData.setName(BLE_NAME);
  adv->setAdvertisementData(advData);
  adv->setScanResponseData(scanData);
  adv->setMinInterval(0x20);  // 20 ms: fast discovery
  adv->setMaxInterval(0x40);
  BLEDevice::startAdvertising();
}

// ---------- Wi-Fi hotspot + UDP (fallback when the TV has no Bluetooth) ----------
// The sensor is its own access point; no router needed. The app sends "h" (hello) every second
// to 192.168.4.1:4210; the sensor then streams to that address. Datagrams: 'D' + 19-byte DATA
// packet, 'E' + EVENT packet (same binary formats as BLE). Commands: "h", "p<id>", "c", "i".
#define WIFI_SSID   "Milo-Motion"
#define WIFI_PASS   "milo-motion"
static const uint16_t UDP_PORT = 4210;
static WiFiUDP udp;
static WiFiServer http(80);      // web panel (see "Web panel" below)
static IPAddress udpClient;
static uint16_t udpClientPort = 0;
static uint32_t udpLastHello = 0;

static bool udpActive() { return udpClientPort != 0 && millis() - udpLastHello < 3000; }

static void udpSend(char kind, const uint8_t *b, size_t n) {
  if (!udpActive()) return;
  udp.beginPacket(udpClient, udpClientPort);
  udp.write((uint8_t)kind);
  udp.write(b, n);
  udp.endPacket();
}

static void wifiInit() {
  WiFi.mode(WIFI_AP);
  WiFi.softAP(WIFI_SSID, WIFI_PASS, 6, 0, 4);   // channel 6, visible, max 4 clients (TV app, web TVs, phone)
  udp.begin(UDP_PORT);
  http.begin();
}

static void blePutI16(uint8_t *p, float v) {
  long x = lroundf(v);
  if (x > 32767) x = 32767;
  if (x < -32768) x = -32768;
  int16_t s = (int16_t)x;
  p[0] = (uint8_t)(s & 0xFF);
  p[1] = (uint8_t)((s >> 8) & 0xFF);
}

static void bleNotifyData(uint16_t seq, float r, float p, bool ok,
                          float gx, float gy, float gz, float ax, float ay, float az) {
  bool toBle = bleConnected && bleData;
  if (!toBle && !udpActive()) return;
  uint8_t b[19];   // must stay <= 20 bytes (default BLE MTU payload)
  b[0] = seq & 0xFF;
  b[1] = seq >> 8;
  blePutI16(b + 2, r * 100.0f);
  blePutI16(b + 4, p * 100.0f);
  blePutI16(b + 6, ax * 1000.0f);   // mg
  blePutI16(b + 8, ay * 1000.0f);
  b[10] = ok ? 1 : 0;
  blePutI16(b + 11, gx * 10.0f);
  blePutI16(b + 13, gy * 10.0f);
  blePutI16(b + 15, gz * 10.0f);
  blePutI16(b + 17, az * 1000.0f);
  if (toBle) {
    bleData->setValue(b, sizeof(b));
    bleData->notify();
  }
  udpSend('D', b, sizeof(b));
}

static void bleNotifyEvent(const uint8_t *b, size_t n) {   // events go to BLE and UDP clients
  udpSend('E', b, n);
  if (!bleConnected || !bleEvent) return;
  bleEvent->setValue((uint8_t *)b, n);
  bleEvent->notify();
}

static void bleSendPong(uint32_t id) {
  uint8_t b[5] = {0x01, (uint8_t)id, (uint8_t)(id >> 8), (uint8_t)(id >> 16), (uint8_t)(id >> 24)};
  bleNotifyEvent(b, sizeof(b));
}

static void handleCommand(const char *cmd, bool fromBle);

static void blePoll() {
  if (bleRestartAdv) {        // after a disconnect, advertise again so the TV can reconnect
    bleRestartAdv = false;
    delay(50);
    BLEDevice::startAdvertising();
  }
  if (bleCmdReady) {
    char local[sizeof(bleCmd)];
    portENTER_CRITICAL(&bleMux);
    memcpy(local, bleCmd, sizeof(local));
    bleCmdReady = false;
    portEXIT_CRITICAL(&bleMux);
    handleCommand(local, true);
  }
}

static void udpPoll() {
  for (int guard = 0; guard < 4; guard++) {
    int n = udp.parsePacket();
    if (n <= 0) return;
    char buf[24];
    int len = udp.read((uint8_t *)buf, sizeof(buf) - 1);
    if (len <= 0) continue;
    buf[len] = '\0';
    udpClient = udp.remoteIP();
    udpClientPort = udp.remotePort();
    udpLastHello = millis();
    if (buf[0] != 'h') handleCommand(buf, true);   // binary pong/status, like BLE
  }
}

// ---------- Web panel: HTTP page + live stream (Server-Sent Events) ----------
// For TVs without the Android app: the browser joins the hotspot and opens http://192.168.4.1.
// Tiny hand-written HTTP server (no libraries). Stream writes are non-blocking (MSG_DONTWAIT):
// a slow or vanished browser can never stall the 100 Hz sensor loop.
static const int SSE_MAX = 3;
static WiFiClient sse[SSE_MAX];
static uint8_t sseMiss[SSE_MAX];
static uint32_t sseLastKeepAlive = 0;

static bool sseAny() {
  for (int i = 0; i < SSE_MAX; i++) if (sse[i]) return true;
  return false;
}

static void sseBroadcast(const char *msg) {          // msg = complete SSE message ("data: ...\n\n")
  size_t n = strlen(msg);
  for (int i = 0; i < SSE_MAX; i++) {
    if (!sse[i]) continue;
    int fd = sse[i].fd();
    int r = fd >= 0 ? lwip_send(fd, msg, n, MSG_DONTWAIT) : -1;
    if (r == (int)n) { sseMiss[i] = 0; continue; }
    if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK) && ++sseMiss[i] < 100) continue;   // busy: skip this one
    sse[i].stop();                                    // gone, or stuck for 2 s: the page reconnects by itself
    sseMiss[i] = 0;
  }
}

static void sseStatus(const char *status) {
  if (!sseAny()) return;
  char m[96];
  snprintf(m, sizeof(m), "event: status\ndata: %s,0x%02X,%d,%d\n\n", status, whoAmI, calStill ? 1 : 0, mpuOk ? 1 : 0);
  sseBroadcast(m);
}

static void httpHead(WiFiClient &c, const char *status, const char *type, size_t len, bool gz) {
  char h[256];
  snprintf(h, sizeof(h),
           "HTTP/1.1 %s\r\nContent-Type: %s\r\n%sContent-Length: %u\r\nCache-Control: no-cache\r\n"
           "Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n",
           status, type, gz ? "Content-Encoding: gzip\r\n" : "", (unsigned)len);
  c.write((const uint8_t *)h, strlen(h));
}

static void httpText(WiFiClient &c, const char *status, const char *body) {
  httpHead(c, status, "text/plain", strlen(body), false);
  c.write((const uint8_t *)body, strlen(body));
}

static void calibrateGyro();

static void httpPoll() {
  if (millis() - sseLastKeepAlive >= 2000) {          // keeps idle streams alive and finds dead ones
    sseLastKeepAlive = millis();
    if (sseAny()) sseBroadcast(":\n\n");
  }
  WiFiClient c = http.available();
  if (!c) return;
  // read the request line, then drain the headers (closing with unread data would reset the connection)
  char req[160];
  size_t n = 0;
  bool lineDone = false, blank = false;
  int lineLen = 0;
  uint32_t t0 = millis();
  while (millis() - t0 < 400 && !blank) {
    int ch = c.read();
    if (ch < 0) {
      if (!c.connected()) break;
      delay(1);
      continue;
    }
    if (!lineDone) {
      if (ch == '\n') lineDone = true;
      else if (ch != '\r' && n < sizeof(req) - 1) req[n++] = (char)ch;
    } else if (ch == '\n') {
      if (lineLen == 0) blank = true;
      lineLen = 0;
    } else if (ch != '\r') {
      lineLen++;
    }
  }
  req[n] = '\0';
  char *path = strchr(req, ' ');
  if (!path) { c.stop(); return; }
  path++;
  char *sp = strchr(path, ' ');
  if (sp) *sp = '\0';

  if (strcmp(path, "/") == 0 || strncmp(path, "/index", 6) == 0) {
    httpHead(c, "200 OK", "text/html; charset=utf-8", WEB_PAGE_GZ_LEN, true);
    for (size_t off = 0; off < WEB_PAGE_GZ_LEN; off += 1024) {
      size_t k = WEB_PAGE_GZ_LEN - off < 1024 ? WEB_PAGE_GZ_LEN - off : 1024;
      c.write(WEB_PAGE_GZ + off, k);
    }
    c.stop();
  } else if (strncmp(path, "/events", 7) == 0) {
    int slot = -1;
    for (int i = 0; i < SSE_MAX; i++) if (!sse[i]) { slot = i; break; }
    if (slot < 0) { sse[0].stop(); slot = 0; }        // all busy: the oldest page gives way
    const char *h = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\n"
                    "Access-Control-Allow-Origin: *\r\nConnection: keep-alive\r\n\r\nretry: 1000\n\n";
    c.write((const uint8_t *)h, strlen(h));
    c.setNoDelay(true);
    sse[slot] = c;
    sseMiss[slot] = 0;
    sseStatus(mpuOk ? "ready" : "no_sensor");
  } else if (strncmp(path, "/cmd?c=", 7) == 0) {
    const char *cmd = path + 7;
    if (cmd[0] == 'p') {
      char body[32];
      snprintf(body, sizeof(body), "pong %ld", atol(cmd + 1));
      httpText(c, "200 OK", body);
      c.stop();
    } else if (cmd[0] == 'c') {
      httpText(c, "200 OK", "calibrating");
      c.stop();
      if (mpuOk) calibrateGyro();
    } else {
      httpText(c, "200 OK", mpuOk ? "ready" : "no_sensor");
      c.stop();
      sseStatus(mpuOk ? "ready" : "no_sensor");
    }
  } else {                                            // anything else (captive-portal probes...): go to the page
    const char *h = "HTTP/1.1 302 Found\r\nLocation: http://192.168.4.1/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
    c.write((const uint8_t *)h, strlen(h));
    c.stop();
  }
}

static float wrap180(float a) {
  while (a >= 180.0f) a -= 360.0f;
  while (a < -180.0f) a += 360.0f;
  return a;
}

static bool writeReg(uint8_t reg, uint8_t val) {
  Wire.beginTransmission(MPU_ADDR);
  Wire.write(reg);
  Wire.write(val);
  return Wire.endTransmission() == 0;
}

static bool readRegs(uint8_t reg, uint8_t *buf, size_t n) {
  Wire.beginTransmission(MPU_ADDR);
  Wire.write(reg);
  if (Wire.endTransmission(false) != 0) return false;
  if (Wire.requestFrom((uint16_t)MPU_ADDR, (size_t)n, true) != n) return false;
  for (size_t i = 0; i < n; i++) buf[i] = (uint8_t)Wire.read();
  return true;
}

static bool readImuRaw(Imu &m) {
  uint8_t b[14];
  if (!readRegs(REG_ACCEL_XOUT_H, b, sizeof(b))) return false;
  int16_t ax = (int16_t)((b[0] << 8) | b[1]);
  int16_t ay = (int16_t)((b[2] << 8) | b[3]);
  int16_t az = (int16_t)((b[4] << 8) | b[5]);
  // b[6], b[7] = temperature (unused)
  int16_t gx = (int16_t)((b[8] << 8) | b[9]);
  int16_t gy = (int16_t)((b[10] << 8) | b[11]);
  int16_t gz = (int16_t)((b[12] << 8) | b[13]);
  m.ax = ax / ACC_LSB_PER_G;
  m.ay = ay / ACC_LSB_PER_G;
  m.az = az / ACC_LSB_PER_G;
  m.gx = gx / GYRO_LSB_PER_DPS;
  m.gy = gy / GYRO_LSB_PER_DPS;
  m.gz = gz / GYRO_LSB_PER_DPS;
  // All-zero frame usually means the sensor is unpowered / bus stuck.
  if (ax == 0 && ay == 0 && az == 0 && gx == 0 && gy == 0 && gz == 0) return false;
  return true;
}

static bool mpuInit() {
  Wire.end();
  Wire.begin(PIN_SDA, PIN_SCL, I2C_HZ);
  Wire.setTimeOut(20);
  delay(10);
  uint8_t who = 0;
  if (!readRegs(REG_WHO_AM_I, &who, 1)) { whoAmI = 0; return false; }
  whoAmI = who;
  if (!writeReg(REG_PWR_MGMT_1, 0x80)) return false;   // device reset
  delay(100);
  if (!writeReg(REG_PWR_MGMT_1, 0x01)) return false;   // wake, clock = PLL gyro X
  delay(10);
  if (!writeReg(REG_SMPLRT_DIV, 0x00)) return false;
  if (!writeReg(REG_CONFIG, 0x03)) return false;       // DLPF ~44 Hz
  if (!writeReg(REG_GYRO_CONFIG, 0x00)) return false;  // +-250 dps
  if (!writeReg(REG_ACCEL_CONFIG, 0x10)) return false; // +-8 g
  delay(20);
  Imu m;
  return readImuRaw(m);
}

static void printStatus(const char *status) {
  char line[160];
  snprintf(line, sizeof(line),
           "{\"status\":\"%s\",\"who\":\"0x%02X\",\"gbias\":[%.2f,%.2f,%.2f],\"still\":%d}",
           status, whoAmI, gBias[0], gBias[1], gBias[2], calStill ? 1 : 0);
  Serial.println(line);
  uint8_t ev[4] = {0x02, whoAmI, (uint8_t)(calStill ? 1 : 0), (uint8_t)(mpuOk ? 1 : 0)};
  bleNotifyEvent(ev, sizeof(ev));
  sseStatus(status);
}

// Average gyro readings while still. Retries if motion is detected.
static void calibrateGyro() {
  Serial.println("{\"status\":\"calibrating\",\"hint\":\"keep sensor still\"}");
  calStill = false;
  for (int attempt = 0; attempt < 3; attempt++) {
    double sum[3] = {0, 0, 0}, sq[3] = {0, 0, 0};
    int n = 0;
    for (int i = 0; i < CAL_SAMPLES; i++) {
      Imu m;
      if (readImuRaw(m)) {
        float g[3] = {m.gx, m.gy, m.gz};
        for (int k = 0; k < 3; k++) { sum[k] += g[k]; sq[k] += g[k] * g[k]; }
        n++;
      }
      delay(3);
    }
    if (n < CAL_SAMPLES / 2) break;   // sensor problem; keep previous bias
    float maxStd = 0;
    for (int k = 0; k < 3; k++) {
      double mean = sum[k] / n;
      double var = sq[k] / n - mean * mean;
      float sd = var > 0 ? sqrt(var) : 0;
      if (sd > maxStd) maxStd = sd;
      gBias[k] = (float)mean;
    }
    if (maxStd < 1.0f) { calStill = true; break; }   // < 1 deg/s noise => still
  }
  anglesInit = false;   // re-seed angles from accelerometer
  printStatus("ready");
}

static void handleCommand(const char *cmd, bool fromBle) {
  if (cmd[0] == 'p') {
    long id = atol(cmd + 1);
    if (fromBle) {
      bleSendPong((uint32_t)id);
      return;
    }
    char line[64];
    snprintf(line, sizeof(line), "{\"pong\":%ld,\"t\":%lu}", id, (unsigned long)millis());
    Serial.println(line);
  } else if (cmd[0] == 'c') {
    if (mpuOk) calibrateGyro();
  } else if (cmd[0] == 'i') {
    printStatus(mpuOk ? "ready" : "no_sensor");
  }
}

static void pollSerialCommands() {
  while (Serial.available() > 0) {
    char ch = (char)Serial.read();
    if (ch == '\n' || ch == '\r') {
      if (cmdLen > 0) {
        cmdBuf[cmdLen] = '\0';
        handleCommand(cmdBuf, false);
        cmdLen = 0;
      }
    } else if (cmdLen < sizeof(cmdBuf) - 1) {
      cmdBuf[cmdLen++] = ch;
    } else {
      cmdLen = 0;  // overflow: drop the garbage line
    }
  }
}

void setup() {
  pinMode(LED_PIN, OUTPUT);
  digitalWrite(LED_PIN, LOW);
  Serial.begin(BAUD);
  delay(200);
  Serial.println("{\"status\":\"boot\",\"fw\":\"milo-motion-1.2-web\"}");
  bleInit();
  wifiInit();
  mpuOk = mpuInit();
  if (mpuOk) {
    calibrateGyro();
  } else {
    Serial.println("{\"err\":\"mpu_init\",\"hint\":\"check SDA=21 SCL=22 VCC=3V3 GND\"}");
  }
  lastSampleUs = micros();
  lastReinitMs = millis();
}

void loop() {
  pollSerialCommands();
  blePoll();
  udpPoll();
  httpPoll();

  if (!mpuOk) {
    // Try to recover once per second (loose wire, sensor re-plugged...).
    if (millis() - lastReinitMs >= 1000) {
      lastReinitMs = millis();
      mpuOk = mpuInit();
      if (mpuOk) {
        failCount = 0;
        calibrateGyro();
      } else {
        Serial.println("{\"err\":\"mpu_init\",\"hint\":\"check SDA=21 SCL=22 VCC=3V3 GND\"}");
        uint8_t ev[4] = {0x02, whoAmI, 0, 0};   // status: sensor not ok
        bleNotifyEvent(ev, sizeof(ev));
      }
      digitalWrite(LED_PIN, !digitalRead(LED_PIN));  // blink = sensor missing
    }
    return;
  }

  uint32_t nowUs = micros();
  if ((uint32_t)(nowUs - lastSampleUs) < SAMPLE_US) return;
  float dt = (nowUs - lastSampleUs) * 1e-6f;
  lastSampleUs = nowUs;
  if (dt > 0.1f) dt = 0.1f;

  Imu m;
  if (!readImuRaw(m)) {
    failCount++;
    char line[48];
    snprintf(line, sizeof(line), "{\"err\":\"mpu_read\",\"count\":%d}", failCount);
    Serial.println(line);
    uint8_t ev[2] = {0x03, (uint8_t)(failCount > 255 ? 255 : failCount)};
    bleNotifyEvent(ev, sizeof(ev));
    if (sseAny()) {
      char m[40];
      snprintf(m, sizeof(m), "event: err\ndata: %d\n\n", failCount);
      sseBroadcast(m);
    }
    if (failCount >= MAX_FAILS) {
      mpuOk = false;
      anglesInit = false;
      lastReinitMs = millis();
    }
    return;
  }
  failCount = 0;
  digitalWrite(LED_PIN, HIGH);  // solid LED = streaming

  float gx = m.gx - gBias[0];
  float gy = m.gy - gBias[1];
  float gz = m.gz - gBias[2];

  float accRoll  = atan2f(m.ay, m.az) * RAD2DEG;
  float accPitch = atan2f(-m.ax, sqrtf(m.ay * m.ay + m.az * m.az)) * RAD2DEG;

  if (!anglesInit) {
    roll = accRoll;
    pitch = accPitch;
    anglesInit = true;
  } else {
    float gyroRoll = roll + gx * dt;
    roll = wrap180(gyroRoll + (1.0f - CF_ALPHA) * wrap180(accRoll - gyroRoll));
    pitch = CF_ALPHA * (pitch + gy * dt) + (1.0f - CF_ALPHA) * accPitch;
    if (pitch > 90.0f) pitch = 90.0f;
    if (pitch < -90.0f) pitch = -90.0f;
  }

  if (++outCounter < OUTPUT_DIV) return;
  outCounter = 0;

  float gyroMag  = sqrtf(gx * gx + gy * gy + gz * gz);
  float accelMag = sqrtf(m.ax * m.ax + m.ay * m.ay + m.az * m.az);
  char line[200];
  snprintf(line, sizeof(line),
           "{\"seq\":%lu,\"t\":%lu,\"roll\":%.2f,\"pitch\":%.2f,\"gx\":%.2f,\"gy\":%.2f,\"gz\":%.2f,\"gyro\":%.2f,\"ax\":%.3f,\"ay\":%.3f,\"az\":%.3f,\"accel\":%.3f}",
           (unsigned long)seqNo++, (unsigned long)millis(), roll, pitch, gx, gy, gz, gyroMag,
           m.ax, m.ay, m.az, accelMag);
  Serial.println(line);
  bleNotifyData((uint16_t)(seqNo - 1), roll, pitch, true, gx, gy, gz, m.ax, m.ay, m.az);
  if (sseAny()) {
    char ev[128];
    snprintf(ev, sizeof(ev), "data: %lu,%lu,%.2f,%.2f,%.1f,%.1f,%.1f,%.3f,%.3f,%.3f\n\n",
             (unsigned long)(seqNo - 1), (unsigned long)millis(), roll, pitch, gx, gy, gz, m.ax, m.ay, m.az);
    sseBroadcast(ev);
  }
}
