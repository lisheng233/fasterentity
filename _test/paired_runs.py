#!/usr/bin/env python3
"""Paired within-launch A/B: FasterEntity OFF vs ON, without and with Radium.

Launch 1: FasterEntity only          states: OFF_1, ON_1, OFF_2, ON_2
Launch 2: FasterEntity + Radium      states: R_OFF_1, R_ON_1, R_OFF_2, R_ON_2
Same JVM/launch for each pair, 260-tick warmup, 5 samples x 2.5s per trial.
"""
import json
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
from prod_matrix import set_mods, start_server, stop_server, setup_world, run_one_trial  # noqa: E402

OUT_TXT = BASE / "_test" / "paired_runs_result.txt"
OUT_JSONL = BASE / "_test" / "paired_runs_results.jsonl"


def launch(session, radium, states):
    set_mods(radium, None)
    proc, log_f, log_path, ok, res = start_server(session)
    if not ok:
        msg = f"SESSION {session} | STARTUP FAILED: {res} | log={log_path}"
        print(msg, flush=True)
        with open(OUT_TXT, "a", encoding="utf-8") as f:
            f.write(msg + "\n")
        try:
            proc.terminate(); proc.wait(timeout=8)
        except Exception:  # noqa: BLE001
            proc.kill()
        log_f.close()
        return
    rc = res
    try:
        setup_world(rc)
        for label, fa_on, desc in states:
            print(f"\n######## SESSION {session} / {label}: {desc} ########", flush=True)
            rec, line = run_one_trial(rc, label, fa_on, desc, 5, 2.5, 260)
            rec["session"] = session
            with open(OUT_TXT, "a", encoding="utf-8") as f:
                f.write(line + "\n")
            with open(OUT_JSONL, "a", encoding="utf-8") as f:
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    except Exception as e:  # noqa: BLE001
        msg = f"SESSION {session} | TRIAL FAILED: {e!r} | log={log_path}"
        print(msg, flush=True)
        with open(OUT_TXT, "a", encoding="utf-8") as f:
            f.write(msg + "\n")
    finally:
        stop_server(proc, rc)
        log_f.close()
        time.sleep(1.0)


def main():
    launch("PAIR_FA_ONLY", False, [
        ("FA_OFF_1", False, "FasterEntity off (vanilla)"),
        ("FA_ON_1", True, "FasterEntity 16T on"),
        ("FA_OFF_2", False, "FasterEntity off (vanilla)"),
        ("FA_ON_2", True, "FasterEntity 16T on"),
    ])
    launch("PAIR_FA_RADIUM", True, [
        ("R_OFF_1", False, "Radium only (FasterEntity off)"),
        ("R_ON_1", True, "Radium + FasterEntity 16T"),
        ("R_OFF_2", False, "Radium only (FasterEntity off)"),
        ("R_ON_2", True, "Radium + FasterEntity 16T"),
    ])
    print("\n=== PAIRED RUNS COMPLETE ===", flush=True)


if __name__ == "__main__":
    main()
