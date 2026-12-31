# Emulator proof run

- run: `53030619311` attempt `1`
- commit: `9f41503816be697f633ca5f91048f59357fefae3`
- runner image: `ubuntu26` (`Linux`)
- system image: `system-images;android-30;google_apis;x86_64`
- app: `com.vexor.chessoverlay` activity `com.vexor.chessoverlay/.MainActivity`
- KVM: usable by the emulator (`emulator -accel-check`)
- Emulator booted with `-gpu swiftshader_indirect`
- `adb devices`:
```
  List of devices attached
  emulator-5554          device product:sdk_gphone_x86_64 model:sdk_gphone_x86_64 device:generic_x86_64_arm64 transport_id:1
  
```
- Android release/sdk: 11/30/
- `adb install -r`: Success
- `adb shell am start -W -n com.vexor.chessoverlay/.MainActivity`: Status: ok
- resumed activity: `mResumedActivity: ActivityRecord{5b1ad87 u0 com.vexor.chessoverlay/.MainActivity t9}`
- screenshot: `screenshots/01-main.png` (226074 bytes)
- Start tapped at the centre of its real uiautomator bounds: `TAP_START label='Start (Show 3 Buttons)' centre=(540,1470)`
- screenshot: `screenshots/02-after-start.png` (196167 bytes)
- app process pid: `3536`
- app windows present: `3` entries in dumpsys window
- logs: `logcat.txt` (30049 lines), `logcat-crash.txt`
- crash check: no fatal exception from `com.vexor.chessoverlay`

Result: emulator booted, APK installed, `com.vexor.chessoverlay/.MainActivity` launched, Start tapped by real bounds, both screenshots captured, no app crash.
