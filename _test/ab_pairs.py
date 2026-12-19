#!/usr/bin/env python3
"""Interleaved A/B measurement with zombie spread reset before each phase."""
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
        payload = PASS.encode()
        self.sock.sendall(struct.pack("<iii", len(payload) + 10, 1, 3) + payload + b"\x00\x00")
        self._recv()
        self._id = 1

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
        payload = command.encode("utf-8")
        self._id += 1
        self.sock.sendall(struct.pack("<iii", len(payload) + 10, self._id, 2) + payload + b"\x00\x00")
        # responses are single packets for our short commands
        while True:
            body = self._recv()
            return body


def parse_perf(text):
    m = re.search(r"avg=([\d.]+) ms p50=([\d.]+) ms p95=([\d.]+) ms max=([\d.]+) ms", text)
    return tuple(float(m.group(i)) for i in range(1, 5)) if m else None


def parse_int(pattern, text):
    m = re.search(pattern, text)
    return int(m.group(1)) if m else -1


def phase(rc, label, setup):
    rc.cmd("fasterentity resetflags")
    rc.cmd("spreadplayers 0 -60 2 40 false @e[type=zombie]")
    for c in setup:
        rc.cmd(c)
    rc.cmd("fasterentity stats reset")
    time.sleep(5.0)
    samples = []
    for _ in range(3):
        time.sleep(1.2)
        v = parse_perf(rc.cmd("fasterentity perf"))
        if v:
            samples.append(v)
    status = rc.cmd("fasterentity status")
    avg = sum(s[0] for s in samples) / max(1, len(samples))
    p95 = sum(s[2] for s in samples) / max(1, len(samples))
    print(f"{label:14s} avg={avg:5.2f} ms p95={p95:5.2f} ms | submitted={parse_int(r'submitted=(\d+)', status):4d} "
          f"brainFallback={parse_int(r'brainMob=(\d+)', status):3d} avgSnap={re.search(r'avgSnapshot=([\d.]+)', status).group(1)}us "
          f"avgCompute={re.search(r'avgCompute=([\d.]+)', status).group(1)}us", flush=True)


def main():
    rc = Rcon()
    print("=== async pathfinding: interleaved ON/OFF ===")
    for i in range(3):
        phase(rc, f"ON_{i+1}", [])
        phase(rc, f"OFF_{i+1}", ["fasterentity toggle async false"])
    print("=== goalSelector: interleaved ON/OFF (async stays on) ===")
    for i in range(2):
        phase(rc, f"GOAL_ON_{i+1}", [])
        phase(rc, f"GOAL_OFF_{i+1}", ["fasterentity toggle goal false"])
    print("=== line-of-sight cache: interleaved 2/1 (async+goal on) ===")
    for i in range(2):
        phase(rc, f"LOS2_{i+1}", [])
        phase(rc, f"LOS1_{i+1}", ["fasterentity toggle los 1"])
    rc.cmd("fasterentity resetflags")
    rc.sock.close()


if __name__ == "__main__":
    main()
