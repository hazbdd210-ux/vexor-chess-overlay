#!/usr/bin/env bash
# Shared emulator boot helpers for CI. Sourced by the job scripts.
# Deliberately avoids third-party emulator actions: we create the AVD, start the
# emulator, and poll boot ourselves so every failure leaves a log behind.

set -uo pipefail

: "${ANDROID_SDK_ROOT:=${ANDROID_HOME:-/usr/local/lib/android/sdk}}"
: "${ARTIFACTS_DIR:=artifacts}"
: "${BOOT_TIMEOUT_SECONDS:=600}"
: "${EMULATOR_PORT:=5554}"
: "${AVD_NAME:=ci_avd}"
: "${SYSTEM_IMAGE:=system-images;android-30;google_apis;x86_64}"
: "${AVD_DEVICE:=pixel_5}"
: "${EMU_RAM:=3072}"

export ANDROID_SDK_ROOT
export ANDROID_HOME="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
export PATH="$ANDROID_SDK_ROOT/platform-tools:$ANDROID_SDK_ROOT/emulator:$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$PATH"

ADB="adb -s emulator-${EMULATOR_PORT}"
EMU_BIN="$ANDROID_SDK_ROOT/emulator/emulator"
EMU_PID=""

log()  { printf '%s\n' "$*"; }
say()  { printf '%s\n' "$*" >> "$ARTIFACTS_DIR/summary.md"; }
step() { log ""; log "==== $* ===="; }

die() {
  local msg="$*"
  log ""
  log "FAILED: $msg"
  say ""
  say "**FAILED:** $msg"
  exit 1
}

env_report() {
  step "runner environment"
  { uname -a; echo; nproc; free -m; df -h; } 2>&1 | tee "$ARTIFACTS_DIR/environment.txt"
  {
    echo "ANDROID_SDK_ROOT=$ANDROID_SDK_ROOT"
    echo "ANDROID_HOME=$ANDROID_HOME"
    echo "SYSTEM_IMAGE=$SYSTEM_IMAGE"
    echo "AVD_NAME=$AVD_NAME"
    echo "EMU_BIN=$EMU_BIN"
  } | tee -a "$ARTIFACTS_DIR/environment.txt"
}

check_kvm() {
  step "KVM check and access"
  [ -x "$EMU_BIN" ] || die "emulator binary is missing at $EMU_BIN; install the SDK before checking KVM"
  {
    ls -la /dev/kvm || true
    id || true
    egrep -c '(vmx|svm)' /proc/cpuinfo || true
  } 2>&1 | tee "$ARTIFACTS_DIR/kvm.txt"
  if [ ! -e /dev/kvm ]; then
    die "/dev/kvm is missing on this runner, so no emulator can boot with acceleration."
  fi

  # /dev/kvm existing is not the same as being usable. The runner user often lands in
  # no group that may open it, the emulator then falls back to software emulation and
  # the boot looks like a hang. Make the device world-writable for this job and re-check.
  if ! "$EMU_BIN" -accel-check 2>&1 | tee -a "$ARTIFACTS_DIR/kvm.txt" | grep -qi "is installed and usable"; then
    log "accel-check says KVM is not usable; applying the udev rule and retrying"
    echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' \
      | sudo tee /etc/udev/rules.d/99-kvm4all.rules | tee -a "$ARTIFACTS_DIR/kvm.txt"
    sudo udevadm control --reload-rules || true
    sudo udevadm trigger --name-match=kvm || true
    sleep 2
    "$EMU_BIN" -accel-check 2>&1 | tee -a "$ARTIFACTS_DIR/kvm.txt" || true
  fi

  if "$EMU_BIN" -accel-check 2>&1 | grep -qi "is installed and usable"; then
    say "- KVM: usable by the emulator (\`emulator -accel-check\`)"
  else
    say "- KVM: **not usable** by the emulator; boot will be software-emulated and slow"
  fi
  if [ ! -r /dev/kvm ] || [ ! -w /dev/kvm ]; then
    say "- /dev/kvm is not readable/writable by this user after the udev rule"
  fi
}

install_sdk() {
  step "install emulator packages: $SYSTEM_IMAGE"
  yes | sdkmanager --licenses > "$ARTIFACTS_DIR/sdkmanager-licenses.log" 2>&1 || true
  sdkmanager --install "platform-tools" "emulator" "platforms;android-30" "$SYSTEM_IMAGE" \
    > "$ARTIFACTS_DIR/sdkmanager-install.log" 2>&1 \
    || { tail -40 "$ARTIFACTS_DIR/sdkmanager-install.log"; die "sdkmanager could not install $SYSTEM_IMAGE"; }
  [ -x "$EMU_BIN" ] || die "emulator binary not found at $EMU_BIN after install"
  adb version | tee "$ARTIFACTS_DIR/adb-version.txt"
  "$EMU_BIN" -version | tee "$ARTIFACTS_DIR/emulator-version.txt"
}

create_avd() {
  step "create AVD $AVD_NAME"
  mkdir -p "$ANDROID_AVD_HOME"
  echo "no" | avdmanager create avd -n "$AVD_NAME" -k "$SYSTEM_IMAGE" --device "$AVD_DEVICE" --force \
    > "$ARTIFACTS_DIR/avdmanager.log" 2>&1 \
    || echo "no" | avdmanager create avd -n "$AVD_NAME" -k "$SYSTEM_IMAGE" --force \
         >> "$ARTIFACTS_DIR/avdmanager.log" 2>&1 \
    || { tail -30 "$ARTIFACTS_DIR/avdmanager.log"; die "avdmanager could not create the AVD"; }

  local cfg="$ANDROID_AVD_HOME/$AVD_NAME.avd/config.ini"
  if [ -f "$cfg" ]; then
    {
      echo "hw.ramSize=$EMU_RAM"
      echo "hw.keyboard=yes"
      echo "disk.dataPartition.size=6G"
      echo "hw.gpu.enabled=yes"
      echo "hw.gpu.mode=swiftshader_indirect"
      echo "showDeviceFrame=no"
    } >> "$cfg"
    cp "$cfg" "$ARTIFACTS_DIR/avd-config.ini" 2>/dev/null || true
  fi
  avdmanager list avd | tee "$ARTIFACTS_DIR/avdmanager-list.txt"
}

start_emulator() {
  local gpu="$1"
  local logf="$ARTIFACTS_DIR/emulator-$gpu.log"
  step "start emulator (-gpu $gpu)"
  adb kill-server >/dev/null 2>&1 || true
  adb start-server >/dev/null 2>&1 || true
  "$EMU_BIN" -avd "$AVD_NAME" \
    -port "$EMULATOR_PORT" \
    -no-window -no-audio -no-boot-anim -no-metrics \
    -no-snapshot -no-snapshot-save -no-snapshot-load \
    -gpu "$gpu" \
    -camera-back none -camera-front none \
    -memory "$EMU_RAM" \
    -accel on \
    -verbose \
    > "$logf" 2>&1 &
  EMU_PID=$!
  echo "$EMU_PID" > "$ARTIFACTS_DIR/emulator.pid"
  log "emulator pid $EMU_PID, log $logf"
  sleep 5
  if ! kill -0 "$EMU_PID" 2>/dev/null; then
    log "emulator process exited within 5s of start; last log lines:"
    tail -40 "$logf" || true
    return 1
  fi
  return 0
}

emulator_diagnostics() {
  step "emulator diagnostics"
  {
    echo "--- adb devices"; adb devices -l || true
    echo "--- emulator log tail"; tail -120 "$ARTIFACTS_DIR"/emulator-*.log 2>/dev/null || true
    echo "--- qemu processes"; ps aux | grep -i -E 'qemu|emulator' | grep -v grep || true
    echo "--- boot props"; $ADB shell getprop 2>&1 | head -80 || true
    echo "--- logcat tail"; $ADB logcat -d -t 300 2>&1 || true
  } >> "$ARTIFACTS_DIR/boot-failure.txt" 2>&1
  tail -30 "$ARTIFACTS_DIR/boot-failure.txt" || true
}

wait_for_boot() {
  step "wait for boot (timeout ${BOOT_TIMEOUT_SECONDS}s)"
  local deadline=$(( SECONDS + BOOT_TIMEOUT_SECONDS ))
  adb start-server >/dev/null 2>&1 || true
  if ! timeout 300 adb wait-for-device; then
    log "adb never saw a device within 300s"
    emulator_diagnostics
    return 1
  fi
  log "adb sees the device: $(adb devices | tr '\n' ' ')"
  while [ "$SECONDS" -lt "$deadline" ]; do
    if ! kill -0 "$EMU_PID" 2>/dev/null; then
      log "emulator process died while waiting for boot"
      emulator_diagnostics
      return 1
    fi
    local booted anim devboot
    booted=$($ADB shell getprop sys.boot_completed 2>/dev/null | tr -d '\r\n')
    devboot=$($ADB shell getprop dev.bootcomplete 2>/dev/null | tr -d '\r\n')
    anim=$($ADB shell getprop init.svc.bootanim 2>/dev/null | tr -d '\r\n')
    if [ "$booted" = "1" ] || [ "$devboot" = "1" ]; then
      log "sys.boot_completed=1 after ${SECONDS}s (bootanim=$anim)"
      return 0
    fi
    log "waiting for boot: sys.boot_completed='$booted' dev.bootcomplete='$devboot' bootanim='$anim' elapsed=${SECONDS}s"
    sleep 5
  done
  log "boot did not complete within ${BOOT_TIMEOUT_SECONDS}s"
  emulator_diagnostics
  return 1
}

boot_emulator() {
  local gpu
  for gpu in swiftshader_indirect swiftshader; do
    if start_emulator "$gpu"; then
      if wait_for_boot; then
        say "- Emulator booted with \`-gpu $gpu\`"
        return 0
      fi
      log "boot failed with -gpu $gpu; stopping and retrying"
      kill "$EMU_PID" 2>/dev/null || true
      sleep 5
      kill -9 "$EMU_PID" 2>/dev/null || true
      adb kill-server >/dev/null 2>&1 || true
    fi
  done
  return 1
}

post_boot_setup() {
  step "post-boot setup"
  $ADB shell input keyevent KEYCODE_WAKEUP || true
  $ADB shell wm dismiss-keyguard || true
  $ADB shell svc power stayon true || true
  $ADB shell settings put global window_animation_scale 0 || true
  $ADB shell settings put global transition_animation_scale 0 || true
  $ADB shell settings put global animator_duration_scale 0 || true
  $ADB shell settings put secure immersive_mode_confirmations confirmed || true
  # Dismiss any "System UI isn't responding" dialog that would cover the app.
  $ADB shell input keyevent KEYCODE_BACK || true
  sleep 2
  $ADB shell dumpsys window windows 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | tee "$ARTIFACTS_DIR/focus-after-boot.txt" || true
}
