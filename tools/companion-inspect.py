#!/usr/bin/env python3
"""CLI inspector for the live companion protocol v1 (docs/PROTOCOL.md): connects to a console's phone bridge
(Peanuts Native with Settings › Screens › Companion on another device on) like a phone viewer would. Python standard
library only.

  python3 tools/companion-inspect.py <console>[:port] [watch] [--seconds N]
  python3 tools/companion-inspect.py <console>[:port] png <file.png>
  python3 tools/companion-inspect.py <console>[:port] touch <x> <y> [--hold MS] [--finger N]

<console> is an address, ws://<console>:<port>/v1, or the console's QR code as text (pncompanion://<console>:<port>/v1?k=<code>,
which carries the pairing code); the port defaults to 8765. The console refuses a hello without its current pairing code
(error "token"): give it with --token <code> or in a pncompanion:// address. t_peanuts_bridge serve takes one as its third argument.

  watch   one line a second: frames, whole pages, boxes (mean and largest), kB/s, ping round trip; haptic, game
          and error messages as they come. Ends after --seconds (default: until Ctrl-C) with totals.
  png     asks for the whole page (frame.full), decodes it and saves it as a PNG.
  touch   a tap at page pixels <x>,<y> (down, --hold ms, up), then reports how long until the first frame after
          the down and after the up (touch-to-picture lag, including one network round trip), and watches 2 s.

Options: --panel WxH (send a panel size, like a phone would; it can change the page's canvas), --no-view (connect
without counting as showing the page: the console draws only if something else shows it), --raw (ask for raw RGBA
instead of QOI), --no-ack (never acknowledge: see the console's flow control hold back), --token CODE (the pairing code, k),
--verbose (every message).

Saved PNGs hold the user's own game art: keep them with the other test files, outside the repository.
"""
import argparse
import base64
import hashlib
import json
import os
import socket
import struct
import sys
import time
import urllib.parse
import zlib

PROTO = 1
DEFAULT_PORT = 8765
PING_EVERY = 0.5   # the console counts a showing viewer as gone 1.5 s after its last message


# ---- WebSocket client (RFC 6455, enough for this protocol) ----

class WS:
    def __init__(self, host, port, path="/v1", timeout=5.0):
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        key = base64.b64encode(os.urandom(16)).decode()
        req = (f"GET {path} HTTP/1.1\r\nHost: {host}:{port}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
               f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n")
        self.sock.sendall(req.encode())
        head = b""
        while b"\r\n\r\n" not in head:
            chunk = self.sock.recv(1)
            if not chunk:
                raise ConnectionError("closed during the handshake")
            head += chunk
        lines = head.decode("latin-1").split("\r\n")
        if " 101 " not in lines[0] + " ":
            raise ConnectionError(f"not a WebSocket: {lines[0]}")
        want = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        accept = next((l.split(":", 1)[1].strip() for l in lines if l.lower().startswith("sec-websocket-accept:")), "")
        if accept != want:
            raise ConnectionError("wrong Sec-WebSocket-Accept")
        self.buf = bytearray()

    def send_text(self, obj):
        data = json.dumps(obj, separators=(",", ":")).encode()
        head = bytearray([0x81])
        n = len(data)
        if n < 126:
            head.append(0x80 | n)
        elif n < 65536:
            head += bytes([0x80 | 126]) + struct.pack(">H", n)
        else:
            head += bytes([0x80 | 127]) + struct.pack(">Q", n)
        mask = os.urandom(4)
        head += mask
        self.sock.sendall(bytes(head) + bytes(b ^ mask[i & 3] for i, b in enumerate(data)))

    def _need(self, n, deadline):
        while len(self.buf) < n:
            left = deadline - time.monotonic()
            if left <= 0:
                return False
            self.sock.settimeout(left)
            try:
                chunk = self.sock.recv(1 << 20)
            except socket.timeout:
                return False
            if not chunk:
                raise ConnectionError("closed by the console")
            self.buf += chunk
        return True

    def recv(self, timeout):
        """One message: (opcode, payload bytes), or None when nothing came in time. Ping/pong frames are answered here."""
        deadline = time.monotonic() + timeout
        while True:
            if not self._need(2, deadline):
                return None
            op, n = self.buf[0] & 15, self.buf[1] & 127
            h = 2
            if n == 126:
                if not self._need(4, deadline):
                    return None
                n, h = struct.unpack(">H", self.buf[2:4])[0], 4
            elif n == 127:
                if not self._need(10, deadline):
                    return None
                n, h = struct.unpack(">Q", self.buf[2:10])[0], 10
            # a frame that started arriving is read whole, even past the deadline
            if not self._need(h + n, time.monotonic() + 30):
                raise ConnectionError("a frame stopped halfway")
            payload = bytes(self.buf[h:h + n])
            del self.buf[:h + n]
            if op == 8:
                raise ConnectionError("closed by the console")
            if op == 9:
                continue
            if op in (1, 2):
                return op, payload

    def close(self):
        try:
            self.sock.sendall(bytes([0x88, 0x80]) + os.urandom(4))
        except OSError:
            pass
        self.sock.close()


# ---- frames ----

FRAME_HDR = struct.Struct("<BBHIHHHHHH")   # type 1, encoding (0 raw RGBA, 1 QOI), reserved, seq, page w, h, box x, y, w, h


def parse_frame(payload):
    t, enc, _, seq, pw, ph, x, y, bw, bh = FRAME_HDR.unpack_from(payload)
    if t != 1:
        return None
    return {"enc": enc, "seq": seq, "pw": pw, "ph": ph, "x": x, "y": y, "bw": bw, "bh": bh, "data": payload[FRAME_HDR.size:]}


def qoi_decode(data):
    """QOI (qoiformat.org) to RGBA bytes."""
    if data[:4] != b"qoif":
        raise ValueError("not QOI")
    w, h = struct.unpack(">II", data[4:12])
    out = bytearray(w * h * 4)
    index = [(0, 0, 0, 0)] * 64
    r, g, b, a = 0, 0, 0, 255
    p, end, o, run = 14, len(data) - 8, 0, 0
    for _ in range(w * h):
        if run:
            run -= 1
        elif p < end:
            b1 = data[p]; p += 1
            if b1 == 0xfe:
                r, g, b = data[p], data[p + 1], data[p + 2]; p += 3
            elif b1 == 0xff:
                r, g, b, a = data[p], data[p + 1], data[p + 2], data[p + 3]; p += 4
            elif b1 >> 6 == 0:
                r, g, b, a = index[b1]
            elif b1 >> 6 == 1:
                r = (r + ((b1 >> 4) & 3) - 2) & 255
                g = (g + ((b1 >> 2) & 3) - 2) & 255
                b = (b + (b1 & 3) - 2) & 255
            elif b1 >> 6 == 2:
                b2 = data[p]; p += 1
                vg = (b1 & 63) - 32
                r = (r + vg - 8 + (b2 >> 4)) & 255
                g = (g + vg) & 255
                b = (b + vg - 8 + (b2 & 15)) & 255
            else:
                run = b1 & 63
            index[(r * 3 + g * 5 + b * 7 + a * 11) % 64] = (r, g, b, a)
        out[o] = r; out[o + 1] = g; out[o + 2] = b; out[o + 3] = a
        o += 4
    return w, h, out


def write_png(path, w, h, rgba):
    def chunk(kind, body):
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body) & 0xffffffff)
    stride = w * 4
    raw = b"".join(b"\0" + bytes(rgba[y * stride:(y + 1) * stride]) for y in range(h))
    with open(path, "wb") as f:
        f.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0))
                + chunk(b"IDAT", zlib.compress(raw, 6)) + chunk(b"IEND", b""))


# ---- a session ----

class Session:
    def __init__(self, args):
        host, port, code = parse_target(args.console)
        code = args.token or code
        self.args = args
        self.ws = WS(host, port)
        caps = {"encodings": ["raw"] if args.raw else ["qoi", "raw"], "ack": not args.no_ack}
        hello = {"t": "hello", "proto": PROTO, "client": {"name": "companion-inspect", "app": "cli"}, "caps": caps}
        if code:
            hello["k"] = code
        self.ws.send_text(hello)
        self.welcome = None
        t0 = time.monotonic()
        while self.welcome is None:
            m = self.ws.recv(max(0.1, 5 - (time.monotonic() - t0)))
            if m is None:
                raise ConnectionError("no welcome within 5 s")
            self.handle(m)
        if args.panel:
            w, h = (int(v) for v in args.panel.lower().split("x"))
            self.ws.send_text({"t": "panel", "w": w, "h": h})
        if not args.no_view:
            self.ws.send_text({"t": "view", "shown": True})
        self.next_ping = time.monotonic() + PING_EVERY
        self.ping_id = 0
        self.ping_sent = {}
        self.rtts = []
        self.on_frame = None

    def handle(self, m):
        op, payload = m
        if op == 1:
            msg = json.loads(payload)
            t = msg.get("t")
            if self.args.verbose:
                print("<", payload.decode())
            if t == "welcome":
                self.welcome = msg
                g, pk, cv, caps = msg.get("game", {}), msg.get("package", {}), msg.get("canvas", {}), msg.get("caps", {})
                print(f"welcome: runtime {msg.get('runtime')}, title {g.get('title_id')} build {g.get('build_id')} ({g.get('state', '?')}), package {pk.get('id')}, "
                      f"canvas {cv.get('w')}x{cv.get('h')}, {caps.get('encoding')} frames, acks {'on' if caps.get('ack') else 'off'}")
            elif t == "pong":
                sent = self.ping_sent.pop(msg.get("id"), None)
                if sent is not None:
                    self.rtts.append((time.monotonic() - sent) * 1000)
            elif t == "error" and msg.get("code") == "token":
                raise ConnectionError("refused: not the console's current pairing code (give it with --token, or the pncompanion:// address its QR code holds)")
            elif t in ("haptic", "game", "error", "frame.clear", "log", "bye") and not self.args.verbose:
                print(f"  {t}: " + ", ".join(f"{k}={v}" for k, v in msg.items() if k != "t"))
        elif op == 2:
            f = parse_frame(payload)
            if f is None:
                return
            if not self.args.no_ack:
                self.ws.send_text({"t": "frame.ack", "seq": f["seq"]})
            if self.args.verbose:
                print(f"< frame {f['seq']}: {f['bw']}x{f['bh']} at {f['x']},{f['y']} of {f['pw']}x{f['ph']}, {len(payload)} bytes")
            if self.on_frame:
                self.on_frame(f, len(payload))

    def pump(self, seconds):
        end = time.monotonic() + seconds
        while True:
            now = time.monotonic()
            if now >= self.next_ping:
                self.ping_id += 1
                self.ping_sent[self.ping_id] = now
                self.ws.send_text({"t": "ping", "id": self.ping_id})
                self.next_ping = now + PING_EVERY
            left = min(end, self.next_ping) - now
            if now >= end:
                return
            m = self.ws.recv(max(0.0, left))
            if m:
                self.handle(m)

    def close(self):
        try:
            if not self.args.no_view:
                self.ws.send_text({"t": "view", "shown": False})
            self.ws.send_text({"t": "bye"})
        except OSError:
            pass
        self.ws.close()


def parse_target(s):
    """host, port and the pairing code (None unless the address is a pncompanion:// one with k=)"""
    code = None
    if s.startswith("pncompanion://"):
        q = urllib.parse.urlsplit(s)
        code = (urllib.parse.parse_qs(q.query).get("k") or [None])[0]
        return q.hostname, q.port or DEFAULT_PORT, code
    if s.startswith("ws://"):
        s = s[5:].split("/", 1)[0]
    if ":" in s:
        host, port = s.rsplit(":", 1)
        return host, int(port), code
    return s, DEFAULT_PORT, code


class Stats:
    def __init__(self):
        self.frames = self.full = self.bytes = self.px = self.max_px = 0
        self.max_box = (0, 0)

    def add(self, f, n):
        self.frames += 1
        self.bytes += n
        px = f["bw"] * f["bh"]
        self.px += px
        if px > self.max_px:
            self.max_px, self.max_box = px, (f["bw"], f["bh"])
        if f["bw"] == f["pw"] and f["bh"] == f["ph"]:
            self.full += 1

    def line(self, span, rtts):
        mean = self.px / self.frames if self.frames else 0
        rtt = f", ping {sum(rtts) / len(rtts):.0f} ms (max {max(rtts):.0f})" if rtts else ""
        return (f"{self.frames / span:5.1f} frames/s ({self.full} whole), boxes {mean:8.0f} px mean, largest {self.max_box[0]}x{self.max_box[1]}, "
                f"{self.bytes / 1024 / span:8.1f} kB/s{rtt}")


def cmd_watch(s, args):
    total, sec = Stats(), Stats()
    s.on_frame = lambda f, n: (total.add(f, n), sec.add(f, n))
    t0 = time.monotonic()
    try:
        while args.seconds is None or time.monotonic() - t0 < args.seconds:
            s.rtts = []
            s.pump(1.0)
            print(sec.line(1.0, s.rtts), flush=True)
            sec.__init__()
    except KeyboardInterrupt:
        pass
    span = time.monotonic() - t0
    print(f"total over {span:.1f} s: {total.frames} frames ({total.full} whole pages), {total.bytes / 1024:.0f} kB, "
          f"{total.bytes / 1024 / span:.1f} kB/s, boxes {total.px / total.frames if total.frames else 0:.0f} px mean")


def cmd_png(s, args):
    got = {}

    def on_frame(f, n):
        if not got and f["bw"] == f["pw"] and f["bh"] == f["ph"]:
            got["f"] = f
    s.on_frame = on_frame
    s.ws.send_text({"t": "frame.full"})
    t0 = time.monotonic()
    while not got and time.monotonic() - t0 < 10:
        s.pump(0.2)
    if not got:
        sys.exit("no whole page within 10 s (is the companion loaded and the page drawn?)")
    f = got["f"]
    t1 = time.monotonic()
    if f["enc"] == 1:
        w, h, rgba = qoi_decode(f["data"])
    else:
        w, h, rgba = f["bw"], f["bh"], f["data"]
    write_png(args.file, w, h, rgba)
    print(f"saved {args.file}: {w}x{h}, frame {len(f['data'])} bytes ({'QOI' if f['enc'] == 1 else 'raw'}, decoded in {time.monotonic() - t1:.1f} s)")


def cmd_touch(s, args):
    marks = {}
    after = []   # every frame in the 2 s after the down: (ms since the down, box)

    # The whole page sent on connect can take a second over Wi-Fi: wait for it, then for 0.5 s without frames, so it is not taken for the answer
    state = {"whole": False, "last": time.monotonic()}

    def settle(f, n):
        state["last"] = time.monotonic()
        if f["bw"] == f["pw"] and f["bh"] == f["ph"]:
            state["whole"] = True
    s.on_frame = settle
    t0 = time.monotonic()
    while time.monotonic() - t0 < 10 and not (state["whole"] and time.monotonic() - state["last"] > 0.5):
        s.pump(0.1)
    if not state["whole"]:
        print("no whole page within 10 s: is the page drawn?")
    elif time.monotonic() - t0 >= 10:
        print("the page never went quiet for 0.5 s: frames after the tap may not be its answer")

    def on_frame(f, n):
        now = time.monotonic()
        if "down" in marks:
            after.append(((now - marks["down"]) * 1000, (f["bw"], f["bh"], f["x"], f["y"])))
        for k in ("down", "up"):
            if k in marks and k + "_frame" not in marks:
                marks[k + "_frame"] = (now - marks[k]) * 1000
                marks[k + "_box"] = (f["bw"], f["bh"], f["x"], f["y"])
    s.on_frame = on_frame
    fid = args.finger
    marks["down"] = time.monotonic()
    s.ws.send_text({"t": "touch", "fingers": [{"id": fid, "x": args.x, "y": args.y, "down": True}]})
    s.pump(args.hold / 1000)
    marks["up"] = time.monotonic()
    s.ws.send_text({"t": "touch", "fingers": [{"id": fid, "x": args.x, "y": args.y, "down": False}]})
    s.pump(2.0)
    for k in ("down", "up"):
        if k + "_frame" in marks:
            bw, bh, x, y = marks[k + "_box"]
            print(f"first frame after the {k}: {marks[k + '_frame']:.0f} ms ({bw}x{bh} at {x},{y})")
        else:
            print(f"no frame after the {k} (nothing on the page changed?)")
    for ms, (bw, bh, x, y) in after[:12]:
        print(f"  frame at +{ms:.0f} ms: {bw}x{bh} at {x},{y}")
    if s.rtts:
        print(f"ping round trip {sum(s.rtts) / len(s.rtts):.0f} ms")


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0], formatter_class=argparse.RawDescriptionHelpFormatter, epilog=__doc__.split("\n\n", 1)[1])
    ap.add_argument("console")
    ap.add_argument("--panel")
    ap.add_argument("--no-view", action="store_true")
    ap.add_argument("--raw", action="store_true")
    ap.add_argument("--no-ack", action="store_true")
    ap.add_argument("--token")
    ap.add_argument("--verbose", "-v", action="store_true")
    sub = ap.add_subparsers(dest="cmd")
    w = sub.add_parser("watch")
    w.add_argument("--seconds", type=float)
    p = sub.add_parser("png")
    p.add_argument("file")
    t = sub.add_parser("touch")
    t.add_argument("x", type=float)
    t.add_argument("y", type=float)
    t.add_argument("--hold", type=float, default=80)
    t.add_argument("--finger", type=int, default=0)
    args = ap.parse_args()
    if args.cmd is None:
        args.cmd, args.seconds = "watch", None
    try:
        s = Session(args)
    except (OSError, ConnectionError) as e:
        sys.exit(f"cannot connect: {e}")
    try:
        {"watch": cmd_watch, "png": cmd_png, "touch": cmd_touch}[args.cmd](s, args)
    except ConnectionError as e:
        sys.exit(str(e))
    finally:
        s.close()


if __name__ == "__main__":
    main()
