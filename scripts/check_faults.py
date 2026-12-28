#!/usr/bin/env python3
"""Breaks the network and the media on purpose and checks how an Android TV emulator recovers.

Usage: check_faults.py app.apk output-directory --sound tv.wav --part music|video|playlists|long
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
from xml.etree import ElementTree

from check_app_switching import (COLORS, MEDIA_PORT, PACKAGE, WINDOW, Check, Tv, adb, connect_phone, install, runs,
                                 shell)
from fake_iphone import App, Music, RemoteControl, Video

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
        live = playback.startswith("live")
        if live and not segment:
            self.answer_live(request, playback)
            return
        if segment and not live:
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

    def answer_live(self, request, playback):
        """A broadcast that keeps its last 60 seconds."""
        first = int((time.monotonic() - self.started.setdefault(playback, time.monotonic())) / SEGMENT)
        lines = ["#EXTM3U", "#EXT-X-VERSION:3", f"#EXT-X-TARGETDURATION:{SEGMENT}", f"#EXT-X-MEDIA-SEQUENCE:{first}"]
        for number in range(first, first + 30):
            lines += [f"#EXTINF:{SEGMENT}.0,", f"blue{number}.ts"]
        data = ("\n".join(lines) + "\n").encode()
        request.send_response(200)
        request.send_header("Content-Type", "application/vnd.apple.mpegurl")
        request.send_header("Content-Length", str(len(data)))
        request.end_headers()
        request.wfile.write(data)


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
    for name, source, stream in (("picture", "blue", "v"), ("chosen", "blue", "a"), ("other", "yellow", "a")):
        subprocess.run([
            "ffmpeg", "-loglevel", "error", "-y", "-i", str(folder / f"{source}.m3u8"), "-map", f"0:{stream}",
            "-c", "copy", "-f", "hls", "-hls_time", str(SEGMENT), "-hls_playlist_type", "vod",
            "-hls_segment_filename", str(folder / f"{name}%d.ts"), str(folder / f"{name}.m3u8"),
        ], check=True)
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


def phone_playlists(folder, playback, name):
    """The same two addresses for every video, as some apps do. Only the content tells the videos apart."""
    media = re.sub(r"^(\w+\d+\.ts)$", rf"http://10.0.2.2:{MEDIA_PORT}/{playback}/\1",
                   (folder / f"{name}.m3u8").read_text(), flags=re.M)
    return {
        "mlhls://localhost/master.m3u8":
            '#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=640x360\nmlhls://localhost/mediadata.m3u8\n',
        "mlhls://localhost/mediadata.m3u8": media,
    }


def dubbed_playlists(folder, playback):
    """A video in two languages. The person chose the one that is not the language of the TV."""
    def audio(language, name, chosen):
        return (f'#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="sound",NAME="{language}",LANGUAGE="{language}",AUTOSELECT=YES,'
                f'DEFAULT={"YES" if chosen else "NO"},URI="mlhls://localhost/{name}.m3u8"\n')

    lists = {
        f"mlhls://localhost/{name}.m3u8": re.sub(
            r"^(\w+\d+\.ts)$", rf"http://10.0.2.2:{MEDIA_PORT}/{playback}/\1", (folder / f"{name}.m3u8").read_text(),
            flags=re.M
        ) for name in ("picture", "chosen", "other")
    }
    lists["mlhls://localhost/master.m3u8"] = (
        "#EXTM3U\n" + audio("en", "other", False) + audio("es", "chosen", True) +
        '#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=640x360,CODECS="avc1.42c01e,mp4a.40.2",AUDIO="sound"\n'
        "mlhls://localhost/picture.m3u8\n"
    )
    return lists


def check_playlists(tv, check, server, phone, media, plays):
    """The TV asks the phone for each playlist, and the answers can get lost, late or without a number."""
    address = "mlhls://localhost/master.m3u8"
    first, second = App("V", 660, "blue", video=address), App("W", 550, "yellow", video=address)

    def lists(name):
        return phone_playlists(media, next(plays), name)

    session = {}

    def begin():
        session["video"] = Video(phone, first, playlists=lists("blue"))

    check.step("the playlists come from the phone", begin, "V", "V", within=8, hold=14)
    video = session["video"]

    def follow():
        video.playlists = lists("yellow")
        video.play(second)

    check.step("the next video repeats the addresses", follow, "W", "W", within=8, hold=14)

    def cut_while_asked():
        video.playlists = lists("blue")
        lost = threading.Event()
        video.on_ask = lambda number, url: lost.set()
        video.play(first)
        lost.wait(5)
        video.events.close()
        time.sleep(1)
        video.on_ask = video.answer
        video.connect_events()

    # The TV waits 8 s for an answer, so a start before that proves that it asked again.
    check.step("the channel closes before the phone answers", cut_while_asked, "V", "V", within=6.5, hold=14)

    def late_answer():
        old = video.playlists
        waiting = threading.Event()
        video.on_ask = lambda number, url: waiting.set()
        video.play(first)
        waiting.wait(5)
        video.playlists = lists("yellow")
        late = [address]

        def answer(number, url):
            if url in late:
                late.remove(url)
                video.answer(None, url, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=640x360\n"
                             "mlhls://localhost/old.m3u8\n")
                return
            video.answer(None, url)

        video.playlists["mlhls://localhost/old.m3u8"] = old["mlhls://localhost/mediadata.m3u8"]
        video.on_ask = answer
        video.play(second)

    check.step("a late answer without number of the video before", late_answer, "W", "W", within=9, hold=16)
    video.on_ask = video.answer

    before = video.position()

    def lose_phone():
        server.fault = "drop"
        video.locked = True
        video.events.close()
        video.control.close()
        time.sleep(10)
        server.fault = None
        video.connect_control()
        video.connect_events()
        video.locked = False

    check.step("the Wi-Fi fails 10 s and the phone connects again", lose_phone, "W", "W", within=20, hold=28)
    after = video.position()
    check.expect("the video did not start again after the Wi-Fi", after > before, f"{before:.1f}s > {after:.1f}s")
    video.rate(0)
    time.sleep(2)
    paused = video.position()
    time.sleep(3)
    check.expect("the phone controls the video after the Wi-Fi", abs(video.position() - paused) < 0.3,
                 f"{paused:.1f}s > {video.position():.1f}s")

    def dubbed():
        video.playlists = dubbed_playlists(media, next(plays))
        video.play(first)

    check.step("the TV plays the language that the person chose on the phone", dubbed, "V", "V", within=8, hold=12)
    video.end()
    time.sleep(10)

    def live():
        session["video"] = Video(phone, App("V", 660, "blue", video=f"http://10.0.2.2:{MEDIA_PORT}/live1/live.m3u8"))

    check.step("a live video", live, "V", "V", within=8, hold=20)
    video = session["video"]
    before = video.position()
    video.seek(2)
    time.sleep(2)
    after = video.position()
    check.expect("the phone goes back in a live video", before > 9 and after < before - 4, f"{before:.1f}s > {after:.1f}s")
    # The start of the broadcast moves as fast as the video, so there must be room to go back.
    video.seek(1_000)
    time.sleep(8)
    video.rate(0)
    time.sleep(1)
    shell("input keyevent KEYCODE_DPAD_DOWN")
    time.sleep(1)
    shell("input keyevent KEYCODE_DPAD_UP")
    time.sleep(0.5)
    before = video.position()
    shell("input keyevent KEYCODE_DPAD_LEFT KEYCODE_DPAD_LEFT KEYCODE_DPAD_LEFT")
    time.sleep(2.5)
    after = video.position()
    check.expect("the remote control goes back in a live video", before - 12 < after < before - 5, f"{before:.1f}s > {after:.1f}s")
    video.end()


def focused():
    """The description of the control that has the focus."""
    for _ in range(6):
        shell("rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml")
        try:
            screen = ElementTree.fromstring(shell("cat /sdcard/ui.xml"))
        except ElementTree.ParseError:
            screen = ()
        for node in screen.iter("node") if len(screen) else ():
            if node.get("focused") == "true" and node.get("package") == PACKAGE:
                # A list that scrolls keeps the focus at the same height, so only the words tell its rows apart.
                words = [part.get("content-desc") or part.get("text") for part in node.iter("node")]
                return " / ".join(filter(None, words)) + " " + node.get("bounds")
        time.sleep(0.5)
    return None


def key(*names):
    for name in names:
        shell(f"input keyevent KEYCODE_{name}")
        time.sleep(0.4)


def usage():
    """Memory, threads and room for open files of both processes."""
    result = {}
    for process in (PACKAGE, f"{PACKAGE}:session"):
        pid = shell(f"pidof {process}").strip()
        memory = re.search(r"TOTAL PSS:\s+(\d+)", shell(f"dumpsys meminfo {pid}"))
        fields = shell(f"cat /proc/{pid}/stat").rsplit(")", 1)[-1].split()
        # The list of files is private. Linux doubles this table when it fills, and never makes it smaller.
        files = re.search(r"FDSize:\s+(\d+)", shell(f"cat /proc/{pid}/status"))
        result[process] = {"pid": pid, "MB": int(memory[1]) // 1024 if memory else 0,
                           "threads": int(fields[17]) if len(fields) > 17 else 0, "files": int(files[1]) if files else 0}
    return result


def check_long_use(tv, check, server, phone, media, plays, film):
    """Many songs and videos in a row, and the remote control at each moment."""
    remote = RemoteControl(phone.identity()["DACP-ID"])
    music = Music(phone)
    covers = [path.read_bytes() for path in sorted(media.glob("cover*.jpg"))]

    def songs(count, first):
        for number in range(first, first + count):
            music.play(App("A", 440, "", f"Song {number}", f"Artist {number}", covers[number % len(covers)]))
            time.sleep(3)

    def films(count):
        music.silence()
        for number in range(count):
            video = Video(phone, film("V", 660, "blue", "blue") if number % 2 else film("W", 550, "yellow", "yellow"))
            time.sleep(4)
            video.end()
            time.sleep(1)
        time.sleep(3)

    def compare(name, before, after, limits):
        for process, old in before.items():
            new = after[process]
            label = "session" if process.endswith("session") else "screen"
            check.expect(f"{name}: the {label} process is still the same", old["pid"] == new["pid"], f"{old} > {new}")
            check.expect(f"{name}: the {label} process was measured", all(new.values()), str(new))
            for what, most in limits.items():
                check.expect(f"{name}: {what} of the {label} process", new[what] - old[what] <= most,
                             f"{old[what]} > {new[what]}, {most} more at most")

    songs(20, 0)
    films(4)
    songs(3, 20)
    before = usage()
    shell(f"dumpsys gfxinfo {PACKAGE} reset")
    songs(50, 23)
    print("     frames of 50 songs:", re.findall(r"(Total frames rendered: \d+|Janky frames: [^\n]+|(?:50|90|99)th percentile: \d+ms)",
                                                shell(f"dumpsys gfxinfo {PACKAGE}"))[:5], flush=True)
    middle = usage()
    compare("50 songs", before, middle, {"MB": 40, "threads": 6, "files": 0})
    films(14)
    songs(3, 73)
    compare("14 videos", middle, usage(), {"MB": 40, "threads": 8, "files": 0})

    # The remote control on the music screen.
    seen = [focused()]
    for name in ("DPAD_LEFT", "DPAD_RIGHT", "DPAD_RIGHT", "DPAD_RIGHT"):
        key(name)
        seen.append(focused())
    check.expect("the arrows reach every music button", None not in seen and len(set(seen)) == 4, str(seen))
    key("DPAD_CENTER")
    time.sleep(1)
    rows = [focused()]
    for _ in range(20):
        key("DPAD_DOWN")
        rows.append(focused())
        if rows[-1] == rows[-2]:
            break
    check.expect("the arrows go through the settings and never lose the focus", None not in rows and len(set(rows)) >= 9,
                 f"{len(set(rows))} rows: {rows}")
    # A song that changes behind the settings must not take the focus.
    songs(1, 76)
    check.expect("a new song leaves the focus in the settings", focused() == rows[-1], str(focused()))
    key("BACK")
    time.sleep(1)
    back = focused()
    check.expect("the focus returns to the music buttons", back in seen, str(back))

    count = len(remote.commands)
    key("MEDIA_NEXT")
    time.sleep(3)
    check.expect("the phone receives a button", len(remote.commands) == count + 1, str(remote.commands[count:]))
    remote.move(19_001)
    count = len(remote.commands)
    key("MEDIA_NEXT")
    time.sleep(6)
    check.expect("the phone receives a button once after its service moved", len(remote.commands) == count + 1,
                 str(remote.commands[count:]))
    check.step("music plays after long use", lambda: songs(1, 77), None, "A", within=4, hold=12)
    music.end()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk")
    parser.add_argument("out", type=Path)
    parser.add_argument("--sound", required=True, help="The WAV file that the emulator writes")
    parser.add_argument("--part", choices=("music", "video", "playlists", "long"), required=True)
    options = parser.parse_args()
    options.out.mkdir(parents=True, exist_ok=True)
    media = options.out / "media"
    if options.part != "music":
        make_media(media)
    if options.part == "long":
        # The noise makes each cover as heavy as a real one.
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                        "testsrc2=s=1000x1000:r=1,noise=alls=20:allf=t", "-frames:v", "12", "-q:v", "3",
                        str(media / "cover%02d.jpg")], check=True)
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
        elif options.part == "playlists":
            check_playlists(tv, check, server, phone, media, plays)
        elif options.part == "long":
            check_long_use(tv, check, server, phone, media, plays, film)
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
    if failures:
        # Whether the TV itself ran out of sound, or did not get enough processor time.
        print("\n".join([line[:240] for line in log.splitlines() if re.search(
            r"underrun|AudioTrack|audio_hw|pcm_|Skipped \d+ frames|Davey|throttle time\(\d{3}", line)][-200:]))
        print("--- app")
    print("\n".join([line for line in log.splitlines() if re.search(
        r"TVPlayAirDiag|WebVideoPlayer|FATAL|MdnsAdvertiser|PCM process|Oboe|concealed=", line)][:600]))
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
