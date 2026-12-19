#!/usr/bin/env python3
"""Runtime verification for round 8: broadphase bucket-state queries with -Dfasterentity.bpVerify=true.

Starts prod-test with the built jar only, spawns the 1000-zombie arena, lets it run ~30 s,
then scans the server log for broadphase verification summaries / mismatches.
"""
import re
import shutil
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
import prod_matrix as pm  # noqa: E402
from stress_48x48 import parse_perf, parse_status, cleanup_entities, entity_count  # noqa: E402

JAR = BASE / "build" / "libs" / "fasterentity-1.1.0.jar"
PROP = "-Dfasterentity.bpVerify=true"


def log(msg=""):
    print(msg, flush=True)


def main():
    pm.MODS["fasterentity"] = JAR
    pm.set_mods(False, None)
    args_path = pm.PROD / "user_jvm_args.txt"
    args = args_path.read_text(encoding="utf-8")
    if PROP not in args:
        args_path.write_text(args.rstrip("\n") + "\n" + PROP + "\n", encoding="utf-8")
    proc, log_f, log_path, ok, res = pm.start_server("ROUND8_VERIFY")
    if not ok:
        log(f"STARTUP FAILED: {res} | log={log_path}")
        try:
            proc.terminate(); proc.wait(timeout=8)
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
        rc.cmd("time set 18000")
        log("spawn: " + rc.cmd("function stress:spawn_all").strip()[:80])
        time.sleep(0.5)
        log("counts: %s zombies, %s villagers" % (
            entity_count(rc, "@e[type=zombie]"), entity_count(rc, "@e[type=villager]")))
        for i in range(6):
            time.sleep(5)
            p = parse_perf(rc.cmd("fasterentity perf"))
            log(f"  t+{5 * (i + 1)}s perf={p}")
        st = parse_status(rc.cmd("fasterentity status"))
        log(f"status: flags=[{st.get('flags')}] submitted={st.get('submitted')} path={st.get('path')} "
            f"workerErrors={st.get('workerErrors')} zombies={entity_count(rc, '@e[type=zombie]')} "
            f"villagers={entity_count(rc, '@e[type=villager]')}")
    finally:
        pm.stop_server(proc, rc)
        log_f.close()
        time.sleep(1.0)
    text = log_path.read_text(encoding="utf-8", errors="replace")
    checks = re.findall(r"checks=(\d+), mismatches=(\d+)", text)
    bad = [ln for ln in text.splitlines() if "mismatch" in ln.lower() and "mismatches=0" not in ln]
    log(f"verify summaries: {checks[-3:] if checks else 'none'}")
    log(f"mismatch lines: {len(bad)}")
    for ln in bad[:5]:
        log("  " + ln)
    log("VERIFY COMPLETE")


if __name__ == "__main__":
    main()
