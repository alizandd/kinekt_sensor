# کنترلر حرکتی Milo — ESP32 + MPU6050 از طریق USB Serial

```
ESP32 + MPU6050 → USB Serial (JSON, 115200) → ویندوز → بازی پایتون → حرکت گربه Milo
```
بدون Wi‑Fi، وب‌سرور، MQTT یا اینترنت. فرم‌ور فقط از `Wire.h` استفاده می‌کند (کتابخانهٔ خارجی لازم نیست).

## ساختار پروژه
| فایل | کار |
|---|---|
| `firmware/motion_controller/motion_controller.ino` | فرم‌ور ESP32 (Complementary Filter، خروجی JSON، پینگ برای اندازه‌گیری تأخیر، بازیابی خودکار سنسور) |
| `game/game.py` | بازی (ستاره، امتیاز، FPS، وضعیت اتصال، Roll/Pitch، جهت حرکت، Recenter، Invert X/Y) |
| `game/serial_reader.py` | Parse امن داده، تشخیص خودکار پورت ESP32، اتصال مجدد بعد از قطع USB |
| `game/motion_processor.py` | فیلتر پایین‌گذر، Calibration، Dead Zone، حساسیت، حداکثر سرعت، حرکت قطری نرمال، Wrap-around |
| `game/sim_source.py` | حالت شبیه‌سازی (بدون ESP32) |
| `game/serial_check.py` | ابزار تست سخت‌افزار با گزارش PASS/FAIL |
| `tests/` | تست‌های خودکار |
| `legacy/game_v1.py` | نسخهٔ قبلی بازی (برای مرجع) |

## بازی روی Android TV (بلوتوث LE، بدون دکمه)
```
ESP32 + MPU6050 → Bluetooth LE ("Milo-Motion") → اپ Milo Motion روی Android TV
```
* Wi‑Fi Direct روی ESP32 پشتیبانی نمی‌شود؛ به‌جای آن BLE استفاده شده (بدون روتر، بدون Pair در تنظیمات تلویزیون، اینترنت تلویزیون قطع نمی‌شود).
* سنسور به محض روشن‌شدن Advertise می‌کند؛ اپ با باز شدن **خودکار** پیدا و وصل می‌شود → «ثابت نگه دار» → **READY! PLAY**. اگر هنگام کالیبراسیون تکان بخورد، خودکار دوباره تلاش می‌کند. بعد از قطع اتصال، خودکار دوباره وصل می‌شود.
* خروجی USB Serial همچنان فعال است (بازی PC و ابزار تست کار می‌کنند).
* ریموت: جهت‌ها = حرکت، OK = کالیبره مرکز، BACK/MENU = تنظیمات (Invert X/Y، حساسیت، سرعت، Dead zone، کالیبره ژیرو، اتصال مجدد، خروج).
* ساخت و نصب APK (بدون Gradle و بدون اینترنت):
  ```powershell
  .\android\build_apk.ps1 -Install -Device 172.16.10.25:5555
  ```
* اندازه‌گیری واقعی روی تلویزیون: ۴۶–۴۷ Hz، RTT بلوتوث ≈ ۲۸ms، تأخیر تخمینی ≈ ۷۲ms (Tilt) / ≈ ۴۴ms (Air mouse).
* **صفحهٔ انتخاب بازی** (ریموت: چپ/راست + OK، در بازی BACK = برگشت):
  | بازی | کنترل |
  |---|---|
  | Milo Stars | Air mouse: دستت را حرکت بده (تنظیم جهت یک‌بار، ذخیره می‌شود) |
  | Sensor Lab | نمایش زندهٔ شتاب X/Y/Z، شتاب بدون جاذبه، ژیرو، افق مصنوعی، نمودار ۵ ثانیه |
  | Power Punch | بعد از GO با تمام قدرت مشت/تکان بده؛ بیشینهٔ شتاب (g) و رکورد ذخیره می‌شود |
  | Milo Jump | سنسور را سریع به بالا تکان بده تا Milo از روی سنگ‌ها بپرد |
* فرم‌ور ۱.۳: بازهٔ شتاب‌سنج ±8g، بستهٔ BLE ۱۹ بایتی (ax/ay/az + gx/gy/gz).
* **Wi‑Fi (بدون بلوتوث):** سنسور هم‌زمان یک هات‌اسپات می‌سازد: `Milo-Motion` / رمز `milo-motion` (UDP 192.168.4.1:4210). بدون روتر.
  * تنظیمات بازی → **Connection**: `AUTO` (پیش‌فرض: اول بلوتوث، اگر ۶ ثانیه داده نیامد → Wi‑Fi)، `BLUETOOTH`، `WI-FI`.
  * بار اول تلویزیون می‌پرسد «دستگاه موردِاستفاده با Milo Motion» → **اتصال**. بعد از آن خودکار وصل می‌شود.
  * این اتصال فقط برای اپ است؛ اینترنت تلویزیون از Ethernet قطع نمی‌شود (تست شد).
  * اندازه‌گیری روی تلویزیون: Wi‑Fi ‏45 Hz، RTT ≈ ۶ms، تأخیر تخمینی ≈ ۳۱ms (بلوتوث: RTT ≈ ۳۰ms).
  * فرم‌ور حالا ۱٫۴۸MB است → پارتیشن «Huge APP» (در `firmware\build.ps1` تنظیم شده).

## مرحلهٔ ۱ — درایور USB (CP2102)
روی این سیستم، برد با چیپ **Silicon Labs CP2102** (`VID_10C4&PID_EA60`) شناسایی شده ولی درایور نصب نیست (**Code 28**).
1. از سایت رسمی Silicon Labs بسته **CP210x Universal Windows Driver** را دانلود کنید:
   `https://www.silabs.com/developer-tools/usb-to-uart-bridge-vcp-drivers`
2. فایل zip را Extract کنید، روی `silabser.inf` راست‌کلیک → **Install** (یا در Device Manager: Update driver → Browse → پوشهٔ Extract‌شده).
3. بررسی در PowerShell:
   ```powershell
   Get-PnpDevice -InstanceId 'USB\VID_10C4*' | Format-List FriendlyName,Status
   ```
   باید `Status : OK` و نامی مثل `Silicon Labs CP210x USB to UART Bridge (COMx)` ببینید.

> ⚠️ روی این سیستم **COM4 و COM5 مربوط به بلوتوث هستند**، نه ESP32. پورت ESP32 بعد از نصب درایور شمارهٔ دیگری می‌گیرد.

## وضعیت واقعی این سیستم (۱۱/۱۱/۲۰۲۶)
* درایور CP210x نسخهٔ 11.5.0.417 (از Microsoft Update Catalog، امضای معتبر) نصب شد → ESP32 روی **COM3**.
* Arduino IDE 2.3.10 در `C:\Program Files\arduino-ide` نصب شد.
* سرور `downloads.arduino.cc` روی این شبکه **403 Forbidden** می‌دهد؛ بنابراین ابزارهای داخلی Arduino (ctags، serial-discovery) و پکیج ESP32 نسخهٔ 3.x (که به آن‌ها وابسته است) نصب نمی‌شوند. پکیج **esp32 نسخهٔ 2.0.9** (کاملاً از GitHub اسپرسیف) نصب شد و فرم‌ور با آن بدون هشدار کامپایل می‌شود.
* چون ctags نیست، کامپایل داخل خود IDE خطا می‌دهد. از اسکریپت زیر استفاده کنید (همان arduino-cli داخل IDE):
  ```powershell
  .\firmware\build.ps1 -Upload -Port COM3                       # فرم‌ور اصلی
  .\firmware\build.ps1 -Sketch blink_test -Upload -Port COM3    # تست Blink
  ```
  اگر بعداً دسترسی به downloads.arduino.cc برقرار شد، از IDE: Boards Manager → esp32 → نسخهٔ 3.3.12 نصب کنید تا IDE هم کامل کار کند.

## مرحلهٔ ۲ — Arduino IDE و پکیج ESP32
1. Arduino IDE 2.x را از سایت رسمی نصب کنید: `https://www.arduino.cc/en/software`
2. `File → Preferences → Additional boards manager URLs`:
   ```
   https://espressif.github.io/arduino-esp32/package_esp32_index.json
   ```
3. `Tools → Board → Boards Manager` → جستجوی `esp32` → **esp32 by Espressif Systems** → Install (نسخهٔ 3.x؛ برای هماهنگی با سیستم قبلی 3.3.12).
4. `Tools → Board → esp32 → ESP32 Dev Module` و `Tools → Port → COMx` (پورت CP210x).
5. تست Blink: `File → Examples → 01.Basics → Blink` → Upload. LED آبی (GPIO2) باید چشمک بزند.
   اگر آپلود در `Connecting....` ماند، دکمهٔ **BOOT** را نگه دارید تا آپلود شروع شود.

## مرحلهٔ ۳ — فرم‌ور
`firmware/motion_controller/motion_controller.ino` را باز و Upload کنید. Serial Monitor با **115200**:
```
{"status":"boot","fw":"milo-motion-1.0"}
{"status":"calibrating","hint":"keep sensor still"}
{"status":"ready","who":"0x68","gbias":[...],"still":1}
{"seq":0,"t":812,"roll":0.52,"pitch":-1.10,...}
```
* هنگام روشن‌شدن، سنسور را ۱ ثانیه ثابت نگه دارید (کالیبراسیون ژیروسکوپ).
* `who` = `0x68` یعنی MPU6050 اصل؛ `0x70`/`0x72`/`0x98` یعنی چیپ مشابه (معمولاً کار می‌کند).
* `{"err":"mpu_init"...}` یعنی سیم‌کشی را بررسی کنید (SDA=21، SCL=22، VCC=3V3، GND). LED چشمک‌زن = سنسور پیدا نشده؛ LED ثابت = ارسال داده.
* **قبل از اجرای بازی Serial Monitor را ببندید.**

## مرحلهٔ ۴ — پایتون (محیط مجازی، بدون Anaconda)
```powershell
cd D:\opt\kinekt
py -3 -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe -m pytest -q
```

## اجرای بازی
```powershell
.\.venv\Scripts\python.exe game\game.py              # تشخیص خودکار پورت
.\.venv\Scripts\python.exe game\game.py --port COM7  # پورت مشخص
.\.venv\Scripts\python.exe game\game.py --sim        # شبیه‌سازی: W/A/S/D = کج‌کردن، U = قطع/وصل USB
.\.venv\Scripts\python.exe game\game.py --sim --demo # خلبان خودکار
```
| حرکت سنسور | حرکت Milo |
|---|---|
| کج به چپ | چپ |
| کج به راست | راست |
| کج به جلو | بالا |
| کج به عقب | پایین |
| ثابت / برگشت به مرکز | توقف (بدون لرزش، به‌خاطر Dead Zone + فیلتر) |

* بعد از اتصال، مرکز **خودکار** کالیبره می‌شود (۰٫۵ ثانیه ثابت نگه دارید). **C** یا دکمهٔ Recenter = کالیبراسیون دوباره.
* اگر جهت‌ها برعکس است: **Invert X** / **Invert Y** (کلید X / Y).
* اسلایدرها: Sensitivity، Max speed، Dead zone. کلیدهای جهت‌دار = کنترل با کیبورد برای مقایسه.
* اگر داده ۰٫۵ ثانیه نرسد، گربه می‌ایستد؛ بعد از قطع USB برنامه هر ثانیه دوباره وصل می‌شود.

## تست سخت‌افزار (با گزارش PASS/FAIL)
```powershell
.\.venv\Scripts\python.exe game\serial_check.py --list        # پورت‌ها و نوع چیپ
.\.venv\Scripts\python.exe game\serial_check.py --seconds 10  # نرخ داده، نویز، تأخیر USB
.\.venv\Scripts\python.exe game\serial_check.py --guided      # تست مرحله‌به‌مرحله
```
تست guided شامل: کالیبراسیون، ۵ ثانیه سکون، کج‌شدن ۳۰ درجه به چپ/راست/جلو/عقب، حرکت سریع و توقف، اندازه‌گیری تأخیر (ping/pong)، قطع و وصل کابل USB. گزارش در `reports/` ذخیره می‌شود.

**دربارهٔ تأخیر:** RTT واقعی USB با ping/pong اندازه‌گیری می‌شود؛ تأخیر کل «کج‌کردن تا تصویر» تخمینی است: `RTT/2 + ۱۰ms (نمونه‌برداری) + ۵۰ms (فیلتر) + ۸ms (فریم)`. برای کاهش تأخیر، `filter_tau` را در `MotionConfig` کم کنید (نویز بیشتر می‌شود).

## عیب‌یابی
| علامت | علت | راه‌حل |
|---|---|---|
| Device Manager: Code 28 | درایور CP210x نصب نیست | مرحلهٔ ۱ |
| `Access is denied` / `PermissionError` | پورت دست برنامهٔ دیگری است | Serial Monitor/Plotter را ببندید |
| `ESP32 port not found` | کابل فقط شارژ است یا درایور نیست | کابل دیتا، `--list` |
| `NO_DATA` | فرم‌ور اشتباه یا Baud اشتباه | فرم‌ور جدید را آپلود کنید (115200) |
| `SENSOR_ERROR` | قطع سیم I2C | سیم‌ها را بررسی کنید؛ فرم‌ور خودکار دوباره وصل می‌شود |
| گربه در سکون حرکت می‌کند | کالیبراسیون در حال حرکت انجام شده | ثابت نگه دارید و C بزنید؛ Dead zone را زیاد کنید |
| جهت‌ها برعکس | جهت نصب سنسور | Invert X / Invert Y |
| خروجی قدیمی `Roll: .. \| Pitch: ..` | فرم‌ور قدیمی | بازی همچنان پشتیبانی می‌کند (بدون ping/تأخیر) |
