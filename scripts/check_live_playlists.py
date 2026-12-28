#!/usr/bin/env python3
"""Plays HLS playlists with unusual dates and names on an Android TV emulator.

Usage: check_live_playlists.py app.apk output-directory --sound tv.wav
Start the emulator as check_app_switching.py describes.
"""
import argparse
import http.server
import re
import subprocess
import sys
import threading
import time
from pathlib import Path

from check_app_switching import COLORS, MEDIA_PORT, PACKAGE, Check, Tv, adb, connect_phone, install, shell
from fake_iphone import App, Video

SEGMENT = 2
WINDOW = 8  # Segments in the live playlist.
DATED = 2  # The only segment with a date. It leaves the playlist after some seconds.
CHANGE = 20  # The first segment of the second program, whose time starts again at zero.


def make_media(folder):
    folder.mkdir(parents=True, exist_ok=True)
    for name, hz in (("blue", 660), ("yellow", 550)):
        subprocess.run([
            "ffmpeg", "-loglevel", "error", "-y",
            "-f", "lavfi", "-i", "color=0x%02x%02x%02x:s=640x360:r=25" % COLORS[name],
            "-f", "lavfi", "-i", f"sine=frequency={hz}", "-af", "volume=6dB", "-t", "120",
            "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", str(25 * SEGMENT), "-c:a", "aac",
            "-f", "hls", "-hls_time", str(SEGMENT), "-hls_playlist_type", "vod",
            "-hls_segment_filename", str(folder / f"{name}%d.ts"), str(folder / f"{name}.m3u8"),
        ], check=True)


def live_playlist(seconds):
    first = int(seconds / SEGMENT)
    lines = ["#EXTM3U", "#EXT-X-VERSION:3", f"#EXT-X-TARGETDURATION:{SEGMENT}", f"#EXT-X-MEDIA-SEQUENCE:{first}",
             f"#EXT-X-DISCONTINUITY-SEQUENCE:{int(first > CHANGE)}"]
    for number in range(first, first + WINDOW):
        if number == DATED:
            lines.append("#EXT-X-PROGRAM-DATE-TIME:2026-12-02T15:35:47.000Z")
        if number == CHANGE:
            lines.append("#EXT-X-DISCONTINUITY")
        name = f"blue{number}" if number < CHANGE else f"yellow{number - CHANGE}"
        lines += [f"#EXTINF:{SEGMENT}.0,", f"{name}.ts"]
    return "\n".join(lines) + "\n"


def named_playlist():
    """Names with the time of day, which look like addresses with a scheme."""
    lines = ["#EXTM3U", "#EXT-X-VERSION:3", f"#EXT-X-TARGETDURATION:{SEGMENT}"]
    for number in range(30):
        lines += [f"#EXTINF:{SEGMENT}.0,", f"2026-12-02T15:35:blue{number}.ts"]
    return "\n".join([*lines, "#EXT-X-ENDLIST"]) + "\n"


def serve(folder):
    started = []

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            name = self.path.rsplit("/", 1)[-1]
            if name == "live.m3u8":
                started or started.append(time.monotonic())
                data = live_playlist(time.monotonic() - started[0]).encode()
            elif name == "named.m3u8":
                data = named_playlist().encode()
            else:
                path = folder / re.sub(r".*:", "", name)
                if not path.is_file():
                    self.send_error(404)
                    return
                data = path.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type",
                             "application/vnd.apple.mpegurl" if name.endswith(".m3u8") else "video/mp2t")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            try:
                self.wfile.write(data)
            except OSError:
                pass  # The player closed the request.

        def log_message(self, *_):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", MEDIA_PORT), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk")
    parser.add_argument("out", type=Path)
    parser.add_argument("--sound", required=True, help="The WAV file that the emulator writes")
    options = parser.parse_args()
    media = options.out / "media"
    make_media(media)
    serve(media)

    address = f"http://10.0.2.2:{MEDIA_PORT}"
    live = App("V", 660, "blue", video=f"{address}/live.m3u8")
    named = App("V", 660, "blue", video=f"{address}/named.m3u8")
    apps = [live, App("W", 550, "yellow")]
    install(options.apk)
    phone = connect_phone(apps)
    shell(f"am start -W -n {PACKAGE}/.MainActivity")
    time.sleep(12)
    tv = Tv(apps, options.sound)
    check = Check(tv, 1.0)
    session = {}
    positions = []

    def play(app):
        def action():
            session["video"] = Video(phone, app)
        return action

    def watch_position():
        began = time.monotonic()
        while time.monotonic() - began < 24:
            positions.append((time.monotonic(), session["video"].position()))
            time.sleep(1)

    try:
        check.step("a live video starts", play(live), "V", "V", within=8, hold=20)
        # The date has left the playlist, and the second program comes with a time of its own.
        check.step("the next program of the live video follows", watch_position, "W", "W", within=16, hold=26)
        slow = [f"{before[1]:.1f}s > {after[1]:.1f}s" for before, after in zip(positions, positions[1:])
                if not 0 <= after[1] - before[1] <= 2 * (after[0] - before[0]) + 1]
        total = positions[-1][1] - positions[0][1]
        elapsed = positions[-1][0] - positions[0][0]
        check.expect("the position that the phone sees keeps its pace", not slow and abs(total - elapsed) < 3,
                     f"{total:.1f}s in {elapsed:.1f}s, jumps: {slow}")
        session["video"].end()
        time.sleep(10)
        check.step("a video whose files have the time in their names", play(named), "V", "V", within=8, hold=16)
        session["video"].end()
    except (OSError, RuntimeError) as error:
        check.expect("the TV answers the phone", False, repr(error))
    finally:
        tv.stop()
        (options.out / "logcat.txt").write_bytes(adb("logcat", "-d", "-v", "time"))
    failures = check.report()
    print("--- log")
    log = (options.out / "logcat.txt").read_text(errors="replace")
    print("\n".join([line for line in log.splitlines() if re.search(
        r"TVPlayAirDiag|WebVideoPlayer|FATAL|ExoPlayerImpl", line)][:300]))
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
