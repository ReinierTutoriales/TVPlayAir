"""Temporary: explains the gaps in the sound of a long video."""
import functools
import http.server
import subprocess
import sys
import threading
import time
from datetime import datetime
from pathlib import Path
import numpy as np
import check_app_switching as c
from fake_iphone import App, Phone, Video
apk, wav, mode = sys.argv[1:]
out = Path("out")
c.make_media(out / "media")
server = http.server.ThreadingHTTPServer(("127.0.0.1", c.MEDIA_PORT), functools.partial(c.RangeHandler, directory=str(out / "media")))
threading.Thread(target=server.serve_forever, daemon=True).start()
subprocess.run(["adb", "install", "-r", "-g", apk], check=True)
c.adb("logcat", "-G", "8M")
c.adb("logcat", "-c")
for a, b in ((17000, 7000), (15000, 5000)):
    c.adb("emu", "redir", "add", f"tcp:{a}:{b}")
phone = Phone(17000, 15000, lambda port: ("127.0.0.1", port))
app = App("V", 660, "blue", video=f"http://10.0.2.2:{c.MEDIA_PORT}/blue.mp4")
c.shell(f"am start -W -n {c.PACKAGE}/.MainActivity")
time.sleep(10)
if mode == "blind":
    c.Tv._watch = lambda self: None
offset = float(c.shell("date +%s.%N")) - time.monotonic()
tv = c.Tv([app], wav)
video = Video(phone, app)
video.locked = True
load = []
for _ in range(170):
    time.sleep(1)
    load.append(open("/proc/loadavg").read().split()[0])
tv.stop()
log = c.adb("logcat", "-d", "-v", "epoch").decode(errors="replace").splitlines()
print("load", load[::10])
last = None
gaps = []
zeros = 0
for at, chunk in tv.chunks:
    if last and at - last > 0.12:
        gaps.append((last, at, "no data"))
    last = at
    pcm = np.frombuffer(chunk[:len(chunk) // 2 * 2], "<i2")
    zeros = zeros + len(pcm) if not pcm.any() else 0
    if zeros > 0.1 * 2 * tv.rate:
        if gaps and gaps[-1][2] == "zeros" and at - gaps[-1][1] < 0.1:
            gaps[-1] = (gaps[-1][0], at, "zeros")
        else:
            gaps.append((at - zeros / 2 / tv.rate, at, "zeros"))
for start, end, kind in gaps:
    print(f"GAP {start - tv.started:.2f} {end - start:.2f}s {kind}")
    if start - tv.started > 4:
        for line in log:
            try:
                at = float(line.split()[0]) - offset
            except (ValueError, IndexError):
                continue
            if start - 1.2 < at < end + 0.5:
                print(f"    {at - tv.started:.2f} {line[20:230]}")
print("SOUND", [(n, round(a - tv.started, 1), round(b - tv.started, 1)) for n, a, b in c.runs(tv.sounds())])
print("bytes", sum(len(x) for _, x in tv.chunks) / 4 / tv.rate, "seconds of", tv.stopped - tv.started)
