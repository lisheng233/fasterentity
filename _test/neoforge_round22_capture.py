#!/usr/bin/env python3
"""Capture a standardized 25 s spark profile + perf samples of the 1000-villager Brain stress arena.

Usage: python _test/neoforge_round22_capture.py <output-profile.sparkprofile> [label]

Requires ./gradlew runServer running with RCON 25576 / password fasterentity and
`_test/neoforge_stress` datapack installed in run/world/datapacks/stress.
"""
import json
import shutil
import statistics
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
from stress_48x48 import Rcon, parse_perf, entity_count  # noqa: E402


def main():
    out = Path(sys.argv[1]) if len(sys.argv) > 1 else BASE / "_test" / "neoforge_brain_capture.sparkprofile"
    label = sys.argv[2] if len(sys.argv) > 2 else out.stem
    rc = Rcon()
    for c in ["forceload add -64 -64 111 111", "gamerule doMobSpawning false",
              "gamerule doDaylightCycle false", "gamerule doWeatherCycle false",
              "gamerule randomTickSpeed 0", "gamerule maxEntityCramming 0",
              "gamerule doFireTick false", "gamerule mobGriefing false",
              "difficulty normal", "weather clear", "time set 18000", "save-off",
              "kill @e[type=!player]"]:
        rc.cmd(c)
    time.sleep(0.5)
    rc.cmd("function stress:build_arena")
    rc.cmd("function stress:spawn_brain")
    time.sleep(1.0)
    nv = entity_count(rc, "@e[type=villager]")
    nz = entity_count(rc, "@e[type=zombie]")
    print(f"[{label}] spawned villagers={nv} zombies={nz}", flush=True)
    rc.cmd("fasterentity resetflags")
    rc.cmd("fasterentity toggle los 1")

    p = parse_perf(rc.cmd("fasterentity perf"))
    start_tick = p["tick"] if p else 0
    deadline = time.time() + 40
    while time.time() < deadline:
        time.sleep(1.0)
        p = parse_perf(rc.cmd("fasterentity perf"))
        if p and p["tick"] - start_tick >= 220:
            break
    print(f"[{label}] warmup perf: {p}", flush=True)

    spark_dir = BASE / "run" / "config" / "spark"
    before = set(spark_dir.glob("profile-*.sparkprofile"))
    rc.cmd("spark profiler start --interval 5 --thread *")
    time.sleep(25)
    rc.cmd("spark profiler stop --save-to-file")
    time.sleep(2)
    created = sorted(set(spark_dir.glob("profile-*.sparkprofile")) - before, key=lambda f: f.stat().st_mtime)
    if not created:
        created = sorted(spark_dir.glob("profile-*.sparkprofile"), key=lambda f: f.stat().st_mtime)[-1:]
    if not created:
        raise SystemExit("no spark profile produced")
    shutil.copyfile(created[-1], out)
    print(f"[{label}] copied {created[-1].name} -> {out} ({out.stat().st_size} bytes)", flush=True)

    time.sleep(1.0)
    samples = []
    for _ in range(8):
        time.sleep(1.2)
        p = parse_perf(rc.cmd("fasterentity perf"))
        if p:
            samples.append(p)
    summary = {
        "label": label,
        "villagers": nv,
        "zombies": nz,
        "avg": round(statistics.mean(x["avg"] for x in samples), 2),
        "p50": round(statistics.mean(x["p50"] for x in samples), 2),
        "p95": round(statistics.mean(x["p95"] for x in samples), 2),
        "samples": samples,
    }
    print(json.dumps(summary, ensure_ascii=False), flush=True)
    out.with_suffix(".perf.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
