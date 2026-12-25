"""Speaks the parts of AirPlay that an iPhone uses for music and direct video.

The music is sent as unencrypted Apple Lossless tones, because the keys of a real iPhone need FairPlay.
"""
import hashlib
import math
import plistlib
import random
import socket
import struct
import threading
import time
from dataclasses import dataclass

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

RATE = 44_100
FRAMES = 352


@dataclass(frozen=True)
class App:
    """What an app of the phone plays. The tone and the color identify it on the TV."""
    name: str
    hz: int
    color: str
    title: str | None = None
    artist: str | None = None
    cover: bytes | None = None
    video: str | None = None
    seconds: int = 240


def alac_tone(hz):
    """One second of packets. Whole numbers of cycles make them repeat without a click."""
    packets = []
    header = 0b001_0000_000000000000_0_00_1  # Stereo element that is not compressed.
    for packet in range(RATE // FRAMES):
        body = bytearray()
        for i in range(packet * FRAMES, (packet + 1) * FRAMES):
            sample = int(9_000 * math.sin(2 * math.pi * hz * i / RATE)) if hz else 0
            body += struct.pack(">hh", sample, sample)
        bits = ((header << (len(body) * 8)) | int.from_bytes(body, "big")) << 3 | 0b111
        size = 23 + len(body) * 8 + 3
        padding = -size % 8
        packets.append((bits << padding).to_bytes((size + padding) // 8, "big"))
    return packets


class Connection:
    """A control connection with its own pairing, like each one an iPhone opens."""

    def __init__(self, address, protocol, headers):
        self.protocol = protocol
        self.headers = headers
        self.socket = socket.create_connection(address, 10)
        self.socket.settimeout(15)
        self.reader = self.socket.makefile("rb")
        self.sequence = 0
        self.lock = threading.Lock()

    def request(self, method, target, headers=None, body=b"", ok=(200,)):
        with self.lock:
            self.sequence += 1
            lines = [f"{method} {target} {self.protocol}", f"CSeq: {self.sequence}"]
            lines += [f"{name}: {value}" for name, value in {**self.headers, **(headers or {})}.items()]
            lines.append(f"Content-Length: {len(body)}")
            self.socket.sendall(("\r\n".join(lines) + "\r\n\r\n").encode() + body)
            status, reply_headers, reply = read_message(self.reader)
        code = int(status.split()[1]) if status else 0
        if code not in ok:
            raise RuntimeError(f"{method} {target} -> {status or 'closed'}")
        return reply_headers, reply

    def pair(self):
        identity = Ed25519PrivateKey.generate()
        public = identity.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)
        binary = {"Content-Type": "application/octet-stream"}
        self.request("POST", "/pair-setup", binary, public)
        curve = X25519PrivateKey.generate()
        curve_public = curve.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)
        _, reply = self.request("POST", "/pair-verify", binary, b"\1\0\0\0" + curve_public + public)
        secret = curve.exchange(X25519PublicKey.from_public_bytes(reply[:32]))
        key = hashlib.sha512(b"Pair-Verify-AES-Key" + secret).digest()[:16]
        iv = hashlib.sha512(b"Pair-Verify-AES-IV" + secret).digest()[:16]
        cipher = Cipher(algorithms.AES(key), modes.CTR(iv)).encryptor()
        cipher.update(reply[32:96])
        signature = cipher.update(identity.sign(curve_public + reply[:32]))
        self.request("POST", "/pair-verify", binary, b"\0\0\0\0" + signature)

    def close(self):
        # makefile() keeps the descriptor open, so close() alone would not end the connection.
        try:
            self.socket.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.socket.close()


def read_message(reader):
    status = reader.readline().decode().strip()
    headers = {}
    while line := reader.readline().strip():
        name, _, value = line.decode().partition(":")
        headers[name.lower()] = value.strip()
    return status, headers, reader.read(int(headers.get("content-length", 0)))


def dmap(code, body):
    return code + struct.pack(">I", len(body)) + body


class Music:
    """An audio session. iOS keeps it open while the person changes between apps."""

    def __init__(self, phone):
        self.phone = phone
        self.uri = f"rtsp://{phone.host}/{random.getrandbits(32)}"
        self.control = Connection((phone.host, phone.raop_port), "RTSP/1.0", phone.identity())
        self.audio = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.audio.bind(("127.0.0.1", 0))
        self.sync = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sync.bind(("127.0.0.1", 0))
        self.ssrc = random.getrandbits(32)
        self.sequence = random.getrandbits(16)
        self.rtp_time = random.getrandbits(32)
        self.packets = None
        self.open = True

        self.control.pair()
        sdp = "\r\n".join([
            "v=0", "o=iTunes 1 0 IN IP4 127.0.0.1", "s=iTunes", "c=IN IP4 127.0.0.1", "t=0 0",
            "m=audio 0 RTP/AVP 96", "a=rtpmap:96 AppleLossless",
            f"a=fmtp:96 {FRAMES} 0 16 40 10 14 2 255 0 0 {RATE}", "",
        ]).encode()
        self._rtsp("ANNOUNCE", {"Content-Type": "application/sdp"}, sdp)
        port = self.sync.getsockname()[1]
        headers, _ = self._rtsp("SETUP", {
            "Transport": f"RTP/AVP/UDP;unicast;mode=record;control_port={port};timing_port={port}"
        })
        ports = dict(part.split("=") for part in headers["transport"].split(";") if "=" in part)
        self.audio_target = phone.open_udp(int(ports["server_port"]))
        self._rtsp("RECORD", {"Range": "npt=0-", "Session": "1", "RTP-Info": self._rtp_info()})
        self.sender = threading.Thread(target=self._send, daemon=True)
        self.sender.start()

    def _rtsp(self, method, headers=None, body=b""):
        return self.control.request(method, self.uri, headers, body)

    def _rtp_info(self):
        return f"seq={self.sequence};rtptime={self.rtp_time}"

    def play(self, app, position=0, describe=True, artwork=True):
        """Starts a song. Another app reuses the session after a FLUSH."""
        self.flush()
        if describe:
            self.describe(app, position, artwork)
        self.packets = self.phone.tone(app.hz)

    def describe(self, app, position=0, artwork=True):
        info = {"RTP-Info": f"rtptime={self.rtp_time}"}
        names = dmap(b"minm", (app.title or "").encode()) + dmap(b"asar", (app.artist or "").encode())
        self._rtsp("SET_PARAMETER", {"Content-Type": "application/x-dmap-tagged", **info}, dmap(b"mlit", names))
        self.progress(app, position)
        if artwork and app.cover:
            self._rtsp("SET_PARAMETER", {"Content-Type": "image/jpeg", **info}, app.cover)
        elif artwork:
            self._rtsp("SET_PARAMETER", {"Content-Type": "image/none", **info})

    def progress(self, app, position=0):
        start = (self.rtp_time - position * RATE) % 2**32
        end = (start + app.seconds * RATE) % 2**32
        body = f"progress: {start}/{self.rtp_time}/{end}\r\n".encode()
        self._rtsp("SET_PARAMETER", {"Content-Type": "text/parameters"}, body)

    def flush(self):
        self.packets = None
        self._rtsp("FLUSH", {"RTP-Info": self._rtp_info()})

    def silence(self):
        """The session stays open and sends silence, as it does while a video plays."""
        self.packets = self.phone.tone(0)

    def resume(self, app, position=0):
        self._rtsp("RECORD", {"Range": "npt=0-", "Session": "1", "RTP-Info": self._rtp_info()})
        self.progress(app, position)
        self.packets = self.phone.tone(app.hz)

    def end(self, teardown=True):
        self.open = False
        self.packets = None
        if teardown:
            self._rtsp("TEARDOWN")
        self.control.close()

    def _send(self):
        due = time.monotonic()
        count = 0
        while self.open:
            packets = self.packets
            if packets:
                header = struct.pack(">BBHII", 0x80, 96, self.sequence, self.rtp_time, self.ssrc)
                self.audio.sendto(header + packets[count % len(packets)], self.audio_target)
                count += 1
                self.sequence = (self.sequence + 1) % 2**16
            # The RTP clock of the phone also runs while nothing is sent.
            self.rtp_time = (self.rtp_time + FRAMES) % 2**32
            due += FRAMES / RATE
            time.sleep(max(0.0, due - time.monotonic()))


class Video:
    """A direct video. Each app has its own session identifier."""

    def __init__(self, phone, app, start_seconds=0.0):
        self.phone = phone
        self.app = app
        self.locked = False
        self.open = True
        self.states = []
        self.info = {}
        session = f"{random.getrandbits(128):032x}"
        headers = {**phone.identity(), "X-Apple-Session-ID": session}
        self.events = Connection((phone.host, phone.airplay_port), "HTTP/1.1", headers)
        self.events.pair()
        self.events.request("POST", "/reverse", {"Upgrade": "PTTH/1.0", "Connection": "Upgrade"}, ok=(101,))
        self.events.socket.settimeout(None)
        threading.Thread(target=self._answer_events, daemon=True).start()
        self.control = Connection((phone.host, phone.airplay_port), "HTTP/1.1", headers)
        self.control.pair()
        body = plistlib.dumps(
            {"Content-Location": app.video, "Start-Position-Seconds": start_seconds, "rate": 1.0},
            fmt=plistlib.FMT_BINARY
        )
        self.control.request("POST", "/play", {"Content-Type": "application/x-apple-binary-plist"}, body)
        self.rate(1)
        threading.Thread(target=self._poll, daemon=True).start()

    def rate(self, value):
        self.control.request("POST", f"/rate?value={value:.6f}")

    def seek(self, seconds):
        self.control.request("POST", f"/scrub?position={seconds:.6f}")

    def position(self):
        _, body = self.control.request("GET", "/playback-info")
        self.info = plistlib.loads(body)
        return self.info["position"]

    def stop(self):
        self.control.request("POST", "/stop")

    def end(self, stop=True):
        self.open = False
        if stop:
            self.stop()
        self.control.close()
        self.events.close()

    def _poll(self):
        while self.open:
            time.sleep(1)
            # A locked phone stops asking.
            if self.open and not self.locked:
                try:
                    self.position()
                except (OSError, RuntimeError):
                    return

    def _answer_events(self):
        try:
            while self.open:
                status, _, body = read_message(self.events.reader)
                if not status:
                    return
                if b"<key>state</key>" in body:
                    self.states.append(plistlib.loads(body.strip())["state"])
                self.events.socket.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
        except (OSError, ValueError):
            return


class Phone:
    def __init__(self, airplay_port, raop_port, open_udp=lambda port: ("127.0.0.1", port), host="127.0.0.1"):
        self.host = host
        self.airplay_port = airplay_port
        self.raop_port = raop_port
        self.open_udp = open_udp
        self._tones = {}

    def identity(self):
        return {"User-Agent": "AirPlay/775.3.1", "DACP-ID": "00AB12CD34EF5678", "Active-Remote": "1234567890"}

    def tone(self, hz):
        if hz not in self._tones:
            self._tones[hz] = alac_tone(hz)
        return self._tones[hz]
