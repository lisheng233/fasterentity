#!/usr/bin/env python3
"""Production-server comparison matrix on the 48x48 stress arena.

Boots the standalone Forge 1.20.1-47.3.0 server in prod-test/ once per variant with the
appropriate mod set, spawns 1000 zombies + 50 Resistance-V villagers via the arena
datapack, warms up 160 ticks, samples /fasterentity perf 6x every 2.5s, and records status.

Variants:
  VANILLA        fasterentity jar present but all features toggled off (vanilla behaviour)
  FAST16         FasterEntity all optimizations, 16 worker threads
  RADIUM         Radium Reforged 0.12.3 (FasterEntity toggled off)
  WMB            Where's My Brain 1.2-SNAPSHOT default config (FasterEntity off)
  WMBfair        WMB with dab.enabled=false, regionalTPS.enabled=false (FasterEntity off)
  RADIUM+WMB     Radium + WMB default (FasterEntity off)
  FAST+RADIUM    FasterEntity ON + Radium
  FAST+WMB       FasterEntity ON + WMB default
  FAST+WMBfair   FasterEntity ON + WMB fair config
  ALL3           FasterEntity ON + Radium + WMB default
"""
import argparse
import json
import os
import shutil
import socket
import subprocess
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
from stress_48x48 import Rcon, parse_perf, parse_status, apply_mode, cleanup_entities, entity_count  # noqa: E402

PROD = BASE / "prod-test"
JAVA = "D:/programs/java/jdk-17/bin/java.exe"
ARGS = ["@user_jvm_args.txt", "@libraries/net/minecraftforge/forge/1.20.1-47.3.0/win_args.txt", "nogui"]

MODS = {
    "fasterentity": BASE / "build" / "libs" / "fasterentity-1.0.0.jar",
    "radium": BASE / "_test" / "_mods" / "radium-mc1.20.1-0.12.3+git.e2cf570.jar",
    "wmb": BASE / "_test" / "_mods" / "wmb-forge-1.2-SNAPSHOT.jar",
    "arch": BASE / "_test" / "_mods" / "architectury-9.2.14-forge.jar",
    "observer": BASE / "_test" / "_mods" / "fasterentity-observer-nomixin.jar",
}

WMB_DEFAULT_CFG = BASE / "_test" / "wmb_default.toml"
WMB_FAIR_CFG = BASE / "_test" / "wmb_fair.toml"

# label, fasterentity_on, radium, wmb_mode ('default'/'fair'/None), description
VARIANTS = [
    ("VANILLA", False, False, None, "vanilla (FasterEntity toggled off)"),
    ("FAST16", True, False, None, "FasterEntity 16 threads, all optimizations"),
    ("RADIUM", False, True, None, "Radium Reforged 0.12.3"),
    ("WMB", False, False, "default", "WMB 1.2 default (DAB + regionalTPS on)"),
    ("WMBfair", False, False, "fair", "WMB 1.2 with DAB+regionalTPS off (pathfinding throttle/cache only)"),
    ("RADIUM+WMB", False, True, "default", "Radium + WMB default"),
    ("FAST+RADIUM", True, True, None, "FasterEntity 16T + Radium"),
    ("FAST+WMB", True, False, "default", "FasterEntity 16T + WMB default"),
    ("FAST+WMBfair", True, False, "fair", "FasterEntity 16T + WMB fair"),
    ("ALL3", True, True, "default", "FasterEntity 16T + Radium + WMB default"),
    ("PURE_VANILLA", False, False, None, "PURE vanilla + observer jar (no FasterEntity mixins)"),
    ("PURE_RADIUM", False, True, None, "PURE Radium 0.12.3 (no FasterEntity mixins)"),
    ("PURE_WMB", False, False, "default", "PURE WMB default (no FasterEntity mixins)"),
    ("PURE_WMBfair", False, False, "fair", "PURE WMB fair (no FasterEntity mixins)"),
    ("PURE_RADIUM+WMB", False, True, "default", "PURE Radium + WMB default (no FasterEntity mixins)"),
]


def set_mods(radium, wmb_mode, observer=False):
    mods_dir = PROD / "mods"
    mods_dir.mkdir(parents=True, exist_ok=True)
    for old in mods_dir.glob("*.jar"):
        old.unlink()
    fa = MODS["observer"] if observer else MODS["fasterentity"]
    shutil.copy2(fa, mods_dir / fa.name)
    if radium:
        shutil.copy2(MODS["radium"], mods_dir / MODS["radium"].name)
    if wmb_mode:
        shutil.copy2(MODS["wmb"], mods_dir / MODS["wmb"].name)
        shutil.copy2(MODS["arch"], mods_dir / MODS["arch"].name)
        cfg = WMB_FAIR_CFG if wmb_mode == "fair" else WMB_DEFAULT_CFG
        (PROD / "config").mkdir(exist_ok=True)
        shutil.copy2(cfg, PROD / "config" / "wmb.toml")


def wait_ready(proc, log_path, timeout=150.0):
    deadline = time.monotonic() + timeout
    last_err = None
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            return False, f"server exited early rc={proc.returncode}"
        if log_path.exists():
            try:
                text = log_path.read_text(encoding="utf-8", errors="replace")
            except OSError:
                text = ""
            if "RCON running" in text and "Done (" in text:
                # try connecting
                for _ in range(20):
                    try:
                        rc = Rcon()
                        return True, rc
                    except Exception as e:  # noqa: BLE001
                        last_err = e
                        time.sleep(0.5)
        time.sleep(1.0)
    return False, f"timeout waiting for RCON ({last_err})"


def start_server(label):
    log_dir = PROD / "logs"
    log_dir.mkdir(exist_ok=True)
    log_path = log_dir / f"matrix_{label.replace('+', '_')}.log"
    log_f = open(log_path, "wb")
    proc = subprocess.Popen([JAVA] + ARGS, cwd=str(PROD), stdout=log_f, stderr=subprocess.STDOUT)
    ok, res = wait_ready(proc, log_path)
    return proc, log_f, log_path, ok, res


def stop_server(proc, rc):
    try:
        if rc is not None:
            rc.cmd("stop", timeout=30)
            rc.sock.close()
    except Exception:  # noqa: BLE001
        pass
    try:
        proc.wait(timeout=25)
    except subprocess.TimeoutExpired:
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()


def setup_world(rc):
    cmds = [
        "forceload add -64 -64 111 111",
        "gamerule doMobSpawning false",
        "gamerule doDaylightCycle false",
        "gamerule doWeatherCycle false",
        "gamerule randomTickSpeed 0",
        "gamerule maxEntityCramming 0",
        "gamerule doFireTick false",
        "gamerule mobGriefing false",
        "difficulty normal",
        "weather clear",
        "time set 18000",
        "function stress:build_arena",
    ]
    for c in cmds:
        rc.cmd(c)


def run_one_trial(rc, label, fasterentity_on, description, samples, interval, warmup_ticks=160):
    apply_mode(rc, "ON" if fasterentity_on else "OFF")
    rc.cmd("time set 18000")
    if not cleanup_entities(rc):
        print(f"  WARN [{label}]: old entities remain after kill", flush=True)
    rc.cmd("fasterentity stats reset")

    t0 = time.monotonic()
    resp = rc.cmd("function stress:spawn_all")
    spawn_wall = time.monotonic() - t0
    time.sleep(0.6)
    nz = entity_count(rc, "@e[type=zombie]")
    nv = entity_count(rc, "@e[type=villager]")
    print(f"  [{label}] spawn {spawn_wall:.2f}s -> zombies={nz} villagers={nv} resp={resp.strip()[:60]}", flush=True)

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
            print(f"  WARN [{label}]: warm-up timeout", flush=True)
            break
    print(f"  [{label}] warmup {perf['tick'] - start_tick} ticks in {time.monotonic() - warm_start:.1f}s; "
          f"mid perf avg={perf['avg']:.2f} p95={perf['p95']:.2f}", flush=True)

    mid_status = parse_status(rc.cmd("fasterentity status"))
    print(f"  [{label}] mid flags=[{mid_status.get('flags')}] pool={mid_status.get('poolThreads')} "
          f"active={mid_status.get('active')} inFlight={mid_status.get('inFlight')}", flush=True)

    samples_out = []
    for i in range(samples):
        time.sleep(interval)
        ts = time.monotonic()
        p = parse_perf(rc.cmd("fasterentity perf"))
        samples_out.append((ts, p))
        if p:
            print(f"    [{label}] s{i+1}: tick={p['tick']} avg={p['avg']:.2f} p50={p['p50']:.2f} "
                  f"p95={p['p95']:.2f} max={p['max']:.2f} ms", flush=True)

    end_status = parse_status(rc.cmd("fasterentity status"))
    nz_end = entity_count(rc, "@e[type=zombie]")
    nv_end = entity_count(rc, "@e[type=villager]")

    valid = [(t, p) for (t, p) in samples_out if p]
    wall = valid[-1][0] - valid[0][0] if len(valid) >= 2 else 0.0
    dtick = valid[-1][1]["tick"] - valid[0][1]["tick"] if len(valid) >= 2 else 0
    tps_wall = dtick / wall if wall > 0 else 0.0
    avg_mspt = sum(p["avg"] for _, p in valid) / len(valid)
    p50_mspt = sum(p["p50"] for _, p in valid) / len(valid)
    p95_mspt = sum(p["p95"] for _, p in valid) / len(valid)
    max_mspt = max(p["max"] for _, p in valid)

    rec = {
        "label": label, "description": description, "fasterentity_on": fasterentity_on,
        "avg": round(avg_mspt, 2), "p50": round(p50_mspt, 2), "p95": round(p95_mspt, 2),
        "max": round(max_mspt, 2), "real_tps": round(tps_wall, 2),
        "zombies": [nz, nz_end], "villagers": [nv, nv_end],
        "flags": end_status.get("flags"), "poolThreads": end_status.get("poolThreads"),
        "configured": end_status.get("configured"),
        "submitted": end_status.get("submitted"), "path": end_status.get("path"),
        "null": end_status.get("null"), "autoApplied": end_status.get("autoApplied"),
        "consumedExact": end_status.get("consumedExact"), "consumedStale": end_status.get("consumedStale"),
        "superseded": end_status.get("superseded"), "cancelled": end_status.get("cancelled"),
        "workerErrors": end_status.get("workerErrors"),
        "fallback": {k: end_status.get(k) for k in ("nonVanilla", "brainMob", "offThread", "radius", "border",
                                                    "sectionsFallback", "queueFallback", "otherFallback")},
        "avgSnapshot": end_status.get("avgSnapshot"), "avgCompute": end_status.get("avgCompute"),
        "maxCompute": end_status.get("maxCompute"), "avgSections": end_status.get("avgSections"),
        "samples": [{"t": round(t, 2), **p} for t, p in samples_out if p],
    }
    line = (
        f"{label:13s} | avg={avg_mspt:6.2f} ms p50={p50_mspt:6.2f} p95={p95_mspt:6.2f} max={max_mspt:6.2f} | "
        f"TPS={tps_wall:5.2f} | mobs {nz}->{nz_end}/{nv}->{nv_end} | flags[{end_status.get('flags')}] "
        f"pool={end_status.get('poolThreads')} | submitted={end_status.get('submitted')} path={end_status.get('path')} "
        f"null={end_status.get('null')} workerErrors={end_status.get('workerErrors')} "
        f"brainMob={end_status.get('brainMob')} otherFallback="
        f"{sum(int(end_status.get(k) or 0) for k in ('nonVanilla','offThread','radius','border','sectionsFallback','queueFallback','otherFallback'))} | "
        f"avgSnap={end_status.get('avgSnapshot')}us avgCompute={end_status.get('avgCompute')}us maxCompute={end_status.get('maxCompute')}us "
        f"sections={end_status.get('avgSections')} | {description}"
    )
    print("  RESULT: " + line, flush=True)
    return rec, line


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="", help="comma-separated labels to run (default: all)")
    ap.add_argument("--samples", type=int, default=6)
    ap.add_argument("--interval", type=float, default=2.5)
    ap.add_argument("--warmup", type=int, default=160)
    ap.add_argument("--out", default="_test/prod_matrix_results.jsonl")
    ap.add_argument("--lines", default="_test/prod_matrix_result.txt")
    args = ap.parse_args()

    only = {x.strip().upper() for x in args.only.split(",") if x.strip()}
    variants = [v for v in VARIANTS if (not only or v[0].upper() in only)]
    out_jsonl = BASE / args.out
    out_lines = BASE / args.lines

    for label, fa_on, radium, wmb_mode, desc in variants:
        print(f"\n######## VARIANT {label}: {desc} (fasterentity_on={fa_on}, radium={radium}, wmb={wmb_mode}) ########", flush=True)
        observer = label.startswith("PURE_")
        if observer:
            fa_on = False
        print(f"  [variant] {label}: observer={observer} fasterentity_on={fa_on} radium={radium} wmb={wmb_mode}", flush=True)
        set_mods(radium, wmb_mode, observer)
        proc, log_f, log_path, ok, res = start_server(label)
        if not ok:
            msg = f"{label:13s} | STARTUP FAILED: {res} | log={log_path}"
            print("  " + msg, flush=True)
            with open(out_lines, "a", encoding="utf-8") as f:
                f.write(msg + "\n")
            try:
                proc.terminate()
                proc.wait(timeout=8)
            except Exception:  # noqa: BLE001
                proc.kill()
            log_f.close()
            continue
        rc = res
        try:
            setup_world(rc)
            rec, line = run_one_trial(rc, label, fa_on, desc, args.samples, args.interval, args.warmup)
            with open(out_lines, "a", encoding="utf-8") as f:
                f.write(line + "\n")
            with open(out_jsonl, "a", encoding="utf-8") as f:
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")
        except Exception as e:  # noqa: BLE001
            msg = f"{label:13s} | TRIAL FAILED: {e!r} | log={log_path}"
            print("  " + msg, flush=True)
            with open(out_lines, "a", encoding="utf-8") as f:
                f.write(msg + "\n")
        finally:
            stop_server(proc, rc)
            log_f.close()
            gc = PROD / "logs" / "gc.log"
            if gc.exists():
                shutil.copy2(gc, PROD / "logs" / f"gc_{label.replace('+', '_')}.log")
            time.sleep(1.0)

    print("\n=== MATRIX RUN COMPLETE ===", flush=True)


if __name__ == "__main__":
    main()
