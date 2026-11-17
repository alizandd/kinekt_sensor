// Blink test for ESP32 Dev Module: on-board LED (GPIO2) + serial heartbeat at 115200.
const int LED_PIN = 2;
unsigned long n = 0;

void setup() {
  pinMode(LED_PIN, OUTPUT);
  Serial.begin(115200);
  delay(200);
  Serial.println("BLINK_TEST start");
}

void loop() {
  digitalWrite(LED_PIN, HIGH);
  Serial.print("BLINK on ");
  Serial.println(n++);
  delay(500);
  digitalWrite(LED_PIN, LOW);
  delay(500);
}
