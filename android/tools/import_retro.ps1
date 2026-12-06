# Copies the retro games (PS1 + SEGA emulator, from the PS1 Stream project) into Milo Motion:
# the Java sources (package dev.ps1stream.tv, kept so the JNI names match) and the prebuilt native
# libraries from that project's debug APK. Run after changing/building D:\opt\PS1\android
# (gradle assembleDebug), then build Milo with build_apk.ps1.
param([string]$Ps1 = "D:\opt\PS1\android")
$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot
$srcFrom = Join-Path $Ps1 "app\src\main\java\dev\ps1stream\tv"
$srcTo = Join-Path $root "src\dev\ps1stream\tv"
$apk = Join-Path $Ps1 "app\build\outputs\apk\debug\app-debug.apk"
if (-not (Test-Path $apk)) { throw "Build the PS1 project first: $apk not found" }

if (Test-Path $srcTo) { Remove-Item -Recurse -Force $srcTo }
New-Item -ItemType Directory -Force $srcTo | Out-Null
Copy-Item "$srcFrom\*.java" $srcTo

$libs = Join-Path $root "jniLibs"
if (Test-Path $libs) { Remove-Item -Recurse -Force $libs }
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead($apk)
try {
    foreach ($e in $zip.Entries) {
        if ($e.FullName -match '^lib/([^/]+)/([^/]+\.so)$') {
            $dir = Join-Path $libs $Matches[1]
            New-Item -ItemType Directory -Force $dir | Out-Null
            [IO.Compression.ZipFileExtensions]::ExtractToFile($e, (Join-Path $dir $Matches[2]), $true)
        }
    }
} finally { $zip.Dispose() }
Get-ChildItem $srcTo, $libs -Recurse -File | ForEach-Object { "{0,10:N0}  {1}" -f $_.Length, $_.FullName.Substring($root.Length + 1) }
