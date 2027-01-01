#!/usr/bin/env python3
"""Changes between apps on a simulated iPhone and checks what an Android TV emulator shows and plays.

Usage: check_app_switching.py app.apk output-directory
Start the emulator with QEMU_AUDIO_DRV=wav and QEMU_WAV_PATH set to the --sound file.
Needs ffmpeg, numpy and cryptography.
Each app has its own color and tone, so every moment of the picture and the sound names the app it comes from.
"""
import argparse
import dataclasses
import functools
import http.server
import os
import re
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path

import numpy as np

from fake_iphone import App, Music, Phone, RemoteControl, Video

PACKAGE = "com.tvplayair.receiver"
WINDOW = 0.1
STALL = 1.0
SHORT_STALL = 0.35
COLORS = {"red": (224, 40, 40), "green": (30, 170, 60), "blue": (40, 60, 230), "yellow": (230, 200, 30),
          "magenta": (210, 40, 200)}
MEDIA_PORT = 18_000


def adb(*arguments, timeout=30, **options):
    try:
        return subprocess.run(["adb", *arguments], capture_output=True, check=False, timeout=timeout, **options).stdout
    except subprocess.TimeoutExpired:
        return b""


def shell(command, timeout=30):
    return adb("shell", command, timeout=timeout).decode(errors="replace")


class RangeHandler(http.server.SimpleHTTPRequestHandler):
    """The player asks for byte ranges, which http.server ignores."""

    def do_GET(self):
        path = Path(self.translate_path(self.path))
        if not path.is_file():
            self.send_error(404)
            return
        data = path.read_bytes()
        wanted = re.fullmatch(r"bytes=(\d+)-(\d*)", self.headers.get("Range", ""))
        start = int(wanted[1]) if wanted else 0
        end = min(int(wanted[2]) if wanted and wanted[2] else len(data) - 1, len(data) - 1)
        self.send_response(206 if wanted else 200)
        self.send_header("Content-Type", "video/mp4")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(end - start + 1))
        if wanted:
            self.send_header("Content-Range", f"bytes {start}-{end}/{len(data)}")
        self.end_headers()
        try:
            self.wfile.write(data[start:end + 1])
        except OSError:
            pass  # The player closes a request when it seeks or stops.

    def log_message(self, *_):
        pass


class Tv:
    """Records the picture and the sound of the emulator with the time of each sample."""

    def __init__(self, apps, sound):
        self.apps = apps
        self.pictures = []
        self.recording = True
        self.sound = sound
        self.chunks = []
        self.unwritten = []
        self.started = time.monotonic()
        self.threads = [threading.Thread(target=target, daemon=True) for target in (self._listen, self._watch)]
        for thread in self.threads:
            thread.start()

    def _listen(self):
        # The emulator writes nothing while the TV is silent, so the time comes from each new piece.
        with open(self.sound, "rb") as file:
            header = b""
            while len(header) < 44 and self.recording:
                header += file.read(44 - len(header))
                time.sleep(0.02)
            if len(header) < 44:
                return  # Nothing opened the sound output of the TV.
            self.channels, self.rate = struct.unpack("<HI", header[22:28])
            file.seek(0, 2)
            file.seek(file.tell() // 4 * 4)
            while self.recording:
                # The emulator starts the file again when it opens its sound output again.
                if os.fstat(file.fileno()).st_size < file.tell():
                    file.seek(44)
                if chunk := file.read():
                    self.chunks.append((time.monotonic(), chunk))
                time.sleep(0.02)

    def _watch(self):
        while self.recording:
            at = time.monotonic()
            raw = adb("exec-out", "screencap", timeout=15)
            if len(raw) < 16:
                continue
            width, height = (int(v) for v in np.frombuffer(raw, "<u4", 2))
            pixels = width * height * 4
            if width <= 0 or height <= 0 or len(raw) < pixels + 12:
                continue
            frame = np.frombuffer(raw, np.uint8, pixels, len(raw) - pixels).reshape(height, width, 4)
            # A point inside the cover that shows only the background on the standby screen.
            x, y = int(width * 0.12), int(height * 0.6)
            color = frame[y:y + 8, x:x + 8, :3].reshape(-1, 3).mean(axis=0)
            self.pictures.append((at, self._picture(color), tuple(int(value) for value in color)))
            # Without a pause the screenshots slow the emulator down.
            time.sleep(0.1)

    def _picture(self, color):
        if color.max() < 28:
            return "standby"
        # The controls darken a video but keep its hue.
        for app in self.apps:
            if app.color in COLORS:
                expected = np.array(COLORS[app.color])
                if np.abs(color / color.max() - expected / expected.max()).max() < 0.2:
                    return app.name
        return "no cover" if color.max() < 80 else "other"

    def stop(self):
        self.recording = False
        for thread in self.threads:
            thread.join(5)
        self.stopped = time.monotonic()

    def sounds(self):
        """The app heard in each window, as (time, name)."""
        if not self.chunks:
            return [(self.started, "silence"), (self.stopped, "silence")]
        rate = self.rate
        track = np.zeros(int((self.stopped - self.started + 1) * rate))
        cursor = 0
        joined = b"".join(chunk for _, chunk in self.chunks)
        peak = np.abs(np.frombuffer(joined[:len(joined) // 2 * 2], "<i2").astype(int)).max(initial=0)
        print(f"Recorded sound: {len(joined)} bytes, {rate} Hz, {self.channels} channels, peak {peak}")
        frame = 2 * self.channels
        read = done = 0
        stalls = []
        # The parts that the emulator did not write. Any other silence was played by the TV itself.
        self.unwritten = []
        for at, chunk in self.chunks:
            read += len(chunk)
            piece = np.frombuffer(joined[done * frame:read // frame * frame], "<i2")[::self.channels]
            done = read // frame
            # Small delays of this thread must not cut the sound into pieces.
            position = int((at - self.started) * rate) - len(piece)
            if position - cursor > rate * 0.15 or cursor - position > rate * 0.5:
                # A TV without sound writes zeros for a while first. Without them, the emulator itself fell behind.
                # After zeros only a short gap is a delay of the emulator.
                heard = track[max(0, cursor - rate // 20):cursor].any()
                if 0 < position - cursor < rate * (STALL if heard else SHORT_STALL):
                    stalls.append((cursor / rate, position / rate))
                if position > cursor:
                    self.unwritten.append((self.started + cursor / rate, self.started + position / rate))
                cursor = max(0, position)
            piece = piece[:len(track) - cursor]
            track[cursor:cursor + len(piece)] = piece
            cursor += len(piece)
        size = int(rate * WINDOW)
        windows = track[:len(track) // size * size].reshape(-1, size) * np.hanning(size)
        steps = np.arange(size) / rate
        level = np.stack([
            np.abs(windows @ np.exp(-2j * np.pi * app.hz * steps)) / size for app in self.apps
        ], axis=1)
        result = []
        for index, values in enumerate(level):
            best = int(values.argmax())
            # The emulator starts with a low volume, where a tone has a peak of about 90. Silence is exactly 0.
            result.append((self.started + index * WINDOW, self.apps[best].name if values[best] > 5 else "silence"))
        for start, end in stalls:
            first, last = int(start / WINDOW), min(int(end / WINDOW), len(result) - 1)
            before = result[max(first, 1) - 1][1]
            for index in range(max(first, 1), last + 1):
                # Nobody knows what the TV played here, so it must not make a silence longer.
                result[index] = (result[index][0], before if before != "silence" else None)
        print(f"The emulator fell behind {len(stalls)} times, {max((b - a for a, b in stalls), default=0):.2f} s at most")
        return [sample for sample in result if sample[1]]


def runs(samples, ignore=0.0):
    """Joins equal samples as [name, start, end]. Shorter moments of silence than [ignore] do not count."""
    joined = []
    for at, name, *_ in samples:
        if joined and joined[-1][0] == name:
            joined[-1][2] = at
        else:
            joined.append([name, at, at])
    if ignore:
        kept = [run for run in joined if run[0] != "silence" or run[2] - run[1] + WINDOW >= ignore]
        if len(kept) != len(joined):
            return runs([(at, name) for name, start, end in kept for at in (start, end)])
    return joined


class Check:
    def __init__(self, tv, scale):
        self.tv = tv
        self.scale = scale
        self.steps = []
        self.notes = []

    def step(self, name, action, screen, sound, within=4.0, hold=8.0):
        print(f"... {name}", flush=True)
        started = time.monotonic()
        action()
        time.sleep(max(0.0, started + hold - time.monotonic()))
        self.steps.append((name, started, time.monotonic(), screen, sound, within))

    def expect(self, name, passed, detail=""):
        self.notes.append((bool(passed), name, detail))

    def report(self):
        failures = 0
        sounds = self.tv.sounds()
        for name, start, end, screen, sound, within in self.steps:
            problems = []
            line = []
            for label, samples, expected, ignore in (
                ("picture", self.tv.pictures, screen, 0.0), ("sound", sounds, sound, 0.35)
            ):
                part = runs([sample for sample in samples if start <= sample[0] < end - 0.2], ignore)
                if label == "sound" and samples and not part:
                    # Only gaps after a silence are left out, so a step without any other sample was silent.
                    part = [["silence", start, start]]
                history = " > ".join(f"{run[0]} {run[1] - start:.1f}s" for run in part) or "nothing"
                line.append(f"{label}: {history}")
                if expected is None:
                    continue
                wrong = [run for run in part if run[0] != expected]
                if not part or part[-1][0] != expected:
                    problems.append(f"{label} is not {expected}")
                elif wrong and wrong[-1][2] - start > within * self.scale:
                    problems.append(f"{label} settles after {wrong[-1][2] - start:.1f}s")
            failures += bool(problems)
            print(f"{'FAIL ' if problems else 'OK   '} {name}{': ' if problems else ''}{'; '.join(problems)}")
            for text in line:
                print(f"        {text}")
            if problems:
                holes = [f"{a - start:.1f}s to {b - start:.1f}s" for a, b in self.tv.unwritten if a < end and b > start]
                print(f"        not written by the emulator: {', '.join(holes) or 'nothing'}")
        for passed, name, detail in self.notes:
            failures += not passed
            print(f"{'OK   ' if passed else 'FAIL '} {name} {detail}")
        print(f"{failures} check(s) failed")
        return failures


def make_media(folder):
    folder.mkdir(parents=True, exist_ok=True)

    def run(*arguments):
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", *arguments], check=True)

    def rgb(color):
        return "0x%02x%02x%02x" % COLORS[color]

    for color in ("red", "green", "magenta"):
        run("-f", "lavfi", "-i", f"color={rgb(color)}:s=600x600", "-frames:v", "1", str(folder / f"{color}.jpg"))
    for color, hz in (("blue", 660), ("yellow", 550)):
        run("-f", "lavfi", "-i", f"color={rgb(color)}:s=640x360:r=25", "-f", "lavfi", "-i", f"sine=frequency={hz}",
            "-af", "volume=6dB", "-t", "300", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-movflags", "+faststart", str(folder / f"{color}.mp4"))
    run("-i", str(folder / "blue.mp4"), "-t", "6", "-c", "copy", "-movflags", "+faststart", str(folder / "short.mp4"))


def install(apk):
    subprocess.run(["adb", "install", "-r", "-g", apk], check=True, stdout=subprocess.DEVNULL)
    shell(f"appops set {PACKAGE} SYSTEM_ALERT_WINDOW allow")
    shell(f"dumpsys deviceidle whitelist +{PACKAGE}")
    adb("logcat", "-G", "8M")
    adb("logcat", "-c")


def connect_phone(apps):
    # Through the network of the emulator the phone has an address of its own, unlike with "adb forward".
    udp_ports = iter(range(26_000, 27_000))

    def open_udp(port):
        host_port = next(udp_ports)
        adb("emu", "redir", "add", f"udp:{host_port}:{port}")
        return "127.0.0.1", host_port

    # The network of the Android 9 emulator refuses connections from outside.
    forwarded = shell("getprop ro.build.version.sdk").strip() == "28"
    for host_port, port in ((17_000, 7_000), (15_000, 5_000), (17_100, 7_100)):
        if forwarded:
            adb("forward", f"tcp:{host_port}", f"tcp:{port}")
        else:
            adb("emu", "redir", "add", f"tcp:{host_port}:{port}")
    phone = Phone(17_000, 15_000, open_udp, mirror_port=17_100)
    for app in apps:
        phone.tone(app.hz)
    phone.tone(0)
    return phone


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk")
    parser.add_argument("out", type=Path)
    parser.add_argument("--sound", required=True, help="The WAV file that the emulator writes")
    parser.add_argument("--idle", type=float, default=95, help="Seconds that the locked phone stays silent")
    parser.add_argument("--scale", type=float, default=1.0, help="Multiplies the time limits on a slow computer")
    options = parser.parse_args()
    media = options.out / "media"
    make_media(media)
    server = http.server.ThreadingHTTPServer(
        ("127.0.0.1", MEDIA_PORT), functools.partial(RangeHandler, directory=str(media))
    )
    threading.Thread(target=server.serve_forever, daemon=True).start()

    def song(name, hz, color=None):
        cover = (media / f"{color}.jpg").read_bytes() if color else None
        return App(name, hz, color or "", f"Song {name}", f"Artist {name}", cover)

    def film(name, hz, color):
        return App(name, hz, color, video=f"http://10.0.2.2:{MEDIA_PORT}/{color}.mp4")

    music_a, music_b, music_c = song("A", 440, "red"), song("B", 880, "green"), song("C", 1320, "magenta")
    plain = song("no cover", 1100)
    video_v, video_w = film("V", 660, "blue"), film("W", 550, "yellow")
    short_v = dataclasses.replace(video_v, video=f"http://10.0.2.2:{MEDIA_PORT}/short.mp4")
    apps = [music_a, music_b, music_c, plain, video_v, video_w]

    install(options.apk)
    phone = connect_phone(apps)
    remote = RemoteControl(phone.identity()["DACP-ID"])
    shell(f"am start -W -n {PACKAGE}/.MainActivity")
    time.sleep(12)

    tv = Tv(apps, options.sound)
    check = Check(tv, options.scale)
    session = {}

    def music(app, **details):
        def action():
            if "music" not in session:
                session["music"] = Music(phone)
            session["music"].play(app, **details)
        return action

    def video(app, silent_music=True):
        def action():
            if silent_music and "music" in session:
                session["music"].silence()
            session["previous"] = session.get("video")
            session["video"] = Video(phone, app)
        return action

    def screens():
        """The screens that the TV has shown so far."""
        log = adb("logcat", "-d", "-s", "TVPlayAirDiag:I").decode(errors="replace")
        return re.findall(r"route=screen show=(\w+)", log)

    def expect_no_home(name, since):
        shown = screens()[since:]
        check.expect(f"the home screen never appears {name}", "home" not in shown, " > ".join(shown))

    def press(key, command):
        before = len(remote.commands)
        shell(f"input keyevent {key}")
        time.sleep(2)
        check.expect(f"the phone receives {command} from the TV", (command, "1234567890") in remote.commands[before:],
                     str(remote.commands[before:]))

    def screenshot(name):
        (options.out / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p"))

    def next_item(start, wait=3.0):
        """The app ends one item and needs some seconds to send the next one."""
        def action():
            session["video"].stop()
            time.sleep(wait)
            start(video_w)
        return action

    def screen_text():
        shell("uiautomator dump /sdcard/ui.xml")
        return shell("cat /sdcard/ui.xml")

    try:
        check.step("music A starts", music(music_a), "A", "A")
        seen = len(screens())
        check.step("video V replaces music A", video(video_v), "V", "V", within=6)
        check.step("music B replaces video V, which is never stopped", music(music_b), "B", "B")
        check.step("music C replaces music B", music(music_c), "C", "C")
        check.step("a song without a cover replaces music C", music(plain), "no cover", "no cover")
        check.expect("the song without a cover shows its title", "Song no cover" in screen_text())
        check.step("video W replaces it", video(video_w), "W", "W", within=6)
        check.step("video V replaces video W", video(video_v), "V", "V", within=6)
        check.step("the app of video W stops late", lambda: session["previous"].end(), "V", "V", within=1)
        expect_no_home("while the apps take turns", seen)
        press("KEYCODE_MEDIA_NEXT", "nextitem")
        press("KEYCODE_MEDIA_PREVIOUS", "previtem")
        shell("input keyevent KEYCODE_DPAD_UP")
        time.sleep(1)
        screenshot("video-controls")
        shell("input keyevent KEYCODE_DPAD_RIGHT")
        press("KEYCODE_DPAD_CENTER", "nextitem")
        seen = len(screens())
        check.step("the next video of the app comes 3 s later", next_item(lambda app: session["video"].play(app)),
                   "W", "W", within=8, hold=11)
        check.step("the app changes the item of its playlist", lambda: session["video"].insert(short_v), "V", None,
                   within=5, hold=5)
        described = [event for event in session["video"].received
                     if event.get("params", {}).get("uuid") == session["video"].uuid]
        check.expect("the phone learns which item plays", any(event.get("state") == "playing" for event in described))
        time.sleep(5)
        ending = [event.get("type") or event.get("state") for event in session["video"].received[-6:]]
        check.expect("the phone learns that the video played to its end", ending == [
            "loading", "itemPlayedToEnd", "stopped", "itemRemoved", "currentItemChanged", "stopped"], str(ending))
        position = session["video"].position()
        check.expect("the ended video stays at its end", position is not None and position > 5, str(position))
        session["video"].seek(0)
        deadline = time.time() + 10
        while time.time() < deadline:
            time.sleep(1)
            position = session["video"].position()
            if position is not None and 0.5 < position < 5:
                break
        check.expect("a looped video starts again", position is not None and 0.5 < position < 5, str(position))
        check.step("the next video follows the end of the last one", lambda: session["video"].play(video_v),
                   "V", "V", within=6)
        expect_no_home("between the videos of an app", seen)
        check.step("video V stops and nothing else plays", lambda: session["video"].end(), "standby", "silence",
                   within=11, hold=13)
        check.step("music B starts after the videos", music(music_b), "B", "B")

        press("KEYCODE_MEDIA_NEXT", "nextitem")
        press("KEYCODE_MEDIA_PREVIOUS", "previtem")
        # The buttons on the screen: previous, play and next.
        shell("input keyevent KEYCODE_DPAD_RIGHT")
        time.sleep(1)
        screenshot("music-controls")
        press("KEYCODE_DPAD_CENTER", "nextitem")
        shell("input keyevent KEYCODE_DPAD_LEFT")
        shell("input keyevent KEYCODE_DPAD_LEFT")
        press("KEYCODE_DPAD_CENTER", "previtem")
        check.step("music B pauses", lambda: session["music"].flush(), "B", "silence")
        check.step("the locked phone is silent", lambda: None, "B", "silence", hold=options.idle)
        check.step("music B continues", lambda: session["music"].resume(music_b, 8), "B", "B")

        def expect_button(name, label):
            check.expect(name, f'"{label}"' in screen_text())

        # Some apps pause without a word: only their sound stops.
        expect_button("the TV offers to pause the music", "Pausar")
        sound = session["music"].packets
        check.step("music B stops without saying so", lambda: setattr(session["music"], "packets", None), "B", "silence",
                   hold=5)
        expect_button("the TV shows the pause", "Reproducir")
        check.step("music B returns without saying so", lambda: setattr(session["music"], "packets", sound), "B", "B")
        expect_button("the TV shows that the music plays", "Pausar")

        check.step("video V starts again", video(video_v), "V", "V", within=6)
        session["video"].locked = True
        before = session["video"].position()
        check.step("video V plays with a locked phone", lambda: None, "V", "V", within=1, hold=options.idle)
        after = session["video"].position()
        check.expect("the video kept its pace", abs(after - before - options.idle) < 4, f"{after - before:.1f}s")
        check.step("video V pauses", lambda: session["video"].rate(0), "V", "silence")
        check.step("the paused video waits for a locked phone", lambda: None, "V", "silence", hold=options.idle)
        check.step("video V continues", lambda: session["video"].rate(1), "V", "V")

        for number in range(3):
            check.step(f"fast change {number + 1} to music A", music(music_a), None, None, hold=1.5)
            check.step(f"fast change {number + 1} to video W", video(video_w), None, None, hold=1.5)
            check.step(f"fast change {number + 1} to music C", music(music_c), None, None, hold=1.5)
        check.step("the last fast change wins", music(music_b), "B", "B", hold=10)

        # Settings, its row for the notifications, and "Open" on the page that the TV shows for the app.
        shell("input keyevent KEYCODE_MENU")
        time.sleep(1)
        for key in ["KEYCODE_DPAD_DOWN"] * 4 + ["KEYCODE_DPAD_CENTER"]:
            shell(f"input keyevent {key}")
            time.sleep(0.5)
        time.sleep(3)
        shell("input keyevent KEYCODE_DPAD_CENTER")
        time.sleep(3)
        shell("input keyevent KEYCODE_BACK")
        shell(f"am start -W -n {PACKAGE}/.MainActivity")
        check.step("music A plays after opening the app from its own page", music(music_a), "A", "A", within=6)

        shell("input keyevent KEYCODE_HOME")
        time.sleep(3)
        check.step("video V opens the minimized app", video(video_v), "V", "V", within=7, hold=10)
        shell("input keyevent KEYCODE_HOME")
        time.sleep(3)
        check.step("music C opens the minimized app", music(music_c), "C", "C", within=5, hold=9)

        seen = len(screens())

        def reconnect():
            session.pop("music").end()
            time.sleep(3)
            music(music_b)()

        check.step("another app opens its own connection 3 s later", reconnect, "B", "B", within=8, hold=11)
        expect_no_home("between two connections", seen)

        old = session.pop("music")
        check.step("music A comes on a new connection", music(music_a), "A", "A")
        check.step("the old connection ends late", old.end, "A", "A", within=1)
        check.step("the phone disconnects without saying so",
                   lambda: session.pop("music").end(teardown=False), "standby", "silence", within=11, hold=13)
    except (OSError, RuntimeError) as error:
        check.expect("the TV answers the phone", False, str(error))
    finally:
        tv.stop()
        (options.out / "logcat.txt").write_bytes(adb("logcat", "-d", "-v", "time"))
    sys.exit(1 if check.report() else 0)


if __name__ == "__main__":
    main()
