#!/usr/bin/env python3
"""Live toggle A/B in one ongoing huizai sect fight (same world/entities, alternating FasterEntity ON/OFF).

Restores base world once, starts server, summons horde, warms 160 ticks, then alternates modes
every phase (1 s settle + 4 samples x 2.5 s) in ABBA-ish order so fight evolution is shared.
"""
import re
import subprocess
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
TEST = BASE / "_test"
sys.path.insert(0, str(TEST))
import hy_paired_trials as hpt  # noqa: E402

OUT_TXT = TEST / "hy_live_toggle_result.txt"
OUT_JSONL = TEST / "hy_live_toggle_results.jsonl"


def phase(rc, label, on, samples=4, interval=2.5, settle=1.0):
    hpt.apply_mode(rc, on)
    rc.cmd("fasterentity stats reset")
    time.sleep(settle)
    out = []
    for i in range(samples):
        time.sleep(interval)
        ts = time.monotonic()
        p = hpt.parse_perf(rc.cmd("fasterentity perf"))
        out.append((ts, p))
        if p:
            print(f"    {label} s{i+1}: tick={p['tick']} avg={p['avg']:.2f} p50={p['p50']:.2f} "
                  f"p95={p['p95']:.2f} max={p['max']:.2f}", flush=True)
    valid = [(t, p) for t, p in out if p]
    wall = valid[-1][0] - valid[0][0] if len(valid) >= 2 else 0
    dtick = valid[-1][1]["tick"] - valid[0][1]["tick"] if len(valid) >= 2 else 0
    tps = dtick / wall if wall > 0 else 0.0
    avg = sum(p["avg"] for _, p in valid) / len(valid)
    p50 = sum(p["p50"] for _, p in valid) / len(valid)
    p95 = sum(p["p95"] for _, p in valid) / len(valid)
    mx = max(p["max"] for _, p in valid)
    counts = {"xiesui": hpt.count(rc, "yvanchuhuizai:xiesui"), "huiwang": hpt.count(rc, "yvanchuhuizai:huiwang"),
              "node": hpt.count(rc, "yvanchuhuizai:huizai_node"),
              "cultivator": hpt.count(rc, "diguoshidai:zhengdao_xiushi")}
    st = hpt.parse_status(rc.cmd("fasterentity status"))
    rec = {"label": label, "fasterentity_on": on, "avg": round(avg, 2), "p50": round(p50, 2),
           "p95": round(p95, 2), "max": round(mx, 2), "real_tps": round(tps, 2), "counts": counts,
           "flags": st.get("flags"), "submitted": st.get("submitted"),
           "samples": [{"t": round(t, 2), **p} for t, p in valid]}
    line = (f"{label:6s} ON={int(on)} | avg={avg:6.2f} ms p50={p50:6.2f} p95={p95:6.2f} max={mx:6.2f} | "
            f"TPS={tps:5.2f} | counts={counts} | submitted={st.get('submitted')} flags_ok="
            f"{'=true' in (st.get('flags') or '')}")
    print("  RESULT:", line, flush=True)
    with open(OUT_TXT, "a", encoding="utf-8") as f:
        f.write(line + "\n")
    with open(OUT_JSONL, "a", encoding="utf-8") as f:
        import json
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    return rec


def main():
    for p in (OUT_TXT, OUT_JSONL):
        if p.exists():
            p.unlink()
    with open(OUT_TXT, "w", encoding="utf-8") as f:
        f.write(f"# huizai sect live toggle A/B — {time.strftime('%Y-%m-%d %H:%M:%S')}\n")
        f.write("# one ongoing fight; phases: ON, OFF, OFF, ON, ON, OFF; 1 s settle + 4 x 2.5 s samples\n")
    hpt.restore_world()
    log_file = hpt.SRV / "logs" / "live_toggle.log"
    log_f = open(log_file, "wb")
    proc = subprocess.Popen(hpt.ARGS, cwd=str(hpt.SRV), stdout=log_f, stderr=subprocess.STDOUT)
    rc = hpt.wait_ready(proc, log_file, 120)
    if not rc:
        proc.kill(); log_f.close(); raise SystemExit("startup failed")
    try:
        hpt.apply_mode(rc, True)
        rc.cmd("fasterentity stats reset")
        rc.cmd("time set 18000"); rc.cmd("weather clear")
        # 创意观察者站在院中：被邪祟/大阵忽略，但让 yvanchupatch 的按距离 AI 降频按“玩家在场”生效
        rc.cmd("efp spawn observer 0 -60 40")
        rc.cmd("efp gamemode observer creative")
        print("observer:", rc.cmd("efp info observer").strip().replace("\n", " | ")[:180], flush=True)
        print("summon:", rc.cmd("function hy:summon_horde").strip()[:80], flush=True)
        time.sleep(0.8)
        first = hpt.parse_perf(rc.cmd("fasterentity perf"))
        start_tick = first["tick"] if first else 0
        t0 = time.monotonic()
        while True:
            time.sleep(1.0)
            perf = hpt.parse_perf(rc.cmd("fasterentity perf"))
            if perf and perf["tick"] - start_tick >= 160:
                break
            if time.monotonic() - t0 > 60:
                print("warn warmup timeout", flush=True); break
        print(f"warmup done at tick {perf['tick']} avg={perf['avg']:.2f}", flush=True)
        recs = []
        seq = [("ON_1", True), ("OFF_1", False), ("OFF_2", False), ("ON_2", True),
               ("ON_3", True), ("OFF_3", False)]
        for label, on in seq:
            recs.append(phase(rc, label, on))
        ons = [r for r in recs if r["fasterentity_on"] and r["submitted"] is not None]
        offs = [r for r in recs if not r["fasterentity_on"]]
        on_avg = sum(r["avg"] for r in ons) / len(ons)
        off_avg = sum(r["avg"] for r in offs) / len(offs)
        on_p95 = sum(r["p95"] for r in ons) / len(ons)
        off_p95 = sum(r["p95"] for r in offs) / len(offs)
        lines = [
            f"ON  ({len(ons)}): avg={on_avg:.2f} ms p95={on_p95:.2f} | runs={[r['avg'] for r in ons]}",
            f"OFF ({len(offs)}): avg={off_avg:.2f} ms p95={off_p95:.2f} | runs={[r['avg'] for r in offs]}",
            f"delta(ON-OFF): {on_avg-off_avg:+.2f} ms/tick ({(on_avg-off_avg)/off_avg*100:+.1f}%) | "
            f"speedup OFF/ON: {off_avg/on_avg:.2f}x | p95 change: {(on_p95-off_p95)/off_p95*100:+.1f}%",
        ]
        for line in lines:
            print(line, flush=True)
        with open(OUT_TXT, "a", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")
    finally:
        rc.close()
        try:
            proc.kill(); proc.wait(timeout=10)
        except Exception:
            pass
        log_f.close()


if __name__ == "__main__":
    main()
