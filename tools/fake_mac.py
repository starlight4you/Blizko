#!/usr/bin/env python3
# Copyright © 2026 Starlight
# SPDX-License-Identifier: Apache-2.0
"""
A small stand-in for a Mac's Screen Sharing server, for trying Blizko without a
Mac. It speaks Apple's RFB 003.889 login (SRP, security type 36), the AES record layer, High
Performance virtual displays and media offers, SRTP media with HEVC 4:4:4 8-bit pictures encoded
by ffmpeg, and Standard mode's raw BGRX framebuffer.

It is a development and test tool, not a complete server: it accepts any frame of reference
Apple's viewer sends closely enough for Blizko's client, always sends HEVC, and loops a
10-frame test pattern.

    python3 Android/tools/fake_mac.py --port 15900 --password macpass

Then add a Mac in the app with host 10.0.2.2 (Android emulator), port 15900, the account name
and password you passed. Requires Python 3 with `cryptography` and `ffmpeg` with libx265.
"""
import argparse
import hashlib
import os
import plistlib
import random
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zlib

try:
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
except Exception as exc:  # pragma: no cover
    sys.stderr.write("fake_mac.py needs the Python 'cryptography' package: %s\n" % exc)
    raise

H = lambda data: hashlib.sha512(data).digest()


def i2b(value):
    if value == 0:
        return b"\x00"
    return value.to_bytes((value.bit_length() + 7) // 8, "big")


def pad(value, length):
    data = value if isinstance(value, bytes) else i2b(value)
    if len(data) >= length:
        return data[-length:]
    return b"\x00" * (length - len(data)) + data


def b2i(data):
    return int.from_bytes(data, "big")


def p16(v): return struct.pack(">H", v & 0xffff)
def p32(v): return struct.pack(">I", v & 0xffffffff)
def p64(v): return struct.pack(">Q", v & 0xffffffffffffffff)

# RFC 5054 4096-bit group, as a Mac offers it.
N_HEX = (
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74"
    "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437"
    "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05"
    "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB"
    "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
    "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718"
    "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33"
    "A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7"
    "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864"
    "D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E2"
    "08E24FA074E5AB3143DB5BFCE0FD108E4B82D120A92108011A723C12A787E6D7"
    "88719A10BDBA5B2699C327186AF4E23C1A946834B6150BDA2583E9CA2AD44CE8"
    "DBBBC2DB04DE8EF92E8EFC141FBECAA6287C59474E6BC05D99B2964FA090C3A2"
    "233BA186515BE7ED1F612970CEE2D7AFB81BDD762170481CD0069127D5B05AA9"
    "93B4EA988D8FDDC186FFB7DC90A6C08F4DF435C934063199FFFFFFFFFFFFFFFF"
)
SRP_N = int(N_HEX, 16)
SRP_G = 5
SRP_LEN = 512
SRP_OPTIONS = "mda=SHA-512,replay_detection,conf+int=ChaCha20-Poly1305,kdf=SALTED-SHA512-PBKDF2"


class WireReader:
    def __init__(self, data):
        self.data = data
        self.pos = 0

    @property
    def remaining(self):
        return len(self.data) - self.pos

    def take(self, n):
        if self.pos + n > len(self.data):
            raise EOFError("short read")
        out = self.data[self.pos:self.pos + n]
        self.pos += n
        return out

    def u8(self): return self.take(1)[0]
    def u16(self): return struct.unpack(">H", self.take(2))[0]
    def u32(self): return struct.unpack(">I", self.take(4))[0]
    def u64(self): return struct.unpack(">Q", self.take(8))[0]
    def i32(self): return struct.unpack(">i", self.take(4))[0]

    def utf8(self):
        return self.take(self.u16())

    def os(self):
        return self.take(self.u8())

    def mpi(self):
        return self.take(self.u16())


def aes_ecb_encrypt(key, data):
    enc = Cipher(algorithms.AES(key), modes.ECB()).encryptor()
    return enc.update(data) + enc.finalize()


def aes_ecb_decrypt(key, data):
    dec = Cipher(algorithms.AES(key), modes.ECB()).decryptor()
    return dec.update(data) + dec.finalize()


def aes_ctr(key, counter16, data):
    enc = Cipher(algorithms.AES(key), modes.CTR(counter16)).encryptor()
    return enc.update(data) + enc.finalize()


class RecordSealer:
    MAX_BODY = (0xffff // 16) * 16 - 2 - 20

    def __init__(self, key, iv):
        self.enc = Cipher(algorithms.AES(key), modes.CBC(iv)).encryptor()
        self.seq = 0

    def seal(self, message):
        out = bytearray()
        offset = 0
        while True:
            body = message[offset:offset + self.MAX_BODY]
            offset += len(body)
            filler = (16 - (2 + len(body) + 20) % 16) % 16
            plain = bytearray(p16(len(body)) + body + b"\x00" * filler)
            covered = bytes(plain)
            seq4 = p32(self.seq)
            self.seq = (self.seq + 1) & 0xffffffff
            trailer = hashlib.sha1(seq4 + covered).digest()
            ciphertext = self.enc.update(covered + trailer)
            out += p16(len(ciphertext)) + ciphertext
            if offset >= len(message):
                break
        return bytes(out)


class RecordOpener:
    def __init__(self, key, iv):
        self.dec = Cipher(algorithms.AES(key), modes.CBC(iv)).decryptor()
        self.seq = 0

    def open(self, record):
        clear = self.dec.update(record)
        body_len = struct.unpack(">H", clear[:2])[0]
        covered = clear[:-20]
        expected = hashlib.sha1(p32(self.seq) + covered).digest()
        if expected != clear[-20:]:
            raise ValueError("record integrity failure")
        self.seq = (self.seq + 1) & 0xffffffff
        return covered[2:2 + body_len]


class StreamReader:
    """Reads clear bytes, then (once an opener is installed) bytes from decrypted records."""

    def __init__(self, rfile):
        self.rfile = rfile
        self.opener = None
        self.buffer = bytearray()

    def _raw(self, n):
        chunks = bytearray()
        while len(chunks) < n:
            part = self.rfile.read(n - len(chunks))
            if not part:
                raise EOFError("connection closed")
            chunks += part
        return bytes(chunks)

    def read(self, n):
        if self.opener is None:
            return self._raw(n)
        while len(self.buffer) < n:
            length = struct.unpack(">H", self._raw(2))[0]
            record = self._raw(length)
            self.buffer += self.opener.open(record)
        out = bytes(self.buffer[:n])
        del self.buffer[:n]
        return out

    def u8(self): return self.read(1)[0]


class SrtpOutbound:
    """AES_CM_256_HMAC_SHA1_80 protection for RTP and RTCP (RFC 3711 / RFC 6188)."""
    def __init__(self, master):
        self.master_key = master[:32]
        self.master_salt = master[32:46]
        self.rtp_enc = self._derive(0, 32)
        self.rtp_auth = self._derive(1, 20)
        self.rtp_salt = self._derive(2, 14)
        self.rtcp_enc = self._derive(3, 32)
        self.rtcp_auth = self._derive(4, 20)
        self.rtcp_salt = self._derive(5, 14)
        self.rtcp_index = 0

    def _derive(self, label, length):
        counter = bytearray(self.master_salt + b"\x00\x00")
        counter[7] ^= label
        return aes_ctr(self.master_key, bytes(counter), b"\x00" * length)

    @staticmethod
    def _iv(salt, ssrc, index):
        iv = bytearray(salt + b"\x00\x00")
        iv[4:8] = bytes(a ^ b for a, b in zip(iv[4:8], p32(ssrc)))
        for shift in range(6):
            iv[13 - shift] ^= (index >> (8 * shift)) & 0xff
        return bytes(iv)

    def protect_rtp(self, packet, roc):
        seq = struct.unpack(">H", packet[2:4])[0]
        ssrc = struct.unpack(">I", packet[8:12])[0]
        index = ((roc & 0xffffffff) << 16) | seq
        payload = packet[12:]
        encrypted = aes_ctr(self.rtp_enc, self._iv(self.rtp_salt, ssrc, index), payload)
        auth_input = packet[:12] + encrypted + p32(roc & 0xffffffff)
        import hmac
        tag = hmac.new(self.rtp_auth, auth_input, hashlib.sha1).digest()[:10]
        return packet[:12] + encrypted + tag

    def protect_rtcp(self, packet, ssrc):
        self.rtcp_index += 1
        index = self.rtcp_index & 0x7fffffff
        # SRTCP IV: (salt * 2^16) XOR (SSRC * 2^64) XOR (index * 2^16)
        full = bytearray(self.rtcp_salt + b"\x00\x00")
        full[4:8] = bytes(a ^ b for a, b in zip(full[4:8], p32(ssrc)))
        value = index << 16
        for shift in range(6):
            full[13 - shift] ^= (value >> (8 * shift)) & 0xff
        encrypted = aes_ctr(self.rtcp_enc, bytes(full), packet[8:])
        trailer = p32(0x80000000 | index)
        auth_input = packet[:8] + encrypted + trailer
        import hmac
        tag = hmac.new(self.rtcp_auth, auth_input, hashlib.sha1).digest()[:10]
        return auth_input + tag


# MARK: HEVC test pattern encoding

frame_cache = {}
frame_lock = threading.Lock()


def _split_annexb(data):
    """Splits an Annex B stream into NAL units (bytes, without start codes)."""
    starts = []
    i = 0
    while i < len(data) - 3:
        if data[i:i + 4] == b"\x00\x00\x00\x01":
            starts.append((i, 4))
            i += 4
        elif data[i:i + 3] == b"\x00\x00\x01":
            starts.append((i, 3))
            i += 3
        else:
            i += 1
    nals = []
    for idx, (pos, sc) in enumerate(starts):
        end = starts[idx + 1][0] if idx + 1 < len(starts) else len(data)
        nal = data[pos + sc:end]
        if nal:
            nals.append(nal)
    return nals


def _is_vcl(nal, codec):
    if not nal:
        return False
    if codec == "h264":
        return 1 <= (nal[0] & 0x1f) <= 5
    return ((nal[0] >> 1) & 0x3f) < 32


def _group_pictures(nals, codec):
    """Groups NAL units into access units: prefix NALs then each VCL slice as its own picture."""
    pictures = []
    prefix = []
    current = None
    for nal in nals:
        if _is_vcl(nal, codec):
            if current is not None:
                pictures.append(current)
            current = prefix + [nal]
            prefix = []
        else:
            if current is not None:
                pictures.append(current)
                current = None
            prefix.append(nal)
    if current is not None:
        pictures.append(current)
    return [p for p in pictures if any(_is_vcl(n, codec) for n in p)]


def encode_test_pattern(width, height, codec="hevc", fps=10, pix_fmt=None):
    """Returns access units (lists of NAL units) for an animated HEVC or H.264 test pattern."""
    chosen_pix = pix_fmt or ("yuv420p" if codec == "h264" else "yuv444p")
    key = (codec, chosen_pix, width, height, fps)
    with frame_lock:
        if key in frame_cache:
            return frame_cache[key]
        workdir = tempfile.gettempdir()
        path = os.path.join(workdir, "blizko_fake_mac_%s_%s_%dx%d_%dfps.raw" % (codec, chosen_pix, width, height, fps))
        vf = "drawbox=x=40:y=40:w=%d:h=%d:color=0x0b1220@0.82:t=fill" % (max(100, width - 80), 150)
        frame_count = max(4, min(60, fps))
        duration = float(frame_count) / float(fps)
        cmd = [
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "testsrc2=size=%dx%d:rate=%d:duration=%.3f" % (width, height, fps, duration),
            "-vf", vf,
        ]
        if codec == "h264":
            cmd += ["-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast",
                    "-x264-params", "keyint=%d:min-keyint=%d:scenecut=0:repeat-headers=1:bframes=0" % (frame_count, frame_count),
                    "-f", "h264", path]
        else:
            cmd += ["-pix_fmt", chosen_pix, "-c:v", "libx265", "-preset", "ultrafast",
                    "-x265-params", "keyint=%d:min-keyint=%d:scenecut=0:repeat-headers=1:bframes=0:log-level=error" % (frame_count, frame_count),
                    "-f", "hevc", path]
        subprocess.run(cmd, check=True)
        with open(path, "rb") as handle:
            nals = _split_annexb(handle.read())
        pictures = _group_pictures(nals, codec)
        if not pictures:
            raise RuntimeError("ffmpeg produced no %s pictures" % codec)
        frame_cache[key] = pictures
        return pictures


def packetize(nals, codec="hevc", max_fragment=1100):
    """RTP payloads (RFC 7798 for HEVC, RFC 6184 for H.264) for one picture."""
    payloads = []
    for nal in nals:
        if len(nal) <= max_fragment:
            payloads.append(nal)
            continue
        if codec == "h264":
            nal_type = nal[0] & 0x1f
            body = nal[1:]
            offset = 0
            while offset < len(body):
                end = min(len(body), offset + max_fragment)
                fu_header = nal_type | (0x80 if offset == 0 else 0) | (0x40 if end == len(body) else 0)
                payloads.append(bytes([(nal[0] & 0xe0) | 28, fu_header]) + body[offset:end])
                offset = end
        else:
            nal_type = (nal[0] >> 1) & 0x3f
            fu_header_base = ((nal[0] & 0x81) | (49 << 1), nal[1])
            body = nal[2:]
            offset = 0
            while offset < len(body):
                end = min(len(body), offset + max_fragment)
                fu_header = nal_type | (0x80 if offset == 0 else 0) | (0x40 if end == len(body) else 0)
                payloads.append(bytes(fu_header_base) + bytes([fu_header]) + body[offset:end])
                offset = end
    return payloads


def protobuf_fields(data):
    """Yields (field_number, wire_type, value) for a protobuf message; enough for media blobs."""
    pos = 0
    def varint():
        nonlocal pos
        value = 0
        shift = 0
        while pos < len(data):
            b = data[pos]; pos += 1
            value |= (b & 0x7f) << shift
            if not (b & 0x80):
                break
            shift += 7
        return value
    while pos < len(data):
        key = varint()
        field, wire = key >> 3, key & 7
        if wire == 0:
            yield field, wire, varint()
        elif wire == 2:
            length = varint()
            value = data[pos:pos + length]
            pos += length
            yield field, wire, value
        elif wire == 1:
            value = data[pos:pos + 8]; pos += 8
            yield field, wire, value
        elif wire == 5:
            value = data[pos:pos + 4]; pos += 4
            yield field, wire, value
        else:
            raise ValueError("unsupported protobuf wire type %d" % wire)


def offer_video_format(video_blob):
    """Reads the codec ids and pixelFormats bitmask (field 8) from the viewer's video offer."""
    try:
        plist = plistlib.loads(video_blob)
        blob = zlib.decompress(plist["avcMediaStreamNegotiatorMediaBlob"])
        for field, wire, value in protobuf_fields(blob):
            if field == 5 and wire == 2:
                ids = []
                pixel_formats = 63
                for f, w, v in protobuf_fields(value):
                    if f == 3 and w == 2:
                        for cf, cw, cv in protobuf_fields(v):
                            if cf == 1 and cw == 0:
                                ids.append(cv)
                    elif f == 8 and w == 0:
                        pixel_formats = v
                codec = "h264" if (123 in ids and 100 not in ids) else "hevc"
                pix_fmt = "yuv420p" if (codec == "h264" or (pixel_formats & (1 << 3)) == 0) else "yuv444p"
                return codec, pix_fmt
    except Exception:
        pass
    return "hevc", "yuv444p"


# MARK: media server (UDP and RTP stream)

class MediaServer:
    def __init__(self, host, audio_port, video_port, log):
        self.log = log
        self.audio_port = audio_port
        self.video_port = video_port
        self.audio_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.video_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        for s in (self.audio_sock, self.video_sock):
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 << 20)
        self.audio_sock.bind(("0.0.0.0", audio_port))
        self.video_sock.bind(("0.0.0.0", video_port))
        self.lock = threading.Condition()
        self.video_addr = None
        self.audio_addr = None
        self.stream = None  # dict: gen, keys, frames, ssrc, interval
        self.generation = 0
        self.stop_event = threading.Event()
        self.rtcp_log = 0
        self.ack_log = 0
        threading.Thread(target=self._recv_loop, daemon=True, name="fake-mac-udp").start()
        threading.Thread(target=self._send_loop, daemon=True, name="fake-mac-media").start()

    def close(self):
        self.stop_event.set()
        for s in (self.audio_sock, self.video_sock):
            try: s.close()
            except Exception: pass

    def _recv_loop(self):
        sockets = [self.audio_sock, self.video_sock]
        while not self.stop_event.is_set():
            try:
                import select
                ready, _, _ = select.select(sockets, [], [], 0.3)
            except Exception:
                break
            for s in ready:
                try:
                    data, addr = s.recvfrom(65535)
                except Exception:
                    continue
                with self.lock:
                    if s is self.video_sock:
                        if self.video_addr != addr:
                            self.log("media: client video address %s:%d" % (addr[0], addr[1]))
                        self.video_addr = addr
                        self.rtcp_log += 1
                        if self.rtcp_log <= 6 or self.rtcp_log % 20 == 0:
                            kind = data[1] if len(data) > 1 else -1
                            self.log("media: RTCP from viewer (%d bytes, type %d)" % (len(data), kind))
                    else:
                        self.audio_addr = addr
                    self.lock.notify_all()

    def start_stream(self, keys, frames, codec="hevc", interval=0.12):
        with self.lock:
            self.generation += 1
            ssrc = random.randint(1, 0xffffffff)
            self.stream = {
                "gen": self.generation,
                "keys": keys,
                "codec": codec,
                "frames": frames,
                "payloads": [packetize(p, codec) for p in frames],
                "ssrc": ssrc,
                "interval": interval,
            }
            self.lock.notify_all()

    def _send_loop(self):
        sent_gen = -1
        sequence = random.randint(0, 0xffff)
        roc = 0
        timestamp = random.randint(0, 0xffffffff)
        frame_index = 0
        packet_count = 0
        octet_count = 0
        last_sr = 0.0
        srtp = None
        while not self.stop_event.is_set():
            with self.lock:
                while (self.stream is None or self.video_addr is None) and not self.stop_event.is_set():
                    self.lock.wait(0.5)
                if self.stop_event.is_set():
                    return
                stream = self.stream
                addr = self.video_addr
            if stream["gen"] != sent_gen:
                sent_gen = stream["gen"]
                srtp = SrtpOutbound(stream["keys"])
                sequence = random.randint(0, 0xffff)
                roc = 0
                timestamp = random.randint(0, 0xffffffff)
                frame_index = 0
                packet_count = 0
                octet_count = 0
                last_sr = 0.0
                self.log("media: streaming %d %s pictures over SRTP, media SSRC %08x" % (len(stream["frames"]), stream["codec"], stream["ssrc"]))
            payloads = stream["payloads"][frame_index]
            now = time.time()
            try:
                if now - last_sr >= 0.9:
                    last_sr = now
                    ntp_sec = int(now) + 2208988800
                    ntp_frac = int((now % 1) * (1 << 32))
                    sr = b"\x80\xc8\x00\x06" + p32(stream["ssrc"]) + p32(ntp_sec) + p32(ntp_frac) + p32(timestamp) + p32(packet_count) + p32(octet_count)
                    protected_sr = srtp.protect_rtcp(sr, stream["ssrc"])
                    self.video_sock.sendto(protected_sr, addr)
                for index, payload in enumerate(payloads):
                    marker = 0x80 if index == len(payloads) - 1 else 0
                    payload_type = 123 if stream["codec"] == "h264" else 100
                    rtp = bytes([0x80, payload_type | marker]) + p16(sequence) + p32(timestamp) + p32(stream["ssrc"]) + payload
                    packet = srtp.protect_rtp(rtp, roc)
                    self.video_sock.sendto(packet, addr)
                    sequence = (sequence + 1) & 0xffff
                    if sequence == 0:
                        roc += 1
                    packet_count += 1
                    octet_count += len(payload)
            except OSError:
                pass
            frame_index = (frame_index + 1) % len(stream["payloads"])
            timestamp = (timestamp + int(round(24000.0 * stream["interval"]))) & 0xffffffff
            next_due = getattr(self, "_next_due", None)
            now_mono = time.monotonic()
            if next_due is None or now_mono - next_due > 0.25:
                next_due = now_mono + stream["interval"]
            else:
                next_due += stream["interval"]
            self._next_due = next_due
            sleep_for = next_due - time.monotonic()
            if sleep_for > 0:
                time.sleep(sleep_for)


# MARK: per-connection server

class ClientConnection:
    def __init__(self, sock, addr, args, media):
        self.sock = sock
        self.addr = addr
        self.args = args
        self.media = media
        self.rfile = sock.makefile("rb")
        self.reader = StreamReader(self.rfile)
        self.sealer = None
        self.wrap_key = None
        self.record_key = None
        self.send_lock = threading.Lock()
        self.stop_event = threading.Event()
        self.modes = [(1422, 888, 1422, 888)]
        self.encoded_cache = {}
        self.standard_layout_sent = False
        self.last_layout = None
        self.screen_id = 3
        self.is_standard = False
        self.is_hp = False

    def log(self, text):
        self.args.log("[%s] %s" % (self.addr[0], text))

    # ---- sending ----

    def send_plain(self, message):
        with self.send_lock:
            data = self.sealer.seal(message) if self.sealer else message
            self.sock.sendall(data)

    def send_raw(self, data):
        with self.send_lock:
            self.sock.sendall(data)

    @staticmethod
    def fb_update(rectangles):
        out = bytearray(b"\x00\x00" + p16(len(rectangles)))
        for x, y, w, h, enc, body in rectangles:
            out += p16(x) + p16(y) + p16(w) + p16(h) + struct.pack(">i", enc) + body
        return bytes(out)

    def send_media_reply(self, body):
        self.send_plain(self.fb_update([(0, 0, 0, 0, 0x3f2, p16(len(body)) + body)]))

    def send_layout(self, flags=0x5):
        modes = self.modes
        payload = bytearray()
        payload += p16(1)  # version
        payload += p16(sum(m[2] for m in modes))
        payload += p16(max(m[3] for m in modes))
        payload += p16(sum(m[0] for m in modes))
        payload += p16(max(m[1] for m in modes))
        payload += p32(0xffffffff)
        payload += p32(flags)
        payload += p16(len(modes))
        point_left = 0
        pixel_left = 0
        for index, (pw, ph, pt_w, pt_h) in enumerate(modes):
            density = float(pw) / float(pt_w)
            payload += struct.pack(">d", density)
            payload += struct.pack(">d", 1.0)
            payload += p32(self.screen_id + index)
            payload += struct.pack(">hhhh", 0, point_left, pt_h, point_left + pt_w)
            payload += struct.pack(">hhhh", 0, pixel_left, ph, pixel_left + pw)
            screen_flags = (0x1 if index == 0 else 0) | (0x4 if (flags & 0x1) else 0)
            payload += p32(screen_flags)
            payload += b"\x00" * 16
            point_left += pt_w
            pixel_left += pw
        body = p16(len(payload)) + bytes(payload)
        self.send_plain(self.fb_update([(0, 0, 0, 0, 0x451, body)]))
        self.last_layout = flags

    def send_ports(self):
        hdr_flag = 0
        if getattr(self, "last_hdr", False):
            hdr_flag = 2
        body = bytearray()
        body += p16(1) + b"\x00" * 6
        body += p16(self.args.audio_port) + p32(1)
        body += p16(self.args.video_port) + p32(1 | hdr_flag)
        body += p16(0) + p32(0)
        body += b"\x00" * 10
        self.send_media_reply(bytes(body))

    # ---- handshake ----

    def serve(self):
        try:
            self.handshake()
            self.heartbeat = threading.Thread(target=self._heartbeat_loop, daemon=True)
            self.heartbeat.start()
            self.message_loop()
        except EOFError:
            pass
        except Exception as exc:
            self.log("connection ended: %s: %s" % (type(exc).__name__, exc))
        finally:
            self.stop_event.set()
            try: self.rfile.close()
            except Exception: pass
            try: self.sock.close()
            except Exception: pass

    def _heartbeat_loop(self):
        while not self.stop_event.wait(2.0):
            if self.sealer is None:
                continue
            try:
                self.send_plain(b"\x14\x00\x00\x04\x00\x01\x00\x04")
            except Exception:
                return

    def handshake(self):
        sock = self.sock
        sock.sendall(b"RFB 003.889\n")
        version = self.reader.read(12)
        if version != b"RFB 003.889\n":
            raise ValueError("unexpected version %r" % version)
        sock.sendall(bytes([3, 30, 36, 2]))
        chosen = self.reader.u8()
        if chosen != 36:
            raise ValueError("fake server implements SRP (36) only, got %d" % chosen)
        self.log("login: security type 36 (SRP)")
        # The type byte (36) and message 1 arrive in one write, so the u32 length follows it directly.
        outer_len = struct.unpack(">I", self.reader.read(4))[0]
        outer = WireReader(self.reader.read(outer_len))
        inner_len = outer.u32()
        inner = outer.take(inner_len)
        fields = WireReader(inner)
        user = fields.utf8().decode("utf-8", "replace")
        fields.utf8(); fields.utf8(); fields.os()
        self.log("login: SRP account %r" % user)
        if user != self.args.username:
            # An unknown account gets made-up parameters and fails at the proof, like a Mac.
            pass
        password = self.args.password if user == self.args.username else "wrong-account"
        wrap_key = self.serve_srp(password)
        self.wrap_key = wrap_key

        client_init = self.reader.u8()
        self.log("ClientInit flags 0x%02x" % client_init)
        bitmap = bytearray(16)
        for t in (0x00, 0x02, 0x03, 0x04, 0x05, 0x06, 0x09, 0x0a, 0x0d, 0x10, 0x12, 0x15, 0x17, 0x1c, 0x1d, 0x1f, 0x20, 0x21, 0x22, 0x26):
            bitmap[t // 8] |= 0x80 >> (t % 8)
        name_field = p16(0) + p32(0x52) + bytes(bitmap) + b"Fake Mac"
        init = p16(1920) + p16(1080)
        init += bytes([32, 24, 0, 1, 0, 255, 0, 255, 0, 255, 16, 8, 0, 0, 0, 0])
        init += p32(len(name_field)) + name_field
        self.send_raw(init)

        # Clear prelude: read until both SetEncryption switches.
        saw_start = saw_enable = False
        while not (saw_start and saw_enable):
            msg = self.read_clear_message()
            if msg is None:
                continue
            if msg[0] == 0x12:
                cmd = struct.unpack(">H", msg[2:4])[0]
                if cmd == 1: saw_start = True
                if cmd == 2: saw_enable = True
        key = os.urandom(16)
        iv = os.urandom(16)
        self.record_key = key
        body = p32(1) + aes_ecb_encrypt(wrap_key, key) + aes_ecb_encrypt(wrap_key, iv)
        rekey = self.fb_update([(0, 0, 0, 0, 0x44f, body)])
        self.send_raw(rekey)
        self.sealer = RecordSealer(key, iv)
        self.reader.opener = RecordOpener(key, iv)
        self.log("record layer established")

    def read_clear_message(self):
        t = self.reader.u8()
        if t == 0x21:  # ViewerInfo
            rest = self.reader.read(3)
            length = struct.unpack(">H", rest[1:3])[0]
            self.reader.read(length)
            return b"\x21" + rest
        if t == 0x0a:
            self.reader.read(3); return b"\x0a"
        if t == 0x15:
            self.reader.read(7); return b"\x15"
        if t == 0x12:
            rest = self.reader.read(3)
            cmd = struct.unpack(">H", rest[1:3])[0]
            self.reader.read(8 if cmd == 1 else 4)
            return b"\x12" + rest
        raise ValueError("unexpected clear message type 0x%02x" % t)

    def serve_srp(self, password):
        salt = os.urandom(32)
        iterations = 2000
        b = int.from_bytes(os.urandom(64), "big") | 1
        stretched = hashlib.pbkdf2_hmac("sha512", password.encode("utf-8"), salt, iterations, 128)
        inner = hashlib.sha512(b":" + stretched).digest()
        x = b2i(hashlib.sha512(salt + inner).digest())
        v = pow(SRP_G, x, SRP_N)
        k = b2i(H(pad(SRP_N, SRP_LEN) + pad(SRP_G, SRP_LEN)))
        B = (k * v + pow(SRP_G, b, SRP_N)) % SRP_N
        fields = bytearray()
        fields += b"\x00"
        fields += p16(SRP_LEN) + pad(SRP_N, SRP_LEN)
        fields += p16(1) + b"\x05"
        fields += bytes([len(salt)]) + salt
        fields += p16(SRP_LEN) + pad(B, SRP_LEN)
        fields += p64(iterations)
        options = SRP_OPTIONS.encode("ascii")
        fields += p16(len(options)) + options
        inner_buf = p32(len(fields)) + bytes(fields)
        self.send_raw(p32(len(inner_buf)) + inner_buf)

        outer_len = struct.unpack(">I", self.reader.read(4))[0]
        outer = WireReader(self.reader.read(outer_len))
        inner_len = outer.u32()
        response = WireReader(outer.take(inner_len))
        A = b2i(response.mpi())
        M1 = response.os()
        response.utf8()
        response.os()
        if A % SRP_N == 0:
            raise ValueError("degenerate client key")
        u = b2i(H(pad(A, SRP_LEN) + pad(B, SRP_LEN)))
        S = pow((A * pow(v, u, SRP_N)) % SRP_N, b, SRP_N)
        K = H(pad(S, SRP_LEN))
        hN = H(pad(SRP_N, SRP_LEN))
        hG = H(pad(SRP_G, SRP_LEN))
        mixed = bytes(a ^ c for a, c in zip(hN, hG))
        expected_m1 = H(mixed + H(b"") + salt + pad(A, SRP_LEN) + pad(B, SRP_LEN) + K)
        if expected_m1 != M1:
            self.log("login: SRP proof rejected")
            self.send_raw(p32(1))
            raise EOFError("wrong password")
        M2 = H(pad(A, SRP_LEN) + M1 + K)
        verdict_fields = bytearray()
        verdict_fields += bytes([len(M2)]) + M2
        verdict_fields += bytes([16]) + b"\x00" * 16
        verdict_fields += p16(0) + p32(0)
        inner_v = p32(len(verdict_fields)) + bytes(verdict_fields)
        self.send_raw(p32(len(inner_v)) + inner_v)
        self.send_raw(p32(0))
        self.log("login: SRP accepted")
        return hashlib.sha256(K).digest()[:16]

    # ---- post-handshake messages ----

    def read_message(self):
        t = self.reader.u8()
        if t == 0x00: return bytes([t]) + self.reader.read(19)
        if t == 0x02:
            head = self.reader.read(3)
            count = struct.unpack(">H", head[1:3])[0]
            return bytes([t]) + head + self.reader.read(4 * count)
        if t == 0x03: return bytes([t]) + self.reader.read(9)
        if t == 0x04: return bytes([t]) + self.reader.read(7)
        if t == 0x05: return bytes([t]) + self.reader.read(5)
        if t == 0x08: return bytes([t]) + self.reader.read(9)
        if t == 0x09: return bytes([t]) + self.reader.read(15)
        if t == 0x0a: return bytes([t]) + self.reader.read(3)
        if t == 0x0b: return bytes([t]) + self.reader.read(7)
        if t == 0x0d: return bytes([t]) + self.reader.read(7)
        if t == 0x10: return bytes([t]) + self.reader.read(17)
        if t == 0x12: return bytes([t]) + self.reader.read(3)
        if t == 0x15: return bytes([t]) + self.reader.read(7)
        if t in (0x17, 0x1c, 0x1d):
            head = self.reader.read(3)
            length = struct.unpack(">H", head[1:3])[0]
            return bytes([t]) + head + self.reader.read(length)
        if t == 0x21:
            head = self.reader.read(3)
            length = struct.unpack(">H", head[1:3])[0]
            return bytes([t]) + head + self.reader.read(length)
        if t == 0x26:
            head = self.reader.read(3)
            length = struct.unpack("<H", head[1:3])[0]
            return bytes([t]) + head + self.reader.read(length)
        raise ValueError("unknown client message type 0x%02x" % t)

    def message_loop(self):
        while not self.stop_event.is_set():
            msg = self.read_message()
            if msg is None:
                break
            try:
                self.handle_message(msg)
            except Exception as exc:
                self.log("error handling message 0x%02x: %s" % (msg[0], exc))

    def handle_message(self, msg):
        t = msg[0]
        if t == 0x00:
            self.log("SetPixelFormat")
        elif t == 0x02:
            count = struct.unpack(">H", msg[2:4])[0]
            encs = list(struct.unpack(">%di" % count, msg[4:4 + 4 * count]))
            self.log("SetEncodings %s" % [hex(e & 0xffffffff) for e in encs[:6]])
            if 0x3f2 in encs:
                self.is_hp = True
            else:
                self.is_standard = True
                if not self.standard_layout_sent:
                    self.standard_layout_sent = True
                    self.modes = [(1422, 888, 711, 444)]
                    self.screen_id += 1
                    self.send_layout(flags=0x4)
        elif t == 0x03:
            incremental = msg[1]
            if self.is_standard:
                self.send_standard_frame(msg)
        elif t == 0x05:
            mask = msg[1]
            x, y = struct.unpack(">HH", msg[2:6])
            self.log("pointer (plain) mask=%d at %d,%d" % (mask, x, y))
        elif t == 0x04:
            down = msg[1]
            keysym = struct.unpack(">I", msg[4:8])[0]
            self.log("key (plain) %s keysym=0x%x" % ("down" if down else "up", keysym))
        elif t == 0x09:
            interval = struct.unpack(">I", msg[4:8])[0]
            self.log("ArmFramebufferUpdates interval=%d" % interval)
        elif t == 0x10:
            flags = msg[1]
            block = msg[2:18]
            try:
                clear = aes_ecb_decrypt(self.record_key, block)
                if clear[10] == 0xff and clear[0] == 0:
                    mask = clear[11]
                    x, y = struct.unpack(">HH", clear[12:16])
                    elapsed = struct.unpack(">I", clear[6:10])[0]
                    self.log("input pointer mask=%d at %d,%d (+%d us)" % (mask, x, y, elapsed))
                elif clear[0] == 0xff:
                    down = clear[1] != 0
                    keysym = struct.unpack(">I", clear[2:6])[0]
                    self.log("input key %s keysym=0x%x" % ("down" if down else "up", keysym))
            except Exception as exc:
                self.log("could not open encrypted input: %s" % exc)
        elif t == 0x17:
            kind = struct.unpack(">H", msg[6:8])[0]
            self.log("event2 kind=%d (%d bytes)" % (kind, len(msg)))
        elif t == 0x1c:
            self.handle_offer(msg)
        elif t == 0x1d:
            self.handle_configuration(msg)
        elif t == 0x26:
            body = msg[4:]
            if len(body) >= 16:
                version, = struct.unpack("<H", body[0:2])
                display_id, report_len = struct.unpack("<IH", body[10:16])
                report = body[16:16 + report_len]
                if len(report) == 58 and report[0] == 9:
                    count = min(report[1], 5)
                    contacts = []
                    for slot in range(count):
                        off = 3 + slot * 5
                        b0 = report[off]
                        cx, cy = struct.unpack("<HH", report[off + 1:off + 5])
                        bit = 53 * 8 + 30 + slot
                        cancelled = (report[bit // 8] >> (bit % 8)) & 1
                        contacts.append("id=%d touch=%d range=%d cancel=%d (%d,%d)" % (
                            b0 & 0x1f, (b0 >> 6) & 1, (b0 >> 7) & 1, cancelled, cx, cy))
                    self.log("hid touch display=%d [%s]" % (display_id, ", ".join(contacts)))
                else:
                    self.log("hid report v=%d display=%d (%d bytes)" % (version, display_id, report_len))
        elif t == 0x21:
            pass
        elif t == 0x0d:
            pass
        elif t == 0x15:
            pass

    def handle_configuration(self, msg):
        body = msg[4:]
        count = struct.unpack(">H", body[2:4])[0]
        offset = 8
        modes = []
        for _ in range(count):
            desc_len = struct.unpack(">H", body[offset:offset + 2])[0]
            desc = body[offset:offset + desc_len]
            offset += desc_len
            dyn = struct.unpack(">I", desc[0x7a:0x7e])[0]
            modes_count = struct.unpack(">H", desc[0x9a:0x9c])[0]
            px_w, px_h, pt_w, pt_h = struct.unpack(">IIII", desc[0x9c:0xac])
            refresh = struct.unpack(">d", desc[0xac:0xb4])[0]
            hdr = struct.unpack(">I", desc[0xb4:0xb8])[0] != 0
            if modes_count > 0:
                modes.append((px_w, px_h, pt_w, pt_h, refresh, hdr))
        if not modes:
            self.log("SetDisplayConfiguration with no modes")
            return
        modes = modes[:1]  # the viewer asks for one virtual display
        self.modes = [(m[0], m[1], m[2], m[3]) for m in modes]
        self.last_hdr = modes[0][5]
        self.log("SetDisplayConfiguration: %d x %d px (%d x %d pt) hdr=%s" % (modes[0][0], modes[0][1], modes[0][2], modes[0][3], self.last_hdr))
        self.screen_id += 1
        # A short delay lets the client see the layout before the ports, like a Mac does.
        def announce():
            try:
                time.sleep(0.05)
                self.send_layout(flags=0x5)
                self.send_ports()
            except Exception as exc:
                self.log("announce failed: %s" % exc)
        threading.Thread(target=announce, daemon=True).start()

    def handle_offer(self, msg):
        length = struct.unpack(">H", msg[2:4])[0]
        body = msg[4:4 + length]
        r = WireReader(body)
        version = r.u16()
        flags = r.u32()
        audio_len = r.u16()
        video0_len = r.u16()
        video1_len = r.u16()
        r.u32()
        r.take(16)
        audio_v2s = r.take(46)
        audio_s2v = r.take(46)
        r.take(audio_len)
        video_v2s = r.take(46)
        video_s2v = r.take(46)
        video_blob = r.take(video0_len)
        self.log("media offer: version %d flags 0x%x audio=%d video=%d" % (version, flags, audio_len, video0_len))
        # Answer: one picture leg, one sound leg.
        answer = p16(2) + b"\x00" * 6 + p16(4) + p16(4) + p16(0) + b"\x00" * 4 + b"\x00" * 8
        self.send_media_reply(answer)
        w, h = self.modes[0][0], self.modes[0][1]
        codec, pix_fmt = offer_video_format(video_blob)
        fps = self.args.fps
        interval = 1.0 / float(fps) if fps > 0 else 0.12
        frames = encode_test_pattern(w, h, codec=codec, fps=fps, pix_fmt=pix_fmt)
        self.media.start_stream(video_s2v, frames, codec=codec, interval=interval)
        self.log("accepted offer: %dx%d %s (%s @ %d fps), media keys received" % (w, h, "H.264" if codec == "h264" else "HEVC", pix_fmt, fps))

    # ---- Standard mode pixels ----

    def standard_pixels(self, width, height):
        cache_key = ("std", width, height)
        if cache_key in self.encoded_cache:
            return self.encoded_cache[cache_key]
        raw = bytearray(width * height * 4)
        for y in range(height):
            base = y * width * 4
            for x in range(width):
                # A calm desktop-like gradient with grid lines, in B,G,R,X order.
                r = (30 + 180 * x // max(1, width - 1) + (60 if (x // 120) % 2 else 0)) & 0xff
                g = (55 + 120 * y // max(1, height - 1)) & 0xff
                b = (170 - 90 * x // max(1, width - 1)) & 0xff
                if x % 160 == 0 or y % 160 == 0:
                    r = min(255, r + 50); g = min(255, g + 50); b = min(255, b + 50)
                i = base + x * 4
                raw[i] = b; raw[i + 1] = g; raw[i + 2] = r; raw[i + 3] = 0
        data = bytes(raw)
        self.encoded_cache[cache_key] = data
        return data

    def send_standard_frame(self, req):
        if len(req) < 10:
            return
        incremental = req[1]
        x, y, w, h = struct.unpack(">HHHH", req[2:10])
        if w == 0 or h == 0:
            return
        pixels = self.standard_pixels(w, h)
        self.send_plain(self.fb_update([(x, y, w, h, 0x0, pixels)]))
        self.log("sent Standard raw frame %dx%d" % (w, h))


# MARK: entry point

def main():
    parser = argparse.ArgumentParser(description="Fake Mac Screen Sharing server for testing Blizko")
    parser.add_argument("--port", type=int, default=15900)
    parser.add_argument("--audio-port", type=int, default=25900)
    parser.add_argument("--video-port", type=int, default=25901)
    parser.add_argument("--username", default="dev")
    parser.add_argument("--password", default="macpass")
    parser.add_argument("--fps", type=int, default=10, help="video frame rate to stream")
    parser.add_argument("--once", action="store_true", help="exit after one connection")
    args = parser.parse_args()
    args.log = lambda text: print(text, flush=True)

    media_holder = {}

    def make_media():
        return MediaServer("0.0.0.0", args.audio_port, args.video_port, args.log)

    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("0.0.0.0", args.port))
    server.listen(4)
    print("fake Mac listening on TCP %d (media UDP %d sound, %d picture)" % (args.port, args.audio_port, args.video_port), flush=True)
    served = 0
    while True:
        sock, addr = server.accept()
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        args.log("connection from %s:%d" % addr)
        media = make_media()
        conn = ClientConnection(sock, addr, args, media)
        try:
            conn.serve()
        finally:
            media.close()
        served += 1
        if args.once:
            break


if __name__ == "__main__":
    main()
