# Offline APK build for Milo Motion (Android TV). No Gradle, no internet.
# Uses: JDK 17 + Android SDK build-tools (aapt2, d8, zipalign, apksigner) + platforms/android-34.
# Usage:  .\android\build_apk.ps1            # test + build
#         .\android\build_apk.ps1 -Install   # also install on the adb device and launch
param([switch]$Install, [string]$Device = "")
$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
$bt = Get-ChildItem "$sdk\build-tools" -Directory | Sort-Object { [version]$_.Name } | Select-Object -Last 1
$bt = $bt.FullName
$androidJar = "$sdk\platforms\android-34\android.jar"
$adb = "$sdk\platform-tools\adb.exe"
$out = Join-Path $root "build"
$javac = (Get-Command javac).Source
$java = (Get-Command java).Source
$keytool = Join-Path (Split-Path $javac) "keytool.exe"

function Run($exe, [string[]]$a) {
    & $exe @a
    if ($LASTEXITCODE -ne 0) { throw "$([IO.Path]::GetFileName($exe)) failed ($LASTEXITCODE)" }
}

if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force "$out\res", "$out\gen", "$out\classes", "$out\test-classes", "$out\dex" | Out-Null

Write-Host "== 1. Unit tests (plain Java)"
$logic = @("MotionProcessor.java", "Packet.java", "World.java", "AirMouse.java", "AccelTools.java", "SteeringWheel.java", "GravityFilter.java", "VoiceLevel.java", "Notes.java", "PitchTracker.java", "SliceMath.java", "Melody.java", "FlickAim.java") | ForEach-Object { Join-Path $root "src\com\milo\motion\$_" }
Run $javac (@("-encoding", "UTF-8", "-d", "$out\test-classes") + $logic + @("$root\test\MotionTest.java"))
Run $java @("-cp", "$out\test-classes", "MotionTest")

Write-Host "== 2. Images"
if (-not (Test-Path "$root\res\drawable\banner.png")) { & python "$root\tools\make_logo.py" }

Write-Host "== 3. Resources (aapt2)"
Run "$bt\aapt2.exe" @("compile", "--dir", "$root\res", "-o", "$out\res\res.zip")
Run "$bt\aapt2.exe" @("link", "-o", "$out\base.apk", "-I", $androidJar, "--manifest", "$root\AndroidManifest.xml",
    "--java", "$out\gen", "--min-sdk-version", "29", "--target-sdk-version", "34", "$out\res\res.zip")

Write-Host "== 4. Compile Java"
$srcs = @(Get-ChildItem "$root\src" -Recurse -Filter *.java | ForEach-Object FullName) + @(Get-ChildItem "$out\gen" -Recurse -Filter *.java | ForEach-Object FullName)
Run $javac (@("-encoding", "UTF-8", "--release", "11", "-Xlint:-options", "-classpath", $androidJar, "-d", "$out\classes") + $srcs)

Write-Host "== 5. Dex (d8)"
$classFiles = Get-ChildItem "$out\classes" -Recurse -Filter *.class | ForEach-Object FullName
Run "$bt\d8.bat" (@("--release", "--min-api", "29", "--lib", $androidJar, "--output", "$out\dex") + $classFiles)

Write-Host "== 6. Package"
Add-Type -AssemblyName System.IO.Compression.FileSystem
Copy-Item "$out\base.apk" "$out\unaligned.apk"
$zip = [System.IO.Compression.ZipFile]::Open("$out\unaligned.apk", "Update")
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$out\dex\classes.dex", "classes.dex") | Out-Null
# Retro games (PS1/SEGA emulator) native libraries, imported by tools\import_retro.ps1
if (Test-Path "$root\jniLibs") {
    foreach ($so in Get-ChildItem "$root\jniLibs" -Recurse -Filter *.so) {
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $so.FullName, "lib/$($so.Directory.Name)/$($so.Name)") | Out-Null
    }
}
$zip.Dispose()
Run "$bt\zipalign.exe" @("-f", "-p", "4", "$out\unaligned.apk", "$out\aligned.apk")

Write-Host "== 7. Sign"
$ks = "$env:USERPROFILE\.android\debug.keystore"
if (-not (Test-Path $ks)) {
    New-Item -ItemType Directory -Force (Split-Path $ks) | Out-Null
    Run $keytool @("-genkeypair", "-keystore", $ks, "-storepass", "android", "-alias", "androiddebugkey", "-keypass", "android",
        "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000", "-dname", "CN=Android Debug,O=Android,C=US")
}
$apk = Join-Path $root "MiloMotion.apk"
Run "$bt\apksigner.bat" @("sign", "--ks", $ks, "--ks-pass", "pass:android", "--key-pass", "pass:android",
    "--ks-key-alias", "androiddebugkey", "--out", $apk, "$out\aligned.apk")
Run "$bt\apksigner.bat" @("verify", $apk)
Write-Host ("APK OK: {0} ({1:N0} bytes)" -f $apk, (Get-Item $apk).Length)

if ($Install) {
    $sel = if ($Device) { @("-s", $Device) } else { @() }
    Run $adb ($sel + @("install", "-r", "-g", $apk))
    Run $adb ($sel + @("shell", "am", "start", "-n", "com.milo.motion/.MainActivity"))
    Write-Host "Installed and launched."
}
