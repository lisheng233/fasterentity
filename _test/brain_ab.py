#!/usr/bin/env python3
"""A/B test for Brain optimizations on a running production server.

Uses the datapack function stress:spawn_brain (1000 Resistance-V villagers + 50 zombies,
which makes Brain.tick / sensors the dominant workload). Toggles only FasterEntity's
ai.brainOptimization (async pathfinding / GoalSelector stay on).
"""
import json
import re
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
from stress_48x48 import Rcon, parse_perf, parse_status, cleanup_entities, entity_count  # noqa: E402

OUT_TXT = BASE / "_test" / "brain_ab_result.txt"
OUT_JSONL = BASE / "_test" / "brain_ab_results.jsonl"


def run_trial(rc, label, brain_on, samples, interval, warmup_ticks):
    rc.cmd("fasterentity resetflags")
    if not brain_on:
        rc.cmd("fasterentity toggle brain false")
    rc.cmd("time set 18000")
    if not cleanup_entities(rc):
        print(f"  WARN [{label}] old entities remain", flush=True)
    rc.cmd("fasterentity stats reset")
    t0 = time.monotonic()
    resp = rc.cmd("function stress:spawn_brain")
    time.sleep(0.6)
    nv = entity_count(rc, "@e[type=villager]")
    nz = entity_count(rc, "@e[type=zombie]")
    print(f"  [{label}] spawn {time.monotonic()-t0:.2f}s villagers={nv} zombies={nz} {resp.strip()[:50]}", flush=True)

    first = parse_perf(rc.cmd("fasterentity perf"))
    start_tick = first["tick"] if first else 0
    warm_start = time.monotonic()
    perf = first
    while True:
        time.sleep(1.0)
        perf = parse_perf(rc.cmd("fasterentity perf"))
        if perf and perf["tick"] - start_tick >= warmup_ticks:
            break
        if time.monotonic() - warm_start > 120.0:
            print(f"  WARN [{label}] warmup timeout", flush=True)
            break
    print(f"  [{label}] warmup {perf['tick']-start_tick} ticks in {time.monotonic()-warm_start:.1f}s; "
          f"perf avg={perf['avg']:.2f} p95={perf['p95']:.2f}", flush=True)

    out = []
    for i in range(samples):
        time.sleep(interval)
        ts = time.monotonic()
        p = parse_perf(rc.cmd("fasterentity perf"))
        out.append((ts, p))
        if p:
            print(f"    [{label}] s{i+1}: tick={p['tick']} avg={p['avg']:.2f} p50={p['p50']:.2f} "
                  f"p95={p['p95']:.2f} max={p['max']:.2f}", flush=True)

    status = parse_status(rc.cmd("fasterentity status"))
    nv_end = entity_count(rc, "@e[type=villager]")
    nz_end = entity_count(rc, "@e[type=zombie]")
    valid = [(t, p) for t, p in out if p]
    wall = valid[-1][0] - valid[0][0] if len(valid) >= 2 else 0.0
    dtick = valid[-1][1]["tick"] - valid[0][1]["tick"] if len(valid) >= 2 else 0
    tps_wall = dtick / wall if wall > 0 else 0.0
    avg = sum(p["avg"] for _, p in valid) / len(valid)
    p50 = sum(p["p50"] for _, p in valid) / len(valid)
    p95 = sum(p["p95"] for _, p in valid) / len(valid)
    mx = max(p["max"] for _, p in valid)

    rec = {
        "label": label, "brain_on": brain_on, "avg": round(avg, 2), "p50": round(p50, 2),
        "p95": round(p95, 2), "max": round(mx, 2), "real_tps": round(tps_wall, 2),
        "villagers": [nv, nv_end], "zombies": [nz, nz_end],
        "flags": status.get("flags"), "submitted": status.get("submitted"), "path": status.get("path"),
        "null": status.get("null"), "workerErrors": status.get("workerErrors"),
        "brainMob": status.get("brainMob"), "avgSnapshot": status.get("avgSnapshot"),
        "avgCompute": status.get("avgCompute"),
        "samples": [{"t": round(t, 2), **p} for t, p in out if p],
    }
    line = (f"{label:12s} brain_on={int(brain_on)} | avg={avg:6.2f} p50={p50:6.2f} p95={p95:6.2f} max={mx:6.2f} ms | "
            f"TPS={tps_wall:5.2f} | mobs {nv}->{nv_end}/{nz}->{nz_end} | flags[{status.get('flags')}] "
            f"submitted={status.get('submitted')} path={status.get('path')} null={status.get('null')} "
            f"workerErrors={status.get('workerErrors')} brainMob={status.get('brainMob')} "
            f"avgSnap={status.get('avgSnapshot')}us avgCompute={status.get('avgCompute')}us")
    print("RESULT:", line, flush=True)
    with open(OUT_TXT, "a", encoding="utf-8") as f:
        f.write(line + "\n")
    with open(OUT_JSONL, "a", encoding="utf-8") as f:
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    return rec


def main():
    rc = Rcon()
    seq = ["ON", "OFF", "ON", "OFF"]
    if len(sys.argv) > 1:
        seq = sys.argv[1].split(",")
    results = []
    for i, mode in enumerate(seq):
        label = f"BRAIN_{mode}_{i+1}"
        results.append(run_trial(rc, label, mode.upper() == "ON", 5, 2.5, 160))
    on = [r for r in results if r["brain_on"]]
    off = [r for r in results if not r["brain_on"]]
    if on and off:
        on_avg = sum(r["avg"] for r in on) / len(on)
        off_avg = sum(r["avg"] for r in off) / len(off)
        on_p95 = sum(r["p95"] for r in on) / len(on)
        off_p95 = sum(r["p95"] for r in off) / len(off)
        msg = (f"SUMMARY: ON avg={on_avg:.2f} ms p95={on_p95:.2f} | OFF avg={off_avg:.2f} ms p95={off_p95:.2f} | "
               f"delta={on_avg-off_avg:+.2f} ms ({(on_avg-off_avg)/off_avg*100:+.1f}%)")
        print(msg, flush=True)
        with open(OUT_TXT, "a", encoding="utf-8") as f:
            f.write(msg + "\n")
    rc.sock.close()


if __name__ == "__main__":
    main()
