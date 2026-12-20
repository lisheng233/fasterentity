#!/usr/bin/env python3
"""Runtime verification for round 16: BlockGetter.clip air short-circuit.

Starts prod-test with the built jar, `-Dfasterentity.raycastVerify=true`, spawns the 1000-zombie
arena, lets it run ~20 s, reads `/fasterentity status` (raycast verify counters) and `/fasterentity perf`,
then scans the server log for mixin/overwrite errors and raycast verify mismatches.
"""
import re
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
import prod_matrix as pm  # noqa: E402
from stress_48x48 import parse_perf, parse_status, cleanup_entities, entity_count  # noqa: E402

JAR = BASE / "build" / "libs" / "fasterentity-1.1.0.jar"
PROP = "-Dfasterentity.raycastVerify=true"


def log(msg=""):
    print(msg, flush=True)


def main():
    pm.MODS["fasterentity"] = JAR
    pm.set_mods(False, None)
    args_path = pm.PROD / "user_jvm_args.txt"
    args = args_path.read_text(encoding="utf-8")
    if PROP not in args:
        args_path.write_text(args.rstrip("\n") + "\n" + PROP + "\n", encoding="utf-8")
    proc, log_f, log_path, ok, res = pm.start_server("ROUND16_VERIFY")
    if not ok:
        log(f"STARTUP FAILED: {res} | log={log_path}")
        try:
            proc.terminate(); proc.wait(timeout=8)
        except Exception:  # noqa: BLE001
            proc.kill()
        log_f.close()
        tail = log_path.read_text(encoding="utf-8", errors="replace").splitlines()[-40:]
        log("\n".join(tail))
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
        for i in range(4):
            time.sleep(5)
            p = parse_perf(rc.cmd("fasterentity perf"))
            log(f"  t+{5 * (i + 1)}s perf={p}")
        st = parse_status(rc.cmd("fasterentity status"))
        log(f"status: flags=[{st.get('flags')}]")
        log("raycast verify: " + str(st.get("raycastVerify", rc.cmd("fasterentity status"))))
        raw = rc.cmd("fasterentity status")
        for line in raw.splitlines():
            if "射线" in line or "开关:" in line:
                log("  " + line)
        log("toggle: " + rc.cmd("fasterentity toggle raycast false").strip())
        time.sleep(1.0)
        log("toggle back: " + rc.cmd("fasterentity toggle raycast true").strip())
        rc.cmd("fasterentity resetflags")
    finally:
        try:
            pm.stop_server(proc, rc)
        except Exception:  # noqa: BLE001
            pass
        log_f.close()
        time.sleep(1.0)
    text = log_path.read_text(encoding="utf-8", errors="replace")
    bad = [ln for ln in text.splitlines()
           if ("ERROR" in ln or "Exception" in ln or "Mixin" in ln or "校验不一致" in ln)
           and "mismatches=0" not in ln]
    log(f"error-like log lines: {len(bad)}")
    for ln in bad[:15]:
        log("  " + ln)
    checks = re.findall(r"射线检测校验中: checks=(\d+), mismatches=(\d+)", text)
    log(f"verify periodic summaries: {checks[-3:] if checks else 'none'}")
    log("VERIFY COMPLETE")


if __name__ == "__main__":
    main()
