#!/usr/bin/env python3
"""v1.1.0+ (round18) clean full OFF/ON paired A/B on the standalone Forge production server.

Same JVM per scenario, interleaved ABBA OFF -> ON -> ON -> OFF -> OFF -> ON, 260-tick warmup,
5 samples x 2.5 s per trial.  OFF toggles every FasterEntity optimization flag off
(async, brainMoveTo, brainBehaviors, goal, brain, data, lookup, broadphase, chunk, blockcache,
collision, raycast, fluid, ladder, tracking; los=1); ON = /fasterentity resetflags.

Scenarios (optional argv[1] = ALL | BRAIN; default both):
  ALL    stress:spawn_all    1000 zombies + 50 Resistance-V villagers (48x48 original arena)
  BRAIN  stress:spawn_brain  1000 Resistance-V villagers + 50 zombies (Brain-heavy arena)
"""
import json
import re
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
import prod_matrix as pm  # noqa: E402
from stress_48x48 import parse_perf, parse_status, cleanup_entities, entity_count  # noqa: E402

JAR = BASE / "build" / "libs" / "fasterentity-1.1.0.jar"
OUT_TXT = BASE / "_test" / "round18_paired_result.txt"
OUT_JSONL = BASE / "_test" / "round18_paired_results.jsonl"

OFF_TOGGLES = ["async", "brainMoveTo", "brainBehaviors", "goal", "brain", "data", "lookup", "broadphase",
               "chunk", "blockcache", "collision", "raycast", "fluid", "ladder", "tracking"]


def log(msg=""):
    print(msg, flush=True)


def apply_mode_full(rc, fa_on):
    rc.cmd("fasterentity resetflags")
    rc.cmd("fasterentity toggle los 1")
    if not fa_on:
        for flag in OFF_TOGGLES:
            rc.cmd(f"fasterentity toggle {flag} false")


def check_flags(flags, fa_on):
    if not flags:
        return False, "no flags parsed"
    bools = {k: v for k, v in re.findall(r"(\w+)=(true|false)", flags)}
    m = re.search(r"los=(\d+)", flags)
    los = m.group(1) if m else None
    expected = {k: ("true" if fa_on else "false") for k in
                ["async", "goal", "brain", "brainMoveTo", "brainBehaviors", "data", "lookup", "broadphase",
                 "chunk", "blockcache", "collision", "raycast", "fluid", "ladder", "tracking"]}
    bad = {k: (v, bools.get(k)) for k, v in expected.items() if bools.get(k) != v}
    if los != "1":
        bad["los"] = ("1", los)
    return (not bad), ("mismatch: " + repr(bad) if bad else "ok")


def run_trial(rc, scenario, tag, fa_on, desc, spawn_fn, expect_z, expect_v, samples, interval, warmup_ticks):
    label = f"{scenario}_{tag}"
    log(f"\n=== [{label}] {desc} (fasterentity_on={fa_on}) ===")
    apply_mode_full(rc, fa_on)
    rc.cmd("time set 18000")
    if not cleanup_entities(rc):
        log(f"  WARN [{label}]: old entities remain after kill")
    rc.cmd("fasterentity stats reset")

    t0 = time.monotonic()
    resp = rc.cmd(f"function {spawn_fn}")
    spawn_wall = time.monotonic() - t0
    time.sleep(0.6)
    nz = entity_count(rc, "@e[type=zombie]")
    nv = entity_count(rc, "@e[type=villager]")
    log(f"  [{label}] spawn {spawn_wall:.2f}s -> zombies={nz} villagers={nv} resp={resp.strip()[:80]!r}")
    if nz != expect_z or nv != expect_v:
        log(f"  WARN [{label}]: expected zombies={expect_z} villagers={expect_v}")

    first = parse_perf(rc.cmd("fasterentity perf"))
    start_tick = first["tick"] if first else 0
    warm_start = time.monotonic()
    perf = first
    while True:
        time.sleep(1.0)
        perf = parse_perf(rc.cmd("fasterentity perf"))
        if perf and perf["tick"] - start_tick >= warmup_ticks:
            break
        if time.monotonic() - warm_start > 180.0:
            log(f"  WARN [{label}]: warm-up timeout")
            break
    log(f"  [{label}] warmup {perf['tick'] - start_tick} ticks in {time.monotonic() - warm_start:.1f}s; "
        f"mid perf avg={perf['avg']:.2f} p95={perf['p95']:.2f}")

    mid_status = parse_status(rc.cmd("fasterentity status"))
    ok_flags, flags_msg = check_flags(mid_status.get("flags"), fa_on)
    log(f"  [{label}] mid flags=[{mid_status.get('flags')}] ({flags_msg}) pool={mid_status.get('poolThreads')} "
        f"configured={mid_status.get('configured')} active={mid_status.get('active')} inFlight={mid_status.get('inFlight')}")
    if not ok_flags:
        log(f"  WARN [{label}]: flag check failed: {flags_msg}")

    samples_out = []
    for i in range(samples):
        time.sleep(interval)
        ts = time.monotonic()
        p = parse_perf(rc.cmd("fasterentity perf"))
        samples_out.append((ts, p))
        if p:
            log(f"    [{label}] s{i+1}: tick={p['tick']} avg={p['avg']:.2f} p50={p['p50']:.2f} "
                f"p95={p['p95']:.2f} max={p['max']:.2f} ms")

    end_status = parse_status(rc.cmd("fasterentity status"))
    nz_end = entity_count(rc, "@e[type=zombie]")
    nv_end = entity_count(rc, "@e[type=villager]")

    valid = [(t, p) for (t, p) in samples_out if p]
    wall = valid[-1][0] - valid[0][0] if len(valid) >= 2 else 0.0
    dtick = valid[-1][1]["tick"] - valid[0][1]["tick"] if len(valid) >= 2 else 0
    tps_wall = dtick / wall if wall > 0 else 0.0
    avg_mspt = sum(p["avg"] for _, p in valid) / len(valid) if valid else 0.0
    p50_mspt = sum(p["p50"] for _, p in valid) / len(valid) if valid else 0.0
    p95_mspt = sum(p["p95"] for _, p in valid) / len(valid) if valid else 0.0
    max_mspt = max((p["max"] for _, p in valid), default=0.0)

    rec = {
        "scenario": scenario, "label": label, "tag": tag, "description": desc, "fasterentity_on": fa_on,
        "spawn": spawn_fn, "flags_ok": ok_flags, "flags_msg": flags_msg,
        "avg": round(avg_mspt, 2), "p50": round(p50_mspt, 2), "p95": round(p95_mspt, 2),
        "max": round(max_mspt, 2), "real_tps": round(tps_wall, 2),
        "zombies": [nz, nz_end], "villagers": [nv, nv_end],
        "flags": end_status.get("flags"), "poolThreads": end_status.get("poolThreads"),
        "configured": end_status.get("configured"),
        "submitted": end_status.get("submitted"), "path": end_status.get("path"),
        "null": end_status.get("null"), "autoApplied": end_status.get("autoApplied"),
        "consumedExact": end_status.get("consumedExact"), "consumedStale": end_status.get("consumedStale"),
        "superseded": end_status.get("superseded"), "cancelled": end_status.get("cancelled"),
        "workerErrors": end_status.get("workerErrors"), "brainMob": end_status.get("brainMob"),
        "avgSnapshot": end_status.get("avgSnapshot"), "avgCompute": end_status.get("avgCompute"),
        "maxCompute": end_status.get("maxCompute"), "avgSections": end_status.get("avgSections"),
        "samples": [{"t": round(t, 2), **p} for t, p in samples_out if p],
    }
    line = (
        f"{label:13s} | avg={avg_mspt:6.2f} ms p50={p50_mspt:6.2f} p95={p95_mspt:6.2f} max={max_mspt:6.2f} | "
        f"TPS={tps_wall:5.2f} | mobs z={nz}->{nz_end} v={nv}->{nv_end} | flags_ok={ok_flags} | "
        f"flags[{end_status.get('flags')}] pool={end_status.get('poolThreads')} configured={end_status.get('configured')} | "
        f"submitted={end_status.get('submitted')} path={end_status.get('path')} null={end_status.get('null')} "
        f"workerErrors={end_status.get('workerErrors')} brainMob={end_status.get('brainMob')} | "
        f"avgSnap={end_status.get('avgSnapshot')}us avgCompute={end_status.get('avgCompute')}us "
        f"sections={end_status.get('avgSections')} | {desc}"
    )
    log("  RESULT: " + line)
    with open(OUT_TXT, "a", encoding="utf-8") as f:
        f.write(line + "\n")
    with open(OUT_JSONL, "a", encoding="utf-8") as f:
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    return rec


def prewarm(rc, scenario, tag, fa_on, spawn_fn, expect_z, expect_v, warmup_ticks):
    """Spawn the scenario, run warm-up ticks, then discard; not a measured trial."""
    label = f"{scenario}_{tag}"
    log(f"\n=== [{label}] prewarm (fasterentity_on={fa_on}) ===")
    apply_mode_full(rc, fa_on)
    rc.cmd("time set 18000")
    if not cleanup_entities(rc):
        log(f"  WARN [{label}]: old entities remain after kill")
    rc.cmd("fasterentity stats reset")
    rc.cmd(f"function {spawn_fn}")
    time.sleep(0.6)
    nz = entity_count(rc, "@e[type=zombie]")
    nv = entity_count(rc, "@e[type=villager]")
    first = parse_perf(rc.cmd("fasterentity perf"))
    start_tick = first["tick"] if first else 0
    warm_start = time.monotonic()
    perf = first
    while True:
        time.sleep(1.0)
        perf = parse_perf(rc.cmd("fasterentity perf"))
        if perf and perf["tick"] - start_tick >= warmup_ticks:
            break
        if time.monotonic() - warm_start > 180.0:
            log(f"  WARN [{label}]: prewarm timeout")
            break
    log(f"  [{label}] zombies={nz} villagers={nv} warmup {perf['tick'] - start_tick} ticks in "
        f"{time.monotonic() - warm_start:.1f}s; perf avg={perf['avg']:.2f} p95={perf['p95']:.2f}")


def summarize(scenario, recs):
    on = [r for r in recs if r["fasterentity_on"]]
    off = [r for r in recs if not r["fasterentity_on"]]
    by_tag = {r["tag"]: r for r in recs}
    lines = [f"\n=== SUMMARY {scenario} ({len(on)} ON / {len(off)} OFF trials) ==="]
    pair_lines = []
    for idx in ("1", "2", "3"):
        o = by_tag.get(f"OFF_{idx}")
        n = by_tag.get(f"ON_{idx}")
        if o and n:
            d = n["avg"] - o["avg"]
            pair_lines.append(
                f"pair {idx}: OFF={o['avg']:6.2f} ON={n['avg']:6.2f} | delta={d:+6.2f} ms ({d / o['avg'] * 100.0:+.1f}%) "
                f"| speedup={o['avg'] / n['avg']:.2f}x | p95 OFF={o['p95']:.2f} ON={n['p95']:.2f}")
    if on and off:
        on_avg = sum(r["avg"] for r in on) / len(on)
        off_avg = sum(r["avg"] for r in off) / len(off)
        on_p50 = sum(r["p50"] for r in on) / len(on)
        off_p50 = sum(r["p50"] for r in off) / len(off)
        on_p95 = sum(r["p95"] for r in on) / len(on)
        off_p95 = sum(r["p95"] for r in off) / len(off)
        lines.extend(pair_lines)
        lines.append(f"ON  ({len(on)}): avg={on_avg:.2f} ms p50={on_p50:.2f} p95={on_p95:.2f} | runs={[r['avg'] for r in on]}")
        lines.append(f"OFF ({len(off)}): avg={off_avg:.2f} ms p50={off_p50:.2f} p95={off_p95:.2f} | runs={[r['avg'] for r in off]}")
        lines.append(f"delta(ON-OFF): {on_avg - off_avg:+.2f} ms/tick ({(on_avg - off_avg) / off_avg * 100.0:+.1f}%)")
        lines.append(f"speedup OFF/ON: {off_avg / on_avg:.2f}x | p95 reduction: {(on_p95 - off_p95) / off_p95 * 100.0:+.1f}%")
        if pair_lines:
            deltas = [(by_tag[f"ON_{i}"]["avg"] - by_tag[f"OFF_{i}"]["avg"]) / by_tag[f"OFF_{i}"]["avg"] * 100.0 for i in ("1", "2", "3")]
            lines.append(f"pairwise delta%: {[round(x, 1) for x in deltas]} | pair-mean delta={sum(deltas) / len(deltas):+.1f}%")
    for line in lines:
        log(line)
    with open(OUT_TXT, "a", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    return lines


def main():
    if not JAR.exists():
        raise SystemExit(f"missing jar: {JAR}")
    want = sys.argv[1].upper() if len(sys.argv) > 1 else "BOTH"
    if not OUT_TXT.exists():
        with open(OUT_TXT, "w", encoding="utf-8") as f:
            f.write(f"# FasterEntity round18 full OFF/ON paired A/B — {time.strftime('%Y-%m-%d %H:%M:%S')}\n")
            f.write("# OFF = all optimization flags false (incl. brainBehaviors, raycast), los=1; ON = resetflags (config: threads=16, all on, maxRadius=64)\n")
            f.write("# per scenario: OFF_PRE + ON_PRE prewarm (discarded), then 3 pairs in ABBA order OFF_1,ON_1,ON_2,OFF_2,OFF_3,ON_3; 260-tick warmup, 5 samples x 2.5s per trial\n")

    pm.MODS["fasterentity"] = JAR
    pm.set_mods(False, None)
    log(f"starting production server with mods: {[p.name for p in (pm.PROD / 'mods').glob('*.jar')]}")
    proc, log_f, log_path, ok, res = pm.start_server(f"PAIR_R18_{want}")
    if not ok:
        log(f"STARTUP FAILED: {res} | log={log_path}")
        try:
            proc.terminate()
            proc.wait(timeout=8)
        except Exception:  # noqa: BLE001
            proc.kill()
        log_f.close()
        raise SystemExit(1)
    rc = res
    results = []
    try:
        log("datapack list: " + rc.cmd("datapack list").replace("\n", " | ")[:500])
        pm.setup_world(rc)
        chk = rc.cmd("function stress:build_arena")
        log("arena build resp: " + chk.strip()[:120])
        if "unknown" in chk.lower() or "unable" in chk.lower() or "error" in chk.lower():
            log("trying datapack enable file/stress ...")
            log(rc.cmd('datapack enable "file/stress"').strip()[:200])
            pm.setup_world(rc)
        st = parse_status(rc.cmd("fasterentity status"))
        log(f"initial flags=[{st.get('flags')}] configured={st.get('configured')} pool={st.get('poolThreads')}")

        scenarios = [
            ("ALL", "stress:spawn_all", 1000, 50),
            ("BRAIN", "stress:spawn_brain", 50, 1000),
        ]
        for scenario, spawn_fn, ez, ev in scenarios:
            if want not in ("BOTH", scenario):
                continue
            recs = []
            prewarm(rc, scenario, "OFF_PRE", False, spawn_fn, ez, ev, 260)
            prewarm(rc, scenario, "ON_PRE", True, spawn_fn, ez, ev, 260)
            for tag, fa_on in [("OFF_1", False), ("ON_1", True), ("ON_2", True),
                               ("OFF_2", False), ("OFF_3", False), ("ON_3", True)]:
                desc = ("round18 all optimizations OFF (vanilla behaviour)" if not fa_on
                        else "round18 all optimizations ON, 16 threads")
                rec = run_trial(rc, scenario, tag, fa_on, desc, spawn_fn, ez, ev, 5, 2.5, 260)
                recs.append(rec)
            results.extend(recs)
            summarize(scenario, recs)
        log(f"\n=== PAIRED round18 ({want}) COMPLETE ===")
    except Exception as e:  # noqa: BLE001
        log(f"TRIAL FAILED: {e!r} | log={log_path}")
        raise
    finally:
        pm.stop_server(proc, rc)
        log_f.close()
        time.sleep(1.0)


if __name__ == "__main__":
    main()
