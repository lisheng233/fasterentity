#!/usr/bin/env python3
"""Multi-toggle A/B on a running production server (FasterEntity only + spark).

Usage: python toggles_ab.py <spawn_function> <mode,mode,...> [samples] [interval]
Modes: ON (resetflags), BRAIN_OFF, BRAINMOVE_OFF, DATA_OFF, LOOKUP_OFF, BOTH_OFF, GOAL_OFF, ASYNC_OFF
"""
import json
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
from stress_48x48 import Rcon, parse_perf, parse_status, cleanup_entities, entity_count  # noqa: E402


def apply_mode(rc, mode):
    rc.cmd("fasterentity resetflags")
    if mode in ("BRAIN_OFF", "BOTH_OFF"):
        rc.cmd("fasterentity toggle brain false")
    if mode in ("DATA_OFF", "BOTH_OFF"):
        rc.cmd("fasterentity toggle data false")
    if mode == "BRAINMOVE_OFF":
        rc.cmd("fasterentity toggle brainMoveTo false")
    if mode == "LOOKUP_OFF":
        rc.cmd("fasterentity toggle lookup false")
    if mode == "GOAL_OFF":
        rc.cmd("fasterentity toggle goal false")
    if mode == "ASYNC_OFF":
        rc.cmd("fasterentity toggle async false")


def main():
    spawn_fn = sys.argv[1] if len(sys.argv) > 1 else "stress:spawn_brain_calm"
    seq = (sys.argv[2] if len(sys.argv) > 2 else "ON,BRAIN_OFF,DATA_OFF,BOTH_OFF,BOTH_OFF,DATA_OFF,BRAIN_OFF,ON").split(",")
    samples = int(sys.argv[3]) if len(sys.argv) > 3 else 5
    interval = float(sys.argv[4]) if len(sys.argv) > 4 else 2.5
    warmup_ticks = 160

    tag = spawn_fn.split(":")[-1]
    out_txt = BASE / "_test" / f"toggles_ab_{tag}_result.txt"
    out_jsonl = BASE / "_test" / f"toggles_ab_{tag}_results.jsonl"
    rc = Rcon()
    results = []
    for idx, mode in enumerate(seq):
        label = f"{mode}_{idx+1}"
        print(f"\n=== {tag} / {label} ===", flush=True)
        apply_mode(rc, mode)
        rc.cmd("time set 18000")
        if not cleanup_entities(rc):
            print("  WARN old entities remain", flush=True)
        rc.cmd("fasterentity stats reset")
        resp = rc.cmd(f"function {spawn_fn}")
        time.sleep(0.6)
        nz = entity_count(rc, "@e[type=zombie]")
        nv = entity_count(rc, "@e[type=villager]")
        print(f"  spawned zombies={nz} villagers={nv} ({resp.strip()[:45]})", flush=True)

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
                print("  WARN warmup timeout", flush=True)
                break
        print(f"  warmup {perf['tick'] - start_tick} ticks in {time.monotonic() - warm_start:.1f}s", flush=True)

        out = []
        for i in range(samples):
            time.sleep(interval)
            ts = time.monotonic()
            p = parse_perf(rc.cmd("fasterentity perf"))
            out.append((ts, p))
            if p:
                print(f"    s{i+1}: tick={p['tick']} avg={p['avg']:.2f} p50={p['p50']:.2f} p95={p['p95']:.2f} max={p['max']:.2f}", flush=True)

        status = parse_status(rc.cmd("fasterentity status"))
        end_z = entity_count(rc, "@e[type=zombie]")
        end_v = entity_count(rc, "@e[type=villager]")
        valid = [(t, p) for t, p in out if p]
        wall = valid[-1][0] - valid[0][0] if len(valid) >= 2 else 0.0
        dtick = valid[-1][1]["tick"] - valid[0][1]["tick"] if len(valid) >= 2 else 0
        tps = dtick / wall if wall > 0 else 0.0
        avg = sum(p["avg"] for _, p in valid) / len(valid)
        p50 = sum(p["p50"] for _, p in valid) / len(valid)
        p95 = sum(p["p95"] for _, p in valid) / len(valid)
        mx = max(p["max"] for _, p in valid)
        rec = {
            "spawn": spawn_fn, "mode": mode, "label": label, "avg": round(avg, 2), "p50": round(p50, 2),
            "p95": round(p95, 2), "max": round(mx, 2), "real_tps": round(tps, 2),
            "zombies": [nz, end_z], "villagers": [nv, end_v], "flags": status.get("flags"),
            "submitted": status.get("submitted"), "brainMob": status.get("brainMob"),
            "avgSnapshot": status.get("avgSnapshot"), "avgCompute": status.get("avgCompute"),
            "samples": [{"t": round(t, 2), **p} for t, p in out if p],
        }
        line = (f"{tag} {label:14s} | avg={avg:6.2f} p50={p50:6.2f} p95={p95:6.2f} max={mx:6.2f} ms | TPS={tps:5.2f} | "
                f"mobs z={nz}->{end_z} v={nv}->{end_v} | flags[{status.get('flags')}] submitted={status.get('submitted')} "
                f"brainMob={status.get('brainMob')}")
        print("RESULT:", line, flush=True)
        with open(out_txt, "a", encoding="utf-8") as f:
            f.write(line + "\n")
        with open(out_jsonl, "a", encoding="utf-8") as f:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
        results.append(rec)

    modes = {}
    for r in results:
        modes.setdefault(r["mode"], []).append(r["avg"])
    print("\n=== SUMMARY ===", flush=True)
    summary_lines = []
    for m, vals in modes.items():
        line = f"{m:10s}: avg={sum(vals)/len(vals):6.2f} ms (n={len(vals)}, runs={vals})"
        print(line, flush=True)
        summary_lines.append(line)
    with open(out_txt, "a", encoding="utf-8") as f:
        f.write("=== SUMMARY ===\n" + "\n".join(summary_lines) + "\n")
    rc.sock.close()


if __name__ == "__main__":
    main()
