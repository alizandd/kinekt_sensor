Milo-Motion firmware export  (fw 1.2-web, built 2026-11-18, Arduino-ESP32 core 2.0.9, Partition: Huge APP)
=================================================================================

نصب روی یک ESP32 جدید (ویندوز):
  1. برد ESP32 را با USB وصل کنید. شماره پورت را از Device Manager > Ports پیدا کنید (مثلاً COM3).
  2. در همین پوشه:   flash.bat COM3
     اگر چیپ قبلاً برنامه دیگری داشته:   flash.bat COM3 erase
  3. اگر "Failed to connect" داد، دکمه BOOT روی برد را موقع اتصال نگه دارید.
  نیاز به نصب Arduino یا Python نیست؛ esptool.exe داخل پوشه tools است.

Flash on a new ESP32 (Windows):
  flash.bat COM3            or   flash.bat COM3 erase
  No Arduino / Python needed - tools\esptool.exe is included.

Contents
  Milo-Motion-full.bin   Single merged image, write at offset 0x0 (use this one)
  parts\                 Same image as separate files (for Arduino-style flashing / web flashers):
                           0x1000  bootloader.bin
                           0x8000  partitions.bin   (huge_app: 3 MB app, no OTA)
                           0xe000  boot_app0.bin
                           0x10000 firmware.bin
  MiloMotion.apk         Android TV app (adb install -r MiloMotion.apk)
  source\                Sketch source, to rebuild with firmware\build.ps1

Other OS / web:  esptool.py --chip esp32 write_flash 0x0 Milo-Motion-full.bin
                 or https://espressif.github.io/esptool-js/ -> offset 0x0

What the chip does after flashing
  - USB serial JSON (115200)
  - BLE name "Milo-Motion"
  - Wi-Fi hotspot  SSID "Milo-Motion"  password "milo-motion"  UDP port 4210
  - Web games page (for TVs without the Android app, or a phone):
      join Wi-Fi "Milo-Motion" (password milo-motion), open  http://192.168.4.1
      same 5 games as the TV app; TV remote: arrows, OK, BACK

  بازی‌ها در مرورگر (تلویزیون غیر اندرویدی یا گوشی):
      به وای‌فای "Milo-Motion" با رمز milo-motion وصل شوید و آدرس  http://192.168.4.1  را باز کنید.

  Every chip flashed with this image uses the SAME BLE name and hotspot name;
  if two controllers will be used in one room, change BLE_NAME / WIFI_SSID in the source and rebuild.

Requirements: ESP32 classic (ESP32-D0WD / WROOM-32), 4 MB flash or more.
Not for ESP32-S2 / S3 / C3 - those need a rebuild with a different board.
