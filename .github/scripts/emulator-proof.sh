#!/usr/bin/env bash
# Boot an emulator on the runner, install the debug APK, launch MainActivity,
# screenshot it, tap Start by real uiautomator bounds, and fail on a crash or a
# missing expected screen. Everything it sees is left in $ARTIFACTS_DIR.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib-emulator.sh
source "$HERE/lib-emulator.sh"
# shellcheck source=chesscom-step.sh
source "$HERE/chesscom-step.sh"

APP_ID="${APP_ID:-com.vexor.chessoverlay}"
MAIN_ACTIVITY="${MAIN_ACTIVITY:-$APP_ID/.MainActivity}"
APK_PATH="${APK_PATH:-app/build/outputs/apk/debug/app-debug.apk}"
export APP_ID ADB_SERIAL="emulator-${EMULATOR_PORT}"

mkdir -p "$ARTIFACTS_DIR/screenshots"
: > "$ARTIFACTS_DIR/summary.md"
say "# Emulator proof run"
say ""
say "- run: \`${GITHUB_RUN_ID:-local}\` attempt \`${GITHUB_RUN_ATTEMPT:-1}\`"
say "- commit: \`${GITHUB_SHA:-unknown}\`"
say "- runner image: \`${ImageOS:-unknown}\` (\`${RUNNER_OS:-unknown}\`)"
say "- system image: \`$SYSTEM_IMAGE\`"
say "- app: \`$APP_ID\` activity \`$MAIN_ACTIVITY\`"

env_report
install_sdk
check_kvm
create_avd
boot_emulator || die "the emulator never reached sys.boot_completed=1. See artifacts/boot-failure.txt and artifacts/emulator-*.log"
post_boot_setup

step "boot evidence"
$ADB devices -l | tee "$ARTIFACTS_DIR/adb-devices.txt"
say "- \`adb devices\`:"
say '```'
sed 's/^/  /' "$ARTIFACTS_DIR/adb-devices.txt" >> "$ARTIFACTS_DIR/summary.md"
say '```'
$ADB shell getprop ro.build.version.release | tr -d '\r' > "$ARTIFACTS_DIR/android-release.txt"
$ADB shell getprop ro.build.version.sdk | tr -d '\r' >> "$ARTIFACTS_DIR/android-release.txt"
say "- Android release/sdk: $(tr '\n' '/' < "$ARTIFACTS_DIR/android-release.txt")"

step "install APK"
[ -f "$APK_PATH" ] || die "APK not found at $APK_PATH"
ls -l "$APK_PATH" | tee "$ARTIFACTS_DIR/apk-info.txt"
$ADB install -r "$APK_PATH" 2>&1 | tee "$ARTIFACTS_DIR/install.txt" || die "adb install failed (see artifacts/install.txt)"
grep -q "Success" "$ARTIFACTS_DIR/install.txt" || die "adb install did not report Success"
say "- \`adb install -r\`: Success"

step "grant overlay permission so Start can actually run"
# SYSTEM_ALERT_WINDOW is not a runtime permission; appops is the adb-settable switch.
$ADB shell appops set "$APP_ID" SYSTEM_ALERT_WINDOW allow 2>&1 | tee "$ARTIFACTS_DIR/appops-overlay.txt" || true
sdk=$($ADB shell getprop ro.build.version.sdk | tr -d '\r\n')
if [ "${sdk:-0}" -ge 33 ] 2>/dev/null; then
  $ADB shell pm grant "$APP_ID" android.permission.POST_NOTIFICATIONS 2>&1 | tee -a "$ARTIFACTS_DIR/appops-overlay.txt" || true
else
  echo "POST_NOTIFICATIONS does not exist below API 33 (sdk=$sdk); not granted" | tee -a "$ARTIFACTS_DIR/appops-overlay.txt"
fi

step "launch $MAIN_ACTIVITY"
$ADB shell am start -W -n "$MAIN_ACTIVITY" 2>&1 | tee "$ARTIFACTS_DIR/am-start.txt"
grep -q "Status: ok" "$ARTIFACTS_DIR/am-start.txt" || die "am start did not report Status: ok (see artifacts/am-start.txt)"
grep -q "$APP_ID" "$ARTIFACTS_DIR/am-start.txt" || die "am start output does not mention $APP_ID"
say "- \`adb shell am start -W -n $MAIN_ACTIVITY\`: Status: ok"

sleep 8
$ADB shell dumpsys activity activities 2>/dev/null | grep -m3 -E 'mResumedActivity|topResumedActivity|ResumedActivity' \
  | tee "$ARTIFACTS_DIR/resumed-activity.txt" || true
if grep -q "$APP_ID" "$ARTIFACTS_DIR/resumed-activity.txt"; then
  say "- resumed activity: \`$(head -1 "$ARTIFACTS_DIR/resumed-activity.txt" | sed 's/^ *//')\`"
else
  say "- resumed activity: **not confirmed in dumpsys** (see artifacts/resumed-activity.txt)"
fi

step "screenshot the main screen"
$ADB exec-out screencap -p > "$ARTIFACTS_DIR/screenshots/01-main.png"
[ -s "$ARTIFACTS_DIR/screenshots/01-main.png" ] || die "01-main.png is empty; screencap produced nothing"
say "- screenshot: \`screenshots/01-main.png\` ($(stat -c%s "$ARTIFACTS_DIR/screenshots/01-main.png") bytes)"

step "dump the UI hierarchy"
$ADB shell uiautomator dump /sdcard/ui-main.xml 2>&1 | tee "$ARTIFACTS_DIR/uiautomator-dump-1.txt" || true
$ADB pull /sdcard/ui-main.xml "$ARTIFACTS_DIR/ui-main.xml" 2>&1 | tee -a "$ARTIFACTS_DIR/uiautomator-dump-1.txt" || true

step "verify screen and tap Start by real bounds"
python3 "$HERE/tap_start.py" "$ARTIFACTS_DIR/ui-main.xml" 2>&1 | tee "$ARTIFACTS_DIR/ui-main-parse.txt"
tap_status=${PIPESTATUS[0]}
if [ "$tap_status" -ne 0 ]; then
  die "the main screen did not match what the app is supposed to show, or the Start button was not found (exit $tap_status, see artifacts/ui-main-parse.txt)"
fi
say "- Start tapped at the centre of its real uiautomator bounds: \`$(grep TAP_START "$ARTIFACTS_DIR/ui-main-parse.txt" | head -1)\`"

step "screenshot after the tap"
sleep 6
$ADB exec-out screencap -p > "$ARTIFACTS_DIR/screenshots/02-after-start.png"
[ -s "$ARTIFACTS_DIR/screenshots/02-after-start.png" ] || die "02-after-start.png is empty"
say "- screenshot: \`screenshots/02-after-start.png\` ($(stat -c%s "$ARTIFACTS_DIR/screenshots/02-after-start.png") bytes)"
$ADB shell uiautomator dump /sdcard/ui-after.xml 2>&1 | tee "$ARTIFACTS_DIR/uiautomator-dump-2.txt" || true
$ADB pull /sdcard/ui-after.xml "$ARTIFACTS_DIR/ui-after-start.xml" 2>&1 | tee -a "$ARTIFACTS_DIR/uiautomator-dump-2.txt" || true

chrome_chess_with_overlay

step "optional extra: the chess.com Android app (may fail on the x86_64 ABI)"
if download_chesscom && install_chesscom; then
  launch_chesscom || true
else
  say "- optional chess.com Android app: skipped after a failure above; the proof does not depend on it"
fi

step "process, overlay and crash evidence"
$ADB shell pidof "$APP_ID" > "$ARTIFACTS_DIR/pid.txt" 2>/dev/null || true
if [ -s "$ARTIFACTS_DIR/pid.txt" ]; then
  say "- app process pid: \`$(cat "$ARTIFACTS_DIR/pid.txt")\`"
else
  say "- app process pid: **not running**"
fi
$ADB shell dumpsys window windows 2>/dev/null | grep -E "Window\{|mCurrentFocus" | head -40 > "$ARTIFACTS_DIR/windows.txt" || true
if grep -q "$APP_ID" "$ARTIFACTS_DIR/windows.txt"; then
  say "- app windows present: \`$(grep -c "$APP_ID" "$ARTIFACTS_DIR/windows.txt")\` entries in dumpsys window"
fi
$ADB logcat -d -v threadtime > "$ARTIFACTS_DIR/logcat.txt" 2>&1 || true
$ADB logcat -d -b crash -v threadtime > "$ARTIFACTS_DIR/logcat-crash.txt" 2>&1 || true
say "- logs: \`logcat.txt\` ($(wc -l < "$ARTIFACTS_DIR/logcat.txt") lines), \`logcat-crash.txt\`"

step "fail on a fatal exception from the app"
python3 "$HERE/check_logcat.py" "$ARTIFACTS_DIR/logcat.txt" "$ARTIFACTS_DIR/logcat-crash.txt" 2>&1 | tee "$ARTIFACTS_DIR/crash-check.txt"
crash_status=${PIPESTATUS[0]}
if [ "$crash_status" -ne 0 ]; then
  die "$APP_ID logged a fatal exception (see artifacts/crash-check.txt and artifacts/logcat-crash.txt)"
fi
say "- crash check: no fatal exception from \`$APP_ID\`"

step "done"
say ""
say "Result: emulator booted, APK installed, \`$MAIN_ACTIVITY\` launched, Start tapped by real bounds, both screenshots captured, no app crash."
log "PROOF COMPLETE"
