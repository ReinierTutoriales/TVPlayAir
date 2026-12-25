"""Temporary: shows where the sound of the emulator gets lost."""
import os
import subprocess
import sys
import threading
import time
import numpy as np
from check_app_switching import adb, shell, open_udp, PACKAGE
from fake_iphone import App, Music, Phone
apk, wav = sys.argv[1:]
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
for second in range(14):
    time.sleep(1)
    data = open(wav, "rb").read()
    pcm = np.frombuffer(data[44:44 + (len(data) - 44) // 2 * 2], "<i2").astype(int)
    print(second, len(data), "peak", np.abs(pcm).max(initial=0), "peak of the last second", np.abs(pcm[-88200:]).max(initial=0), flush=True)
print(shell("dumpsys audio | grep -A8 'STREAM_MUSIC:'"))
print(shell("dumpsys media.audio_flinger | grep -v '^ *$' | head -170"))
print(shell("logcat -d | grep -i -E 'audio_hw|ranchu|AudioFlinger|AudioTrack|pcm' | tail -40"))
