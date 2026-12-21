#!/usr/bin/env python3
"""Round 19 verification on prod-test server: startVerify + sensorVerify + path verify in Brain and All scenarios."""
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
import prod_matrix as pm  # noqa: E402
from stress_48x48 import parse_perf, parse_status, cleanup_entities, entity_count  # noqa: E402

JAR = BASE / "build" / "libs" / "fasterentity-1.1.0.jar"


def log(msg=""):
    print(msg, flush=True)


def scenario(rc, name, spawn_fn, wait_ticks=160):
    log(f"\n=== {name} ===")
    rc.cmd("fasterentity resetflags")
    rc.cmd("fasterentity toggle los 1")
    cleanup_entities(rc)
    rc.cmd("fasterentity stats reset")
    rc.cmd("time set 18000")
    t0 = time.monotonic()
    log("spawn: " + rc.cmd(f"function {spawn_fn}").strip()[:80])
    time.sleep(0.6)
    log("counts: zombies=%s villagers=%s" % (
        entity_count(rc, "@e[type=zombie]"), entity_count(rc, "@e[type=villager]")))
    first = parse_perf(rc.cmd("fasterentity perf"))
    start_tick = first["tick"] if first else 0
    p = first
    while True:
        time.sleep(1.0)
        p = parse_perf(rc.cmd("fasterentity perf"))
        if p and p["tick"] - start_tick >= wait_ticks:
            break
        if time.monotonic() - t0 > 180:
            log("WARN warmup timeout")
            break
    log(f"warmup +{p['tick'] - start_tick} ticks avg={p['avg']:.2f} p50={p['p50']:.2f} p95={p['p95']:.2f}")
    log("verify cmd: " + rc.cmd("fasterentity verify 50000").strip().replace("\n", " | ")[:200])
    for i in range(5):
        time.sleep(5)
        perf = parse_perf(rc.cmd("fasterentity perf"))
        st = parse_status(rc.cmd("fasterentity status"))
        log(f"  t+{5 * (i + 1)}s perf={perf} checked={st.get('checked')} mismatches={st.get('mismatches')} "
            f"submitted={st.get('submitted')} path={st.get('path')} submitted-null={st.get('null')} "
            f"workerErrors={st.get('workerErrors')} avgSections={st.get('avgSections')} "
            f"avgSnapshot={st.get('avgSnapshot')}")


def main():
    pm.MODS["fasterentity"] = JAR
    pm.set_mods(False, None)
    proc, log_f, log_path, ok, res = pm.start_server("ROUND19_VERIFY")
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
        log("arena: " + rc.cmd("function stress:build_arena").strip()[:100])
        scenario(rc, "BRAIN (1000 villagers + 50 zombies)", "stress:spawn_brain")
        scenario(rc, "ALL (1000 zombies + 50 villagers)", "stress:spawn_all")
        st = parse_status(rc.cmd("fasterentity status"))
        log(f"\nFINAL checked={st.get('checked')} mismatches={st.get('mismatches')} "
            f"flags=[{st.get('flags')}] workerErrors={st.get('workerErrors')}")
    finally:
        pm.stop_server(proc, rc)
        log_f.close()
        time.sleep(1.0)
    # scan server log for verification errors
    try:
        text = log_path.read_text(encoding="utf-8", errors="replace")
        bad = [ln for ln in text.splitlines() if "不一致" in ln or "ERROR" in ln or "Exception" in ln]
        log(f"error-like log lines: {len(bad)}")
        for ln in bad[:10]:
            log("  " + ln[:240])
    except OSError as e:
        log(f"WARN could not read server log: {e}")


if __name__ == "__main__":
    main()
