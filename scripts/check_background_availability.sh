#!/usr/bin/env bash
# Checks on a connected Android TV or emulator that the receiver stays available without its screen.
# Usage: scripts/check_background_availability.sh path/to/app.apk
set -uo pipefail

package=com.tvplayair.receiver
apk=${1:?"Usage: $0 app.apk"}
idle_seconds=${IDLE_SECONDS:-75}
failures=0

report() {
  if [ "$1" = 0 ]; then echo "OK    $2"; else echo "FAIL  $2"; failures=$((failures + 1)); fi
}

session_pid() { adb shell pidof "$package:session" | tr -d '\r'; }
ui_pid() { adb shell pidof "$package" | tr -d '\r'; }

wait_for_receiver() {
  local deadline=$((SECONDS + $1))
  while [ "$SECONDS" -lt "$deadline" ]; do
    curl -s -o /dev/null --max-time 3 http://127.0.0.1:17000/server-info && return 0
    sleep 2
  done
  return 1
}

check_receiver() {
  local stage=$1
  wait_for_receiver "${2:-10}"
  report $? "$stage: the AirPlay port answers"
  adb shell dumpsys activity services "$package/.session.SessionService" | grep -q "isForeground=true"
  report $? "$stage: the receiver is a foreground service"
}

adb install -r -g "$apk" > /dev/null || exit 1
adb forward tcp:17000 tcp:7000 > /dev/null
adb logcat -c
adb shell am start -W -n "$package/.MainActivity" > /dev/null
check_receiver "open" 60
first_pid=$(session_pid)

adb shell input keyevent KEYCODE_HOME
sleep "$idle_seconds"
check_receiver "minimized for ${idle_seconds}s"
[ "$(session_pid)" = "$first_pid" ]
report $? "minimized: the receiver process did not restart"
adb shell dumpsys activity processes "$package" | grep -E "isFrozen=true|frozen=true"
[ $? -ne 0 ]
report $? "minimized: no process of the app is frozen"

adb shell am start -W -n "$package/.MainActivity" > /dev/null
adb shell input keyevent KEYCODE_BACK
sleep 20
check_receiver "closed with Back"

if adb root > /dev/null 2>&1; then
  adb wait-for-device
  sleep 3
  adb forward tcp:17000 tcp:7000 > /dev/null
  adb shell input keyevent KEYCODE_HOME
  ui=$(ui_pid)
  [ -n "$ui" ] && adb shell kill -9 "$ui"
  adb shell kill -9 "$(session_pid)"
  check_receiver "killed in the background" 120
fi

echo "--- mDNS"
adb shell dumpsys servicediscovery 2> /dev/null | grep -iE "airplay|raop" | tail -20
echo "--- log"
adb logcat -d -v time | grep -E "TVPlayAirDiag|MdnsAdvertiser|SessionService|ActivityManager.*tvplayair|ForegroundService|FATAL|AndroidRuntime" | tail -120
echo "$failures check(s) failed"
[ "$failures" = 0 ]
