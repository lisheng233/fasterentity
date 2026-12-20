#!/usr/bin/env python3
"""48x48 stress test for FasterEntity.

Scenario (see _test/arena_layout.py):
  - bedrock-only superflat world, structures disabled, no natural mob spawning
  - 48x48 walled arena with plains-like terraces/hills, a trench, a pond,
    fence lines, cobblestone wall stubs and 2x2 pillars
  - 1000 zombies + 50 villagers with Resistance V (amplifier 4), spread over free cells

Trials alternate:
  OFF  = async=false, goal=false, brain=false, los=1  (vanilla behaviour)
  ON   = resetflags (config: threads=16, async/goal/brain on, los=1)

Usage: python _test/stress_48x48.py [--sequence OFF,ON,OFF,ON,OFF] [--samples 6] [--interval 2.5]
The first entry is treated as an optional warm-up trial; label it with 'w' suffix like OFFw.
"""
import argparse
import os
import re
import socket
import struct
import sys
import time

HOST = os.environ.get("RCON_HOST", "127.0.0.1")
PORT = int(os.environ.get("RCON_PORT", "25576"))
PASS = os.environ.get("RCON_PASS", "fasterentity")


class Rcon:
    def __init__(self):
        self.sock = socket.create_connection((HOST, PORT), timeout=30)
        payload = PASS.encode()
        self.sock.sendall(struct.pack("<iii", len(payload) + 10, 1, 3) + payload + b"\x00\x00")
        rid, _typ, _body = self._recv()
        if rid == -1:
            raise RuntimeError("RCON auth failed")
        self.next_id = 1

    def _recv_packet(self):
        raw = b""
        while len(raw) < 4:
            chunk = self.sock.recv(4 - len(raw))
            if not chunk:
                raise ConnectionError("rcon closed")
            raw += chunk
        length = struct.unpack("<i", raw)[0]
        data = b""
        while len(data) < length:
            chunk = self.sock.recv(length - len(data))
            if not chunk:
                raise ConnectionError("rcon closed")
            data += chunk
        rid, typ = struct.unpack("<ii", data[:8])
        body = data[8:-2].decode("utf-8", "replace")
        return rid, typ, body

    def _recv(self):
        return self._recv_packet()

    def cmd(self, command, timeout=180.0):
        self.sock.settimeout(timeout)
        self.next_id += 1
        rid = self.next_id
        payload = command.encode("utf-8")
        self.sock.sendall(struct.pack("<iii", len(payload) + 10, rid, 2) + payload + b"\x00\x00")
        chunks = []
        while True:
            r, _t, body = self._recv_packet()
            if r == rid:
                chunks.append(body)
                # Our commands answer in one packet; a large packet would still arrive in one RCON response.
                break
        return "\n".join(chunks)


def parse_perf(text):
    m = re.search(
        r"tickCount=(\d+) avg=([\d.]+) ms p50=([\d.]+) ms p95=([\d.]+) ms max=([\d.]+) ms ~TPS=([\d.]+)",
        text)
    if not m:
        return None
    return {
        "tick": int(m.group(1)),
        "avg": float(m.group(2)),
        "p50": float(m.group(3)),
        "p95": float(m.group(4)),
        "max": float(m.group(5)),
        "tps_est": float(m.group(6)),
    }


def parse_status(text):
    d = {}

    def grab(pat, line, key, is_float=False):
        m = re.search(pat, line)
        if m:
            d[key] = float(m.group(1)) if is_float else int(m.group(1))

    for line in text.splitlines():
        if line.startswith("开关:"):
            m = re.search(r"asyncPath=(\w+) goalSelector=(\w+) brain=(\w+) brainMoveTo=(\w+) brainBehaviors=(\w+) fastEntityData=(\w+) fastEntityLookup=(\w+) fastEntityBroadphase=(\w+) fastChunkLookup=(\w+) fastEntityBlockCache=(\w+) fastBlockCollisions=(\w+) fastBlockRaycast=(\w+) fastFluidCheck=(\w+) fastLadderCheck=(\w+) fastUnobservedTracking=(\w+) losCacheTicks=(\d+)", line)
            if m:
                d["flags"] = (f"async={m.group(1)} goal={m.group(2)} brain={m.group(3)} brainMoveTo={m.group(4)} "
                              f"brainBehaviors={m.group(5)} data={m.group(6)} lookup={m.group(7)} "
                              f"broadphase={m.group(8)} chunk={m.group(9)} blockcache={m.group(10)} "
                              f"collision={m.group(11)} raycast={m.group(12)} fluid={m.group(13)} ladder={m.group(14)} "
                              f"tracking={m.group(15)} los={m.group(16)}")
        elif line.startswith("工作线程池:"):
            grab(r"configured=(\d+)", line, "configured")
            grab(r"auto=(\d+)", line, "auto")
            grab(r"poolThreads=(\d+)", line, "poolThreads")
            grab(r"active=(\d+)", line, "active")
            grab(r"queue=(\d+)", line, "queue")
            grab(r"inFlight=(\d+)", line, "inFlight")
        elif line.startswith("请求:"):
            for key in ("submitted", "autoApplied", "consumedExact", "consumedStale", "superseded", "workerErrors"):
                grab(key + r"=(\d+)", line, key)
            grab(r"\bpath=(\d+)", line, "path")
            grab(r"\bnull=(\d+)", line, "null")
            grab(r"cancelledByStop=(\d+)", line, "cancelled")
        elif line.startswith("回退同步:"):
            grab(r"nonVanilla=(\d+)", line, "nonVanilla")
            grab(r"brainMob=(\d+)", line, "brainMob")
            grab(r"brainBusy=(\d+)", line, "brainBusy")
            grab(r"offThread=(\d+)", line, "offThread")
            grab(r"radius=(\d+)", line, "radius")
            grab(r"border=(\d+)", line, "border")
            grab(r"sections=(\d+)", line, "sectionsFallback")
            grab(r"queue=(\d+)", line, "queueFallback")
            grab(r"other=(\d+)", line, "otherFallback")
        elif line.startswith("耗时:"):
            grab(r"avgSnapshot=([\d.]+) us", line, "avgSnapshot", True)
            grab(r"avgCompute=([\d.]+) us", line, "avgCompute", True)
            grab(r"maxCompute=([\d.]+) us", line, "maxCompute", True)
            grab(r"avgSections=([\d.]+)", line, "avgSections", True)
        elif line.startswith("校验:"):
            grab(r"checked=(\d+)", line, "checked")
            grab(r"mismatches=(\d+)", line, "mismatches")
    return d


def entity_count(rc, selector):
    out = rc.cmd(f"execute if entity {selector}")
    m = re.search(r"count:\s*(\d+)", out)
    return int(m.group(1)) if m else 0


def apply_mode(rc, mode):
    rc.cmd("fasterentity resetflags")
    if mode == "OFF":
        rc.cmd("fasterentity toggle async false")
        rc.cmd("fasterentity toggle goal false")
        rc.cmd("fasterentity toggle brain false")
        rc.cmd("fasterentity toggle los 1")
    else:
        rc.cmd("fasterentity toggle los 1")  # already default 1; explicit for clarity


def cleanup_entities(rc):
    for _ in range(3):
        rc.cmd("kill @e[type=!player]")
        rc.cmd("kill @e[type=item]")
        time.sleep(0.4)
        if entity_count(rc, "@e[type=!player]") == 0:
            return True
    return False


def run_trial(rc, label, mode, samples, interval, measured, out_lines):
    print(f"\n=== trial {label} ({mode}) {'[warmup, not measured]' if not measured else ''} ===", flush=True)
    apply_mode(rc, mode)
    if not cleanup_entities(rc):
        print("  WARN: could not remove all old entities!", flush=True)
    rc.cmd("fasterentity stats reset")
    rc.cmd("time set 18000")

    t0 = time.monotonic()
    spawn_resp = rc.cmd("function stress:spawn_all")
    spawn_wall = time.monotonic() - t0
    time.sleep(0.6)

    nz = entity_count(rc, "@e[type=zombie]")
    nv = entity_count(rc, "@e[type=villager]")
    print(f"  spawn: {spawn_wall:.2f}s | response={spawn_resp!r} | zombies={nz} villagers={nv}", flush=True)
    if nz != 1000 or nv != 50:
        print(f"  ERROR: expected 1000 zombies + 50 villagers, got {nz} + {nv}", flush=True)

    # warm-up measured in game ticks (>=160 ticks so the 100-tick ring contains only post-spawn ticks)
    first = parse_perf(rc.cmd("fasterentity perf"))
    start_tick = first["tick"] if first else 0
    warm_wall = time.monotonic()
    perf = first
    while True:
        time.sleep(1.0)
        perf = parse_perf(rc.cmd("fasterentity perf"))
        if perf and perf["tick"] - start_tick >= 160:
            break
        if time.monotonic() - warm_wall > 90.0:
            print("  WARN: warm-up timeout", flush=True)
            break
    print(f"  warm-up done: {perf['tick'] - start_tick} ticks in {time.monotonic() - warm_wall:.1f}s", flush=True)

    mid_status = parse_status(rc.cmd("fasterentity status"))
    print(f"  mid status: flags=[{mid_status.get('flags')}] poolThreads={mid_status.get('poolThreads')} "
          f"active={mid_status.get('active')} queue={mid_status.get('queue')} inFlight={mid_status.get('inFlight')}", flush=True)

    sample_list = []
    for i in range(samples):
        time.sleep(interval)
        ts = time.monotonic()
        p = parse_perf(rc.cmd("fasterentity perf"))
        sample_list.append((ts, p))
        if p:
            print(f"    sample {i+1}: tick={p['tick']} avg={p['avg']:.2f} p50={p['p50']:.2f} "
                  f"p95={p['p95']:.2f} max={p['max']:.2f} ms", flush=True)

    end_status = parse_status(rc.cmd("fasterentity status"))
    nz_end = entity_count(rc, "@e[type=zombie]")
    nv_end = entity_count(rc, "@e[type=villager]")

    valid = [(t, p) for (t, p) in sample_list if p]
    if len(valid) >= 2:
        wall = valid[-1][0] - valid[0][0]
        dtick = valid[-1][1]["tick"] - valid[0][1]["tick"]
        tps_wall = dtick / wall if wall > 0 else 0.0
    else:
        tps_wall = 0.0
    avg_mspt = sum(p["avg"] for _, p in valid) / len(valid)
    p50_mspt = sum(p["p50"] for _, p in valid) / len(valid)
    p95_mspt = sum(p["p95"] for _, p in valid) / len(valid)
    max_mspt = max(p["max"] for _, p in valid)

    line = (
        f"TRIAL {label:10s} mode={mode:3s} measured={int(measured)} | "
        f"MSPT avg={avg_mspt:.2f} p50={p50_mspt:.2f} p95={p95_mspt:.2f} max={max_mspt:.2f} ms | "
        f"realTPS={tps_wall:.2f} | zmob={nz}->{nz_end} vil={nv}->{nv_end} | "
        f"flags[{end_status.get('flags')}] pool={end_status.get('poolThreads')} configured={end_status.get('configured')} | "
        f"submitted={end_status.get('submitted')} path={end_status.get('path')} null={end_status.get('null')} "
        f"autoApplied={end_status.get('autoApplied')} consumedExact={end_status.get('consumedExact')} "
        f"consumedStale={end_status.get('consumedStale')} superseded={end_status.get('superseded')} "
        f"cancelled={end_status.get('cancelled')} workerErrors={end_status.get('workerErrors')} | "
        f"fallback(nonVanilla={end_status.get('nonVanilla')} brainMob={end_status.get('brainMob')} "
        f"offThread={end_status.get('offThread')} radius={end_status.get('radius')} border={end_status.get('border')} "
        f"sections={end_status.get('sectionsFallback')} queue={end_status.get('queueFallback')} other={end_status.get('otherFallback')}) | "
        f"avgSnapshot={end_status.get('avgSnapshot')}us avgCompute={end_status.get('avgCompute')}us "
        f"maxCompute={end_status.get('maxCompute')}us avgSections={end_status.get('avgSections')}"
    )
    print("  RESULT:", line, flush=True)
    out_lines.append(line)
    return {"label": label, "mode": mode, "measured": measured, "avg": avg_mspt, "p50": p50_mspt,
            "p95": p95_mspt, "max": max_mspt, "tps": tps_wall, "status": end_status,
            "mid_status": mid_status, "samples": sample_list, "z_end": nz_end, "v_end": nv_end}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sequence", default="OFFw,ON,OFF,ON,OFF",
                    help="comma list; entries ending in 'w' are warm-up trials")
    ap.add_argument("--samples", type=int, default=6)
    ap.add_argument("--interval", type=float, default=2.5)
    ap.add_argument("--out", default="_test/stress_48x48_result.txt")
    args = ap.parse_args()

    rc = Rcon()
    # world global settings
    setup_cmds = [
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
    for cmd in setup_cmds:
        resp = rc.cmd(cmd)
        print(f"> {cmd} -> {resp.strip()[:120]}")
    st = parse_status(rc.cmd("fasterentity status"))
    print("initial status flags:", st.get("flags"), "configured=", st.get("configured"), "auto=", st.get("auto"))

    out_lines = [f"# 48x48 stress test — {time.strftime('%Y-%m-%d %H:%M:%S')}",
                 "# scenario: 1000 zombies + 50 Resistance-V villagers, 48x48 arena with hills/trench/pond/fences/walls/pillars",
                 "# config: async threads=16; ON=async+goal+brain on, los=1; OFF=async+goal+brain off, los=1 (vanilla behaviour)"]
    results = []
    for idx, tok in enumerate(args.sequence.split(",")):
        tok = tok.strip()
        if not tok:
            continue
        measured = not tok.endswith("w")
        mode = tok[:-1] if tok.endswith("w") else tok
        mode = mode.upper()
        label = tok if not measured else mode
        if tok.endswith("w"):
            label = mode + "_warm"
        res = run_trial(rc, label, mode, args.samples, args.interval, measured, out_lines)
        results.append(res)
        if not measured:
            # warm-up labels may collide with real labels; prefix after run
            pass

    # summary of measured trials
    def mean(xs):
        return sum(xs) / len(xs) if xs else 0.0
    on = [r for r in results if r["measured"] and r["mode"] == "ON"]
    off = [r for r in results if r["measured"] and r["mode"] == "OFF"]
    summary = ["", "=== SUMMARY (measured trials) ==="]
    if on and off:
        on_avg, off_avg = mean([r["avg"] for r in on]), mean([r["avg"] for r in off])
        on_p95, off_p95 = mean([r["p95"] for r in on]), mean([r["p95"] for r in off])
        summary.append(f"ON  ({len(on)} trials): avgMSPT={on_avg:.2f} ms, p95={on_p95:.2f} ms, realTPS={mean([r['tps'] for r in on]):.2f}")
        summary.append(f"OFF ({len(off)} trials): avgMSPT={off_avg:.2f} ms, p95={off_p95:.2f} ms, realTPS={mean([r['tps'] for r in off]):.2f}")
        summary.append(f"delta(ON-OFF): {on_avg - off_avg:+.2f} ms/tick ({(on_avg - off_avg) / off_avg * 100.0:+.1f}%)")
        if off_avg > 0:
            summary.append(f"speedup OFF/ON: {off_avg / on_avg:.2f}x")
    for line in summary:
        print(line)
    out_lines.extend(summary)
    with open(args.out, "a", encoding="utf-8") as f:
        f.write("\n".join(out_lines) + "\n\n")
    rc.sock.close()


if __name__ == "__main__":
    main()
