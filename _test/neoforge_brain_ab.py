#!/usr/bin/env python3
"""1.21.1 NeoForge dev server ON/OFF A/B on the 1000-villager Brain arena (same entities, alternating blocks).

Requires `./gradlew runServer` already running with RCON 25576 / password fasterentity and the
`_test/neoforge_stress` datapack installed in run/world/datapacks/stress.
"""
import json
import statistics
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
from stress_48x48 import Rcon, parse_perf, cleanup_entities, entity_count  # noqa: E402

OFF_TOGGLES = ["async", "brainMoveTo", "brainBehaviors", "goal", "brain", "lookup", "broadphase",
               "chunk", "blockcache", "collision", "raycast", "fluid", "ladder", "tracking"]
OUT = BASE / "_test" / "neoforge_brain_ab.jsonl"


def log(msg=""):
    print(msg, flush=True)


def apply_mode(rc, fa_on):
    rc.cmd("fasterentity resetflags")
    rc.cmd("fasterentity toggle los 1")
    if not fa_on:
        for flag in OFF_TOGGLES:
            rc.cmd(f"fasterentity toggle {flag} false")


def wait_ticks(rc, ticks):
    p = parse_perf(rc.cmd("fasterentity perf"))
    start = p["tick"] if p else 0
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        time.sleep(0.5)
        p = parse_perf(rc.cmd("fasterentity perf"))
        if p and p["tick"] - start >= ticks:
            return p
    return p


def sample_block(rc, label, fa_on, n=4, interval=1.5):
    apply_mode(rc, fa_on)
    wait_ticks(rc, 110)
    samples = []
    for _ in range(n):
        time.sleep(interval)
        p = parse_perf(rc.cmd("fasterentity perf"))
        if p:
            samples.append(p)
    avg = statistics.mean(p["avg"] for p in samples)
    p50 = statistics.mean(p["p50"] for p in samples)
    p95 = statistics.mean(p["p95"] for p in samples)
    rec = {"label": label, "on": fa_on, "avg": round(avg, 2), "p50": round(p50, 2), "p95": round(p95, 2)}
    log(f"  {label}: avg={avg:.2f} p50={p50:.2f} p95={p95:.2f} | "
        + " ".join(f"{p['avg']:.1f}/{p['p50']:.1f}/{p['p95']:.1f}" for p in samples))
    with open(OUT, "a", encoding="utf-8") as f:
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    return rec


def main():
    if OUT.exists():
        OUT.unlink()
    rc = Rcon()
    for c in ["forceload add -64 -64 111 111", "gamerule doMobSpawning false", "gamerule doDaylightCycle false",
              "gamerule doWeatherCycle false", "gamerule randomTickSpeed 0", "gamerule maxEntityCramming 0",
              "gamerule doFireTick false", "gamerule mobGriefing false", "difficulty normal", "weather clear"]:
        rc.cmd(c)
    # ensure arena exists
    rc.cmd("time set 18000")
    rc.cmd("kill @e[type=!player]")
    time.sleep(0.5)
    rc.cmd("function stress:build_arena")
    rc.cmd("function stress:spawn_brain")
    time.sleep(0.8)
    nv = entity_count(rc, "@e[type=villager]")
    nz = entity_count(rc, "@e[type=zombie]")
    log(f"spawned villagers={nv} zombies={nz}")
    log("villager effect: " + rc.cmd("data get entity @e[type=villager,limit=1] active_effects")[:200])
    rc.cmd("fasterentity stats reset")
    apply_mode(rc, True)
    wait_ticks(rc, 220)
    p = parse_perf(rc.cmd("fasterentity perf"))
    log(f"after warmup: {p}")
    recs = []
    for i in range(3):
        recs.append(sample_block(rc, f"OFF_{i+1}", False))
        recs.append(sample_block(rc, f"ON_{i+1}", True))
    off = [r for r in recs if not r["on"]]
    on = [r for r in recs if r["on"]]
    off_avg = statistics.mean(r["avg"] for r in off)
    on_avg = statistics.mean(r["avg"] for r in on)
    off_p50 = statistics.mean(r["p50"] for r in off)
    on_p50 = statistics.mean(r["p50"] for r in on)
    log(f"\n=== SUMMARY Brain 1000 villagers + 50 zombies (1.21.1 NeoForge dev server) ===")
    log(f"OFF avg={off_avg:.2f} p50={off_p50:.2f} | ON avg={on_avg:.2f} p50={on_p50:.2f}")
    log(f"avg delta={on_avg - off_avg:+.2f} ({(on_avg - off_avg) / off_avg * 100:+.1f}%) speedup={off_avg / on_avg:.2f}x | "
        f"p50 delta={(on_p50 - off_p50) / off_p50 * 100:+.1f}%")
    log("counts after: villagers=%s zombies=%s" % (
        entity_count(rc, "@e[type=villager]"), entity_count(rc, "@e[type=zombie]")))
    st = rc.cmd("fasterentity status")
    for line in st.splitlines():
        if any(k in line for k in ("submitted=", "workerErrors", "开关:", "工作线程池:")):
            log("STATUS " + line)
    rc.cmd("fasterentity resetflags")


if __name__ == "__main__":
    main()
