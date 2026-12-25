"""Temporary: shows where the sound of the emulator gets lost."""
import os
import subprocess
import sys
import threading
import time
import numpy as np
from check_app_switching import adb, shell, PACKAGE
from fake_iphone import App, Music, Phone
apk, wav = sys.argv[1:]


def open_udp(port):
    adb("emu", "redir", "add", f"udp:{port}:{port}")
    return "127.0.0.1", port


subprocess.run(["adb", "install", "-r", "-g", apk], check=True)
for a, b in ((17000, 7000), (15000, 5000)):
    adb("emu", "redir", "add", f"tcp:{a}:{b}")
phone = Phone(17000, 15000, open_udp)
app = App("A", 440, "red", "Song", "Artist")
phone.tone(440)
print(shell("getprop | grep -i -E 'audio|ro.hardware'; ls -l /vendor/lib*/hw | grep audio"))
os.system("grep -i audio ~/.android/avd/tv.avd/*.ini; which pactl")
shell(f"am start -W -n {PACKAGE}/.MainActivity")
time.sleep(10)
music = Music(phone)
threading.Thread(target=lambda: music.play(app), daemon=True).start()


def measure(label, seconds):
    for second in range(seconds):
        time.sleep(1)
        data = open(wav, "rb").read()
        pcm = np.frombuffer(data[44:44 + (len(data) - 44) // 2 * 2], "<i2").astype(int)
        print(label, second, len(data), data[:44].hex() if second == 0 else "",
              "peak", np.abs(pcm).max(initial=0), "last", np.abs(pcm[-88200:]).max(initial=0), flush=True)


measure("start", 8)
print(shell("cmd media_session volume --stream 3 --get; cmd media_session volume --stream 3 --set 15"))
measure("volume", 5)
print(shell("dumpsys audio | grep -A8 'STREAM_MUSIC:'"))
print(shell("dumpsys media.audio_flinger | grep -v '^ *$' | head -170"))
print(shell("logcat -d | grep -i -E 'audio_hw|ranchu|AudioFlinger|AudioTrack|pcm' | tail -40"))
