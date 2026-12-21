#!/usr/bin/env python3
"""Round 19 A/B: baseline jar (4d6b510) vs round-19 optimization jar on the Brain stress scenario (all ON)."""
import json
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
import prod_matrix as pm  # noqa: E402
from stress_48x48 import parse_perf, parse_status, cleanup_entities, entity_count  # noqa: E402

JARS = {
    "OLD": BASE / "_test" / "_mods" / "old_fasterentity.jar",
    "NEW": BASE / "_test" / "_mods" / "new_fasterentity.jar",
}
OUT = BASE / "_test" / "round19_ab_brain_results.jsonl"


def log(msg=""):
    print(msg, flush=True)


def run_one(jar_tag, trial):
    label = f"{jar_tag}_{trial}"
    pm.MODS["fasterentity"] = JARS[jar_tag]
    pm.set_mods(False, None)
    proc, log_f, log_path, ok, res = pm.start_server(f"R19AB_{label}")
    if not ok:
        log(f"STARTUP FAILED {label}: {res}")
        try:
            proc.terminate()
            proc.wait(timeout=8)
        except Exception:  # noqa: BLE001
            proc.kill()
        log_f.close()
        raise SystemExit(1)
    rc = res
    try:
        pm.setup_world(rc)
        rc.cmd("function stress:build_arena")
        rc.cmd("fasterentity resetflags")
        rc.cmd("fasterentity toggle los 1")
        cleanup_entities(rc)
        rc.cmd("fasterentity stats reset")
        rc.cmd("time set 18000")
        log(f"\n=== {label} spawn brain ===")
        log("  " + rc.cmd("function stress:spawn_brain").strip()[:80])
        time.sleep(0.6)
        nv = entity_count(rc, "@e[type=villager]")
        nz = entity_count(rc, "@e[type=zombie]")
        log(f"  counts villagers={nv} zombies={nz}")
        first = parse_perf(rc.cmd("fasterentity perf"))
        start_tick = first["tick"] if first else 0
        t0 = time.monotonic()
        p = first
        while True:
            time.sleep(1.0)
            p = parse_perf(rc.cmd("fasterentity perf"))
            if p and p["tick"] - start_tick >= 260:
                break
            if time.monotonic() - t0 > 180:
                log("  WARN warmup timeout")
                break
        log(f"  warmup +{p['tick'] - start_tick} ticks avg={p['avg']:.2f} p50={p['p50']:.2f}")
        samples = []
        for i in range(5):
            time.sleep(2.5)
            ts = time.monotonic()
            q = parse_perf(rc.cmd("fasterentity perf"))
            samples.append((ts, q))
            if q:
                log(f"    s{i+1}: avg={q['avg']:.2f} p50={q['p50']:.2f} p95={q['p95']:.2f} max={q['max']:.2f} tick={q['tick']}")
        st = parse_status(rc.cmd("fasterentity status"))
        valid = [(t, q) for t, q in samples if q]
        wall = valid[-1][0] - valid[0][0] if len(valid) >= 2 else 0.0
        dtick = valid[-1][1]["tick"] - valid[0][1]["tick"] if len(valid) >= 2 else 0
        rec = {
            "label": label, "jar": jar_tag,
            "avg": round(sum(q["avg"] for _, q in valid) / len(valid), 2),
            "p50": round(sum(q["p50"] for _, q in valid) / len(valid), 2),
            "p95": round(sum(q["p95"] for _, q in valid) / len(valid), 2),
            "tps": round(dtick / wall, 2) if wall > 0 else 0.0,
            "submitted": st.get("submitted"), "workerErrors": st.get("workerErrors"),
            "avgSnapshot": st.get("avgSnapshot"), "avgSections": st.get("avgSections"),
        }
        log("  RESULT " + json.dumps(rec, ensure_ascii=False))
        with open(OUT, "a", encoding="utf-8") as f:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
        return rec
    finally:
        pm.stop_server(proc, rc)
        log_f.close()
        time.sleep(1.0)


def main():
    if OUT.exists():
        OUT.unlink()
    recs = []
    for tag, trial in [("OLD", 1), ("NEW", 1), ("NEW", 2), ("OLD", 2)]:
        recs.append(run_one(tag, trial))
    log("\n=== SUMMARY BRAIN A/B ===")
    old = [r for r in recs if r["jar"] == "OLD"]
    new = [r for r in recs if r["jar"] == "NEW"]
    for r in recs:
        log(f"{r['label']}: avg={r['avg']} p50={r['p50']} p95={r['p95']} tps={r['tps']} snap={r['avgSnapshot']}us")
    if old and new:
        oa = sum(r["avg"] for r in old) / len(old)
        na = sum(r["avg"] for r in new) / len(new)
        log(f"OLD avg={oa:.2f} NEW avg={na:.2f} delta={na - oa:+.2f} ({(na - oa) / oa * 100:+.1f}%) speedup={oa / na:.2f}x")


if __name__ == "__main__":
    main()
