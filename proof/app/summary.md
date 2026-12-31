# Emulator proof run

- run: `53033712856` attempt `1`
- commit: `db068b74406171952ac2f672cc1b97e5e0a4d8a2`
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
- resumed activity: `mResumedActivity: ActivityRecord{abb04cb u0 com.vexor.chessoverlay/.MainActivity t9}`
- screenshot: `screenshots/01-main.png` (227195 bytes)
- Start tapped at the centre of its real uiautomator bounds: `TAP_START label='Start (Show 3 Buttons)' centre=(540,1470)`
- screenshot: `screenshots/02-after-start.png` (197061 bytes)
- screenshot: `screenshots/06-overlay-over-chess-in-chrome.png`
- resumed activity: `mResumedActivity: ActivityRecord{f5caf83 u0 com.android.chrome/org.chromium.chrome.browser.firstrun.FirstRunActivity t11}`
- overlay windows from `com.vexor.chessoverlay` over Chrome: 3
- note: the chess.com page text was not found in the final UI dump; the screenshot is the evidence to check
- chess.com package downloaded from: `https://d.cdnpure.com/b/APK/com.chess?version=latest`
- downloaded size: 201252504 bytes
- archive contents:
```
Archive:  artifacts/downloads/chesscom.bin
  Length      Date    Time    Name
---------  ---------- -----   ----
157934724  1980-00-00 00:00   com.chess.apk
    25533  1980-00-00 00:00   icon.png
 42195855  1980-00-00 00:00   config.arm64_v8a.apk
  1092488  1980-00-00 00:00   config.xxhdpi.apk
     3280  1980-00-00 00:00   manifest.json
---------                     -------
201251880                     5 files
```
- mirror manifest: `{"xapk_version":2,"package_name":"com.chess","name":"Chess","locales_name":{"af":"Skaak","am":"Chess","ar":"الشطرنج","as":"Chess","az":"Chess","az-AZ":"Chess","be":"Chess","bg":"Шах","bn":"দাবা","bs":`
- apk files in the archive: com.chess.apk config.arm64_v8a.apk config.xxhdpi.apk  
- installed package: `com.chess`
- installed version: `    versionCode=280191 minSdk=28 targetSdk=36     versionName=4.10.40-googleplay `
- native ABIs shipped: `config.arm64_v8a.apk `
- chess.com pid after launch: `6431`
- resumed activity: `mResumedActivity: ActivityRecord{21645b u0 com.chess/.welcome.impl.SignupActivity t13}`
- screenshot: `screenshots/05-chesscom-first.png`
- app process pid: `3376`
- app windows present: `3` entries in dumpsys window
- logs: `logcat.txt` (35925 lines), `logcat-crash.txt`
- crash check: no fatal exception from `com.vexor.chessoverlay`

Result: emulator booted, APK installed, `com.vexor.chessoverlay/.MainActivity` launched, Start tapped by real bounds, both screenshots captured, no app crash.
