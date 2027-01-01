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
  adb shell dumpsys activity services "$package/.session.SessionService" | grep "isForeground=true" > /dev/null
  report $? "$stage: the receiver is a foreground service"
}

# Plays "music" and checks which part of the app takes it.
audio_starts() { adb logcat -d | grep -c "OboeAudioConsumer.*start(gen="; }

resumed_activity() {
  adb shell dumpsys activity activities | grep -iE "topResumedActivity|mResumedActivity" | awk 'NR == 1 { print }'
}

app_on_screen() {
  local resumed
  resumed=$(adb shell dumpsys activity activities | grep -iE "topResumedActivity|mResumedActivity")
  printf '%s\n' "$resumed" | awk -v pkg="$package/" 'NR == 1 { exit ($0 ~ pkg ? 0 : 1) }'
}

start_music() {
  starts=$(audio_starts)
  python3 "$(dirname "$0")/fake_music_sender.py" --port 15000 --seconds "$1" > music.log 2>&1 &
  music=$!
  sleep 6
}

check_music_controls() {
  adb shell am start -W -n "$package/.MainActivity" > /dev/null
  sleep 5
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1
  adb shell cat /sdcard/ui.xml > ui.xml
  adb exec-out screencap -p > "$2.png"
  grep -q "Pista siguiente" ui.xml && grep -q "Pista anterior" ui.xml
  report $? "$1: the music screen offers previous and next"
}

forward() {
  adb forward tcp:17000 tcp:7000 > /dev/null
  adb forward tcp:15000 tcp:5000 > /dev/null
}

adb install -r -g "$apk" > /dev/null || exit 1
forward
adb logcat -G 8M
adb logcat -c
adb shell am start -W -n "$package/.MainActivity" > /dev/null
check_receiver "open" 60
first_pid=$(session_pid)
for service in _airplay _raop; do
  for _ in $(seq 15); do
    adb logcat -d -s MdnsAdvertiser | grep "Confirmed $service._tcp" > /dev/null && break
    sleep 2
  done
  adb logcat -d -s MdnsAdvertiser | grep "Confirmed $service._tcp" > /dev/null
  report $? "open: the TV sees its own $service service on the network"
done
# Close the questions about battery use and opening over other apps.
for _ in 1 2 3; do
  sleep 3
  resumed_activity
  app_on_screen && break
  adb shell input keyevent KEYCODE_BACK
done
adb shell am start -W -n "$package/.MainActivity" > /dev/null

adb shell input keyevent KEYCODE_HOME
sleep "$idle_seconds"
check_receiver "minimized for ${idle_seconds}s"
[ "$(session_pid)" = "$first_pid" ]
report $? "minimized: the receiver process did not restart"
adb shell dumpsys activity processes "$package" | grep -E "isFrozen=true|frozen=true"
[ $? -ne 0 ]
report $? "minimized: no process of the app is frozen"
# Each wake-up costs energy all day, because the receiver never closes.
wakeups() {
  adb shell "for task in /proc/$first_pid/task/*; do
    echo \"\$(cat \$task/comm | tr ' ' _) \$(grep ^voluntary_ctxt_switches \$task/status | tr -dc 0-9)\"
  done" 2> /dev/null | tr -d '\r' | awk '{ sum[$1] += $2 } END { for (name in sum) print name, sum[name] }' | sort
}
wakeups > wakeups-before.txt
sleep 20
wakeups > wakeups-after.txt
echo "--- wake-ups per second of each receiver thread at rest"
join wakeups-before.txt wakeups-after.txt | awk '{ printf "%.1f %s\n", ($3 - $2) / 20, $1 }' | sort -rn | head -8
busiest=$(join wakeups-before.txt wakeups-after.txt | awk '{ rate = ($3 - $2) / 20; if (rate > top) top = rate } END { print int(top + 0.5) }')
[ -s wakeups-after.txt ] && [ "$busiest" -le 10 ]
report $? "minimized: no thread wakes up more than 10 times per second (${busiest:-?})"
start_music 25
[ "$(audio_starts)" -gt "$starts" ]
report $? "minimized: music plays"
check_music_controls "minimized" music-minimized
wait "$music"
report $? "minimized: the music session ends without errors"

adb shell input keyevent KEYCODE_BACK
sleep 20
check_receiver "closed with Back"
start_music 25
[ "$(audio_starts)" -gt "$starts" ]
report $? "closed with Back: music plays"
check_music_controls "closed with Back" music-closed
wait "$music"
report $? "closed with Back: the music session ends without errors"

adb shell appops set "$package" SYSTEM_ALERT_WINDOW allow
for stage in minimized closed; do
  if [ "$stage" = minimized ]; then
    adb shell am start -W -n "$package/.MainActivity" > /dev/null
    sleep 2
    adb shell input keyevent KEYCODE_HOME
  else
    adb shell am start -W -n "$package/.MainActivity" > /dev/null
    sleep 2
    adb shell input keyevent KEYCODE_BACK
    adb shell input keyevent KEYCODE_HOME
  fi
  sleep 12
  ! app_on_screen
  report $? "$stage with access: the app is not on screen"
  start_music 12
  app_on_screen
  report $? "$stage with access: music opens the app"
  wait "$music"
done

awake() { adb shell dumpsys power | grep "mWakefulness=Awake" > /dev/null; }
adb shell input keyevent KEYCODE_HOME
sleep 12
adb shell input keyevent KEYCODE_SLEEP
sleep 5
! awake
report $? "asleep: the screen is off"
start_music 12
awake && app_on_screen
report $? "asleep with access: music turns the screen on and opens the app"
wait "$music"
adb shell input keyevent KEYCODE_WAKEUP
sleep 3

adb shell input keyevent KEYCODE_HOME
sleep 5
old_pid=$(session_pid)
adb shell am crash "$old_pid"
sleep 2
check_receiver "after a crash in the background" 120
[ -n "$(session_pid)" ] && [ "$(session_pid)" != "$old_pid" ]
report $? "after a crash in the background: Android started a new process"

echo "--- mDNS"
adb shell dumpsys servicediscovery 2> /dev/null | grep -iE "airplay|raop" | tail -20
echo "--- log"
adb logcat -d -v time | grep -E "TVPlayAirDiag|MdnsAdvertiser|SessionService|ActivityManager.*tvplayair|ForegroundService|FATAL|AndroidRuntime|DacpController|OboeAudio|AudioContinuity" | tail -200
echo "$failures check(s) failed"
[ "$failures" = 0 ]
