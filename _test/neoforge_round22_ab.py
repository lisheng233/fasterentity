#!/usr/bin/env python3
"""Same-process A/B for Brain status-mirror optimization (requires temporary `statusmirror` toggle)."""
import json
import statistics
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
from stress_48x48 import Rcon, parse_perf, entity_count  # noqa: E402


def wait_ticks(rc, ticks):
    p = parse_perf(rc.cmd("fasterentity perf"))
    start = p["tick"] if p else 0
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        time.sleep(0.5)
        p = parse_perf(rc.cmd("fasterentity perf"))
        if p and p["tick"] - start >= ticks:
            return p
    return p


def sample_block(rc, label, mode, n=6, interval=1.2):
    print(rc.cmd(f"fasterentity toggle statusmirror {mode}"), flush=True)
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
    print(f"{label:12s} mode={mode}: avg={avg:.2f} p50={p50:.2f} p95={p95:.2f} "
          + " ".join(f"{p['avg']:.1f}/{p['p50']:.1f}" for p in samples), flush=True)
    return {"label": label, "mode": mode, "avg": round(avg, 2), "p50": round(p50, 2), "p95": round(p95, 2)}


def main():
    rc = Rcon()
    for c in ["forceload add -64 -64 111 111", "gamerule doMobSpawning false", "gamerule doDaylightCycle false",
              "gamerule doWeatherCycle false", "gamerule randomTickSpeed 0", "gamerule maxEntityCramming 0",
              "gamerule doFireTick false", "gamerule mobGriefing false", "difficulty normal", "weather clear",
              "time set 18000", "save-off", "kill @e[type=!player]"]:
        rc.cmd(c)
    time.sleep(0.5)
    rc.cmd("function stress:build_arena")
    rc.cmd("function stress:spawn_brain")
    time.sleep(1.0)
    print("villagers", entity_count(rc, "@e[type=villager]"), "zombies", entity_count(rc, "@e[type=zombie]"), flush=True)
    rc.cmd("fasterentity resetflags")
    rc.cmd("fasterentity toggle los 1")
    # warm both loops
    rc.cmd("fasterentity toggle statusmirror false")
    wait_ticks(rc, 100)
    rc.cmd("fasterentity toggle statusmirror true")
    wait_ticks(rc, 100)
    recs = []
    for i in range(4):
        order = [("false", "legacy"), ("true", "mirror")] if i % 2 == 0 else [("true", "mirror"), ("false", "legacy")]
        for mode, label in order:
            recs.append(sample_block(rc, f"{label}_{i}", mode))
    for mode in ("false", "true"):
        sub = [r for r in recs if r["mode"] == mode]
        print(f"== mode={mode} mean avg={statistics.mean(r['avg'] for r in sub):.2f} p50={statistics.mean(r['p50'] for r in sub):.2f}")
    Path("_test/neoforge_round22_ab.json").write_text(json.dumps(recs, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
