#!/usr/bin/env bash
# Saves a picture of every TVPlayAir screen from a connected Android TV or emulator.
# Usage: scripts/capture_screens.sh app.apk output-directory
# Needs ffmpeg and python3. The emulator reaches this computer at 10.0.2.2.
set -uo pipefail

package=com.tvplayair.receiver
apk=${1:?"Usage: $0 app.apk output-directory"}
out=${2:?"Usage: $0 app.apk output-directory"}
scripts=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$out"

shot() { adb exec-out screencap -p > "$out/$1.png"; echo "$1"; }
key() { for name in "$@"; do adb shell input keyevent "KEYCODE_$name"; sleep 0.7; done; }

media=$(mktemp -d)
trap 'kill $(jobs -p) 2> /dev/null; rm -rf "$media"' EXIT
ffmpeg -loglevel error -f lavfi -i "gradients=s=1000x1000:c0=0xE8543F:c1=0x3B1C6B:c2=0xF6B352:n=3:x0=100:y0=80:x1=900:y1=950:seed=7" \
  -frames:v 1 "$media/cover.jpg"
ffmpeg -loglevel error -f lavfi -i "mandelbrot=s=1280x720:r=24" -f lavfi -i "sine=frequency=330" \
  -t 40 -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:a aac -movflags +faststart "$media/video.mp4"
(cd "$media" && exec python3 -m http.server 18000 > /dev/null 2>&1) &

adb install -r -g "$apk" > /dev/null || exit 1
adb shell appops set "$package" SYSTEM_ALERT_WINDOW allow
adb shell dumpsys deviceidle whitelist "+$package" > /dev/null
adb forward tcp:17000 tcp:7000 > /dev/null
adb forward tcp:15000 tcp:5000 > /dev/null
adb shell am start -W -n "$package/.MainActivity" > /dev/null
sleep 12
shot 1-standby
key DPAD_CENTER
sleep 1
shot 2-settings
key DPAD_DOWN DPAD_DOWN DPAD_DOWN DPAD_DOWN DPAD_DOWN DPAD_DOWN DPAD_DOWN
shot 3-settings-end
key BACK

python3 "$scripts/fake_music_sender.py" --port 15000 --seconds 22 --title "Luces de la ciudad" \
  --artist "Marina Sol" --artwork "$media/cover.jpg" > /dev/null &
music=$!
sleep 7
shot 4-music
key DPAD_RIGHT
shot 5-music-next
sleep 8
shot 6-music-idle
wait "$music"
sleep 2
python3 "$scripts/fake_music_sender.py" --port 15000 --seconds 8 \
  --title "Un título bastante más largo de lo habitual que ocupa dos líneas" --artist "Artista invitado" > /dev/null &
music=$!
sleep 6
shot 7-music-no-cover
wait "$music"
sleep 2

curl -s -o /dev/null -X POST -H "Content-Type: text/parameters" -H "X-Apple-Session-ID: check" \
  --data-binary $'Content-Location: http://10.0.2.2:18000/video.mp4\nStart-Position: 0\n' http://127.0.0.1:17000/play
sleep 9
key DPAD_DOWN
shot 8-video-controls
sleep 7
shot 9-video
