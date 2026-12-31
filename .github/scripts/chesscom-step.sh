#!/usr/bin/env bash
# Installs the real chess.com app (package com.chess) from a public mirror and
# proves the overlay renders on top of it. Sourced by emulator-proof.sh, after
# lib-emulator.sh, so it shares $ADB, $ARTIFACTS_DIR, log/say/die.
#
# Why a mirror: installing from the Play Store needs a Google account signed in on
# the emulator, and that account was never supplied. The mirror gives the same app
# package; the package name and version are verified after install, and every
# downloaded byte stays in artifacts/downloads for inspection.

CHESS_PKG="${CHESS_PKG:-com.chess}"
CHESS_URL="${CHESS_URL:-https://d.cdnpure.com/b/APK/com.chess?version=latest}"
CHESS_URL_FALLBACK="${CHESS_URL_FALLBACK:-https://d.cdnpure.com/b/XAPK/com.chess?version=latest}"
# The XAPK is ~200MB. Keep it outside the artifacts directory so a run's evidence stays a
# few MB and the proof branch push never has to carry it. Only listings go to artifacts.
CHESS_DL_DIR="${CHESS_DL_DIR:-/tmp/chesscom-download}"
CHESS_UA='Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36'

download_chesscom() {
  step "download chess.com from a public mirror"
  local dl="$CHESS_DL_DIR"
  mkdir -p "$dl"
  local got=0 url
  for url in "$CHESS_URL" "$CHESS_URL_FALLBACK"; do
    log "trying $url"
    if curl -sS -m 600 -A "$CHESS_UA" -e "https://apkpure.com/" -L -o "$dl/chesscom.bin" "$url"; then
      if [ "$(head -c 2 "$dl/chesscom.bin" 2>/dev/null)" = "PK" ]; then
        got=1
        echo "$url" > "$ARTIFACTS_DIR/chesscom-source.txt"
        break
      fi
      log "not a zip: $(head -c 120 "$dl/chesscom.bin" | tr -d '\0' | tr '\n' ' ')"
    fi
  done
  if [ "$got" != 1 ]; then
    say "- chess.com APK: **download failed** (optional extra, does not affect the proof)"
    log "chess.com download failed; continuing, this step is optional"
    return 1
  fi
  say "- chess.com package downloaded from: \`$(cat "$ARTIFACTS_DIR/chesscom-source.txt")\`"
  say "- downloaded size: $(stat -c%s "$dl/chesscom.bin") bytes (kept outside artifacts on purpose)"
  unzip -l "$dl/chesscom.bin" > "$ARTIFACTS_DIR/chesscom-archive.txt" 2>&1 || true
  say "- archive contents:"
  say '```'
  sed -n '1,12p' "$ARTIFACTS_DIR/chesscom-archive.txt" >> "$ARTIFACTS_DIR/summary.md"
  say '```'
}

install_chesscom() {
  local dl="$CHESS_DL_DIR"
  local dir="$dl/chesscom"
  rm -rf "$dir"; mkdir -p "$dir"
  unzip -o -q "$dl/chesscom.bin" -d "$dir" || { say "- chess.com APK: unpack failed (optional extra)"; return 1; }

  local apks=()
  while IFS= read -r f; do apks+=("$f"); done < <(find "$dir" -maxdepth 1 -name '*.apk' | sort)
  if [ "${#apks[@]}" -eq 0 ]; then say "- chess.com APK: archive has no .apk files (optional extra)"; return 1; fi

  if [ -f "$dir/manifest.json" ]; then
    cp "$dir/manifest.json" "$ARTIFACTS_DIR/chesscom-manifest.json"
    say "- mirror manifest: \`$(tr -d '\n' < "$dir/manifest.json" | cut -c1-200)\`"
  fi
  say "- apk files in the archive: $(printf '%s ' "$(basename -a "${apks[@]}" | tr '\n' ' ')")"

  step "install chess.com (${#apks[@]} apk part(s))"
  # Install every part, arm64 split included: the installer accepts it, and leaving it
  # out would hide whether the app really needs its native libraries on this ABI.
  $ADB install-multiple -r -t "${apks[@]}" 2>&1 | tee "$ARTIFACTS_DIR/chesscom-install.txt" || true
  if ! grep -q "Success" "$ARTIFACTS_DIR/chesscom-install.txt"; then
    log "install-multiple with every part failed; retrying without the arm64 split"
    local lean=()
    local f
    for f in "${apks[@]}"; do
      case "$(basename "$f")" in
        *arm64*|*armeabi*|*armv7*) continue ;;
      esac
      lean+=("$f")
    done
    $ADB install-multiple -r -t "${lean[@]}" 2>&1 | tee -a "$ARTIFACTS_DIR/chesscom-install.txt" || true
  fi
  if ! grep -q "Success" "$ARTIFACTS_DIR/chesscom-install.txt"; then
    say "- chess.com APK: **install failed** on this emulator (optional extra, does not affect the proof)"
    log "chess.com install failed; continuing, this step is optional"
    return 1
  fi

  step "verify the installed chess.com package"
  $ADB shell pm list packages 2>/dev/null | tr -d '\r' > "$ARTIFACTS_DIR/packages-chesscom.txt"
  if ! grep -qx "package:${CHESS_PKG}" "$ARTIFACTS_DIR/packages-chesscom.txt"; then
    say "- chess.com APK: installed package is not \`${CHESS_PKG}\`, ignoring it (optional extra)"
    return 1
  fi
  $ADB shell dumpsys package "$CHESS_PKG" 2>/dev/null | grep -m2 -E 'versionName|versionCode' \
    | tee "$ARTIFACTS_DIR/chesscom-version.txt" || true
  local ver
  ver="$(tr -d '\r' < "$ARTIFACTS_DIR/chesscom-version.txt" | tr '\n' ' ')"
  say "- installed package: \`$CHESS_PKG\`"
  say "- installed version: \`$ver\`"
  say "- native ABIs shipped: \`$(find "$dir" -maxdepth 1 -name 'config.*_*.apk' -printf '%f ' 2>/dev/null)\`"
}

launch_chesscom() {
  step "launch chess.com"
  $ADB shell am force-stop "$CHESS_PKG" >/dev/null 2>&1 || true
  $ADB shell monkey -p "$CHESS_PKG" -c android.intent.category.LAUNCHER 1 \
    > "$ARTIFACTS_DIR/chesscom-launch.txt" 2>&1 || true
  local waited=0 pid=""
  while [ "$waited" -lt 60 ]; do
    pid="$($ADB shell pidof "$CHESS_PKG" 2>/dev/null | tr -d '\r\n')"
    if [ -n "$pid" ] && $ADB shell dumpsys activity activities 2>/dev/null | grep -q "$CHESS_PKG"; then
      break
    fi
    sleep 5; waited=$((waited + 5))
  done
  sleep 10
  $ADB shell dumpsys activity activities 2>/dev/null | grep -m2 -E 'mResumedActivity|ResumedActivity' \
    | tee "$ARTIFACTS_DIR/chesscom-resumed.txt" || true
  echo "${pid:-none}" > "$ARTIFACTS_DIR/chesscom-pid.txt"
  say "- chess.com pid after launch: \`${pid:-none}\`"
  say "- resumed activity: \`$(head -1 "$ARTIFACTS_DIR/chesscom-resumed.txt" 2>/dev/null | sed 's/^ *//')\`"

  $ADB exec-out screencap -p > "$ARTIFACTS_DIR/screenshots/05-chesscom-first.png"
  [ -s "$ARTIFACTS_DIR/screenshots/05-chesscom-first.png" ] || die "the chess.com screenshot came out empty"
  say "- screenshot: \`screenshots/05-chesscom-first.png\`"
  $ADB shell uiautomator dump /sdcard/ui-chess.xml > /dev/null 2>&1 || true
  $ADB pull /sdcard/ui-chess.xml "$ARTIFACTS_DIR/ui-chesscom.xml" > /dev/null 2>&1 || true

  # Say plainly why chess.com is not running, instead of skipping it.
  if [ -z "$pid" ]; then
    $ADB logcat -d -v threadtime 2>/dev/null | grep -iE "com\.chess|FATAL EXCEPTION|UnsatisfiedLink|INSTALL_FAILED|dlopen|abi" \
      | tail -60 > "$ARTIFACTS_DIR/chesscom-failure.txt" || true
    tail -20 "$ARTIFACTS_DIR/chesscom-failure.txt" || true
    say ""
    say "## chess.com did not start on this emulator"
    say ""
    say "It installed as \`$CHESS_PKG\` but no process was running 60s after launch. Exact lines from logcat are in \`chesscom-failure.txt\`; the likely cause is that chess.com ships arm64 native code and this emulator is x86_64. This is the optional extra, so the proof is unaffected."
    return 1
  fi
}

chesscom_with_overlay() {
  step "bring chess.com back to the front under the running overlay"
  $ADB shell monkey -p "$CHESS_PKG" -c android.intent.category.LAUNCHER 1 > "$ARTIFACTS_DIR/chesscom-relaunch.txt" 2>&1 || true
  sleep 6
  # Re-trigger overlay service so its panel is (re)shown above the foreground app.
  $ADB shell am start-foreground-service -n "$APP_ID/.OverlayService" -a start > "$ARTIFACTS_DIR/overlay-restart.txt" 2>&1 \
    || $ADB shell am startservice -n "$APP_ID/.OverlayService" -a start >> "$ARTIFACTS_DIR/overlay-restart.txt" 2>&1 || true
  sleep 5
  $ADB shell dumpsys activity activities 2>/dev/null | grep -m2 -E 'mResumedActivity|ResumedActivity' \
    | tee "$ARTIFACTS_DIR/chesscom-resumed-final.txt" || true
  $ADB exec-out screencap -p > "$ARTIFACTS_DIR/screenshots/06-overlay-over-chesscom.png"
  [ -s "$ARTIFACTS_DIR/screenshots/06-overlay-over-chesscom.png" ] \
    || die "the overlay-over-chess.com screenshot came out empty"
  $ADB shell dumpsys window 2>/dev/null | grep -E "Window\\{.*$APP_ID|mCurrentFocus" > "$ARTIFACTS_DIR/windows-final.txt" || true
  local appwin chessfront
  appwin="$(grep -c "$APP_ID" "$ARTIFACTS_DIR/windows-final.txt" 2>/dev/null || echo 0)"
  chessfront="$(grep -c "$CHESS_PKG" "$ARTIFACTS_DIR/chesscom-resumed-final.txt" 2>/dev/null || echo 0)"
  say "- screenshot: \`screenshots/06-overlay-over-chesscom.png\`"
  say "- overlay windows from \`$APP_ID\` while chess.com is in front: $appwin"
  say "- chess.com in the resumed activity line: $chessfront"
  [ "$appwin" -ge 1 ] || die "no overlay window from $APP_ID was on screen over chess.com (see artifacts/windows-final.txt)"
  [ "$chessfront" -ge 1 ] || die "chess.com was not the resumed activity when the final screenshot was taken (see artifacts/chesscom-resumed-final.txt)"
}

chrome_chess_with_overlay() {
  step "chess.com in Chrome, under the running overlay (must pass)"
  local chrome=com.android.chrome
  if ! $ADB shell pm list packages 2>/dev/null | tr -d '\r' | grep -qx "package:${chrome}"; then
    die "Chrome is not installed on this image, so chess.com cannot be opened in the browser"
  fi
  local url="https://www.chess.com/play/online"
  $ADB shell am start -a android.intent.action.VIEW -d "$url" -p "$chrome" \
    > "$ARTIFACTS_DIR/chrome-open.txt" 2>&1 || true

  # Chrome's first run is a real gate: until "Accept & continue" is pressed the page
  # never loads. Match it through the parsed dump (tap_text.py), not a raw grep, because
  # the button text arrives as "Accept &amp; continue" in the XML.
  local waited=0 found=0
  while [ "$waited" -lt 210 ]; do
    sleep 10; waited=$((waited + 10))
    $ADB shell uiautomator dump /sdcard/ui-chrome.xml > /dev/null 2>&1 || true
    $ADB pull /sdcard/ui-chrome.xml "$ARTIFACTS_DIR/ui-chrome.xml" > /dev/null 2>&1 || true
    if [ ! -s "$ARTIFACTS_DIR/ui-chrome.xml" ]; then
      log "no UI dump yet (${waited}s)"
      continue
    fi
    if python3 "$HERE/tap_text.py" "$ARTIFACTS_DIR/ui-chrome.xml" "accept" > /dev/null 2>&1; then
      log "dismissed Chrome's first-run screen at ${waited}s"
      sleep 8
      continue
    fi
    if grep -qi "chess\.com" "$ARTIFACTS_DIR/ui-chrome.xml" 2>/dev/null; then
      log "chess.com content is on screen after ${waited}s"
      found=1
      break
    fi
    log "waiting for chess.com to render (${waited}s)"
  done

  if [ "$found" != 1 ]; then
    $ADB exec-out screencap -p > "$ARTIFACTS_DIR/screenshots/06-chrome-not-chesscom.png" || true
    say "- screenshot: \`screenshots/06-chrome-not-chesscom.png\` (Chrome never showed chess.com)"
    say "- last Chrome UI dump: \`ui-chrome.xml\`"
    die "Chrome never showed chess.com within 210s; the screenshot is saved as 06-chrome-not-chesscom.png rather than claimed as proof"
  fi

  sleep 5
  $ADB exec-out screencap -p > "$ARTIFACTS_DIR/screenshots/06-overlay-over-chess-in-chrome.png"
  [ -s "$ARTIFACTS_DIR/screenshots/06-overlay-over-chess-in-chrome.png" ] \
    || die "the overlay-over-chess.com-in-Chrome screenshot came out empty"
  $ADB shell uiautomator dump /sdcard/ui-chrome-final.xml > /dev/null 2>&1 || true
  $ADB pull /sdcard/ui-chrome-final.xml "$ARTIFACTS_DIR/ui-chrome-final.xml" > /dev/null 2>&1 || true
  $ADB shell dumpsys activity activities 2>/dev/null | grep -m2 -E 'mResumedActivity|ResumedActivity' \
    | tee "$ARTIFACTS_DIR/chrome-resumed.txt" || true
  $ADB shell dumpsys window 2>/dev/null | grep -E "Window\{.*$APP_ID" > "$ARTIFACTS_DIR/windows-chrome.txt" || true
  local appwin
  appwin="$(grep -c "$APP_ID" "$ARTIFACTS_DIR/windows-chrome.txt" 2>/dev/null || echo 0)"
  say "- screenshot: \`screenshots/06-overlay-over-chess-in-chrome.png\`"
  say "- chess.com text present in the final Chrome dump: $(grep -ci 'chess\.com' "$ARTIFACTS_DIR/ui-chrome-final.xml" 2>/dev/null || echo 0) line(s)"
  say "- resumed activity: \`$(head -1 "$ARTIFACTS_DIR/chrome-resumed.txt" 2>/dev/null | sed 's/^ *//')\`"
  say "- overlay windows from \`$APP_ID\` over Chrome: $appwin"
  [ "$appwin" -ge 1 ] || die "no overlay window from $APP_ID was on screen over Chrome (see artifacts/windows-chrome.txt)"
}
