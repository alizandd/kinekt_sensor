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

  Bluetooth LE: a HID controller for the TV (and the Milo web app)
  ----------------------------------------------------------------
  The sensor pairs with the TV as a standard BLE HID device (name "Milo"), so
  it IS a gamepad + mouse with no app on the TV. One pairing; the Milo web app
  reads it with navigator.getGamepads() / pointer events. Composite report map:
    Report ID 1  Mouse    : buttons(1 byte) + dx + dy + wheel (relative, i8)
    Report ID 2  Gamepad  : buttons(1 byte) + X + Y (absolute, i8 -127..127)
  Tilt (roll/pitch) drives the gamepad left stick; the air-mouse (gyro about
  the up/horizontal axes) drives the mouse. The maths that used to live in the
  Android app (MotionProcessor / AirMouse) now runs here, since the TV has no
  app. Just-Works bonding.

  The old custom GATT service is gone; the legacy Android app now uses the
  Wi-Fi hotspot (UDP 4210) below, which is unchanged. USB serial JSON also
  keeps working for debugging.
*/

#include <Wire.h>
#include <math.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEHIDDevice.h>
#include <HIDTypes.h>
#include <BLESecurity.h>
#include <WiFi.h>
#include <WiFiUdp.h>
#include <lwip/sockets.h>
#include "web_page.h"   // the web panel, gzipped; generated from web/index.html by tools/make_web_header.py

// ---------- Configuration ----------
#if CONFIG_IDF_TARGET_ESP32S3
static const int      PIN_SDA     = 41;       // ESP32-S3 test board (GPIO22 does not exist on S3)
static const int      PIN_SCL     = 42;
#else
static const int      PIN_SDA     = 21;       // classic ESP32 sensor
static const int      PIN_SCL     = 22;
#endif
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

// ---------- Bluetooth LE HID (gamepad + mouse) ----------
#define BLE_NAME "Milo"

// Composite HID report map: Report ID 1 = mouse, Report ID 2 = gamepad.
static const uint8_t HID_REPORT_MAP[] = {
  // ----- Mouse (Report ID 1): buttons + relative dx,dy,wheel -----
  0x05, 0x01,        // Usage Page (Generic Desktop)
  0x09, 0x02,        // Usage (Mouse)
  0xA1, 0x01,        // Collection (Application)
  0x85, 0x01,        //   Report ID (1)
  0x09, 0x01,        //   Usage (Pointer)
  0xA1, 0x00,        //   Collection (Physical)
  0x05, 0x09,        //     Usage Page (Buttons)
  0x19, 0x01,        //     Usage Minimum (1)
  0x29, 0x03,        //     Usage Maximum (3)
  0x15, 0x00,        //     Logical Minimum (0)
  0x25, 0x01,        //     Logical Maximum (1)
  0x95, 0x03,        //     Report Count (3)
  0x75, 0x01,        //     Report Size (1)
  0x81, 0x02,        //     Input (Data,Var,Abs) - 3 buttons
  0x95, 0x01,        //     Report Count (1)
  0x75, 0x05,        //     Report Size (5)
  0x81, 0x03,        //     Input (Const) - padding
  0x05, 0x01,        //     Usage Page (Generic Desktop)
  0x09, 0x30,        //     Usage (X)
  0x09, 0x31,        //     Usage (Y)
  0x09, 0x38,        //     Usage (Wheel)
  0x15, 0x81,        //     Logical Minimum (-127)
  0x25, 0x7F,        //     Logical Maximum (127)
  0x75, 0x08,        //     Report Size (8)
  0x95, 0x03,        //     Report Count (3)
  0x81, 0x06,        //     Input (Data,Var,Rel) - X,Y,Wheel
  0xC0,              //   End Collection
  0xC0,              // End Collection
  // ----- Gamepad (Report ID 2): 8 buttons + absolute X,Y -----
  0x05, 0x01,        // Usage Page (Generic Desktop)
  0x09, 0x05,        // Usage (Gamepad)
  0xA1, 0x01,        // Collection (Application)
  0x85, 0x02,        //   Report ID (2)
  0x05, 0x09,        //   Usage Page (Buttons)
  0x19, 0x01,        //   Usage Minimum (1)
  0x29, 0x08,        //   Usage Maximum (8)
  0x15, 0x00,        //   Logical Minimum (0)
  0x25, 0x01,        //   Logical Maximum (1)
  0x95, 0x08,        //   Report Count (8)
  0x75, 0x01,        //   Report Size (1)
  0x81, 0x02,        //   Input (Data,Var,Abs) - 8 buttons
  0x05, 0x01,        //   Usage Page (Generic Desktop)
  0x09, 0x30,        //   Usage (X)
  0x09, 0x31,        //   Usage (Y)
  0x15, 0x81,        //   Logical Minimum (-127)
  0x25, 0x7F,        //   Logical Maximum (127)
  0x75, 0x08,        //   Report Size (8)
  0x95, 0x02,        //   Report Count (2)
  0x81, 0x02,        //   Input (Data,Var,Abs) - X,Y
  0xC0,              // End Collection
  // ----- Consumer control (Report ID 3): one 16-bit usage = a TV remote key -----
  0x05, 0x0C,        // Usage Page (Consumer)
  0x09, 0x01,        // Usage (Consumer Control)
  0xA1, 0x01,        // Collection (Application)
  0x85, 0x03,        //   Report ID (3)
  0x15, 0x00,        //   Logical Minimum (0)
  0x26, 0xFF, 0x03,  //   Logical Maximum (0x3FF)
  0x19, 0x00,        //   Usage Minimum (0)
  0x2A, 0xFF, 0x03,  //   Usage Maximum (0x3FF)
  0x75, 0x10,        //   Report Size (16)
  0x95, 0x01,        //   Report Count (1)
  0x81, 0x00,        //   Input (Data,Array) - one usage code
  0xC0,              // End Collection
  // ----- Keyboard (Report ID 4): arrows + Enter + Backspace drive the TV UI -----
  0x05, 0x01,        // Usage Page (Generic Desktop)
  0x09, 0x06,        // Usage (Keyboard)
  0xA1, 0x01,        // Collection (Application)
  0x85, 0x04,        //   Report ID (4)
  0x05, 0x07,        //   Usage Page (Keyboard/Keypad)
  0x19, 0xE0,        //   Usage Minimum (Left Control)
  0x29, 0xE7,        //   Usage Maximum (Right GUI)
  0x15, 0x00,        //   Logical Minimum (0)
  0x25, 0x01,        //   Logical Maximum (1)
  0x75, 0x01,        //   Report Size (1)
  0x95, 0x08,        //   Report Count (8)
  0x81, 0x02,        //   Input (Data,Var,Abs) - modifier byte
  0x95, 0x01,        //   Report Count (1)
  0x75, 0x08,        //   Report Size (8)
  0x81, 0x03,        //   Input (Const) - reserved byte
  0x95, 0x06,        //   Report Count (6)
  0x75, 0x08,        //   Report Size (8)
  0x15, 0x00,        //   Logical Minimum (0)
  0x25, 0x65,        //   Logical Maximum (101)
  0x05, 0x07,        //   Usage Page (Keyboard/Keypad)
  0x19, 0x00,        //   Usage Minimum (0)
  0x29, 0x65,        //   Usage Maximum (101)
  0x81, 0x00,        //   Input (Data,Array) - up to 6 keys
  0xC0               // End Collection
};

// Keyboard usages the TV UI reacts to.
enum {
  KEY_RIGHT = 0x4F, KEY_LEFT = 0x50, KEY_DOWN = 0x51, KEY_UP = 0x52,
  KEY_ENTER = 0x28, KEY_BACKSPACE = 0x2A, KEY_ESC = 0x29,
};

// TV remote keys (HID Consumer usages), as commercial BLE TV remotes send them.
enum {
  RC_NONE  = 0x000,
  RC_OK    = 0x041,  // Menu Pick (center/OK)
  RC_UP    = 0x042,  // Menu Up
  RC_DOWN  = 0x043,  // Menu Down
  RC_LEFT  = 0x044,  // Menu Left
  RC_RIGHT = 0x045,  // Menu Right
  RC_HOME  = 0x223,  // AC Home
  RC_BACK  = 0x224,  // AC Back
  RC_VOLUP = 0x0E9,  // Volume Increment
  RC_VOLDN = 0x0EA,  // Volume Decrement
};

static BLEHIDDevice   *hidDev   = nullptr;
static BLECharacteristic *hidMouse = nullptr;   // input report ID 1
static BLECharacteristic *hidPad   = nullptr;   // input report ID 2
static BLECharacteristic *hidCons  = nullptr;   // input report ID 3 (consumer / remote)
static BLECharacteristic *hidKbd   = nullptr;   // input report ID 4 (keyboard)
static volatile bool bleConnected = false;
static volatile bool bleRestartAdv = false;

class MiloServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer *s, esp_ble_gatts_cb_param_t *param) override {
    bleConnected = true;
    // 7.5-15 ms interval, no latency, 1 s supervision timeout (units 1.25 ms / 10 ms):
    // snappy input, and the TV notices a power-cut quickly and reconnects after reboot.
    s->updateConnParams(param->connect.remote_bda, 6, 12, 0, 100);
  }
  void onDisconnect(BLEServer *) override { bleConnected = false; bleRestartAdv = true; }
};

static void bleInit() {
  BLEDevice::init(BLE_NAME);
  BLEServer *server = BLEDevice::createServer();
  server->setCallbacks(new MiloServerCallbacks());

  hidDev = new BLEHIDDevice(server);
  hidMouse = hidDev->inputReport(1);
  hidPad   = hidDev->inputReport(2);
  hidCons  = hidDev->inputReport(3);
  hidKbd   = hidDev->inputReport(4);
  hidDev->manufacturer()->setValue("Milo");
  hidDev->pnp(0x02, 0xE502, 0xA111, 0x0210);      // USB vendor source, arbitrary IDs
  hidDev->hidInfo(0x00, 0x01);                     // not localized, remote-wake capable
  hidDev->reportMap((uint8_t *)HID_REPORT_MAP, sizeof(HID_REPORT_MAP));
  hidDev->startServices();
  hidDev->setBatteryLevel(100);

  // Just-Works bonding so the TV stores the pairing and reconnects on its own.
  BLESecurity *sec = new BLESecurity();
  sec->setAuthenticationMode(ESP_LE_AUTH_REQ_SC_BOND);
  sec->setCapability(ESP_IO_CAP_NONE);
  sec->setInitEncryptionKey(ESP_BLE_ENC_KEY_MASK | ESP_BLE_ID_KEY_MASK);

  BLEAdvertising *adv = BLEDevice::getAdvertising();
  adv->setAppearance(ESP_BLE_APPEARANCE_HID_GAMEPAD);
  adv->addServiceUUID(hidDev->hidService()->getUUID());
  adv->setMinInterval(0x20);  // 20 ms: fast discovery
  adv->setMaxInterval(0x40);
  BLEDevice::startAdvertising();
}

// Send one HID report. buttons+axes; mouse is relative, gamepad absolute.
static void hidSendMouse(uint8_t buttons, int8_t dx, int8_t dy, int8_t wheel) {
  if (!bleConnected || !hidMouse) return;
  uint8_t r[4] = { buttons, (uint8_t)dx, (uint8_t)dy, (uint8_t)wheel };
  hidMouse->setValue(r, sizeof(r));
  hidMouse->notify();
}
static void hidSendPad(uint8_t buttons, int8_t x, int8_t y) {
  if (!bleConnected || !hidPad) return;
  uint8_t r[3] = { buttons, (uint8_t)x, (uint8_t)y };
  hidPad->setValue(r, sizeof(r));
  hidPad->notify();
}
// Consumer (remote) key: send the usage, caller sends RC_NONE to release.
static void hidSendConsumer(uint16_t usage) {
  if (!bleConnected || !hidCons) return;
  uint8_t r[2] = { (uint8_t)(usage & 0xFF), (uint8_t)(usage >> 8) };
  hidCons->setValue(r, sizeof(r));
  hidCons->notify();
}
// Press then release a remote key (a full click).
static void hidTapConsumer(uint16_t usage) {
  hidSendConsumer(usage);
  delay(12);
  hidSendConsumer(RC_NONE);
}
// Keyboard: press one key then release it (a full key press).
static void hidTapKey(uint8_t key) {
  if (!bleConnected || !hidKbd) return;
  uint8_t r[8] = { 0, 0, key, 0, 0, 0, 0, 0 };
  hidKbd->setValue(r, sizeof(r));
  hidKbd->notify();
  delay(12);
  memset(r, 0, sizeof(r));
  hidKbd->setValue(r, sizeof(r));
  hidKbd->notify();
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

// The raw 19-byte packet still goes to UDP clients (the legacy Android app's
// Wi-Fi fallback and the serial/web debug path). The TV gets input over HID,
// not this packet.
static void bleNotifyData(uint16_t seq, float r, float p, bool ok,
                          float gx, float gy, float gz, float ax, float ay, float az) {
  if (!udpActive()) return;
  uint8_t b[19];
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
  udpSend('D', b, sizeof(b));
}

static void bleNotifyEvent(const uint8_t *b, size_t n) {   // events go to UDP clients only
  udpSend('E', b, n);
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

// ---------- Motion -> HID (ported from MotionProcessor.java / AirMouse.java) ----------
// The TV has no app, so the maths that used to run in the Android app runs here.
static const float OUT_DT = (OUTPUT_DIV * SAMPLE_US) * 1e-6f;   // 0.02 s at 50 Hz

static float applyDeadzoneF(float v, float dz) {
  float a = fabsf(v);
  return a <= dz ? 0.0f : copysignf(a - dz, v);
}
static int8_t clampI8(long v) { return (int8_t)(v > 127 ? 127 : (v < -127 ? -127 : v)); }

// Tilt -> gamepad left stick. Hold the sensor level = center (0,0); tilt from
// level drives the stick. Roll -> X (steering), pitch -> Y. Config mirrors
// MotionProcessor: deadzone 4 deg, full tilt 30 deg, clamp 60 deg, tau 0.05 s.
static float tfRoll = 0, tfPitch = 0;
static bool  tfInit = false;
static void tiltToStick(float roll, float pitch, int8_t *outX, int8_t *outY) {
  const float DZ = 4.0f, FULL = 30.0f, MAXA = 60.0f, TAU = 0.05f;
  if (!tfInit) { tfRoll = roll; tfPitch = pitch; tfInit = true; }
  else {
    float a = OUT_DT / (TAU + OUT_DT);
    tfRoll  = wrap180(tfRoll + a * wrap180(roll - tfRoll));
    tfPitch = tfPitch + a * (pitch - tfPitch);
  }
  float dx = tfRoll  >  MAXA ? MAXA : (tfRoll  < -MAXA ? -MAXA : tfRoll);
  float dy = tfPitch >  MAXA ? MAXA : (tfPitch < -MAXA ? -MAXA : tfPitch);
  float span = FULL - DZ; if (span < 1e-6f) span = 1e-6f;
  float x = applyDeadzoneF(dx, DZ) / span;
  float y = applyDeadzoneF(dy, DZ) / span;
  float mag = sqrtf(x * x + y * y);
  if (mag > 1.0f) { x /= mag; y /= mag; }
  *outX = clampI8(lroundf(x * 127.0f));
  *outY = clampI8(lroundf(y * 127.0f));
}

// Air-mouse -> relative mouse. X = rotation about the up axis (grip-independent,
// AirMouse.upFromAngles + yaw); Y = pitch rate (the fixed vertical axis the
// design spec chose instead of the app's learned "wave up/down" setup).
// gx,gy,gz are already bias-corrected in loop(). Fractional remainder is kept
// so slow motion is not lost to int8 rounding.
static float amUp[3] = {0, 0, 1};
static float amAccX = 0, amAccY = 0;
static float dot3(const float *a, const float *b) { return a[0]*b[0] + a[1]*b[1] + a[2]*b[2]; }
static void airMouse(float gx, float gy, float gz, float roll, float pitch, int8_t *outX, int8_t *outY) {
  const float DZ = 3.0f, GAIN = 40.0f, SIGN_X = -1.0f;
  float r = roll * 0.0174532925f, p = pitch * 0.0174532925f;
  float u[3] = { -sinf(p), sinf(r) * cosf(p), cosf(r) * cosf(p) };
  float a = OUT_DT / (0.15f + OUT_DT);
  for (int i = 0; i < 3; i++) amUp[i] += a * (u[i] - amUp[i]);
  float n = sqrtf(dot3(amUp, amUp)); if (n < 1e-9f) n = 1e-9f;
  float un[3] = { amUp[0]/n, amUp[1]/n, amUp[2]/n };
  float w[3] = { gx, gy, gz };
  float rx = SIGN_X * dot3(w, un);     // turn the hand about vertical -> cursor X
  float ry = gy;                        // fixed vertical axis (pitch rate)
  rx = applyDeadzoneF(rx, DZ);
  ry = applyDeadzoneF(ry, DZ);
  amAccX += rx * GAIN * OUT_DT;
  amAccY += ry * GAIN * OUT_DT;
  long dxp = lroundf(amAccX), dyp = lroundf(amAccY);
  if (dxp > 127) dxp = 127; if (dxp < -127) dxp = -127;
  if (dyp > 127) dyp = 127; if (dyp < -127) dyp = -127;
  amAccX -= dxp; amAccY -= dyp;
  *outX = (int8_t)dxp; *outY = (int8_t)dyp;
}

// ---------- Control scheme ----------
// Two input modes for the motion sensor:
//   AIR_MOUSE (default) - motion moves the TV cursor; it hovers over items and
//                         the user clicks (OK) to enter. This is the TV-UI mode.
//   GAME               - motion is the gamepad left stick (for the Milo games).
// The air-mouse on/off button toggles between them; in GAME the air-mouse is
// off, so entering a game and switching to GAME gives the "sensor like before".
//
// Buttons (the product has real keys; see the GPIO map below). On this S3 test
// board only BOOT (GPIO0) is wired: tap = OK/click, long hold = toggle mode.
// The D-pad / OK / Back / Home keys drive the TV UI WITHOUT the air-mouse
// (HID keyboard). Wire them to the DPAD_* pins to enable; -1 = not wired.
#define BOOT_BTN 0
static const int DPAD_UP = -1, DPAD_DOWN = -1, DPAD_LEFT = -1, DPAD_RIGHT = -1,
                 BTN_OK = -1, BTN_BACK = -1, BTN_HOME = -1;   // set GPIOs on the product

enum { MODE_AIR_MOUSE = 0, MODE_GAME = 1 };
static int   gMode = MODE_AIR_MOUSE;
static int8_t lastPadX = 0, lastPadY = 0;

// Physical remote keys (work in any mode, independent of the air-mouse).
struct KeyBtn { int pin; uint8_t key; uint16_t cons; bool down; };
static KeyBtn keyBtns[] = {
  { DPAD_UP,    KEY_UP,    RC_UP,   false },
  { DPAD_DOWN,  KEY_DOWN,  RC_DOWN, false },
  { DPAD_LEFT,  KEY_LEFT,  RC_LEFT, false },
  { DPAD_RIGHT, KEY_RIGHT, RC_RIGHT,false },
  { BTN_OK,     KEY_ENTER, RC_OK,   false },
  { BTN_BACK,   KEY_BACKSPACE, RC_BACK, false },
  { BTN_HOME,   0,         RC_HOME, false },
};
static void pollKeys() {
  for (size_t i = 0; i < sizeof(keyBtns) / sizeof(keyBtns[0]); i++) {
    KeyBtn &b = keyBtns[i];
    if (b.pin < 0) continue;
    bool down = digitalRead(b.pin) == LOW;
    if (down && !b.down) {            // press edge -> tap the key
      if (b.key) hidTapKey(b.key);
      hidTapConsumer(b.cons);         // also send the consumer code (TV back/home/ok)
    }
    b.down = down;
  }
}

// BOOT button = the mouse's left button, like a real mouse:
//   tap = click, hold + move = drag / scroll, release = button up.
// Hold >=2 s WITHOUT moving = toggle air-mouse <-> game (a drag never toggles).
// In GAME mode it is the gamepad A button (down/up).
static bool     btnDown = false;
static uint32_t btnT0 = 0;
static bool     btnToggled = false;
static uint32_t dragDist = 0;              // cursor travel while held (counts)
static uint8_t  mouseButtons() { return (btnDown && !btnToggled && gMode == MODE_AIR_MOUSE) ? 0x01 : 0x00; }
static void pollButton() {
  bool down = digitalRead(BOOT_BTN) == LOW;
  uint32_t now = millis();
  if (down && !btnDown) {                   // press
    btnDown = true; btnT0 = now; btnToggled = false; dragDist = 0;
    if (gMode == MODE_AIR_MOUSE) hidSendMouse(0x01, 0, 0, 0);
    else hidSendPad(0x01, lastPadX, lastPadY);
  } else if (down && btnDown) {
    if (!btnToggled && now - btnT0 >= 2000 && dragDist < 15) {   // still hold: toggle mode
      btnToggled = true;
      if (gMode == MODE_AIR_MOUSE) hidSendMouse(0x00, 0, 0, 0);   // release before switching
      else hidSendPad(0x00, lastPadX, lastPadY);
      gMode = (gMode == MODE_AIR_MOUSE) ? MODE_GAME : MODE_AIR_MOUSE;
      Serial.printf("{\"mode\":\"%s\"}\n", gMode == MODE_AIR_MOUSE ? "air_mouse" : "game");
    }
  } else if (!down && btnDown) {            // release
    btnDown = false;
    if (!btnToggled) {
      if (gMode == MODE_AIR_MOUSE) hidSendMouse(0x00, 0, 0, 0);
      else hidSendPad(0x00, lastPadX, lastPadY);
    }
  }
}

void setup() {
  pinMode(LED_PIN, OUTPUT);
  pinMode(BOOT_BTN, INPUT_PULLUP);
  for (size_t i = 0; i < sizeof(keyBtns) / sizeof(keyBtns[0]); i++)
    if (keyBtns[i].pin >= 0) pinMode(keyBtns[i].pin, INPUT_PULLUP);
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
  pollButton();
  pollKeys();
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

  // AIR_MOUSE: motion moves the TV cursor (hover + click to enter). GAME: motion
  // is the gamepad stick for the Milo games. The physical D-pad keys (pollKeys)
  // drive the TV UI in either mode. One Bluetooth pairing.
  if (bleConnected) {
    if (gMode == MODE_AIR_MOUSE) {
      int8_t mx, my;
      airMouse(gx, gy, gz, roll, pitch, &mx, &my);
      if (mx != 0 || my != 0) {
        hidSendMouse(mouseButtons(), mx, my, 0);          // button held = drag
        if (btnDown) dragDist += abs(mx) + abs(my);
      }
    } else {
      int8_t px, py;
      tiltToStick(roll, pitch, &px, &py);
      lastPadX = px; lastPadY = py;
      hidSendPad((btnDown && !btnToggled) ? 0x01 : 0x00, px, py);   // keep A held while pressed
    }
  }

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
