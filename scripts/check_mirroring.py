#!/usr/bin/env python3
"""Mirrors the screen of a simulated iPhone and checks what an Android TV emulator shows and plays.

Usage: check_mirroring.py app.apk output-directory --sound tv.wav --part picture|changes|rhythm
Start the emulator as check_app_switching.py describes. Needs ffmpeg with libx264.
Every picture carries its own number twice, once inverted. A screenshot therefore tells how late the TV
shows a picture, and a number that contradicts its copy proves that the picture is damaged.
"""
import argparse
import functools
import http.server
import re
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

import numpy as np

from check_app_switching import (COLORS, MEDIA_PORT, PACKAGE, Check, RangeHandler, Tv, adb, connect_phone, install,
                                 make_media, shell)
from fake_iphone import App, Mirror, Music, Screen, Video

BITS = 12


def bit_boxes(width, height):
    """The place of each bit and of its inverted copy."""
    size = width * 0.8 / BITS
    for row in range(2):
        top = height * (0.40 + 0.12 * row)
        for bit in range(BITS):
            left = width * 0.1 + bit * size
            yield bit, row, (int(left), int(top), int(left + size), int(top + height * 0.12))


def encode(width, height, color, rate, seconds, noise=False, options=()):
    """One key picture and then only changes, as iOS sends them."""
    encoder = subprocess.Popen([
        "ffmpeg", "-loglevel", "error", "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", f"{width}x{height}",
        "-r", str(rate), "-i", "-", "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
        "-pix_fmt", "yuv420p", "-x264-params", "aud=1:keyint=infinite:scenecut=0:sliced-threads=0:sync-lookahead=0",
        *options, "-f", "h264", "-"
    ], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    base = np.empty((height, width, 3), np.uint8)
    base[:] = COLORS[color]
    if noise:
        area = base[:height * 35 // 100]
        area[:] = np.random.default_rng(1).integers(0, 256, area.shape, np.uint8)
    boxes = list(bit_boxes(width, height))

    def feed():
        for number in range(rate * seconds):
            frame = base.copy()
            for bit, row, (left, top, right, bottom) in boxes:
                frame[top:bottom, left:right] = 255 if (number >> bit & 1) ^ row else 0
            left = number * 8 % (width - 40)
            frame[height * 80 // 100:height * 90 // 100, left:left + 40] = 255
            encoder.stdin.write(frame.tobytes())
        encoder.stdin.close()

    threading.Thread(target=feed, daemon=True).start()
    stream = encoder.stdout.read()
    encoder.wait()
    pictures = []
    parameters = {}
    for unit in re.split(b"\0\0\0?\1", stream)[1:]:
        kind = unit[0] & 31
        if kind == 9:
            pictures.append(b"")
        elif kind in (7, 8):
            parameters[kind] = unit
        elif kind in (1, 5):
            pictures[-1] += len(unit).to_bytes(4, "big") + unit
    sps, pps = parameters[7], parameters[8]
    config = (b"\1" + sps[1:4] + b"\xff\xe1" + len(sps).to_bytes(2, "big") + sps
              + b"\1" + len(pps).to_bytes(2, "big") + pps)
    print(f"Screen {width}x{height} at {rate} fps: {len(pictures)} pictures, the first one has "
          f"{len(pictures[0]) // 1024} KB, {len(stream) * 8 / seconds / 1e6:.1f} Mbit/s", flush=True)
    return Screen(config, pictures, width, height, rate)


class MirrorTv(Tv):
    """Also reads the number of each picture of the phone."""
    screens = ()
    rest = 0.05

    def __init__(self, *arguments):
        self.numbers = []
        self.copies = []
        self.damage = []
        super().__init__(*arguments)

    def _watch(self):
        # Android 7 loses bytes of a screenshot that goes straight to adb.
        by_file = int(shell("getprop ro.build.version.sdk") or "0") < 26
        while self.recording:
            if by_file:
                shell("screencap /data/local/tmp/tv.raw", timeout=15)
                at = time.monotonic()
                with tempfile.NamedTemporaryFile() as copy:
                    adb("pull", "/data/local/tmp/tv.raw", copy.name, timeout=15)
                    raw = Path(copy.name).read_bytes()
            else:
                capture = subprocess.Popen(["adb", "exec-out", "screencap"], stdout=subprocess.PIPE,
                                           stderr=subprocess.DEVNULL)
                timed_out = threading.Event()
                # Android 9 can stall screencap during launcher transitions; kill it so recording continues.
                watchdog = threading.Timer(15.0, lambda: (timed_out.set(), capture.kill()))
                watchdog.start()
                try:
                    head = capture.stdout.read(16)
                    # The TV has taken the picture by now. Copying all of it can take a second on a slow computer.
                    at = time.monotonic()
                    raw = head + capture.stdout.read()
                    capture.wait(timeout=5)
                except (OSError, subprocess.TimeoutExpired):
                    capture.kill()
                    capture.wait()
                    raw = b""
                finally:
                    watchdog.cancel()
                if timed_out.is_set():
                    continue
            if len(raw) < 16:
                continue
            width, height = (int(v) for v in np.frombuffer(raw, "<u4", 2))
            pixels = width * height * 4
            if width <= 0 or height <= 0 or len(raw) < pixels + 12:
                continue
            self.copies.append(time.monotonic() - at)
            frame = np.frombuffer(raw, np.uint8, pixels, len(raw) - pixels).reshape(height, width, 4)
            name, number = self._mirror(frame[:, :, :3])
            if not name:
                x, y = int(width * 0.12), int(height * 0.6)
                name = self._picture(frame[y:y + 8, x:x + 8, :3].reshape(-1, 3).mean(axis=0))
            self.pictures.append((at, name))
            self.numbers.append((at, name, number))
            time.sleep(self.rest)

    def _mirror(self, frame):
        for width, height, color in self.screens:
            scale = min(frame.shape[1] / width, frame.shape[0] / height)
            shown = frame[int((frame.shape[0] - height * scale) / 2):, int((frame.shape[1] - width * scale) / 2):]
            wide, high = int(width * scale), int(height * scale)
            expected = np.array(COLORS[color])
            # Both sides, because a tile of the home screen can have the color of the phone.
            edges = [shown[int(high * 0.5) - 4:int(high * 0.5) + 4, int(wide * x) - 4:int(wide * x) + 4]
                     .reshape(-1, 3).mean(axis=0) for x in (0.05, 0.95)]
            if any(edge.max() < 100 or np.abs(edge / edge.max() - expected / expected.max()).max() > 0.2
                   for edge in edges):
                continue
            rows = [0, 0]
            values = [shown[(top + bottom) // 2 - 4:(top + bottom) // 2 + 4,
                            (left + right) // 2 - 4:(left + right) // 2 + 4].mean()
                      for _, _, (left, top, right, bottom) in bit_boxes(wide, high)]
            for bit, row, (left, top, right, bottom) in bit_boxes(wide, high):
                middle, center = (top + bottom) // 2, (left + right) // 2
                value = shown[middle - 4:middle + 4, center - 4:center + 4].mean()
                if 70 < value < 185:
                    self.damage.append((time.monotonic(), f"bit {bit} is neither black nor white: {value:.0f}, "
                                                          f"edges {np.round(edges)}, all {np.round(values).astype(int)}"))
                    return "damaged", None
                rows[row] |= int(value > 128) << bit
            if rows[0] ^ rows[1] != 2**BITS - 1:
                self.damage.append((time.monotonic(), f"the number is {rows[0]:b} and its copy {rows[1]:b}"))
                return "damaged", None
            return "mirror", rows[0]
        return None, None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk")
    parser.add_argument("out", type=Path)
    parser.add_argument("--sound", required=True, help="The WAV file that the emulator writes")
    parser.add_argument("--part", choices=("picture", "changes", "rhythm"), required=True)
    options = parser.parse_args()
    options.out.mkdir(parents=True, exist_ok=True)

    upright = encode(498, 1080, "yellow", 30, 45)
    # It stays on screen through several checks, and a phone without more pictures looks like a frozen TV.
    wide = encode(1280, 720, "green", 30, 120)
    screens = [(498, 1080, "yellow"), (1280, 720, "green")]
    if options.part == "picture":
        again = encode(1280, 720, "green", 30, 30, options=("-crf", "28", "-level", "4.2"))
        heavy = encode(1920, 1080, "magenta", 30, 20, noise=True, options=("-crf", "14"))
        screens.append((1920, 1080, "magenta"))
    elif options.part == "rhythm":
        # The emulator shows only a part of these pictures, so the report judges their sound and not their rhythm.
        fast = encode(640, 360, "green", 60, 65)
    else:
        media = options.out / "media"
        make_media(media)
        server = http.server.ThreadingHTTPServer(
            ("127.0.0.1", MEDIA_PORT), functools.partial(RangeHandler, directory=str(media)))
        threading.Thread(target=server.serve_forever, daemon=True).start()

    phone_sound = App("phone", 440, "")
    song = App("song", 880, "", "Song", "Artist")
    film = App("film", 660, "blue", video=f"http://10.0.2.2:{MEDIA_PORT}/blue.mp4")
    apps = [phone_sound, song, film]
    adb("root")
    adb("wait-for-device")
    install(options.apk)
    # Android fades a window in and out, and a screenshot of that looks like a damaged picture.
    shell("settings put global window_animation_scale 0")
    shell("settings put global transition_animation_scale 0")
    phone = connect_phone(apps)
    shell(f"am start -W -n {PACKAGE}/.MainActivity")
    time.sleep(12)
    MirrorTv.screens = screens
    tv = MirrorTv(apps, options.sound)
    check = Check(tv, 1.0)
    session = {}
    phases = []

    def mirror(name, action, within=4.0, hold=10.0, lag=1.0, sound=None, still=False):
        """After [within] seconds the picture must be whole, follow the phone and stay at most [lag] behind.

        The delay includes the time that the emulator needs to take a screenshot."""
        def recorded():
            action()
            session["mirror"].blocked = 0.0
        began = time.monotonic()
        check.step(name, recorded, "mirror", sound, within=within, hold=hold)
        phone_mirror = session["mirror"]
        # A slow computer needs up to 3 s for one screenshot, and without several there is nothing to measure.
        deadline = time.monotonic() + 15
        while (sum(at >= began + within for at, *_ in list(tv.numbers)) < 4 and time.monotonic() < deadline
               and not phone_mirror.error):
            time.sleep(0.1)
        phases.append((name, began, began + within, time.monotonic() - 0.3, dict(phone_mirror.shown), lag, still,
                       phone_mirror.blocked, phone_mirror.error))
        phone_mirror.error = None

    def start(screen, sound=False):
        def action():
            session["mirror"] = Mirror(phone, sound)
            session["mirror"].show(screen)
            if sound:
                session["mirror"].sound.tone(phone_sound.hz)
        return action

    def show(screen):
        return lambda: session["mirror"].show(screen)

    def end(name, teardown=True, sound="silence", within=5.0):
        check.step(name, lambda: session["mirror"].end(teardown), "standby", sound, within=within, hold=within + 4)

    def wifi_fails():
        time.sleep(2)
        session["mirror"].hold()
        time.sleep(2)
        # The pictures of the outage arrive together.
        phone_mirror = session["mirror"]
        with phone_mirror.lock:
            for _ in range(60):
                phone_mirror.shown[phone_mirror.next] = time.monotonic()
                phone_mirror._packet(0, phone_mirror.cipher.update(phone_mirror.screen.frames[phone_mirror.next]))
                phone_mirror.next += 1
        phone_mirror.resume()

    def tv_is_busy(seconds):
        def action():
            time.sleep(2)
            process = shell(f"pidof {PACKAGE}").strip()
            shell(f"kill -STOP {process}")
            time.sleep(seconds)
            shell(f"kill -CONT {process}")
        return action

    def home_and_back():
        time.sleep(1)
        shell("input keyevent HOME")
        time.sleep(5)
        shell(f"am start -W -n {PACKAGE}/.MainActivity")

    def uneven(screen, sound=False):
        def action():
            start(screen, sound)()
            session["mirror"].uneven = True
        return action

    def one_video_after_another():
        """Upright and wide videos in turn, each with a short silence before its sound."""
        for turn in range(6):
            session["mirror"].sound.packets = None
            session["mirror"].show(wide if turn % 2 else upright)
            time.sleep(0.4)
            session["mirror"].sound.tone(phone_sound.hz)
            time.sleep(1.6)

    def rhythm(name, action, sound=None, hold=26):
        shell(f"log -t TVPlayAirDiag 'part={name}'")
        mirror(name, action, within=6, hold=hold, sound=sound)

    def still():
        time.sleep(1)
        session["mirror"].hold()

    try:
        if options.part == "picture":
            mirror("mirroring starts with an upright phone", start(upright))
            mirror("the phone turns", show(wide))
            mirror("the same size arrives with another configuration", show(again))
            mirror("a picture that does not change", still, still=True, hold=14)
            mirror("the picture moves again", lambda: session["mirror"].resume(), within=2)
            mirror("a full HD screen with a large first picture", show(heavy), lag=1.0)
            mirror("the phone turns back", show(wide))
            mirror("the Wi-Fi fails for 2 s", wifi_fails, within=8, hold=14)
            mirror("the TV is busy for 3 s", tv_is_busy(3), within=10, hold=16)
            mirror("the TV shows its home screen for 5 s", home_and_back, within=12, hold=18)
            end("mirroring ends", sound=None)
            mirror("mirroring starts again", start(wide))
            mirror("the phone opens the picture connection again",
                   lambda: (session["mirror"].reconnect(), session["mirror"].show(upright)), within=5)
            end("the phone disappears", teardown=False, sound=None, within=9)
        elif options.part == "rhythm":
            tv.rest = 2.0  # Taking a screenshot stops the emulator for a moment.
            rhythm("uneven Wi-Fi at 60 fps", uneven(fast))
            end("the first mirroring ends", sound=None)
            rhythm("uneven Wi-Fi at 60 fps with sound", uneven(fast, sound=True), sound="phone", hold=45)
            tv.rest = 0.05
            rhythm("uneven Wi-Fi at 30 fps with sound", show(upright), sound="phone")
            before = time.monotonic()
            shell("log -t TVPlayAirDiag 'part=one video after another'")
            mirror("one video after another", one_video_after_another, within=15, hold=24, sound="phone")
            black = sum(before <= at < before + 12.5 and name == "standby" for at, name in tv.pictures)
            check.expect("one video after another: no black screen between them", black == 0, f"{black} black pictures")
            end("the second mirroring ends", sound=None)
            rhythm("even Wi-Fi at 30 fps with sound", start(wide, sound=True), sound="phone")
            end("the third mirroring ends", sound=None)
        else:
            mirror("mirroring starts with sound", start(wide, sound=True), sound="phone", hold=14)
            mirror("the phone turns with sound", show(upright), sound="phone")
            mirror("the TV shows its home screen while the phone sounds", home_and_back, within=12, sound="phone", hold=18)

            def film_opens():
                session["mirror"].stop_picture()
                session["film"] = Video(phone, film)
            check.step("a direct video opens while the phone mirrors", film_opens, "film", "film", within=8, hold=16)

            def film_ends():
                session["film"].end()
                session["mirror"].start_picture()
                session["mirror"].show(wide)
            mirror("the phone mirrors again after the video", film_ends, within=6, sound="phone", hold=14)
            end("mirroring with sound ends")

            def music():
                session["music"] = Music(phone)
                session["music"].play(song)
            check.step("music plays", music, None, "song", hold=10)
            mirror("mirroring starts over the music", start(upright, sound=True), within=6, sound="phone", hold=14)
            end("mirroring over music ends", sound=None)
            session["music"].end(teardown=False)  # The TV closed it when the mirroring took its place.
            check.step("a direct video plays", lambda: session.update(film=Video(phone, film)), "film", "film",
                       within=8, hold=14)
            mirror("mirroring starts over the video", start(wide, sound=True), within=6, sound="phone", hold=14)
            session["film"].end(stop=False)
            end("mirroring over a video ends")
            mirror("mirroring starts before the person leaves it", start(wide, sound=True), sound="phone", hold=8)
            check.step("the Back key leaves the mirroring", lambda: shell("input keyevent BACK"), "standby", "silence",
                       within=2, hold=7)
            left = session.pop("mirror")
            left.open = left.sound.open = False
            for turn in range(3):
                mirror(f"quick start {turn + 1}", start(wide, sound=True), sound="phone", hold=6)
                session["mirror"].end()
                time.sleep(1)
    except (OSError, RuntimeError, KeyError) as error:
        check.expect("the TV answers the phone", False, repr(error))
    finally:
        tv.stop()
        (options.out / "logcat.txt").write_bytes(adb("logcat", "-d", "-v", "time"))

    print("--- how the TV follows the phone")
    if tv.copies:
        print(f"Copying a screenshot took {np.median(tv.copies):.2f}s, at most {max(tv.copies):.2f}s")
    else:
        print("Copying a screenshot: no screenshots were captured")
    for name, began, start_at, end_at, shown, lag, still_picture, blocked, error in phases:
        samples = [sample for sample in tv.numbers if start_at <= sample[0] < end_at]
        whole = [(at, at - shown[number], number) for at, state, number in samples if number in shown]
        first = next((at - began for at, state, number in tv.numbers if at >= began and number in shown), None)
        damaged = sum(began <= at < end_at and state == "damaged" for at, state, _ in tv.numbers)
        lags = sorted(value for _, value, _ in whole)
        middle = lags[len(lags) // 2] if lags else None
        frozen = 0.0
        for index in range(1, len(whole)):
            if whole[index][2] == whole[index - 1][2]:
                frozen = max(frozen, whole[index][0] - next(
                    at for at, _, number in whole if number == whole[index][2]))
        text = (f"first {first and round(first, 1)}s, behind {middle and round(middle, 2)}s "
                f"(worst {lags[-1] if lags else 0:.2f}s), frozen {frozen:.1f}s, damaged {damaged}, "
                f"phone held back {blocked:.1f}s")
        good = lags and not damaged and not error and (still_picture or (middle <= lag and frozen < 1.0))
        check.expect(f"{name}: the picture follows the phone", good, f"{text}{' ' + error if error else ''}")
        for at, what in tv.damage:
            if began <= at < end_at:
                print(f"{name}: damaged {at - began:.1f}s after it began, {what}")
    if options.part == "rhythm":
        part = None
        paces = {}
        for line in (options.out / "logcat.txt").read_text(errors="replace").splitlines():
            if "part=" in line:
                part = line.split("part=")[1].strip()
            elif "event=pace" in line and part:
                paces.setdefault(part, []).append(dict(re.findall(r"(\w+)=(-?\d+)", line)))
        for part in ("uneven Wi-Fi at 60 fps with sound", "uneven Wi-Fi at 30 fps with sound", "even Wi-Fi at 30 fps with sound"):
            # A busy emulator loses many of Android's reports about shown pictures, so this judges when the TV sent each
            # picture to the screen. The screenshots prove that they show. The first report includes the start of the sound.
            last = paces.get(part, [])[1:]
            total_received = sum(int(pace["received"]) for pace in last)
            total_sent = sum(int(pace["sent"]) for pace in last)
            min_window_ratio = 0.85 if "60" in part else 0.9
            good = total_sent >= 200 and total_sent >= 0.9 * total_received and all(
                int(pace["sent"]) >= min_window_ratio * int(pace["received"])
                and int(pace["sentJitterMs"]) <= 25
                and abs(int(pace.get("sentBehindSoundMs", 999))) <= 100 for pace in last)
            check.expect(f"{part}: the picture keeps the rhythm of the phone and of its sound", good, str(last))
    failures = check.report()
    print("--- log")
    log = (options.out / "logcat.txt").read_text(errors="replace")
    print("\n".join([line for line in log.splitlines() if re.search(
        r"TVPlayAirDiag|MirrorDecoder|MirrorReceiver|FATAL|RaopRtspServer: SETUP|ANR in", line)][:500]))
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
