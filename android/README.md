# TexTek Detector for Android

Minimal native Java dashboard for the TexTek ESP32-S3 USB detector. The app uses only Android platform APIs; there are no runtime library dependencies.

## Requirements

- Android 8.0 (API 26) or newer with USB Host support
- Android SDK 36 (default location `%LOCALAPPDATA%\Android\Sdk`)
- JDK from `C:\Program Files\Android\Android Studio\jbr`
- Gradle 8.13 (the cached distribution can be used directly)

## Build

From this `android` directory in PowerShell:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
$gradle = Resolve-Path "$env:USERPROFILE\.gradle\wrapper\dists\gradle-8.13-bin\*\gradle-8.13\bin\gradle.bat" | Select-Object -First 1
& $gradle assembleDebug
```

The APK is written to `app\build\outputs\apk\debug\app-debug.apk`.

## Install and drive

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

1. Flash the detector firmware, then connect its native USB port to the Android phone.
2. Open **TexTek Detector**. If Android opened it from the USB attach prompt, keep that device assignment enabled.
3. Tap **START** and allow precise location, notifications, and USB access.
4. Confirm the dashboard shows `Connected` and GPS accuracy, then drive. Keep the phone safely mounted and do not operate it while moving.
5. Tap **STATUS** to request immediate detector counters, **EXPORT** to share the latest/current GeoJSON, or **STOP** to close the session cleanly.

The ESP32-S3 is expected at VID `0x303A`, PID `0x1001`, using USB CDC at 115200 8N1. If it does not connect, verify the cable supports data, USB Host/OTG is available, and no serial-monitor app owns the device.

A basic USB-C-to-C cable may make the phone the USB host, but it normally cannot charge the phone simultaneously. For long drives use a powered USB-C hub or adapter with USB Power Delivery pass-through that supports both host data and charging.

Exports are GeoJSON FeatureCollections containing a route `LineString` and GPS-tagged candidate `Point` features with location age, accuracy, speed, and bearing when available.

## USB troubleshooting

The USB card now reports what Android actually enumerates:

- `No USB device · enable OTG/host`: Android sees nothing. Enable the phone's OTG setting if present, reconnect after opening the app, verify the XIAO powers up, and try a known data-capable cable or powered USB host/PD hub.
- `Found XXXX:YYYY · not compatible`: Android sees a device, but it is not an Espressif CDC ACM interface accepted by the app. Report the displayed ID.
- `Allow USB access · XXXX:YYYY`: approve Android's USB permission dialog.
- `Connected · XXXX:YYYY`: USB CDC is open; the app has sent `STATUS` to the detector.

Some Android vendors automatically turn OTG off after several minutes. A direct USB-C cable also makes the phone supply power to the XIAO; a powered USB-C data hub is preferable for long drives.
