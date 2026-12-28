#!/usr/bin/env bash
# Exercise service startup, IPC, audio focus and native output on Android TV 7, 8 and 9.
set -eu
package=com.tvplayair.receiver
trap 'adb logcat -d | grep -E "AndroidRuntime|TVPlayAir|AirPlay|Raop|OboeAudioConsumer|SessionService|linker" | tail -100 || true' EXIT
adb install -r -g "${1:?Path to the APK}"
adb forward tcp:17000 tcp:7000
adb forward tcp:15000 tcp:5000
# Android 8 can refuse this while its log is busy.
for attempt in 1 2 3 4 5; do
    if adb logcat -c; then break; fi
    if [ "$attempt" = 5 ]; then exit 1; fi
    sleep 2
done
adb shell am start -W -n "$package/.MainActivity"
for _ in $(seq 30); do
    if curl -fsS --max-time 2 http://127.0.0.1:17000/server-info -o /dev/null 2>/dev/null; then break; fi
    sleep 2
done
curl -fsS --max-time 5 http://127.0.0.1:17000/server-info -o /dev/null
adb shell dumpsys activity services "$package/.session.SessionService" | grep 'isForeground=true'
adb shell input keyevent KEYCODE_HOME
sleep 5
python3 scripts/fake_music_sender.py --port 15000 --seconds 10 --artwork app/src/main/res/mipmap-xhdpi/tv_banner.png
adb logcat -d > legacy.log
grep 'TVPlayAirOboe.*Oboe stream opened' legacy.log
# The TV apps of the emulator can fail on their own. Only this one matters.
if grep -E 'Unable to (read|share) the cover' legacy.log; then exit 1; fi
if grep -E "AndroidRuntime: Process: $package|>>> $package" legacy.log; then exit 1; fi
curl -fsS --max-time 5 http://127.0.0.1:17000/server-info -o /dev/null
