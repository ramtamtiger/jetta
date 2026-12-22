"""Head-unit emulator for Jetta Bridge.

Speaks the same frame protocol as the app, so the phone side can be developed and tested
without a car. It is a development tool: it does not talk to any vehicle, does not emulate
Android Auto, and does not implement the proprietary QingLink wire format.

Usage:
    python hu_emulator.py --host 0.0.0.0 --port 5000
    python hu_emulator.py --selftest        # runs the protocol round-trip test and exits

Wire format (big endian):
    0   2  magic 0x4A42
    2   1  protocol major
    3   1  protocol minor
    4   1  channel id
    5   1  flags
    6   4  sequence
   10   4  payload length
   14   n  payload
 14+n   4  CRC32(payload)
"""
from __future__ import annotations

import argparse
import socket
import struct
import sys
import threading
import time
import zlib

MAGIC = 0x4A42
HEADER = 14
TRAILER = 4
MAX_PAYLOAD = 1 << 20
PROTOCOL_MAJOR = 1
PROTOCOL_MINOR = 0

CH_UNKNOWN, CH_CONTROL, CH_CAST, CH_TOUCH, CH_VIDEO, CH_AUDIO, CH_CANBUS, CH_RADIO, CH_SYSTEM = range(9)

CHANNEL_NAMES = {
    CH_UNKNOWN: "UNKNOWN",
    CH_CONTROL: "CONTROL",
    CH_CAST: "CAST",
    CH_TOUCH: "TOUCH",
    CH_VIDEO: "VIDEO",
    CH_AUDIO: "AUDIO",
    CH_CANBUS: "CANBUS",
    CH_RADIO: "RADIO",
    CH_SYSTEM: "SYSTEM",
}

FLAG_KEY_FRAME = 0x01

CTRL_HELLO = 1
CTRL_HELLO_ACK = 2
CTRL_PING = 3
CTRL_PONG = 4
CTRL_ERROR = 5


def encode(channel: int, payload: bytes, sequence: int = 0, flags: int = 0) -> bytes:
    header = struct.pack(
        ">HBBBBII",
        MAGIC,
        PROTOCOL_MAJOR,
        PROTOCOL_MINOR,
        channel,
        flags,
        sequence,
        len(payload),
    )
    return header + payload + struct.pack(">I", zlib.crc32(payload) & 0xFFFFFFFF)


def read_exactly(sock: socket.socket, count: int) -> bytes:
    chunks = []
    remaining = count
    while remaining:
        chunk = sock.recv(remaining)
        if not chunk:
            raise ConnectionError("peer closed the stream")
        chunks.append(chunk)
        remaining -= len(chunk)
    return b"".join(chunks)


def read_frame(sock: socket.socket) -> tuple[int, int, int, bytes]:
    header = read_exactly(sock, HEADER)
    magic, major, minor, channel, flags, sequence, length = struct.unpack(">HBBBBII", header)
    if magic != MAGIC:
        raise ValueError(f"bad magic 0x{magic:04x}")
    if major != PROTOCOL_MAJOR:
        raise ValueError(f"incompatible protocol {major}.{minor}")
    if length > MAX_PAYLOAD:
        raise ValueError(f"payload length {length} above cap")
    payload = read_exactly(sock, length) if length else b""
    (declared_crc,) = struct.unpack(">I", read_exactly(sock, TRAILER))
    actual = zlib.crc32(payload) & 0xFFFFFFFF
    if declared_crc != actual:
        raise ValueError(f"checksum mismatch: {declared_crc:08x} != {actual:08x}")
    return channel, flags, sequence, payload


def encode_hello_ack(build_id: str, role: str = "hu") -> bytes:
    b = build_id.encode()
    r = role.encode()
    return bytes([CTRL_HELLO_ACK, PROTOCOL_MAJOR, PROTOCOL_MINOR]) + struct.pack(">H", len(b)) + b + struct.pack(">H", len(r)) + r


def encode_touch(pointer_id: int, phase: int, x: float, y: float, duration_ms: int, gesture_id: int) -> bytes:
    return struct.pack(">IBffii", pointer_id, phase, x, y, duration_ms, gesture_id)


def encode_vehicle(speed: int, rpm: int, door_mask: int, flags: int, temp_tenths: int, fuel: int) -> bytes:
    return struct.pack(">BHHBBhBB", 1, speed, rpm, door_mask, flags, temp_tenths, fuel, 0)


class Emulator:
    def __init__(self, host: str, port: int, save_video: str | None = None) -> None:
        self.host = host
        self.port = port
        self.sequence = 0
        self.video_frames = 0
        self.running = True
        self.save_video = save_video
        self.video_file = None
        self.video_bytes = 0
        self.video_key_frames = 0
        self.pings = 0
        if save_video:
            self.video_file = open(save_video, "wb")
            print(f"[hu] recording video to {save_video}", flush=True)

    def next_sequence(self) -> int:
        self.sequence += 1
        return self.sequence

    def write_video(self, payload: bytes, is_key: bool) -> None:
        """Appends one access unit to the capture file as an Annex-B stream."""
        if self.video_file is None:
            return
        # MediaCodec normally emits Annex-B with a start code already. If it does not, add
        # one so the file stays playable instead of silently becoming a corrupt capture.
        if payload[:4] == b"\x00\x00\x00\x01" or payload[:3] == b"\x00\x00\x01":
            self.video_file.write(payload)
        else:
            self.video_file.write(b"\x00\x00\x00\x01" + payload)
        self.video_bytes += len(payload)
        if is_key:
            self.video_key_frames += 1
        self.video_file.flush()

    def close_video(self) -> None:
        if self.video_file is not None:
            self.video_file.close()
            self.video_file = None
            print(
                f"[hu] video saved: {self.save_video} "
                f"({self.video_bytes:,} bytes, {self.video_frames} frames, "
                f"{self.video_key_frames} key frames)",
                flush=True,
            )
            print(f"[hu] check it with: python tools/h264_check.py {self.save_video}", flush=True)

    def serve_forever(self) -> None:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as server:
            server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            server.bind((self.host, self.port))
            server.listen(1)
            print(f"[hu] listening on {self.host}:{self.port}", flush=True)
            while self.running:
                conn, address = server.accept()
                print(f"[hu] phone connected from {address}", flush=True)
                try:
                    self.handle(conn)
                except Exception as error:  # noqa: BLE001 - a dev tool reports and continues
                    print(f"[hu] session ended: {error}", flush=True)
                finally:
                    conn.close()
                    print("[hu] phone disconnected", flush=True)

    def handle(self, conn: socket.socket) -> None:
        conn.settimeout(30.0)
        reader = threading.Thread(target=self.read_loop, args=(conn,), daemon=True)
        reader.start()

        # Answer the phone's HELLO as soon as it arrives; then push periodic state.
        self.send(conn, CH_CONTROL, encode_hello_ack("hu-emulator-1.0.0"))

        tick = 0
        while self.running and reader.is_alive():
            time.sleep(1.0)
            tick += 1
            # A slow tap every few seconds keeps the touch path exercised end to end.
            if tick % 5 == 0:
                self.send(conn, CH_TOUCH, encode_touch(0, 1, 0.5, 0.5, 0, tick))
                self.send(conn, CH_TOUCH, encode_touch(0, 3, 0.5, 0.5, 60, tick))
            self.send(
                conn,
                CH_CANBUS,
                encode_vehicle(
                    speed=40 + (tick % 20),
                    rpm=1800 + (tick % 300),
                    door_mask=0,
                    flags=0,
                    temp_tenths=215,
                    fuel=63,
                ),
            )

    def send(self, conn: socket.socket, channel: int, payload: bytes, flags: int = 0) -> None:
        conn.sendall(encode(channel, payload, self.next_sequence(), flags))

    def read_loop(self, conn: socket.socket) -> None:
        while self.running:
            try:
                channel, flags, sequence, payload = read_frame(conn)
            except Exception as error:  # noqa: BLE001
                print(f"[hu] read stopped: {error}", flush=True)
                return
            name = CHANNEL_NAMES.get(channel, str(channel))
            if channel == CH_VIDEO:
                self.video_frames += 1
                key = bool(flags & FLAG_KEY_FRAME)
                self.write_video(payload, key)
                # Always report a key frame: it is the only proof the stream is decodable
                # from that point, and sampling every 30th frame can hide all of them.
                if key:
                    print(
                        f"[hu] video #{self.video_frames} {len(payload)}B KEY",
                        flush=True,
                    )
                elif self.video_frames % 30 == 1:
                    print(f"[hu] video #{self.video_frames} {len(payload)}B", flush=True)
            elif channel == CH_CONTROL and payload[:1] == bytes([CTRL_HELLO]):
                print(f"[hu] hello: {payload[1:].decode(errors='replace')}", flush=True)
            elif channel == CH_CONTROL and payload[:1] == bytes([CTRL_PING]):
                (nonce,) = struct.unpack(">i", payload[1:5])
                # Answer the heartbeat so the phone's watchdog sees live traffic both ways.
                self.send(conn, CH_CONTROL, bytes([CTRL_PONG]) + struct.pack(">i", nonce))
                if self.pings % 20 == 1:
                    print(f"[hu] heartbeat #{self.pings}", flush=True)
                self.pings += 1
            elif channel == CH_CONTROL and payload[:1] == bytes([CTRL_PONG]):
                print(f"[hu] pong seq={sequence}", flush=True)
            else:
                print(f"[hu] frame {name} seq={sequence} {len(payload)}B", flush=True)


def selftest() -> int:
    """Round-trips the codec over a loopback socket pair; no car, no phone."""
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.bind(("127.0.0.1", 0))
    server.listen(1)
    port = server.getsockname()[1]

    results: list[str] = []

    def client() -> None:
        with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
            sock.sendall(encode(CH_CONTROL, bytes([CTRL_HELLO]) + b"1.0.0/1.0", 1))
            channel, flags, sequence, payload = read_frame(sock)
            results.append(f"ack channel={CHANNEL_NAMES.get(channel)} seq={sequence} bytes={len(payload)}")
            sock.sendall(encode(CH_VIDEO, b"\x00\x00\x00\x01keyframe", 2, FLAG_KEY_FRAME))
            sock.sendall(encode(CH_TOUCH, encode_touch(0, 1, 0.25, 0.75, 0, 1), 3))

    thread = threading.Thread(target=client, daemon=True)
    thread.start()

    conn, _ = server.accept()
    with conn:
        conn.settimeout(5)
        channel, _flags, _seq, payload = read_frame(conn)
        results.append(f"hello channel={CHANNEL_NAMES.get(channel)} text={payload[1:].decode()}")
        conn.sendall(encode(CH_CONTROL, encode_hello_ack("hu-selftest"), 10))

        channel, flags, _seq, payload = read_frame(conn)
        results.append(f"video channel={CHANNEL_NAMES.get(channel)} key={bool(flags & FLAG_KEY_FRAME)} bytes={len(payload)}")

        channel, _flags, _seq, payload = read_frame(conn)
        pointer, phase, x, y, duration, gesture = struct.unpack(">IBffii", payload)
        results.append(f"touch channel={CHANNEL_NAMES.get(channel)} phase={phase} x={x} y={y} gesture={gesture}")

        # Negative cases: a corrupted checksum and an oversized declared length must fail.
        bad = bytearray(encode(CH_CANBUS, b"\x01\x02\x03"))
        bad[HEADER] ^= 0xFF
        try:
            read_frame_from_bytes(conn, bytes(bad))
            results.append("corrupt-checksum: NOT REJECTED (bug)")
        except ValueError as error:
            results.append(f"corrupt-checksum rejected: {error}")

        huge = bytearray(encode(CH_VIDEO, b"\x01"))
        struct.pack_into(">I", huge, 10, MAX_PAYLOAD + 1)
        try:
            read_frame_from_bytes(conn, bytes(huge))
            results.append("oversized-length: NOT REJECTED (bug)")
        except ValueError as error:
            results.append(f"oversized-length rejected: {error}")

    thread.join(timeout=5)
    server.close()

    for line in results:
        print("  " + line)
    ok = all("NOT REJECTED" not in line for line in results) and len(results) >= 6
    print("SELFTEST:", "PASS" if ok else "FAIL")
    return 0 if ok else 1


def read_frame_from_bytes(sock: socket.socket, data: bytes) -> tuple[int, int, int, bytes]:
    """Feeds pre-built bytes through the normal reader by looping them back over a socket."""
    a, b = socket.socketpair()
    try:
        a.sendall(data)
        a.close()
        return read_frame(b)
    finally:
        b.close()


def main() -> int:
    parser = argparse.ArgumentParser(description="Jetta Bridge head-unit emulator")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=5000)
    parser.add_argument("--selftest", action="store_true")
    parser.add_argument(
        "--save-video",
        metavar="PATH",
        help="record the video the phone sends into a .h264 file",
    )
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    emulator = Emulator(args.host, args.port, save_video=args.save_video)
    try:
        emulator.serve_forever()
    except KeyboardInterrupt:
        print("\n[hu] stopped")
    finally:
        emulator.close_video()
    return 0


if __name__ == "__main__":
    sys.exit(main())
