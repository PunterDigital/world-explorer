#!/usr/bin/env bash
# Runs the phone tests on the emulator that is already running (CI).
# - Waits until Android has finished its start-up work, which can make Play services hang.
# - Android itself can still crash on the emulator and take the tests with it (#8901). Only then,
#   the emulator restarts and the tests run once more. A failed test or a crash of the app isn't
#   run again: it fails the job.
set -uo pipefail

android_pid() { adb shell pidof system_server 2>/dev/null | tr -d '\r'; }

# Until the phone is idle half of the time, twice in a row; 4 minutes at most.
wait_until_calm() {
  local calm=0 idle
  for _ in $(seq 1 48); do
    idle=$(adb shell vmstat 5 2 2>/dev/null | tail -1 | awk '{print $15}')
    if [ "${idle:-0}" -ge 50 ] 2>/dev/null; then calm=$((calm + 1)); else calm=0; fi
    if [ "$calm" -ge 2 ]; then echo "The phone is calm."; return; fi
  done
  echo "The phone is still busy; starting anyway."
}

restart_phone() {
  adb reboot
  sleep 10
  timeout 300 adb wait-for-device
  timeout 300 adb shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 1; done'
  adb shell settings put global hide_error_dialogs 1
  adb shell input keyevent 82
}

wait_until_calm
before=$(android_pid)
./gradlew connectedDebugAndroidTest && exit 0
after=$(android_pid)
if [ -n "$before" ] && [ "$before" = "$after" ]; then exit 1; fi

echo "::warning::Android crashed on the emulator during the tests. Restarting it and running them once more."
adb logcat -d | grep -E 'ANR in|WATCHDOG|FATAL EXCEPTION' | tail -40
restart_phone
wait_until_calm
./gradlew connectedDebugAndroidTest
