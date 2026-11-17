@echo off
REM Flash Milo-Motion firmware onto a fresh ESP32 (ESP32-WROOM / D0WD, 4 MB flash).
REM Usage:  flash.bat COM3          (flash, keeps nothing else on the chip)
REM         flash.bat COM3 erase    (erase whole flash first - use on a used chip)
setlocal
set PORT=%1
if "%PORT%"=="" (
  echo Usage: flash.bat COMx [erase]
  echo Find the port in Device Manager ^> Ports ^(COM ^& LPT^).
  exit /b 1
)
cd /d "%~dp0"
if /i "%2"=="erase" (
  tools\esptool.exe --chip esp32 --port %PORT% --baud 921600 erase_flash || goto :fail
)
tools\esptool.exe --chip esp32 --port %PORT% --baud 921600 --before default_reset --after hard_reset ^
  write_flash -z --flash_mode dio --flash_freq 80m --flash_size 4MB 0x0 Milo-Motion-full.bin || goto :fail
echo.
echo OK - firmware flashed to %PORT%.
exit /b 0
:fail
echo.
echo FAILED. If it says "Failed to connect", hold the BOOT button on the board while it connects,
echo or try a lower speed by editing 921600 to 115200.
exit /b 1
