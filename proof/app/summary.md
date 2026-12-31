# Emulator proof run

- run: `53029807764` attempt `1`
- commit: `ee9f1ca5f58d487d92c87253d6c19eec35d15f6f`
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
- resumed activity: `mResumedActivity: ActivityRecord{aad69ce u0 com.vexor.chessoverlay/.MainActivity t9}`
- screenshot: `screenshots/01-main.png` (227033 bytes)

**FAILED:** the main screen did not match what the app is supposed to show, or the Start button was not found (exit 1, see artifacts/ui-main-parse.txt)
