# Emulator proof run

- run: `53089692801` attempt `1`
- commit: `6e5a05d5163433e95f8fcf1b655a13f03c982fff`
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
- resumed activity: `mResumedActivity: ActivityRecord{8e281ec u0 com.vexor.chessoverlay/.MainActivity t9}`
- screenshot: `screenshots/01-main.png` (227546 bytes)
- Start tapped at the centre of its real uiautomator bounds: `TAP_START label='Start (Show 3 Buttons)' centre=(540,1470)`
- screenshot: `screenshots/02-after-start.png` (195505 bytes)
- screenshot: `screenshots/06-chrome-not-chesscom.png` (Chrome never showed chess.com)
- last Chrome UI dump: `ui-chrome.xml`

**FAILED:** Chrome never showed chess.com within 210s; the screenshot is saved as 06-chrome-not-chesscom.png rather than claimed as proof
