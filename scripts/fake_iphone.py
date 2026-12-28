"""Speaks the parts of AirPlay that an iPhone uses for music, direct video and screen mirroring.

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
import uuid
from dataclasses import dataclass

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

RATE = 44_100
FRAMES = 352
SOUND_LEAD = 7_497  # While it mirrors, a phone sends its sound 0.17 s before the moment it belongs to.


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
        self.secret = b""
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
        self.secret = secret = curve.exchange(X25519PublicKey.from_public_bytes(reply[:32]))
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
        self.control = self._connect()
        self.audio = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.audio.bind(("127.0.0.1", 0))
        self.sync = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sync.bind(("127.0.0.1", 0))
        self.ssrc = random.getrandbits(32)
        self.sequence = random.getrandbits(16)
        self.rtp_time = random.getrandbits(32)
        self.packets = None
        self.open = True
        self.network = None  # A function(packet, send) that loses or delays packets.
        self.resends = True
        self.requests = 0
        self.sent = {}

        self._negotiate(self.sync.getsockname()[1])
        threading.Thread(target=self._answer_requests, daemon=True).start()
        self._rtsp("RECORD", {"Range": "npt=0-", "Session": "1", "RTP-Info": self._rtp_info()})
        self.sender = threading.Thread(target=self._send, daemon=True)
        self.sender.start()

    def _connect(self):
        control = Connection((self.phone.host, self.phone.raop_port), "RTSP/1.0", self.phone.identity())
        control.pair()
        return control

    def _negotiate(self, port):
        sdp = "\r\n".join([
            "v=0", "o=iTunes 1 0 IN IP4 127.0.0.1", "s=iTunes", "c=IN IP4 127.0.0.1", "t=0 0",
            "m=audio 0 RTP/AVP 96", "a=rtpmap:96 AppleLossless",
            f"a=fmtp:96 {FRAMES} 0 16 40 10 14 2 255 0 0 {RATE}", "",
        ]).encode()
        self._rtsp("ANNOUNCE", {"Content-Type": "application/sdp"}, sdp)
        headers, _ = self._rtsp("SETUP", {
            "Transport": f"RTP/AVP/UDP;unicast;mode=record;control_port={port};timing_port={port}"
        })
        ports = dict(part.split("=") for part in headers["transport"].split(";") if "=" in part)
        self.audio_target = self.phone.open_udp(int(ports["server_port"]))
        self.control_target = self.phone.open_udp(int(ports["control_port"]))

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

    def _send_audio(self, packet):
        self.audio.sendto(packet, self.audio_target)

    def _answer_requests(self):
        """The TV asks again for the packets that it misses."""
        while self.open:
            request, _ = self.sync.recvfrom(2_048)
            if len(request) < 8 or request[1] != 0xD5:
                continue
            self.requests += 1
            first, count = struct.unpack(">HH", request[4:8])
            for sequence in range(first, first + count):
                packet = self.sent.get(sequence % 2**16)
                if self.resends and packet:
                    self.sync.sendto(b"\x80\xd6\0\1" + packet, self.control_target)

    def _tell_time(self, due):
        """Only mirroring needs the clock of the sound."""

    def _send(self):
        due = time.monotonic()
        count = 0
        while self.open:
            self._tell_time(due)
            packets = self.packets
            if packets:
                header = struct.pack(">BBHII", 0x80, 96, self.sequence, self.rtp_time, self.ssrc)
                packet = header + packets[count % len(packets)]
                self.sent[self.sequence] = packet
                self.sent.pop((self.sequence - 1_000) % 2**16, None)
                if self.network:
                    self.network(packet, self._send_audio)
                else:
                    self._send_audio(packet)
                count += 1
                self.sequence = (self.sequence + 1) % 2**16
            # The RTP clock of the phone also runs while nothing is sent.
            self.rtp_time = (self.rtp_time + FRAMES) % 2**32
            due += FRAMES / RATE
            time.sleep(max(0.0, due - time.monotonic()))


class Video:
    """A direct video. Each app has its own session identifier.

    [playlists] are the ones that only the phone can read. The TV asks for them on the reverse channel.
    """

    def __init__(self, phone, app, start_seconds=0.0, playlists=None):
        self.phone = phone
        self.app = app
        self.locked = False
        self.open = True
        self.states = []
        self.received = []
        self.info = {}
        self.playlists = playlists or {}
        self.asked = []  # The time, number and URL of each playlist that the TV asks for.
        self.on_ask = self.answer
        session = f"{random.getrandbits(128):032x}"
        self.headers = {**phone.identity(), "X-Apple-Session-ID": session}
        self.connect_control()
        self.connect_events()
        self.play(app, start_seconds)
        threading.Thread(target=self._poll, daemon=True).start()

    def connect_control(self):
        self.control = Connection((self.phone.host, self.phone.airplay_port), "HTTP/1.1", self.headers)
        self.control.pair()

    def connect_events(self):
        self.events = Connection((self.phone.host, self.phone.airplay_port), "HTTP/1.1", self.headers)
        self.events.pair()
        self.events.request("POST", "/reverse", {"Upgrade": "PTTH/1.0", "Connection": "Upgrade"}, ok=(101,))
        self.events.socket.settimeout(None)
        threading.Thread(target=self._answer_events, args=(self.events,), daemon=True).start()

    def answer(self, number, url, content=None):
        """Sends a playlist to the TV. Without [number] the answer does not say which question it belongs to."""
        content = self.playlists[url] if content is None else content
        params = {"FCUP_Response_ClientInfo": 1, "FCUP_Response_ClientRef": 40030004, "FCUP_Response_StatusCode": 0,
                  "FCUP_Response_URL": url, "FCUP_Response_Data": content.encode()}
        if number is not None:
            params["FCUP_Response_RequestID"] = number
        self._send_plist("/action", {"type": "unhandledURLResponse", "params": params})

    def play(self, app, start_seconds=0.0):
        """Starts an item. The app reuses the connection for its next one."""
        self.app = app
        self._send_plist("/play", self._item(app, start_seconds))
        self.rate(1)

    def insert(self, app):
        """Changes the item of the open playlist, as some apps do instead of a new /play."""
        self.app = app
        self._send_plist("/action", {"type": "playlistInsert", "params": {"item": self._item(app, 0.0)}})

    def _item(self, app, start_seconds):
        self.uuid = str(uuid.uuid4()).upper()
        return {
            "Content-Location": app.video, "Start-Position-Seconds": start_seconds, "rate": 1.0, "uuid": self.uuid
        }

    def _send_plist(self, path, content):
        self.control.request(
            "POST", path, {"Content-Type": "application/x-apple-binary-plist"},
            plistlib.dumps(content, fmt=plistlib.FMT_BINARY)
        )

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

    def _answer_events(self, events):
        try:
            while self.open:
                status, _, body = read_message(events.reader)
                if not status:
                    return
                event = plistlib.loads(body.strip())
                self.received.append(event)
                if "state" in event:
                    self.states.append(event["state"])
                events.socket.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
                if event.get("type") == "unhandledURLRequest":
                    question = event["request"]
                    number, url = question["FCUP_Response_RequestID"], question["FCUP_Response_URL"]
                    self.asked.append((time.monotonic(), number, url))
                    self.on_ask(number, url)
        except (OSError, ValueError, RuntimeError):
            return


@dataclass(frozen=True)
class Screen:
    """What the phone shows: H.264 pictures with one key picture at the start, as iOS encodes them."""
    config: bytes
    frames: list
    width: int
    height: int
    rate: int


def ntp_time(moment=None):
    """The clock of the phone, for a moment of time.monotonic()."""
    return time.time() - (0 if moment is None else time.monotonic() - moment) + 2_208_988_800


class Mirror:
    """Screen mirroring. The keys of a real iPhone need FairPlay, so these come from the pairing alone."""

    def __init__(self, phone, sound=False):
        self.phone = phone
        self.uri = f"rtsp://{phone.host}/{random.getrandbits(32)}"
        self.session = str(uuid.uuid4()).upper()
        self.control = Connection((phone.host, phone.raop_port), "RTSP/1.0", phone.identity())
        self.control.pair()
        self._setup({"sessionUUID": self.session, "timingProtocol": "NTP", "timingPort": 7_010, "isScreenMirroringSession": True})
        self.open = True
        self.lock = threading.Lock()
        self.data = None
        self.screen = None
        self.next = 0
        self.shown = {}  # The time when each picture left the phone.
        self.blocked = 0.0
        self.paused = False
        self.uneven = False
        self.error = None
        self.sound = None
        self.start_picture()
        self.control.request("RECORD", self.uri, {"Range": "npt=0-", "Session": "1"})
        if sound:
            self.sound = MirrorSound(self)
        threading.Thread(target=self._send, daemon=True).start()

    def _setup(self, content):
        _, body = self.control.request("SETUP", self.uri, {"Content-Type": "application/x-apple-binary-plist"},
                                       plistlib.dumps(content, fmt=plistlib.FMT_BINARY))
        return plistlib.loads(body)

    def _teardown(self, kind):
        self.control.request("TEARDOWN", self.uri, {"Content-Type": "application/x-apple-binary-plist"},
                             plistlib.dumps({"streams": [{"type": kind}]}, fmt=plistlib.FMT_BINARY))

    def start_picture(self):
        """Opens the picture. iOS does it again after a direct video, on the same session."""
        stream = random.getrandbits(62)
        self._setup({"streams": [{"type": 110, "streamConnectionID": stream}]})
        secret = self.control.secret
        key = hashlib.sha512(secret[:16] + secret).digest()[:16]
        self.cipher = Cipher(
            algorithms.AES(hashlib.sha512(f"AirPlayStreamKey{stream}".encode() + key).digest()[:16]),
            modes.CTR(hashlib.sha512(f"AirPlayStreamIV{stream}".encode() + key).digest()[:16])
        ).encryptor()
        self.connect()

    def connect(self):
        data = socket.create_connection((self.phone.host, self.phone.mirror_port), 10)
        data.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        # A phone keeps little in its own buffers, so a TV that stops reading soon holds it back.
        data.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 256 * 1024)
        data.settimeout(30)
        self.data = data

    def reconnect(self):
        """Some senders open the picture connection again when its size changes."""
        with self.lock:
            self.data.close()
            time.sleep(0.2)
            self.connect()

    def stop_picture(self):
        with self.lock:
            self.screen = None
            self._teardown(110)
            self.data.close()

    def show(self, screen):
        """Changes the picture of the phone, for example when it turns."""
        with self.lock:
            self.screen, self.next = screen, 0
            self.shown = {}
            self._packet(1, screen.config, struct.pack("<ff", screen.width, screen.height))

    def hold(self):
        """A picture that does not change. The phone sends a sign of life only."""
        self.paused = True

    def resume(self):
        self.paused = False

    def end(self, teardown=True):
        self.open = False
        if self.sound:
            self.sound.stop()
        with self.lock:
            if teardown:
                self._teardown(110)
                self.control.request("TEARDOWN", self.uri)
            self.control.close()
            self.data.close()

    def _packet(self, kind, payload, size=b"", taken=None):
        now = ntp_time(taken)
        header = bytearray(128)
        struct.pack_into("<IBB", header, 0, len(payload), kind, 0)
        struct.pack_into("<II", header, 8, int(now % 1 * 2**32), int(now))
        header[16:16 + len(size)] = size
        header[40:40 + len(size)] = size
        self.data.sendall(bytes(header) + payload)

    def _sign_of_life(self):
        with self.lock:
            try:
                if self.open and self.screen:
                    self._packet(2, b"")
            except OSError as error:
                self.error = repr(error)
                self.screen = None

    def _send(self):
        due = alive = time.monotonic()
        stall_at = 0.0
        while self.open:
            screen = self.screen
            if screen is None or self.paused or self.next >= len(screen.frames):
                time.sleep(0.02)
                due = time.monotonic()
                if due - alive >= 1:
                    alive = due
                    self._sign_of_life()
                continue
            if self.uneven:
                # A Wi-Fi delivers the pictures in order, with small delays and now and then several at once.
                now = time.monotonic()
                wait = random.uniform(0, 0.012)
                if now >= stall_at:
                    wait = random.uniform(0.04, 0.09)
                    stall_at = now + random.uniform(0.2, 0.6)
                time.sleep(max(0.0, due + wait - now))
            try:
                with self.lock:
                    if self.screen is not screen:
                        continue
                    began = time.monotonic()
                    self.shown[self.next] = began
                    self._packet(0, self.cipher.update(screen.frames[self.next]), taken=due)
                    self.blocked = max(self.blocked, time.monotonic() - began)
                    self.next += 1
            except OSError as error:
                if self.open and self.screen is screen:
                    self.error = repr(error)
                    self.screen = None
                continue
            due += 1 / screen.rate
            time.sleep(max(0.0, due - time.monotonic()))


class MirrorSound(Music):
    """The sound of the phone while it mirrors. It shares the control connection with the picture."""

    def __init__(self, mirror):
        self.mirror = mirror
        self.told = 0.0
        super().__init__(mirror.phone)
        self.uri = mirror.uri

    def _connect(self):
        return self.mirror.control

    def _negotiate(self, port):
        reply = self.mirror._setup({"streams": [{
            "type": 96, "ct": 2, "sr": RATE, "spf": FRAMES, "controlPort": port, "usingScreen": True
        }]})["streams"][0]
        self.audio_target = self.phone.open_udp(reply["dataPort"])
        self.control_target = self.phone.open_udp(reply["controlPort"])

    def _tell_time(self, due):
        """Each second the phone says which part of the sound belongs to this moment. It sends the sound earlier."""
        if due < self.told + 1:
            return
        self.told = due
        now = ntp_time(due)
        self.sync.sendto(struct.pack(">BBHIIII", 0x90, 0xD4, 7, (self.rtp_time - SOUND_LEAD) % 2**32, int(now),
                                     int(now % 1 * 2**32), self.rtp_time), self.control_target)

    def tone(self, hz):
        self.packets = self.phone.tone(hz)

    def stop(self):
        self.open = False
        self.packets = None


class RemoteControl:
    """The service of the phone that receives the buttons of the TV. It answers mDNS questions by itself."""

    def __init__(self, dacp_id, mdns_port=5_353, http_port=19_000):
        self.commands = []
        name = b"".join(bytes([len(part)]) + part for part in (f"iTunes_Ctrl_{dacp_id}".encode(), b"_dacp", b"_tcp", b"local"))
        target = b"\x05phone\x05local\0"
        record = struct.pack(">HHI", 33, 0x8001, 120) + struct.pack(">HHHH", 6 + len(target), 0, 0, http_port) + target
        self.answer = struct.pack(">HHHHHH", 0, 0x8400, 0, 1, 0, 0) + name + b"\0" + record
        self.port_at = len(self.answer) - len(target) - 2
        self.mdns = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.mdns.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.mdns.bind(("127.0.0.1", mdns_port))
        self.http = socket.create_server(("127.0.0.1", http_port))
        threading.Thread(target=self._answer_mdns, daemon=True).start()
        threading.Thread(target=self._answer_http, args=(self.http,), daemon=True).start()

    def move(self, http_port):
        """iOS can open the service again on another port while the music plays."""
        self.http.shutdown(socket.SHUT_RDWR)
        self.http.close()
        self.answer = self.answer[:self.port_at] + struct.pack(">H", http_port) + self.answer[self.port_at + 2:]
        self.http = socket.create_server(("127.0.0.1", http_port))
        threading.Thread(target=self._answer_http, args=(self.http,), daemon=True).start()

    def _answer_mdns(self):
        while True:
            _, sender = self.mdns.recvfrom(9_000)
            self.mdns.sendto(self.answer, sender)

    def _answer_http(self, server):
        while True:
            try:
                connection, _ = server.accept()
            except OSError:
                return  # The service moved.
            with connection, connection.makefile("rb") as reader:
                status, headers, _ = read_message(reader)
                self.commands.append((status.split()[1].rsplit("/", 1)[-1], headers.get("active-remote")))
                connection.sendall(b"HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n")


class Phone:
    def __init__(self, airplay_port, raop_port, open_udp=lambda port: ("127.0.0.1", port), host="127.0.0.1",
                 mirror_port=7_100):
        self.host = host
        self.airplay_port = airplay_port
        self.raop_port = raop_port
        self.open_udp = open_udp
        self.mirror_port = mirror_port
        self._tones = {}

    def identity(self):
        return {"User-Agent": "AirPlay/775.3.1", "DACP-ID": "00AB12CD34EF5678", "Active-Remote": "1234567890"}

    def tone(self, hz):
        if hz not in self._tones:
            self._tones[hz] = alac_tone(hz)
        return self._tones[hz]
