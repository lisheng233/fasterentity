#!/usr/bin/env python3
"""FasterEntity paired OFF/ON trials in the 秽灾宗门 scenario (full modpack, dedicated server).

Each trial restores hy_server/world from hy_server/world_base (shengdi sect built, walls removed,
huizai overworld level 7, 2 cultivators on the floor), then starts the Forge 47.4.23 server,
summons 256 xiesui + 64 huiwang + 2 nodes (NodeLevel 7) on the south side, warms 160 ticks,
samples /fasterentity perf 5 x 2.5 s, and records status.
"""
import json
import re
import shutil
import socket
import struct
import subprocess
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
TEST = BASE / "_test"
SRV = TEST / "hy_server"
JAVA = r"D:/programs/java/jdk-17/bin/java.exe"
ARGS = [JAVA, "@user_jvm_args.txt", "@libraries/net/minecraftforge/forge/1.20.1-47.4.23/win_args.txt", "nogui"]
OUT_TXT = TEST / "hy_paired_result.txt"
OUT_JSONL = TEST / "hy_paired_results.jsonl"

OFF_TOGGLES = ["async", "brainMoveTo", "goal", "brain", "data", "lookup", "broadphase",
               "chunk", "blockcache", "collision", "fluid", "ladder", "tracking"]


def log(msg=""):
    print(msg, flush=True)


class Rcon:
    def __init__(self, timeout=10.0):
        deadline = time.time() + timeout
        last = None
        while time.time() < deadline:
            try:
                self.s = socket.create_connection(("127.0.0.1", 25576), timeout=5)
                p = b"fasterentity"
                self.s.sendall(struct.pack("<iii", len(p) + 10, 1, 3) + p + b"\x00\x00")
                rid, _, _ = self._recv()
                if rid != -1:
                    self.id = 1
                    return
            except Exception as e:  # noqa: BLE001
                last = e
                time.sleep(0.5)
        raise RuntimeError(f"rcon connect failed: {last}")

    def _recv(self):
        raw = b""
        while len(raw) < 4:
            c = self.s.recv(4 - len(raw))
            if not c:
                raise ConnectionError("rcon closed")
            raw += c
        n = struct.unpack("<i", raw)[0]
        data = b""
        while len(data) < n:
            c = self.s.recv(n - len(data))
            if not c:
                raise ConnectionError("rcon closed")
            data += c
        rid, typ = struct.unpack("<ii", data[:8])
        return rid, typ, data[8:-2].decode("utf-8", "replace")

    def cmd(self, cmd, tmo=180.0):
        self.s.settimeout(tmo)
        self.id += 1
        rid = self.id
        b = cmd.encode("utf-8")
        self.s.sendall(struct.pack("<iii", len(b) + 10, rid, 2) + b + b"\x00\x00")
        while True:
            r, _t, body = self._recv()
            if r == rid:
                return body

    def close(self):
        try:
            self.s.close()
        except Exception:  # noqa: BLE001
            pass


def parse_perf(text):
    m = re.search(r"tickCount=(\d+) avg=([\d.]+) ms p50=([\d.]+) ms p95=([\d.]+) ms max=([\d.]+) ms", text)
    if not m:
        return None
    return {"tick": int(m.group(1)), "avg": float(m.group(2)), "p50": float(m.group(3)),
            "p95": float(m.group(4)), "max": float(m.group(5))}


def parse_status(text):
    d = {}
    for line in text.splitlines():
        if line.startswith("开关:"):
            d["flags"] = line.strip()
        for key in ("submitted", "path", "null", "workerErrors", "brainMob", "autoApplied",
                    "consumedExact", "consumedStale", "superseded"):
            m = re.search(rf"\b{key}=(\d+)", line)
            if m:
                d[key] = int(m.group(1))
        m = re.search(r"poolThreads=(\d+)", line)
        if m:
            d["poolThreads"] = int(m.group(1))
        m = re.search(r"avgSnapshot=([\d.]+) us avgCompute=([\d.]+) us maxCompute=([\d.]+) us avgSections=([\d.]+)", line)
        if m:
            d["avgSnapshot"], d["avgCompute"], d["maxCompute"], d["avgSections"] = [float(x) for x in m.groups()]
    return d


def count(rc, entity_type):
    out = rc.cmd(f"execute if entity @e[type={entity_type}]")
    m = re.search(r"count:\s*(\d+)", out)
    return int(m.group(1)) if m else 0


def restore_world():
    world = SRV / "world"
    if world.exists():
        shutil.rmtree(world)
    shutil.copytree(SRV / "world_base", world)
    lock = world / "session.lock"
    if lock.exists():
        lock.unlink()


def apply_mode(rc, fa_on):
    rc.cmd("fasterentity resetflags")
    rc.cmd("fasterentity toggle los 1")
    if not fa_on:
        for f in OFF_TOGGLES:
            rc.cmd(f"fasterentity toggle {f} false")


def wait_ready(proc, log_path, timeout=120.0):
    end = time.time() + timeout
    while time.time() < end:
        if proc.poll() is not None:
            return False
        if log_path.exists():
            try:
                txt = log_path.read_text(encoding="utf-8", errors="replace")
            except OSError:
                txt = ""
            if "RCON running" in txt:
                try:
                    return Rcon(timeout=15)
                except Exception:  # noqa: BLE001
                    pass
        time.sleep(1.0)
    return False


def run_trial(label, fa_on, samples=5, interval=2.5, warmup_ticks=160):
    restore_world()
    log_file = SRV / "logs" / f"trial_{label}.log"
    log_f = open(log_file, "wb")
    proc = subprocess.Popen(ARGS, cwd=str(SRV), stdout=log_f, stderr=subprocess.STDOUT)
    t0 = time.monotonic()
    rc = wait_ready(proc, log_file, 120)
    if not rc:
        proc.kill()
        log_f.close()
        raise RuntimeError(f"server startup failed for {label}")
    log(f"\n=== [{label}] fasterentity_on={fa_on} startup={time.monotonic()-t0:.1f}s ===")
    try:
        apply_mode(rc, fa_on)
        rc.cmd("fasterentity stats reset")
        rc.cmd("time set 18000")
        rc.cmd("weather clear")
        st0 = parse_status(rc.cmd("fasterentity status"))
        log(f"  flags: {st0.get('flags')}")
        before = {"xiesui": count(rc, "yvanchuhuizai:xiesui"), "huiwang": count(rc, "yvanchuhuizai:huiwang"),
                  "node": count(rc, "yvanchuhuizai:huizai_node"), "cultivator": count(rc, "diguoshidai:zhengdao_xiushi")}
        log(f"  before spawn: {before}")
        t_spawn = time.monotonic()
        resp = rc.cmd("function hy:summon_horde")
        log(f"  summon {time.monotonic()-t_spawn:.2f}s: {resp.strip()[:90]}")
        time.sleep(0.8)
        after_spawn = {"xiesui": count(rc, "yvanchuhuizai:xiesui"), "huiwang": count(rc, "yvanchuhuizai:huiwang"),
                       "node": count(rc, "yvanchuhuizai:huizai_node"), "cultivator": count(rc, "diguoshidai:zhengdao_xiushi")}
        log(f"  after spawn: {after_spawn}")

        first = parse_perf(rc.cmd("fasterentity perf"))
        start_tick = first["tick"] if first else 0
        warm_start = time.monotonic()
        perf = first
        while True:
            time.sleep(1.0)
            perf = parse_perf(rc.cmd("fasterentity perf"))
            if perf and perf["tick"] - start_tick >= warmup_ticks:
                break
            if time.monotonic() - warm_start > 60.0:
                log("  WARN warmup timeout")
                break
        log(f"  warmup {perf['tick']-start_tick} ticks in {time.monotonic()-warm_start:.1f}s; "
            f"mid perf avg={perf['avg']:.2f} p50={perf['p50']:.2f} p95={perf['p95']:.2f}")
        mid_counts = {"xiesui": count(rc, "yvanchuhuizai:xiesui"), "huiwang": count(rc, "yvanchuhuizai:huiwang"),
                      "node": count(rc, "yvanchuhuizai:huizai_node"), "cultivator": count(rc, "diguoshidai:zhengdao_xiushi")}
        log(f"  mid counts: {mid_counts}")

        out = []
        for i in range(samples):
            time.sleep(interval)
            ts = time.monotonic()
            p = parse_perf(rc.cmd("fasterentity perf"))
            out.append((ts, p))
            if p:
                log(f"    s{i+1}: tick={p['tick']} avg={p['avg']:.2f} p50={p['p50']:.2f} p95={p['p95']:.2f} max={p['max']:.2f}")
        end_status = parse_status(rc.cmd("fasterentity status"))
        end_counts = {"xiesui": count(rc, "yvanchuhuizai:xiesui"), "huiwang": count(rc, "yvanchuhuizai:huiwang"),
                      "node": count(rc, "yvanchuhuizai:huizai_node"), "cultivator": count(rc, "diguoshidai:zhengdao_xiushi")}
        valid = [(t, p) for t, p in out if p]
        wall = valid[-1][0] - valid[0][0] if len(valid) >= 2 else 0.0
        dtick = valid[-1][1]["tick"] - valid[0][1]["tick"] if len(valid) >= 2 else 0
        tps = dtick / wall if wall > 0 else 0.0
        avg = sum(p["avg"] for _, p in valid) / len(valid)
        p50 = sum(p["p50"] for _, p in valid) / len(valid)
        p95 = sum(p["p95"] for _, p in valid) / len(valid)
        mx = max(p["max"] for _, p in valid)
        rec = {"label": label, "fasterentity_on": fa_on, "avg": round(avg, 2), "p50": round(p50, 2),
               "p95": round(p95, 2), "max": round(mx, 2), "real_tps": round(tps, 2),
               "before": before, "after_spawn": after_spawn, "mid": mid_counts, "end": end_counts,
               "flags": end_status.get("flags"), "submitted": end_status.get("submitted"),
               "path": end_status.get("path"), "null": end_status.get("null"),
               "workerErrors": end_status.get("workerErrors"), "brainMob": end_status.get("brainMob"),
               "avgSnapshot": end_status.get("avgSnapshot"), "avgCompute": end_status.get("avgCompute"),
               "avgSections": end_status.get("avgSections"),
               "samples": [{"t": round(t, 2), **p} for t, p in valid]}
        line = (f"{label:8s} ON={int(fa_on)} | avg={avg:6.2f} ms p50={p50:6.2f} p95={p95:6.2f} max={mx:6.2f} | "
                f"TPS={tps:5.2f} | mid={mid_counts} end={end_counts} | submitted={end_status.get('submitted')} "
                f"workerErrors={end_status.get('workerErrors')} brainMob={end_status.get('brainMob')} | "
                f"avgSnap={end_status.get('avgSnapshot')}us avgCompute={end_status.get('avgCompute')}us")
        log("  RESULT: " + line)
        with open(OUT_TXT, "a", encoding="utf-8") as f:
            f.write(line + "\n")
        with open(OUT_JSONL, "a", encoding="utf-8") as f:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
        return rec
    finally:
        rc.close()
        try:
            proc.kill()
            proc.wait(timeout=10)
        except Exception:  # noqa: BLE001
            pass
        log_f.close()
        time.sleep(1.0)


def main():
    for p in (OUT_TXT, OUT_JSONL):
        if p.exists():
            p.unlink()
    with open(OUT_TXT, "w", encoding="utf-8") as f:
        f.write(f"# huizai sect scenario paired OFF/ON — {time.strftime('%Y-%m-%d %H:%M:%S')}\n")
        f.write("# each trial restores world_base, starts dedicated Forge 47.4.23 server, summons horde, "
                "160-tick warmup, 5 samples x 2.5 s\n")
    recs = []
    # ABBA order balances host drift
    seq = [("OFF_1", False), ("ON_1", True), ("ON_2", True), ("OFF_2", False)]
    if len(sys.argv) > 1:
        wanted = sys.argv[1].split(",")
        seq = [s for s in seq if s[0] in wanted]
    for label, on in seq:
        try:
            recs.append(run_trial(label, on))
        except Exception as e:  # noqa: BLE001
            log(f"TRIAL {label} FAILED: {e!r}")
    off = [r for r in recs if not r["fasterentity_on"]]
    on = [r for r in recs if r["fasterentity_on"]]
    if off and on:
        off_avg = sum(r["avg"] for r in off) / len(off)
        on_avg = sum(r["avg"] for r in on) / len(on)
        off_p95 = sum(r["p95"] for r in off) / len(off)
        on_p95 = sum(r["p95"] for r in on) / len(on)
        lines = [
            f"ON  ({len(on)}): avg={on_avg:.2f} ms p95={on_p95:.2f} | runs={[r['avg'] for r in on]}",
            f"OFF ({len(off)}): avg={off_avg:.2f} ms p95={off_p95:.2f} | runs={[r['avg'] for r in off]}",
            f"delta(ON-OFF): {on_avg-off_avg:+.2f} ms/tick ({(on_avg-off_avg)/off_avg*100:+.1f}%) | "
            f"speedup OFF/ON: {off_avg/on_avg:.2f}x | p95 change: {(on_p95-off_p95)/off_p95*100:+.1f}%",
        ]
        for line in lines:
            log(line)
        with open(OUT_TXT, "a", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
