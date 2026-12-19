#!/usr/bin/env python3
"""Capture spark profiles (ON and OFF) for the huizai sect scenario from fresh base world."""
import shutil
import subprocess
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
TEST = BASE / "_test"
sys.path.insert(0, str(TEST))
import hy_paired_trials as hpt  # noqa: E402

PROFILE_OUT = TEST / "hy_profiles"
PROFILE_OUT.mkdir(exist_ok=True)


def newest_profile(after):
    cands = []
    for root in [hpt.SRV, hpt.SRV / "config" / "spark", hpt.SRV / "spark", hpt.SRV / "logs"]:
        if not root.exists():
            continue
        for p in root.rglob("*.sparkprofile"):
            if p.stat().st_mtime >= after - 1:
                cands.append(p)
    cands.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    return cands[0] if cands else None


def capture(label, fa_on, seconds=25):
    hpt.restore_world()
    log_file = hpt.SRV / "logs" / f"spark_{label}.log"
    log_f = open(log_file, "wb")
    proc = subprocess.Popen(hpt.ARGS, cwd=str(hpt.SRV), stdout=log_f, stderr=subprocess.STDOUT)
    rc = hpt.wait_ready(proc, log_file, 120)
    if not rc:
        proc.kill(); log_f.close(); raise RuntimeError("startup failed")
    print(f"\n=== spark [{label}] ===", flush=True)
    try:
        hpt.apply_mode(rc, fa_on)
        rc.cmd("fasterentity stats reset")
        rc.cmd("time set 18000"); rc.cmd("weather clear")
        print("summon:", rc.cmd("function hy:summon_horde").strip()[:80], flush=True)
        time.sleep(0.8)
        first = hpt.parse_perf(rc.cmd("fasterentity perf"))
        start_tick = first["tick"] if first else 0
        t0 = time.monotonic()
        while True:
            time.sleep(1.0)
            perf = hpt.parse_perf(rc.cmd("fasterentity perf"))
            if perf and perf["tick"] - start_tick >= 120:
                break
            if time.monotonic() - t0 > 40:
                break
        print("warmup done, starting spark", flush=True)
        t_start = time.time()
        print("spark start:", rc.cmd("spark profiler start --interval 5 --thread *").strip().replace("\n", " | ")[:200], flush=True)
        # sample perf during profile
        for i in range(max(1, seconds // 5)):
            time.sleep(5)
            p = hpt.parse_perf(rc.cmd("fasterentity perf"))
            print(f"  t+{5*(i+1)}s perf: {p}", flush=True)
        print("spark stop:", rc.cmd("spark profiler stop --save-to-file").strip().replace("\n", " | ")[:300], flush=True)
        time.sleep(2)
        # give spark time to write file
        prof = None
        for _ in range(15):
            prof = newest_profile(t_start)
            if prof:
                break
            time.sleep(1)
        if prof:
            dst = PROFILE_OUT / f"hy_{label}.sparkprofile"
            shutil.copy2(prof, dst)
            print("saved profile:", dst, "from", prof, flush=True)
        else:
            print("no profile file found!", flush=True)
        st = hpt.parse_status(rc.cmd("fasterentity status"))
        print("status:", {k: st.get(k) for k in ("submitted", "workerErrors", "brainMob", "flags")}, flush=True)
    finally:
        rc.close()
        try:
            proc.kill(); proc.wait(timeout=10)
        except Exception:
            pass
        log_f.close()
        time.sleep(1.0)


if __name__ == "__main__":
    for label, on in [("ON", True), ("OFF", False)]:
        if len(sys.argv) > 1 and label not in sys.argv[1].split(","):
            continue
        capture(label, on, 25)
