#!/usr/bin/env python3
"""Uses the app on an Android TV emulator as a person does, and saves a picture and measures of each moment.

Usage: walk_app.py app.apk output-directory --sound tv.wav --part first|music|video|mirror|screens
Start the emulator as check_app_switching.py describes. This looks for problems: it shows, it does not judge.
"""
import argparse
import functools
import http.server
import random
import re
import subprocess
import threading
import time
from pathlib import Path

from check_app_switching import MEDIA_PORT, PACKAGE, RangeHandler, Tv, adb, connect_phone, shell
from fake_iphone import App, Mirror, Music, RemoteControl, Video

START = f"am start -W -n {PACKAGE}/.MainActivity"


class Ear(Tv):
    """Only listens. The screenshots of the parent would slow the TV down."""
    def _watch(self):
        pass


class Walk:
    def __init__(self, out):
        self.out = out
        self.count = 0
        self.out.mkdir(parents=True, exist_ok=True)

    def shot(self, name):
        self.count += 1
        path = self.out / f"{self.count:02d}-{name}.png"
        path.write_bytes(adb("exec-out", "screencap", "-p"))
        print(f"[{self.count:02d}] {name} | {self.front()}", flush=True)

    def front(self):
        found = re.search(r"(?:topResumedActivity|mResumedActivity).*? (\S+/\S+)",
                          shell("dumpsys activity activities"))
        return found[1] if found else "?"

    def key(self, *names, pause=0.6):
        for name in names:
            shell(f"input keyevent KEYCODE_{name}")
            time.sleep(pause)

    def texts(self, name):
        shell("uiautomator dump /sdcard/ui.xml")
        ui = shell("cat /sdcard/ui.xml")
        focused = re.findall(r'<node[^>]*focused="true"[^>]*>', ui)
        words = [word for word in re.findall(r'(?:text|content-desc)="([^"]+)"', ui)]
        print(f"     {name} texts: {words}", flush=True)
        print(f"     {name} focus: {[re.findall(r'bounds=.([^ ]+). ', node + ' ') for node in focused]}", flush=True)

    def measure(self, name, seconds=10):
        """Processor and memory of both processes."""
        def ticks():
            result = {}
            for process in (PACKAGE, f"{PACKAGE}:session"):
                pid = shell(f"pidof {process}").strip()
                if pid:
                    fields = shell(f"cat /proc/{pid}/stat").rsplit(")", 1)[-1].split()
                    result[process] = (pid, int(fields[11]) + int(fields[12]))
            return result
        before = ticks()
        time.sleep(seconds)
        after = ticks()
        for process, (pid, value) in after.items():
            used = (value - before.get(process, (pid, value))[1]) * 10 / seconds
            memory = re.search(r"TOTAL PSS:\s+(\d+)", shell(f"dumpsys meminfo {pid}"))
            graphics = re.search(r"Graphics:\s+(\d+)", shell(f"dumpsys meminfo {pid}"))
            print(f"     {name}: {process.removeprefix('com.tvplayair.')} pid {pid} cpu {used:.0f} ms/s "
                  f"memory {int(memory[1]) // 1024 if memory else '?'} MB "
                  f"(graphics {int(graphics[1]) // 1024 if graphics else '?'})", flush=True)

    def smoothness(self, name, action):
        shell(f"dumpsys gfxinfo {PACKAGE} reset")
        action()
        text = shell(f"dumpsys gfxinfo {PACKAGE}")
        print(f"     {name} frames:", re.findall(
            r"(Total frames rendered: \d+|Janky frames: [^\n]+|(?:50|90|99)th percentile: \d+ms)", text)[:5], flush=True)


def install(apk, granted):
    subprocess.run(["adb", "install", "-r", *(["-g"] if granted else []), apk], check=True, stdout=subprocess.DEVNULL)
    if granted:
        shell(f"appops set {PACKAGE} SYSTEM_ALERT_WINDOW allow")
        shell(f"dumpsys deviceidle whitelist +{PACKAGE}")
    adb("logcat", "-G", "8M")
    adb("logcat", "-c")


def first_run(walk, options):
    install(options.apk, granted=False)
    subprocess.Popen(["adb", "shell", START], stdout=subprocess.DEVNULL)
    for moment in ("0.5", "1.5", "3"):
        time.sleep(1)
        walk.shot(f"first-start-{moment}")
    for question in range(4):
        time.sleep(3)
        walk.shot(f"question-{question}")
        walk.texts(f"question-{question}")
        if PACKAGE in walk.front() and question:
            break
        walk.key("BACK")
    time.sleep(2)
    walk.shot("home-without-access")
    walk.key("DPAD_CENTER")
    time.sleep(3)
    walk.shot("home-press-auto-open")
    walk.key("BACK")
    time.sleep(2)
    shell(f"appops set {PACKAGE} SYSTEM_ALERT_WINDOW allow")
    shell(f"dumpsys deviceidle whitelist +{PACKAGE}")
    shell(f"am force-stop {PACKAGE}")
    for _ in range(4):
        print("     cold start", re.findall(r"TotalTime: \d+", shell(START + " -S")), flush=True)
        time.sleep(4)
    time.sleep(8)
    walk.shot("home")
    walk.texts("home")
    walk.smoothness("home left and right", lambda: walk.key(*["DPAD_LEFT", "DPAD_LEFT", "DPAD_RIGHT", "DPAD_RIGHT"] * 3,
                                                             pause=0.3))
    walk.key("DPAD_LEFT", "DPAD_LEFT")
    walk.shot("home-name-focused")
    for number in range(4):
        walk.key("DPAD_CENTER")
        time.sleep(1.5)
        print("     name:", re.findall(r'text="([^"]*)"', _ui())[:3], flush=True)
    walk.shot("home-after-name-changes")
    walk.key("DPAD_UP", "DPAD_UP", "DPAD_LEFT")
    walk.shot("home-focus-at-edge")
    walk.key("MENU")
    time.sleep(1)
    walk.shot("settings")
    walk.smoothness("settings scroll", lambda: walk.key(*["DPAD_DOWN"] * 12, *["DPAD_UP"] * 12, pause=0.25))
    for row in range(12):
        if row in (3, 7, 9, 11):
            walk.shot(f"settings-row-{row}")
        walk.key("DPAD_DOWN")
    walk.shot("settings-end")
    walk.key(*["DPAD_UP"] * 14, pause=0.3)
    walk.key(*["DPAD_DOWN"] * 5)
    walk.key("DPAD_CENTER")
    walk.shot("settings-resolution-pressed")
    walk.key("DPAD_DOWN", "DPAD_CENTER")
    walk.shot("settings-codec-pressed")
    walk.key("DPAD_DOWN", *["DPAD_LEFT"] * 25, pause=0.15)
    walk.shot("settings-offset-limit")
    walk.key("DPAD_CENTER")
    walk.shot("settings-offset-reset")
    walk.key("BACK")
    walk.shot("settings-closed")
    walk.texts("settings closed")
    shell("svc wifi disable")
    shell("svc ethernet disable")
    for wait in (2, 10):
        time.sleep(wait)
        walk.shot(f"home-without-network-{wait}")
    shell("svc wifi enable")
    shell("svc ethernet enable")
    time.sleep(20)
    walk.shot("home-network-back")
    shell("settings put system font_scale 1.3")
    time.sleep(4)
    walk.shot("large-text-home")
    walk.key("MENU")
    time.sleep(1)
    walk.shot("large-text-settings")
    walk.key("BACK")
    shell("settings put system font_scale 1.0")
    shell("wm size 1280x720; wm density 213")
    time.sleep(4)
    walk.shot("720p-home")
    shell("wm size reset; wm density reset")
    time.sleep(4)
    walk.measure("home at rest", 15)
    walk.key("BACK")
    time.sleep(2)
    walk.shot("after-back-at-home")


def _ui():
    shell("uiautomator dump /sdcard/ui.xml")
    return shell("cat /sdcard/ui.xml")


def prepare(options):
    """Pictures and sounds that look like real content."""
    media = options.out / "media"
    media.mkdir(parents=True, exist_ok=True)

    def make(*arguments):
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", *arguments], check=True)

    colors = "gradients=s=1000x1000:c0=0xE8543F:c1=0x3B1C6B:c2=0xF6B352:n=3:x0=100:y0=80:x1=900:y1=950:seed=7"
    make("-f", "lavfi", "-i", colors, "-frames:v", "1", str(media / "warm.jpg"))
    make("-f", "lavfi", "-i", "color=white:s=600x600", "-frames:v", "1", str(media / "white.jpg"))
    make("-f", "lavfi", "-i", "testsrc2=s=1280x720", "-frames:v", "1", str(media / "wide.jpg"))
    make("-f", "lavfi", "-i", "mandelbrot=s=160x160", "-frames:v", "1", str(media / "tiny.jpg"))
    if options.part in ("video", "mirror"):
        for name, size, seconds in (("film", "1920x1080", 90), ("upright", "608x1080", 40), ("next", "1280x720", 40)):
            make("-f", "lavfi", "-i", f"testsrc2=s={size}:r=30", "-f", "lavfi", "-i", "sine=frequency=660",
                 "-af", "volume=6dB", "-t", str(seconds), "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt",
                 "yuv420p", "-c:a", "aac", "-movflags", "+faststart", str(media / f"{name}.mp4"))
    server = http.server.ThreadingHTTPServer(
        ("127.0.0.1", MEDIA_PORT), functools.partial(RangeHandler, directory=str(media)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    install(options.apk, granted=True)
    songs = [
        App("warm", 440, "", "Luces de la ciudad", "Marina Sol", (media / "warm.jpg").read_bytes()),
        App("white", 880, "", "White", "The Whites", (media / "white.jpg").read_bytes(), seconds=30),
        App("wide", 1320, "", "Episodio 214: una conversación muy larga sobre casi todas las cosas que importan "
            "de verdad cuando nadie mira", "Un pódcast con un nombre también bastante largo para una línea",
            (media / "wide.jpg").read_bytes(), seconds=7_300),
        App("tiny", 440, "", "夜に駆ける 🎵", "YOASOBI", (media / "tiny.jpg").read_bytes()),
        App("bare", 880, ""),
    ]
    films = {name: App(name, 660, "", video=f"http://10.0.2.2:{MEDIA_PORT}/{name}.mp4")
             for name in ("film", "upright", "next", "missing")}
    phone = connect_phone([*songs, *films.values()])
    shell(START)
    time.sleep(12)
    return phone, songs, films


def loudness(ear, marks):
    """The time from each action until its tone is heard."""
    sounds = ear.sounds()
    for name, at, tone in marks:
        heard = next((sample[0] - at for sample in sounds if sample[0] >= at and sample[1] == tone), None)
        print(f"     sound after '{name}': {heard and round(heard, 2)} s", flush=True)


def mash(walk, seconds, seed):
    """A child with the remote control. HOME and BACK are left out, because they leave the screen."""
    choose = random.Random(seed)
    keys = ["DPAD_LEFT", "DPAD_RIGHT", "DPAD_UP", "DPAD_DOWN", "DPAD_CENTER", "MEDIA_PLAY_PAUSE", "MENU",
            "MEDIA_NEXT", "MEDIA_FAST_FORWARD", "MEDIA_REWIND"]
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        shell("input keyevent " + " ".join(f"KEYCODE_{choose.choice(keys)}" for _ in range(6)))
    walk.shot("after-key-mash")


def music_part(walk, options, ear, marks):
    phone, songs, _ = options.ready
    warm, white, wide, tiny, bare = songs
    remote = RemoteControl(phone.identity()["DACP-ID"])
    began = time.monotonic()
    music = Music(phone)
    music.play(warm)
    marks.append(("music starts", began, "warm"))
    for wait in (0.3, 1, 3):
        time.sleep(wait)
        walk.shot(f"music-start-{wait}")
    walk.texts("music")
    walk.measure("music", 15)
    for name, song in (("white", white), ("long-text", wide), ("tiny-cover-asian", tiny), ("no-data", bare)):
        marks.append((f"change to {name}", time.monotonic(), song.name))
        music.play(song)
        time.sleep(4)
        walk.shot(f"music-{name}")
    music.play(warm)
    time.sleep(3)
    walk.smoothness("music buttons", lambda: walk.key(*["DPAD_LEFT", "DPAD_LEFT", "DPAD_RIGHT", "DPAD_RIGHT"] * 3, pause=0.3))
    before = len(remote.commands)
    walk.key("DPAD_CENTER", "MEDIA_PLAY_PAUSE", "MEDIA_NEXT")
    time.sleep(1.5)
    print("     commands for the phone:", remote.commands[before:], flush=True)
    walk.shot("music-buttons")
    music.flush()
    time.sleep(3)
    walk.shot("music-paused")
    walk.texts("music paused")
    time.sleep(20)
    walk.shot("music-paused-20s")
    marks.append(("music continues", time.monotonic(), "warm"))
    music.resume(warm, 30)
    time.sleep(3)
    walk.shot("music-continues")
    walk.key("MENU")
    time.sleep(1)
    walk.shot("settings-over-music")
    walk.key("BACK")
    walk.key("BACK")
    time.sleep(2)
    walk.shot("music-after-back")
    shell(START)
    time.sleep(3)
    walk.shot("music-return-to-app")
    walk.key("HOME")
    time.sleep(3)
    walk.shot("music-home-of-tv")
    before = len(remote.commands)
    walk.key("MEDIA_NEXT", "MEDIA_PLAY_PAUSE")
    time.sleep(1.5)
    print("     commands from the home screen of the TV:", remote.commands[before:], flush=True)
    walk.measure("music without screen", 10)
    shell(START)
    time.sleep(3)
    walk.shot("music-return-from-home")
    mash(walk, 25, 1)
    walk.key("BACK")
    shell(START)
    time.sleep(2)
    walk.shot("music-after-mash-and-back")
    music.play(white)
    time.sleep(33)
    walk.shot("song-past-its-end")
    for minute in range(4):
        music.play(songs[minute % 4])
        time.sleep(45)
        walk.measure(f"long music {minute}", 5)
    music.end()
    for wait in (2, 8):
        time.sleep(wait)
        walk.shot(f"music-ended-{wait}")
    walk.measure("home after music", 15)
    # Two phones: the second one takes the TV.
    first = Music(phone)
    first.play(warm)
    time.sleep(5)
    marks.append(("second phone", time.monotonic(), "white"))
    second = Music(phone)
    second.play(white)
    time.sleep(5)
    walk.shot("second-phone")
    try:
        first.end()
    except (OSError, RuntimeError) as error:
        print("     the first phone was disconnected:", repr(error), flush=True)
    time.sleep(5)
    walk.shot("second-phone-after-first-leaves")
    second.end()
    time.sleep(4)


def screens_part(walk, options, ear, marks):
    """The ways out of the app and back to it."""
    from check_mirroring import encode
    phone, songs, _ = options.ready
    RemoteControl(phone.identity()["DACP-ID"])

    def copies():
        lines = shell("dumpsys activity activities")
        print("     copies of the screen:", len(set(re.findall(rf"Hist +#\d+: (ActivityRecord\S+ u0 {PACKAGE}\S+)", lines))),
              flush=True)

    music = Music(phone)
    music.play(songs[0])
    time.sleep(4)
    walk.key("MENU")
    time.sleep(1)
    walk.key(*["DPAD_DOWN"] * 4)
    walk.key("DPAD_CENTER")
    time.sleep(4)
    walk.shot("app-page-of-the-tv")
    walk.key("DPAD_CENTER")
    time.sleep(5)
    walk.shot("opened-from-the-app-page")
    copies()
    walk.key("BACK")
    time.sleep(2)
    shell(START)
    time.sleep(3)
    copies()
    marks.append(("song after the app page", time.monotonic(), "white"))
    music.play(songs[1])
    time.sleep(4)
    walk.shot("song-after-the-app-page")
    walk.texts("song after the app page")
    music.end()
    time.sleep(10)
    walk.key("BACK")
    shell(START)
    time.sleep(3)
    mirror = Mirror(phone, True)
    mirror.show(encode(1920, 1080, "green", 30, 40))
    mirror.sound.tone(440)
    time.sleep(5)
    walk.shot("mirror")
    print("--- BACK while mirroring at", shell("date +%T").strip(), flush=True)
    walk.key("BACK", pause=0.4)
    for wait in (0, 1, 2, 7):
        time.sleep(wait)
        walk.shot(f"mirror-left-{wait}")
    shell("cmd connectivity airplane-mode enable")
    for wait in (3, 8):
        time.sleep(wait)
        walk.shot(f"airplane-mode-{wait}")
    shell("cmd connectivity airplane-mode disable")
    time.sleep(15)
    walk.shot("airplane-mode-off")


def video_part(walk, options, ear, marks):
    phone, songs, films = options.ready
    RemoteControl(phone.identity()["DACP-ID"])
    marks.append(("video starts", time.monotonic(), "film"))
    video = Video(phone, films["film"])
    for wait in (0.3, 1, 3):
        time.sleep(wait)
        walk.shot(f"video-start-{wait}")
    walk.texts("video")
    time.sleep(6)
    walk.shot("video-playing")
    walk.measure("video 1080p", 10)
    walk.key("DPAD_DOWN")
    walk.shot("video-controls")
    walk.smoothness("video controls", lambda: walk.key("DPAD_LEFT", "DPAD_RIGHT", "DPAD_UP", "DPAD_DOWN", pause=0.3))
    walk.key("DPAD_UP")
    walk.shot("video-timeline")
    before = video.position()
    walk.key("DPAD_RIGHT", "DPAD_RIGHT", "DPAD_RIGHT", pause=0.2)
    walk.shot("video-seek-preview")
    time.sleep(2.5)
    print(f"     seek: {before:.1f} > {video.position():.1f}", flush=True)
    walk.shot("video-after-seek")
    time.sleep(6)
    walk.key("DPAD_CENTER")
    time.sleep(1)
    walk.shot("video-paused")
    print("     info when paused:", video.info, flush=True)
    time.sleep(8)
    walk.shot("video-paused-8s")
    walk.key("DPAD_CENTER")
    time.sleep(1)
    walk.key("MENU")
    time.sleep(1)
    walk.shot("settings-over-video")
    walk.key("BACK")
    time.sleep(1)
    walk.key("HOME")
    time.sleep(4)
    before = video.position()
    walk.shot("video-home-of-tv")
    time.sleep(3)
    print(f"     position without screen: {before:.1f} > {video.position():.1f}", flush=True)
    shell(START)
    for wait in (0.5, 3):
        time.sleep(wait)
        walk.shot(f"video-return-{wait}")
    walk.key("SLEEP")
    time.sleep(6)
    before = video.position()
    walk.key("WAKEUP")
    time.sleep(4)
    print(f"     position over sleep: {before:.1f} > {video.position():.1f}", flush=True)
    walk.shot("video-after-sleep")
    mash(walk, 20, 2)
    walk.key("BACK")
    time.sleep(1)
    walk.shot("video-after-mash-back-1")
    walk.key("BACK")
    time.sleep(2)
    walk.shot("video-back-2")
    shell(START)
    time.sleep(3)
    walk.shot("video-return-after-back")
    print("     phone state:", video.states[-6:], flush=True)
    video.end()
    time.sleep(1)
    walk.shot("video-ended-1")
    time.sleep(9)
    walk.shot("video-ended-10")
    walk.measure("home after video", 10)
    video = Video(phone, films["upright"])
    time.sleep(5)
    walk.shot("upright-video")
    video.play(films["next"])
    for wait in (0.5, 1, 4):
        time.sleep(wait)
        walk.shot(f"next-video-{wait}")
    video.end()
    time.sleep(10)
    video = Video(phone, films["missing"])
    for wait in (2, 3, 6):
        time.sleep(wait)
        walk.shot(f"missing-video-{wait}")
    video.end(stop=False)
    time.sleep(3)
    for _ in range(12):
        video = Video(phone, films["next"])
        time.sleep(3)
        video.end()
        time.sleep(1)
    time.sleep(10)
    walk.shot("home-after-12-videos")
    walk.measure("home after 12 videos", 10)


def mirror_part(walk, options, ear, marks):
    from check_mirroring import encode
    phone, songs, films = options.ready
    upright, wide = encode(498, 1080, "yellow", 30, 60), encode(1920, 1080, "green", 30, 90)
    marks.append(("mirroring starts", time.monotonic(), "warm"))
    mirror = Mirror(phone, True)
    mirror.show(upright)
    mirror.sound.tone(440)
    for wait in (0.3, 1, 3):
        time.sleep(wait)
        walk.shot(f"mirror-start-{wait}")
    walk.texts("mirror")
    walk.measure("mirror upright", 10)
    mirror.show(wide)
    for wait in (0.2, 0.5, 3):
        time.sleep(wait)
        walk.shot(f"mirror-turned-{wait}")
    walk.measure("mirror 1080p", 10)
    walk.key("DPAD_DOWN")
    walk.shot("mirror-key-down")
    time.sleep(6)
    walk.key("DPAD_CENTER")
    time.sleep(1)
    walk.shot("mirror-select")
    walk.key("BACK")
    walk.shot("mirror-back-from-select")
    walk.key("SLEEP")
    time.sleep(5)
    walk.key("WAKEUP")
    time.sleep(3)
    walk.shot("mirror-after-sleep")
    mash(walk, 15, 3)
    for number in range(3):
        walk.key("BACK")
        time.sleep(2)
        walk.shot(f"mirror-back-{number}")
    print("     phone error:", mirror.error, flush=True)
    try:
        mirror.end()
    except (OSError, RuntimeError) as error:
        print("     the phone was told that mirroring ended:", repr(error), flush=True)
    shell(START)
    time.sleep(6)
    walk.shot("mirror-ended")
    walk.measure("home after mirror", 10)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk")
    parser.add_argument("out", type=Path)
    parser.add_argument("--sound", required=True, help="The WAV file that the emulator writes")
    parser.add_argument("--part", choices=("first", "music", "video", "mirror", "screens"), required=True)
    options = parser.parse_args()
    walk = Walk(options.out)
    ear = None
    marks = []
    try:
        if options.part == "first":
            first_run(walk, options)
        else:
            options.ready = prepare(options)
            tones = {440: "warm", 880: "white", 1320: "wide", 660: "film"}
            ear = Ear([App(name, hz, "") for hz, name in tones.items()], options.sound)
            {"music": music_part, "video": video_part, "mirror": mirror_part, "screens": screens_part}[options.part](walk, options, ear, marks)
    except Exception as error:  # Everything seen so far is still useful.
        import traceback
        traceback.print_exc()
        walk.shot("stopped-here")
        print("STOPPED", repr(error), flush=True)
    if ear:
        ear.stop()
        names = {song.name: tone for song, tone in zip(options.ready[1], ("warm", "white", "wide", "warm", "white"))}
        loudness(ear, [(name, at, names.get(tone, tone)) for name, at, tone in marks])
    log = adb("logcat", "-d", "-v", "time").decode(errors="replace")
    (options.out / "logcat.txt").write_text(log)
    pids = set(re.findall(r"Start proc (\d+):com\.tvplayair", log))
    print("--- processes of the app:", sorted(pids))
    print("--- warnings and errors")
    seen = {}
    for line in log.splitlines():
        own = re.search(r"\((\s*\d+)\)", line)
        if (own and own[1].strip() in pids and re.search(r" [WEF]/", line)) or re.search(
                r"FATAL|ANR in|has died.*tvplayair|tvplayair.*has died|Skipped \d+ frames|TVPlayAirDiag", line):
            text = re.sub(r"\d+", "#", line[19:])
            seen[text] = seen.get(text, 0) + 1
            if seen[text] <= 2 or "TVPlayAirDiag" in line:
                print(line[:260])


if __name__ == "__main__":
    main()
