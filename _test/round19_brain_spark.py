#!/usr/bin/env python3
"""Capture a 25 s spark profile of the Brain-heavy stress arena (1000 villagers + 50 zombies), all ON."""
import shutil
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
import prod_matrix as pm  # noqa: E402
from stress_48x48 import parse_perf, parse_status, cleanup_entities, entity_count  # noqa: E402

JAR = BASE / "build" / "libs" / "fasterentity-1.1.0.jar"
SPARK = Path(r"D:/programs/mc/.minecraft/versions/The Immortal Path Of Yvanchu 1.20.1-1.0pre/mods/spark-1.10.53-forge.jar")
OUT = Path(sys.argv[1]) if len(sys.argv) > 1 else BASE / "_test" / "round19_brain_ON.sparkprofile"


def log(msg=""):
    print(msg, flush=True)


def main():
    pm.MODS["fasterentity"] = JAR
    pm.set_mods(False, None)
    if SPARK.exists():
        shutil.copy2(SPARK, pm.PROD / "mods" / SPARK.name)
    else:
        log(f"WARN: spark jar not found at {SPARK}; trying already-present jar in prod-test/mods")
    spark_cfg = pm.PROD / "config" / "spark"
    spark_cfg.mkdir(parents=True, exist_ok=True)
    (spark_cfg / "config.json").write_text(
        '{\n  "_header": "spark configuration file",\n  "backgroundProfiler": false\n}\n', encoding="utf-8")
    proc, log_f, log_path, ok, res = pm.start_server("ROUND19_SPARK")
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
    try:
        pm.setup_world(rc)
        chk = rc.cmd("function stress:build_arena")
        log("arena resp: " + chk.strip()[:120])
        rc.cmd("fasterentity resetflags")
        rc.cmd("fasterentity toggle los 1")
        rc.cmd("fasterentity stats reset")
        cleanup_entities(rc)
        rc.cmd("time set 18000")
        log("spawn: " + rc.cmd("function stress:spawn_brain").strip()[:80])
        time.sleep(0.6)
        log("counts: villagers=%s zombies=%s" % (
            entity_count(rc, "@e[type=villager]"), entity_count(rc, "@e[type=zombie]")))
        first = parse_perf(rc.cmd("fasterentity perf"))
        start_tick = first["tick"] if first else 0
        t0 = time.monotonic()
        p = first
        while True:
            time.sleep(1.0)
            p = parse_perf(rc.cmd("fasterentity perf"))
            if p and p["tick"] - start_tick >= 260:
                break
            if time.monotonic() - t0 > 150:
                log("WARN warmup timeout")
                break
        log(f"warmup done +{p['tick'] - start_tick} ticks avg={p['avg']:.2f} p50={p['p50']:.2f} p95={p['p95']:.2f}")
        st = parse_status(rc.cmd("fasterentity status"))
        log(f"flags=[{st.get('flags')}] pool={st.get('poolThreads')}")
        rc.cmd("fasterentity stats reset")
        t_start = time.time()
        log("spark start: " + rc.cmd("spark profiler start --interval 5 --thread *").strip().replace("\n", " | ")[:200])
        for i in range(5):
            time.sleep(5)
            p = parse_perf(rc.cmd("fasterentity perf"))
            log(f"  t+{5 * (i + 1)}s perf={p}")
        log("spark stop: " + rc.cmd("spark profiler stop --save-to-file").strip().replace("\n", " | ")[:300])
        time.sleep(2)
        prof = None
        for root in [pm.PROD / "config" / "spark", pm.PROD / "spark", pm.PROD / "logs"]:
            if root.exists():
                for cand in root.rglob("*.sparkprofile"):
                    if cand.stat().st_mtime >= t_start - 1:
                        if prof is None or cand.stat().st_mtime > prof.stat().st_mtime:
                            prof = cand
        if prof:
            shutil.copy2(prof, OUT)
            log("saved profile: " + str(OUT))
        else:
            log("no profile found")
        st = parse_status(rc.cmd("fasterentity status"))
        log(f"status submitted={st.get('submitted')} path={st.get('path')} workerErrors={st.get('workerErrors')} "
            f"brainMob={st.get('brainMob')} brainBusy={st.get('brainBusy')} "
            f"acquirePoi={st.get('brainAcquirePoiAsync')} yieldJobSite={st.get('brainYieldJobSiteAsync')}")
    finally:
        pm.stop_server(proc, rc)
        log_f.close()
        time.sleep(1.0)


if __name__ == "__main__":
    main()
