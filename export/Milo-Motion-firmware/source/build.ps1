# Compile (and optionally upload) a sketch with the arduino-cli bundled in Arduino IDE 2.
# Usage:
#   .\firmware\build.ps1                         # compile motion_controller
#   .\firmware\build.ps1 -Upload -Port COM3      # compile + upload
#   .\firmware\build.ps1 -Sketch blink_test -Upload -Port COM3
#
# Note: downloads.arduino.cc returns 403 on this network, so Arduino's builtin tools
# (ctags, serial-discovery) are missing. ctags only auto-generates function prototypes;
# these sketches define every function before use, so the ctags step is replaced by a no-op.
param(
    [string]$Sketch = "motion_controller",
    [switch]$Upload,
    [string]$Port = "COM3",
    [string]$Fqbn = "esp32:esp32:esp32:PartitionScheme=huge_app"   # BLE + Wi-Fi need > 1.3 MB
)
$ErrorActionPreference = "Stop"
$cli = "C:\Program Files\arduino-ide\resources\app\lib\backend\resources\arduino-cli.exe"
$cfg = "$env:USERPROFILE\.arduinoIDE\arduino-cli.yaml"
$path = Join-Path $PSScriptRoot $Sketch
if ($Sketch -eq "motion_controller") {
    # pack web/index.html into web_page.h (the web panel served by the sensor)
    $repo = Split-Path $PSScriptRoot
    $py = Join-Path $repo ".venv\Scripts\python.exe"
    if (-not (Test-Path $py)) { $py = "python" }
    & $py (Join-Path $repo "tools\make_web_header.py")
    if ($LASTEXITCODE -ne 0) { throw "make_web_header.py failed" }
}
$cliArgs = @("compile", "--fqbn", $Fqbn, "--warnings", "all", $path, "--config-file", $cfg,
          "--build-property", "tools.ctags.pattern=C:\Windows\System32\cmd.exe /c rem")
if ($Upload) { $cliArgs += @("--upload", "-p", $Port) }
& $cli @cliArgs 2>&1 | Where-Object { $_ -notmatch "Error initializing instance|library_index|Writing at" }
if ($LASTEXITCODE -ne 0) { throw "arduino-cli failed (exit $LASTEXITCODE)" }
Write-Host "OK: $Sketch $(if ($Upload) { "uploaded to $Port" } else { "compiled" })"
