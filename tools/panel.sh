#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Drive a debug build of WakePanel over adb (emulator or device).
#
#   tools/panel.sh cmd --es sim walk          # send a debug command (see DebugCommandReceiver)
#   tools/panel.sh dump                       # hub state (display, detector numbers, event log)
#   tools/panel.sh power                      # wakefulness and brightness override from dumpsys
#   tools/panel.sh shot out.png               # screenshot
#   tools/panel.sh lux 300                    # set the emulator's light sensor
#   tools/panel.sh deploy [host:port]         # build the debug APK, install it and start the panel
#
# deploy over Wi-Fi: on the tablet, Developer options -> Wireless debugging -> "Pair
# device with pairing code", then once `adb pair <ip>:<pair-port> <code>` here.
# After that `tools/panel.sh deploy <ip>:<port>` (the port shown under Wireless
# debugging; it changes after a reboot). With several devices, set ANDROID_SERIAL.
set -euo pipefail
ADB="${ADB:-adb}"
PKG="${PKG:-de.patrick_banholzer.wakepanel.debug}"
case "${1:-}" in
  cmd) shift; "$ADB" shell am broadcast -a de.patrick_banholzer.wakepanel.debug.CMD -p "$PKG" -f 0x01000020 "$@" | sed -n 's/^Broadcast completed: result=0, data="\(.*\)/\1/p; /^[a-z]/p' ;;
  dump) "$ADB" shell dumpsys activity service "$PKG/de.patrick_banholzer.wakepanel.sensing.SensorService" | sed -n '/display=/,$p' ;;
  power) "$ADB" shell dumpsys power | grep -E 'mWakefulness=|mScreenBrightnessOverrideFromWindowManager|mHoldingDisplaySuspendBlocker' ;;
  shot) "$ADB" exec-out screencap -p > "${2:-screen.png}" ;;
  lux) "$ADB" emu sensor set light "$2" ;;
  start) "$ADB" shell am start -n "$PKG/de.patrick_banholzer.wakepanel.ui.KioskActivity" ;;
  deploy)
    if [[ -n "${2:-}" ]]; then
      "$ADB" connect "$2" | grep -q "connected to" || { echo "adb connect $2 failed" >&2; exit 1; }
      export ANDROID_SERIAL="$2"
    fi
    cd "$(dirname "$0")/.."
    ./gradlew -q :app:assembleGithubDebug
    # -d: a build from an older commit may have a lower versionCode than an update.
    "$ADB" install -r -d -t app/build/outputs/apk/github/debug/app-github-debug.apk
    "$ADB" shell am start -n "$PKG/de.patrick_banholzer.wakepanel.ui.KioskActivity" ;;
  *) sed -n '3,15p' "$0"; exit 1 ;;
esac
