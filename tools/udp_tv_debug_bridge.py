#!/usr/bin/env python3
"""
LaserTVRemote Desktop / Android TV Companion Bridge & Packet Inspector.

Can run on any PC, Mac, or Raspberry Pi connected to the same Wi-Fi as the smartphone:
1. Listens on UDP Port 41234 for 100Hz 12-byte binary laser pointer packets (`<BHffB`).
2. Listens on TCP Port 41235 for reliable JSON click/swipe/keyboard commands.
3. Optional `--adb-serial <TV_IP:5555>` flag forwards taps and swipes directly to an un-rooted Android TV!
"""

import argparse
import json
import socket
import struct
import subprocess
import threading

PACKET_FORMAT = "<BHffB"
PACKET_SIZE = 12
MAGIC_RELATIVE = 0xA5
MAGIC_ABSOLUTE = 0xA6


class LaserDesktopBridge:
    def __init__(self, udp_port: int = 41234, tcp_port: int = 41235, adb_serial: str = None):
        self.udp_port = udp_port
        self.tcp_port = tcp_port
        self.adb_serial = adb_serial
        self.cursor_x = 960.0
        self.cursor_y = 540.0
        self.last_seq = -1

    def decode_udp_packet(self, raw_bytes: bytes) -> dict:
        if len(raw_bytes) < PACKET_SIZE:
            return None
        magic, seq, x, y, flags = struct.unpack(PACKET_FORMAT, raw_bytes[:PACKET_SIZE])
        if magic not in (MAGIC_RELATIVE, MAGIC_ABSOLUTE):
            return None
        return {
            "is_absolute": (magic == MAGIC_ABSOLUTE),
            "seq": seq,
            "x": x,
            "y": y,
            "clutch_active": bool(flags & 0x01),
            "trigger_down": bool(flags & 0x02),
            "click_freeze": bool(flags & 0x04),
            "recenter": bool(flags & 0x08),
        }

    def run_udp_server(self):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.bind(("0.0.0.0", self.udp_port))
        print(f"[UDP] Listening for 100Hz 12-byte Laser frames on 0.0.0.0:{self.udp_port}")
        while True:
            data, addr = sock.recvfrom(64)
            frame = self.decode_udp_packet(data)
            if not frame:
                continue
            if frame["recenter"]:
                self.cursor_x, self.cursor_y = 960.0, 540.0
                print("[UDP] Laser recentered to (960, 540)")
                continue
            if frame["is_absolute"]:
                self.cursor_x = max(0.0, min(1920.0, frame["x"] * 1920.0))
                self.cursor_y = max(0.0, min(1080.0, frame["y"] * 1080.0))
            else:
                self.cursor_x = max(0.0, min(1920.0, self.cursor_x + frame["x"]))
                self.cursor_y = max(0.0, min(1080.0, self.cursor_y + frame["y"]))
            print(
                f"\r[UDP #{frame['seq']:05d}] Cursor=({self.cursor_x:6.1f}, {self.cursor_y:6.1f}) "
                f"Clutch={frame['clutch_active']}",
                end="",
                flush=True,
            )

    def run_tcp_server(self):
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("0.0.0.0", self.tcp_port))
        server.listen(4)
        print(f"[TCP] Listening for Reliable Click/Swipe commands on 0.0.0.0:{self.tcp_port}")
        while True:
            client, addr = server.accept()
            print(f"\n[TCP] Mobile transmitter connected from {addr}")
            threading.Thread(target=self.handle_tcp_client, args=(client,), daemon=True).start()

    def handle_tcp_client(self, client: socket.socket):
        with client, client.makefile("r", encoding="utf-8") as reader:
            for line in reader:
                line = line.strip()
                if not line:
                    continue
                try:
                    cmd = json.loads(line)
                except json.JSONDecodeError:
                    continue
                cmd_type = cmd.get("type")
                print(f"\n[TCP Command] {cmd}")
                if self.adb_serial:
                    self.forward_to_adb(cmd_type, cmd)

    def forward_to_adb(self, cmd_type: str, cmd: dict):
        base = ["adb", "-s", self.adb_serial, "shell", "input"]
        if cmd_type == "CLICK":
            x, y = int(cmd.get("x", self.cursor_x)), int(cmd.get("y", self.cursor_y))
            subprocess.Popen(base + ["tap", str(x), str(y)])
        elif cmd_type == "SWIPE":
            x1, y1 = int(cmd.get("x1", 960)), int(cmd.get("y1", 540))
            x2, y2 = int(cmd.get("x2", 960)), int(cmd.get("y2", 200))
            dur = int(cmd.get("dur", 220))
            subprocess.Popen(base + ["swipe", str(x1), str(y1), str(x2), str(y2), str(dur)])
        elif cmd_type == "KEY":
            keymap = {"BACK": "4", "HOME": "3", "PLAY_PAUSE": "85", "VOLUME_UP": "24"}
            kc = keymap.get(cmd.get("code", "BACK"), "4")
            subprocess.Popen(base + ["keyevent", kc])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="LaserTVRemote UDP/TCP Receiver & ADB Bridge")
    parser.add_argument("--udp-port", type=int, default=41234)
    parser.add_argument("--tcp-port", type=int, default=41235)
    parser.add_argument("--adb-serial", type=str, default=None, help="Optional Android TV ADB IP:5555")
    args = parser.parse_args()

    bridge = LaserDesktopBridge(args.udp_port, args.tcp_port, args.adb_serial)
    t_udp = threading.Thread(target=bridge.run_udp_server, daemon=True)
    t_udp.start()
    bridge.run_tcp_server()
