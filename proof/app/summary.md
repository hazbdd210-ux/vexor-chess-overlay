# Emulator proof run

- run: `53092163566` attempt `1`
- commit: `0a3f8b7ed5709c5f221a3f09b9287c5a37450168`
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
- resumed activity: `mResumedActivity: ActivityRecord{b235276 u0 com.vexor.chessoverlay/.MainActivity t9}`
- screenshot: `screenshots/01-main.png` (228573 bytes)
- Start tapped at the centre of its real uiautomator bounds: `TAP_START label='Start (Show 3 Buttons)' centre=(540,1470)`
- screenshot: `screenshots/02-after-start.png` (196434 bytes)
- screenshot: `screenshots/06-chrome-not-chesscom.png` (Chrome never showed chess.com)
- last Chrome UI dump: `ui-chrome.xml`

**FAILED:** Chrome never showed chess.com within 210s; the screenshot is saved as 06-chrome-not-chesscom.png rather than claimed as proof
