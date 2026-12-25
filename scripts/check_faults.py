#!/usr/bin/env python3
"""Breaks the network and the media on purpose and checks how an Android TV emulator recovers.

Usage: check_faults.py app.apk output-directory --sound tv.wav --part music|video
Start the emulator as check_app_switching.py describes. Needs ffmpeg with libx264 and libx265.
"""
import argparse
import http.server
import random
import re
import subprocess
import sys
import threading
import time
from pathlib import Path

from check_app_switching import (COLORS, MEDIA_PORT, PACKAGE, WINDOW, Check, Tv, adb, connect_phone, install, runs,
                                 shell)
from fake_iphone import App, Music, Video

SEGMENT = 2


class MediaServer:
    """Serves HLS near real time, so the TV cannot hide a fault behind a long buffer."""

    def __init__(self, folder):
        self.folder = folder
        self.fault = None
        self.started = {}
        self.requests = []
        media = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                media.answer(self)

            def log_message(self, *_):
                pass

        server = http.server.ThreadingHTTPServer(("127.0.0.1", MEDIA_PORT), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()

    def answer(self, request):
        # The first part of the path names the playback, and the rest is the file.
        _, playback, name = request.path.split("/", 2)
        path = self.folder / name
        segment = re.search(r"(\d+)\.ts$", name)
        if segment:
            began = self.started.setdefault(playback, time.monotonic())
            time.sleep(max(0.0, began + int(segment[1]) * SEGMENT - 6 - time.monotonic()))
        self.requests.append((time.monotonic(), request.path, self.fault))
        fault = self.fault
        try:
            if fault == "hang":
                while self.fault == "hang":
                    time.sleep(0.2)
                request.close_connection = True
                return
            if fault == "drop":
                request.close_connection = True
                return
            if fault or not path.is_file():
                request.send_error(fault or 404)
                return
            data = path.read_bytes()
            request.send_response(200)
            request.send_header("Content-Type",
                                "video/mp2t" if segment else "application/vnd.apple.mpegurl")
            request.send_header("Content-Length", str(len(data)))
            request.end_headers()
            request.wfile.write(data)
        except OSError:
            pass  # The player closed the request.


def make_media(folder):
    folder.mkdir(parents=True, exist_ok=True)

    def hls(name, color, hz, *codec, size="640x360", rate=25, seconds=180):
        subprocess.run([
            "ffmpeg", "-loglevel", "error", "-y",
            "-f", "lavfi", "-i", "color=0x%02x%02x%02x:s=%s:r=%d" % (*COLORS[color], size, rate),
            "-f", "lavfi", "-i", f"sine=frequency={hz}", "-af", "volume=6dB", "-t", str(seconds), *codec,
            "-g", str(rate * SEGMENT),
            "-c:a", "aac", "-f", "hls", "-hls_time", str(SEGMENT), "-hls_playlist_type", "vod",
            "-hls_segment_filename", str(folder / f"{name}%d.ts"), str(folder / f"{name}.m3u8"),
        ], check=True)

    h264 = ("-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p")
    hls("blue", "blue", 660, *h264)
    hls("yellow", "yellow", 550, *h264)
    # The playlist promises HEVC of 640x360, but the picture is larger than the decoder accepts.
    hls("odd", "magenta", 550, "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "log-level=error",
        "-pix_fmt", "yuv420p", size="8192x4320", rate=2, seconds=8)
    (folder / "rejected.m3u8").write_text(
        "#EXTM3U\n"
        '#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,CODECS="hvc1.1.6.L93.B0,mp4a.40.2"\nodd.m3u8\n'
        '#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=640x360,CODECS="avc1.42c01e,mp4a.40.2"\nyellow.m3u8\n'
    )


def lose(share, seed=1):
    chance = random.Random(seed)
    return lambda packet, send: None if chance.random() < share else send(packet)


def outages(every, seconds):
    began = time.monotonic()
    return lambda packet, send: None if (time.monotonic() - began) % every > every - seconds else send(packet)


def bursts(every):
    """Wi-Fi that saves power delivers the packets of a while together."""
    held = []
    last = [time.monotonic()]

    def network(packet, send):
        held.append(packet)
        if time.monotonic() - last[0] >= every:
            last[0] = time.monotonic()
            for item in held:
                send(item)
            held.clear()
    return network


def swap(packet, send, held=[]):
    """Every pair of packets arrives in the wrong order."""
    if held:
        send(packet)
        send(held.pop())
    else:
        held.append(packet)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk")
    parser.add_argument("out", type=Path)
    parser.add_argument("--sound", required=True, help="The WAV file that the emulator writes")
    parser.add_argument("--part", choices=("music", "video"), required=True)
    options = parser.parse_args()
    options.out.mkdir(parents=True, exist_ok=True)
    media = options.out / "media"
    if options.part == "video":
        make_media(media)
    server = MediaServer(media)
    plays = iter(range(1, 1_000))

    def film(name, hz, color, playlist):
        return App(name, hz, color, video=f"http://10.0.2.2:{MEDIA_PORT}/{next(plays)}/{playlist}.m3u8")

    song_a = App("A", 440, "", "Song A", "Artist A")
    song_b = App("B", 880, "", "Song B", "Artist B")
    names = [song_a, song_b, film("V", 660, "blue", "blue"), film("W", 550, "yellow", "yellow")]
    install(options.apk)
    phone = connect_phone(names)
    shell(f"am start -W -n {PACKAGE}/.MainActivity")
    time.sleep(12)
    tv = Tv(names, options.sound)
    check = Check(tv, 1.0)
    limits = []
    session = {}

    def heard(name, action, longest, hold=20.0, screen=None, sound="A", within=4.0):
        """[longest] is the longest silence allowed after the first [within] seconds."""
        began = time.monotonic()
        check.step(name, action, screen, None if longest > 1 else sound, within=within, hold=hold)
        limits.append((name, began + within, time.monotonic() - 0.3, longest))

    def network(change, resends=True):
        def action():
            session["music"].resends = resends
            session["music"].requests = 0
            session["music"].network = change() if change else None
        return action

    def video(app):
        def action():
            session["video"] = Video(phone, app)
        return action

    def outage(name, fault, seconds):
        """The server fails for a while in the middle of a video."""
        check.step(f"{name}: the video starts", video(film("V", 660, "blue", "blue")), "V", "V", within=8, hold=12)
        before = session["video"].position()

        def action():
            server.fault = fault
            time.sleep(seconds)
            server.fault = None

        check.step(f"{name}: the video continues after {seconds} s", action, "V", "V", within=seconds + 10,
                   hold=seconds + 18)
        after = session["video"].position()
        check.expect(f"{name}: the video did not start again", after > before, f"{before:.1f}s > {after:.1f}s")
        session["video"].end()
        time.sleep(10)

    def music_session():
        session["music"] = Music(phone)
        session["music"].play(song_a)

    try:
        if options.part == "music":
            heard("music without faults", music_session, 0.2)
            for name, change, resends, longest in (
                ("3 % of the packets are lost and sent again", lambda: lose(0.03), True, 0.2),
                ("10 % of the packets are lost and sent again", lambda: lose(0.10), True, 0.3),
                ("3 % of the packets are lost for ever", lambda: lose(0.03), False, 0.0),
                ("packets arrive in the wrong order", lambda: swap, True, 0.2),
                ("packets arrive together every 150 ms", lambda: bursts(0.15), True, 0.2),
                ("the Wi-Fi fails 0.3 s in every 5 s", lambda: outages(5, 0.3), True, 0.8),
                ("the Wi-Fi fails 2 s in every 10 s", lambda: outages(10, 2), True, 2.9),
            ):
                heard(name, network(change, resends), longest)
                print(f"        requests from the TV: {session['music'].requests}", flush=True)
                if not resends or "lost" in name:
                    check.expect(f"{name}: the TV asks for them", session["music"].requests > 0,
                                 str(session["music"].requests))
            heard("the music is whole again after the faults", network(None), 0.2)
            session["music"].end()
            time.sleep(10)

            old_pid = shell(f"pidof {PACKAGE}:session").strip()
            shell(f"am crash {old_pid}")
            time.sleep(15)
            heard("music plays after the receiver crashes", music_session, 0.2, hold=14, within=6)
            session["music"].end()

            shell("svc wifi disable")
            time.sleep(8)
            shell("svc wifi enable")
            time.sleep(25)
            heard("music plays after the TV loses its Wi-Fi", music_session, 0.2, hold=14, within=6)
        else:
            check.step("the TV rejects the best format of a video", video(film("W", 550, "yellow", "rejected")),
                       "W", "W", within=14, hold=22)
            session["video"].end()
            time.sleep(10)
            outage("the server answers 503", 503, 12)
            outage("the server closes the connections", "drop", 12)
            outage("the server does not answer", "hang", 20)
            outage("the server fails for long", 503, 40)

            check.step("a video that does not exist", video(film("V", 660, "blue", "missing")), "standby", "silence",
                       within=12, hold=20)
            check.expect("the phone learns that the missing video failed",
                         any(event.get("type") == "currentItemChanged" or event.get("state") == "stopped"
                             for event in session["video"].received), str(session["video"].received[-4:]))
            session["video"].end(stop=False)
            heard("music plays after a video that failed", music_session, 0.2, hold=12)
    except (OSError, RuntimeError) as error:
        check.expect("the TV answers the phone", False, repr(error))
    finally:
        server.fault = None
        tv.stop()
        (options.out / "logcat.txt").write_bytes(adb("logcat", "-d", "-v", "time"))
    sounds = tv.sounds()
    for name, start, end, longest in limits:
        part = [sample for sample in sounds if start <= sample[0] < end]
        silent = [run[2] - run[1] + WINDOW for run in runs(part) if run[0] == "silence"]
        check.expect(f"{name}: silences of {longest} s at most",
                     any(sample[1] == "A" for sample in part) and max(silent, default=0) <= longest + 0.01,
                     f"longest {max(silent, default=0):.1f}s, {len(silent)} silences, {sum(silent):.1f}s in total")
    failures = check.report()
    print("--- log")
    log = (options.out / "logcat.txt").read_text(errors="replace")
    print("\n".join([line for line in log.splitlines() if re.search(
        r"TVPlayAirDiag|WebVideoPlayer|FATAL|MdnsAdvertiser|PCM process|Oboe|concealed=", line)][:600]))
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
