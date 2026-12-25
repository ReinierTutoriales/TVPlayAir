#!/usr/bin/env python3
"""Opens an AirPlay audio session like an iPhone does and keeps it open without sending sound."""
import argparse
import socket
import struct
import sys
import time

parser = argparse.ArgumentParser()
parser.add_argument("--host", default="127.0.0.1")
parser.add_argument("--port", type=int, default=5000)
parser.add_argument("--seconds", type=float, default=30)
parser.add_argument("--title", default="Prueba de controles")
parser.add_argument("--artist", default="TVPlayAir")
parser.add_argument("--artwork", help="JPEG file to send as the cover")
options = parser.parse_args()

uri = "rtsp://127.0.0.1/1"
common = {"User-Agent": "TVPlayAirCheck/1.0", "DACP-ID": "00AB12CD34EF5678", "Active-Remote": "1234567890"}
sdp = "\r\n".join([
    "v=0", "o=iTunes 1 0 IN IP4 127.0.0.1", "s=iTunes", "c=IN IP4 127.0.0.1", "t=0 0",
    "m=audio 0 RTP/AVP 96", "a=rtpmap:96 AppleLossless",
    "a=fmtp:96 352 0 16 40 10 14 2 255 0 0 44100", "",
]).encode()


def dmap(code, body):
    return code + struct.pack(">I", len(body)) + body


track = dmap(b"mlit", dmap(b"minm", options.title.encode()) + dmap(b"asar", options.artist.encode()))
connection = socket.create_connection((options.host, options.port), 10)
connection.settimeout(10)
reader = connection.makefile("rb")
sequence = 0


def request(method, headers=None, body=b""):
    global sequence
    sequence += 1
    lines = [f"{method} {uri} RTSP/1.0", f"CSeq: {sequence}"]
    lines += [f"{name}: {value}" for name, value in {**common, **(headers or {})}.items()]
    if body:
        lines.append(f"Content-Length: {len(body)}")
    connection.sendall(("\r\n".join(lines) + "\r\n\r\n").encode() + body)
    status = reader.readline().decode().strip()
    length = 0
    while (line := reader.readline().strip()):
        name, _, value = line.decode().partition(":")
        if name.lower() == "content-length":
            length = int(value)
    reader.read(length)
    print(f"{method} -> {status}", flush=True)
    if " 200 " not in status:
        sys.exit(1)


request("OPTIONS")
request("ANNOUNCE", {"Content-Type": "application/sdp"}, sdp)
request("SETUP", {"Transport": "RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;control_port=6001;timing_port=6002"})
request("RECORD", {"Range": "npt=0-", "Session": "1", "RTP-Info": "seq=1;rtptime=1"})
request("SET_PARAMETER", {"Content-Type": "application/x-dmap-tagged", "RTP-Info": "rtptime=1"}, track)
# 44,100 units per second: the first minute of a song of almost four.
request("SET_PARAMETER", {"Content-Type": "text/parameters"}, b"progress: 1/2646001/10143001\r\n")
if options.artwork:
    with open(options.artwork, "rb") as cover:
        request("SET_PARAMETER", {"Content-Type": "image/jpeg", "RTP-Info": "rtptime=1"}, cover.read())
time.sleep(options.seconds)
request("TEARDOWN")
