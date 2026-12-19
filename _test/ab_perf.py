#!/usr/bin/env python3
"""A/B tick-time measurement for FasterEntity on a live dev server.

Requires a stress scenario already spawned (zombies chasing resistant villagers).
Toggles features at runtime with /fasterentity toggle and samples /fasterentity perf.
"""
import os
import re
import socket
import struct
import time

HOST = os.environ.get("RCON_HOST", "127.0.0.1")
PORT = int(os.environ.get("RCON_PORT", "25576"))
PASS = os.environ.get("RCON_PASS", "fasterentity")


class Rcon:
    def __init__(self):
        self.sock = socket.create_connection((HOST, PORT), timeout=30)
        self._id = 1
        self._send(3, PASS)
        self._recv()

    def _send(self, pkt_type, body):
        payload = body.encode("utf-8")
        self._id += 1
        self.sock.sendall(struct.pack("<iii", len(payload) + 10, self._id, pkt_type) + payload + b"\x00\x00")
        return self._id

    def _recv(self):
        raw = b""
        while len(raw) < 4:
            raw += self.sock.recv(4 - len(raw))
        length = struct.unpack("<i", raw)[0]
        data = b""
        while len(data) < length:
            data += self.sock.recv(length - len(data))
        return data[8:-2].decode("utf-8", "replace")

    def cmd(self, command):
        rid = self._send(2, command)
        while True:
            body = self._recv()
            # Single-packet responses in our tests; loop handles the auth/stale packet case
            if self._id == rid:
                return body


def parse_perf(text):
    m = re.search(r"avg=([\d.]+) ms p50=([\d.]+) ms p95=([\d.]+) ms max=([\d.]+) ms", text)
    if not m:
        return None
    return tuple(float(m.group(i)) for i in range(1, 5))


def parse_int(pattern, text):
    m = re.search(pattern, text)
    return int(m.group(1)) if m else -1


def set_phase(rc, name, commands):
    for c in commands:
        rc.cmd(c)
    rc.cmd("fasterentity stats reset")
    time.sleep(7.0)
    avgs, p50s, p95s, maxs = [], [], [], []
    for _ in range(4):
        time.sleep(1.3)
        vals = parse_perf(rc.cmd("fasterentity perf"))
        if vals:
            avgs.append(vals[0])
            p50s.append(vals[1])
            p95s.append(vals[2])
            maxs.append(vals[3])
    status = rc.cmd("fasterentity status")
    submitted = parse_int(r"submitted=(\d+)", status)
    path = parse_int(r"path=(\d+)", status)
    nulls = parse_int(r" null=(\d+)", status)
    brain = parse_int(r"brainMob=(\d+)", status)
    if not avgs:
        print(f"{name:18s} FAILED to parse perf")
        return
    print(f"{name:18s} avg={sum(avgs)/len(avgs):5.2f} ms  p50={sum(p50s)/len(p50s):5.2f}  "
          f"p95={sum(p95s)/len(p95s):5.2f}  max={max(maxs):5.2f}  | submitted={submitted:4d} "
          f"path={path:4d} null={nulls:3d} brainFallback={brain:3d}")


def main():
    rc = Rcon()
    print("phase              avg tick (4 samples)                         | async/path stats in ~12s")
    set_phase(rc, "ALL_ON", ["fasterentity resetflags"])
    set_phase(rc, "ASYNC_OFF", ["fasterentity resetflags", "fasterentity toggle async false"])
    set_phase(rc, "ALL_ON_2", ["fasterentity resetflags"])
    set_phase(rc, "GOAL_OFF", ["fasterentity resetflags", "fasterentity toggle goal false"])
    set_phase(rc, "ALL_ON_3", ["fasterentity resetflags"])
    set_phase(rc, "LOS_1(no cache)", ["fasterentity resetflags", "fasterentity toggle los 1"])
    set_phase(rc, "ALL_ON_4", ["fasterentity resetflags"])
    set_phase(rc, "BRAIN_OFF", ["fasterentity resetflags", "fasterentity toggle brain false"])
    set_phase(rc, "ALL_OFF", ["fasterentity resetflags", "fasterentity toggle async false",
                              "fasterentity toggle goal false", "fasterentity toggle brain false",
                              "fasterentity toggle los 1"])
    set_phase(rc, "ALL_ON_5", ["fasterentity resetflags"])
    rc.sock.close()


if __name__ == "__main__":
    main()
