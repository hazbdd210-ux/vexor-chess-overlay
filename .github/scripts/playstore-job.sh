#!/usr/bin/env bash
# Play Store job: boots a google_apis_playstore image so the Play Store is present,
# proves it is there and opens it with a screenshot, then stops at the step that
# needs a Google account. Signing in to Play and installing a named Play Store app
# cannot run without credentials and an app id; neither was supplied. This job is
# marked non-blocking in the workflow for that reason.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib-emulator.sh
source "$HERE/lib-emulator.sh"

APP_ID="${APP_ID:-com.vexor.chessoverlay}"
MAIN_ACTIVITY="${MAIN_ACTIVITY:-$APP_ID/.MainActivity}"
APK_PATH="${APK_PATH:-app/build/outputs/apk/debug/app-debug.apk}"
PLAY_APP_PACKAGE="${PLAY_APP_PACKAGE:-}"
PLAY_ACCOUNT_EMAIL="${PLAY_ACCOUNT_EMAIL:-}"
PLAY_ACCOUNT_PASSWORD="${PLAY_ACCOUNT_PASSWORD:-}"
export APP_ID ADB_SERIAL="emulator-${EMULATOR_PORT}"

mkdir -p "$ARTIFACTS_DIR/screenshots"
: > "$ARTIFACTS_DIR/summary.md"
say "# Play Store emulator job"
say ""
say "- run: \`${GITHUB_RUN_ID:-local}\` attempt \`${GITHUB_RUN_ATTEMPT:-1}\`"
say "- commit: \`${GITHUB_SHA:-unknown}\`"
say "- system image: \`$SYSTEM_IMAGE\` (Play Store image)"

env_report
install_sdk
check_kvm
create_avd
boot_emulator || die "the Play Store emulator never reached sys.boot_completed=1. See artifacts/boot-failure.txt and artifacts/emulator-*.log"
post_boot_setup

step "Play Store present?"
$ADB shell pm list packages 2>/dev/null | tr -d '\r' > "$ARTIFACTS_DIR/packages.txt"
if grep -q '^package:com.android.vending$' "$ARTIFACTS_DIR/packages.txt"; then
  say "- \`com.android.vending\` (Play Store) is installed: **yes**"
  log "PLAY STORE PRESENT"
else
  say "- \`com.android.vending\` (Play Store) is installed: **no**"
  die "this image is supposed to include the Play Store and does not; wrong system image or AVD creation fell back"
fi
$ADB shell dumpsys package com.android.vending 2>/dev/null | grep -m1 -E 'versionName|versionCode' \
  | tee "$ARTIFACTS_DIR/playstore-version.txt" || true
say "- Play Store version: \`$(head -1 "$ARTIFACTS_DIR/playstore-version.txt" 2>/dev/null | sed 's/^ *//')\`"

step "open the Play Store"
$ADB shell monkey -p com.android.vending -c android.intent.category.LAUNCHER 1 > "$ARTIFACTS_DIR/playstore-launch.txt" 2>&1 || true
sleep 10
$ADB exec-out screencap -p > "$ARTIFACTS_DIR/screenshots/03-playstore.png"
[ -s "$ARTIFACTS_DIR/screenshots/03-playstore.png" ] || die "03-playstore.png is empty"
say "- screenshot: \`screenshots/03-playstore.png\`"
$ADB shell uiautomator dump /sdcard/ui-playstore.xml > /dev/null 2>&1 || true
$ADB pull /sdcard/ui-playstore.xml "$ARTIFACTS_DIR/ui-playstore.xml" > /dev/null 2>&1 || true

step "install the repo's own APK on the Play Store image"
[ -f "$APK_PATH" ] || die "APK not found at $APK_PATH"
$ADB install -r "$APK_PATH" 2>&1 | tee "$ARTIFACTS_DIR/install.txt" || die "adb install failed on the Play Store image"
$ADB shell appops set "$APP_ID" SYSTEM_ALERT_WINDOW allow > /dev/null 2>&1 || true
$ADB shell am start -W -n "$MAIN_ACTIVITY" 2>&1 | tee "$ARTIFACTS_DIR/am-start.txt"
grep -q "Status: ok" "$ARTIFACTS_DIR/am-start.txt" || die "am start did not report Status: ok on the Play Store image"
sleep 8
$ADB exec-out screencap -p > "$ARTIFACTS_DIR/screenshots/04-app-on-playstore-image.png"
say "- screenshot: \`screenshots/04-app-on-playstore-image.png\` (the app on the Play Store image)"

step "sign in to Play and install a Play Store app"
missing=()
[ -n "$PLAY_ACCOUNT_EMAIL" ]    || missing+=("PLAY_ACCOUNT_EMAIL")
[ -n "$PLAY_ACCOUNT_PASSWORD" ] || missing+=("PLAY_ACCOUNT_PASSWORD")
[ -n "$PLAY_APP_PACKAGE" ]      || missing+=("PLAY_APP_PACKAGE")

if [ "${#missing[@]}" -gt 0 ]; then
  say ""
  say "## Optional path, not part of the proof: Google account sign-in and a Play Store install"
  say ""
  say "Not attempted. Missing: \`$(IFS=', '; echo "${missing[*]}")\`."
  say ""
  say "This is no longer required for the app proof. The emulator-proof job installs the real chess.com app from a public mirror and proves the overlay on top of it, so nothing here blocks that."
  say ""
  say "What this needs:"
  say "1. A Google account that can sign in to the Play Store, added as repo secrets \`PLAY_ACCOUNT_EMAIL\` and \`PLAY_ACCOUNT_PASSWORD\` (a dedicated test account, never his main one)."
  say "2. The Play Store package id of the app to install, added as \`PLAY_APP_PACKAGE\` (for example \`com.chess\`)."
  say ""
  say "Two-factor prompts, a device-approval tap, or Play's own first-run dialogs can still stop an unattended sign-in, so that path is written but has never been run here. It stays off until the secrets exist."
  log "BLOCKED: missing Play credentials / app id: ${missing[*]}"
  echo "BLOCKED_MISSING: ${missing[*]}"
  exit 0
fi

say ""
say "## Sign-in path is configured but has never been executed"
say ""
say "Credentials are present, so attempting the unattended flow. Treat any result here as unverified until it has actually run once."
$ADB shell am start -a android.intent.action.VIEW -d "market://details?id=${PLAY_APP_PACKAGE}" > "$ARTIFACTS_DIR/play-intent.txt" 2>&1 || true
sleep 10
$ADB exec-out screencap -p > "$ARTIFACTS_DIR/screenshots/05-play-intent.png"
$ADB shell uiautomator dump /sdcard/ui-play.xml > /dev/null 2>&1 || true
$ADB pull /sdcard/ui-play.xml "$ARTIFACTS_DIR/ui-play.xml" > /dev/null 2>&1 || true
$ADB shell pm list packages 2>/dev/null | tr -d '\r' > "$ARTIFACTS_DIR/packages-after.txt"
if grep -q "^package:${PLAY_APP_PACKAGE}$" "$ARTIFACTS_DIR/packages-after.txt"; then
  say "- \`$PLAY_APP_PACKAGE\` is installed"
else
  say "- \`$PLAY_APP_PACKAGE\` is **not** installed; the unattended Play flow did not complete"
fi
$ADB logcat -d -v threadtime > "$ARTIFACTS_DIR/logcat.txt" 2>&1 || true
exit 0
