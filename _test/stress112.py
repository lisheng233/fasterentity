#!/usr/bin/env python3
"""Minimal RCON helper + stress arena driver for the FasterEntity 1.12.2 dev server."""
import os
import re
import socket
import struct
import time

HOST = os.environ.get("RCON_HOST", "127.0.0.1")
PORT = int(os.environ.get("RCON_PORT", "25589"))
PASS = os.environ.get("RCON_PASS", "fasterentity")


class Rcon:
    def __init__(self):
        self.sock = socket.create_connection((HOST, PORT), timeout=30)
        payload = PASS.encode()
        self.sock.sendall(struct.pack("<iii", len(payload) + 10, 1, 3) + payload + b"\x00\x00")
        rid, _typ, _body = self._recv()
        if rid == -1:
            raise RuntimeError("RCON auth failed")
        self.next_id = 1

    def _recv_packet(self):
        raw = b""
        while len(raw) < 4:
            chunk = self.sock.recv(4 - len(raw))
            if not chunk:
                raise ConnectionError("rcon closed")
            raw += chunk
        length = struct.unpack("<i", raw)[0]
        data = b""
        while len(data) < length:
            chunk = self.sock.recv(length - len(data))
            if not chunk:
                raise ConnectionError("rcon closed")
            data += chunk
        return data

    def _recv(self):
        length = struct.unpack("<i", self.sock.recv(4))[0]
        body = b""
        while len(body) < length:
            body += self.sock.recv(length - len(body))
        rid, typ = struct.unpack("<ii", body[:8])
        text = body[8:-2].decode("utf-8", errors="replace")
        return rid, typ, text

    def cmd(self, command, timeout=60.0):
        self.next_id += 1
        rid = self.next_id
        payload = command.encode("utf-8")
        self.sock.sendall(struct.pack("<iii", len(payload) + 10, rid, 2) + payload + b"\x00\x00")
        self.sock.settimeout(timeout)
        while True:
            got, _typ, text = self._recv()
            if got == rid:
                return text


def parse_perf(text):
    m = re.search(r"tick=(\d+) avg=([0-9.]+)ms p50=([0-9.]+)ms p95=([0-9.]+)ms max=([0-9.]+)ms", text)
    if not m:
        return None
    return {
        "tick": int(m.group(1)), "avg": float(m.group(2)), "p50": float(m.group(3)),
        "p95": float(m.group(4)), "max": float(m.group(5)),
    }


def wait_ticks(rc, ticks, timeout=60.0):
    p = parse_perf(rc.cmd("fasterentity perf"))
    start = p["tick"] if p else 0
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        time.sleep(0.4)
        p = parse_perf(rc.cmd("fasterentity perf"))
        if p and p["tick"] - start >= ticks:
            return p
    return p


ALL_FLAGS = ["aiTasks", "entityQuery", "broadphase", "collision", "chunkLookup", "villageScan", "entityData", "pathOpt", "tickOpt"]


def setup_arena(rc):
    for c in [
        "gamerule doMobSpawning false", "gamerule doDaylightCycle false", "gamerule doWeatherCycle false",
        "gamerule randomTickSpeed 0", "gamerule maxEntityCramming 0", "gamerule doFireTick false",
        "gamerule mobGriefing false", "difficulty 2", "time set 6000", "weather clear",
        "kill @e[type=!Player]",
    ]:
        rc.cmd(c)
    # Clear existing walls/obstacles region and rebuild 48x48 arena around spawn (-332, 467)
    ox, oz = -332, 467
    x1, x2 = ox - 24, ox + 23
    z1, z2 = oz - 24, oz + 23
    rc.cmd(f"fill {x1} 6 {z1} {x2} 20 {z2} minecraft:air")
    rc.cmd(f"fill {x1 - 1} 6 {z1 - 1} {x1 - 1} 8 {z2 + 1} minecraft:cobblestone")
    rc.cmd(f"fill {x2 + 1} 6 {z1 - 1} {x2 + 1} 8 {z2 + 1} minecraft:cobblestone")
    rc.cmd(f"fill {x1} 6 {z1 - 1} {x2} 8 {z1 - 1} minecraft:cobblestone")
    rc.cmd(f"fill {x1} 6 {z2 + 1} {x2} 8 {z2 + 1} minecraft:cobblestone")
    # A few interior pillars / fences for collision & pathfinding variety
    for px, pz in [(ox - 12, oz - 12), (ox + 11, oz - 12), (ox - 12, oz + 11), (ox + 11, oz + 11)]:
        rc.cmd(f"fill {px} 6 {pz} {px + 1} 8 {pz + 1} minecraft:cobblestone")


def toggle_all(rc, on):
    for f in ALL_FLAGS:
        rc.cmd(f"fasterentity toggle {f} {'true' if on else 'false'}")
