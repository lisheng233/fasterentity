#!/usr/bin/env python3
"""Tiny RCON batch client for local FasterEntity tests.
Usage: python _test/rcon.py "cmd1" "cmd2" ...   (or pipe commands on stdin with -)
Env: RCON_HOST, RCON_PORT, RCON_PASS, RCON_DELAY_MS
"""
import os
import socket
import struct
import sys
import time

HOST = os.environ.get("RCON_HOST", "127.0.0.1")
PORT = int(os.environ.get("RCON_PORT", "25576"))
PASS = os.environ.get("RCON_PASS", "fasterentity")
DELAY = int(os.environ.get("RCON_DELAY_MS", "80"))


def send_packet(sock, req_id, pkt_type, body):
    payload = body.encode("utf-8")
    sock.sendall(struct.pack("<iii", len(payload) + 10, req_id, pkt_type) + payload + b"\x00\x00")


def recv_packet(sock):
    raw_len = b""
    while len(raw_len) < 4:
        chunk = sock.recv(4 - len(raw_len))
        if not chunk:
            raise ConnectionError("rcon closed")
        raw_len += chunk
    length = struct.unpack("<i", raw_len)[0]
    data = b""
    while len(data) < length:
        chunk = sock.recv(length - len(data))
        if not chunk:
            raise ConnectionError("rcon closed")
        data += chunk
    req_id, pkt_type = struct.unpack("<ii", data[:8])
    body = data[8:-2].decode("utf-8", "replace")
    return req_id, pkt_type, body


def main():
    args = sys.argv[1:]
    if not args:
        return 0
    if args == ["-"]:
        commands = [line.rstrip("\n") for line in sys.stdin if line.strip()]
    else:
        commands = args

    sock = socket.create_connection((HOST, PORT), timeout=30)
    send_packet(sock, 1, 3, PASS)
    req_id, pkt_type, body = recv_packet(sock)
    if req_id == -1:
        print("[rcon] auth failed", file=sys.stderr)
        return 3

    next_id = 2
    for cmd in commands:
        send_packet(sock, next_id, 2, cmd)
        while True:
            rid, typ, resp = recv_packet(sock)
            if rid == next_id:
                break
        if os.environ.get("RCON_QUIET") != "1":
            print(f"> {cmd}")
            if resp.strip():
                print(resp.strip())
        next_id += 1
        if DELAY > 0:
            time.sleep(DELAY / 1000.0)
    sock.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
