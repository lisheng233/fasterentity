#!/usr/bin/env python3
"""Same-process alternating OFF/ON benchmark for FasterEntity 1.12.2.

Usage (with server on RCON 25591, devtest enabled):
  RCON_PORT=25591 python _test/bench112.py
"""
import json
import statistics
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
from stress112 import Rcon, parse_perf, wait_ticks, toggle_all  # noqa: E402

OUT = BASE / "_test" / "bench112_results.jsonl"


def sample_block(rc, label, on, n=6, interval=1.0):
    toggle_all(rc, on)
    wait_ticks(rc, 80)
    samples = []
    for _ in range(n):
        time.sleep(interval)
        p = parse_perf(rc.cmd("fasterentity perf"))
        if p:
            samples.append(p)
    avg = statistics.mean(p["avg"] for p in samples)
    p50 = statistics.mean(p["p50"] for p in samples)
    p95 = statistics.mean(p["p95"] for p in samples)
    rec = {"label": label, "on": on, "avg": round(avg, 3), "p50": round(p50, 3), "p95": round(p95, 3)}
    print(f"{label}: avg={avg:.2f} p50={p50:.2f} p95={p95:.2f} | "
          + " ".join(f"{p['avg']:.1f}/{p['p50']:.1f}" for p in samples), flush=True)
    with open(OUT, "a", encoding="utf-8") as f:
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    return rec


def main():
    if OUT.exists():
        OUT.unlink()
    rc = Rcon()
    for c in ["gamerule doMobSpawning false", "gamerule doDaylightCycle false",
              "gamerule doWeatherCycle false", "gamerule randomTickSpeed 0",
              "gamerule maxEntityCramming 0", "gamerule doFireTick false",
              "gamerule mobGriefing false", "difficulty 2", "time set 6000", "weather clear"]:
        rc.cmd(c)
    print(rc.cmd("fasterentity devspawn 1000 50"), flush=True)
    time.sleep(2)
    rc.cmd("fasterentity resetflags")
    wait_ticks(rc, 120)
    recs = []
    for i in range(4):
        order = [(False, "OFF"), (True, "ON")] if i % 2 == 0 else [(True, "ON"), (False, "OFF")]
        for on, name in order:
            recs.append(sample_block(rc, f"{name}_{i+1}", on))
    off = [r for r in recs if not r["on"]]
    on = [r for r in recs if r["on"]]
    oa = statistics.mean(r["avg"] for r in off)
    na = statistics.mean(r["avg"] for r in on)
    op = statistics.mean(r["p50"] for r in off)
    np_ = statistics.mean(r["p50"] for r in on)
    print(f"\nSUMMARY OFF avg={oa:.2f} p50={op:.2f} | ON avg={na:.2f} p50={np_:.2f} | "
          f"avg delta={(na-oa)/oa*100:+.1f}% speedup={oa/na:.2f}x | p50 delta={(np_-op)/op*100:+.1f}%")


if __name__ == "__main__":
    main()
