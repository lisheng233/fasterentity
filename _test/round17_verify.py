#!/usr/bin/env python3
"""Runtime verification for round 17: swim/amphibious async pathfinding + AcquirePoi/YieldJobSite Brain behaviors.

Starts prod-test with the built jar, builds a water tank (fish/dolphin/guardian/turtle/axolotl) and a village-like
workstation area (jobless + farmer villagers + composters), runs `/fasterentity verify 100000` and lets the
world tick ~40 s, then reports status counters and scan the log for mixin/worker/verify errors.
"""
import re
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
import prod_matrix as pm  # noqa: E402
from stress_48x48 import parse_perf, cleanup_entities  # noqa: E402

JAR = BASE / "build" / "libs" / "fasterentity-1.1.0.jar"


def log(msg=""):
    print(msg, flush=True)


def rcon_all(rc, cmds):
    for c in cmds:
        rc.cmd(c)


def build_aquatic_area(rc):
    # clear an area inside the forceloaded region (x 46..82, z 58..82), ground top at y=-63
    rcon_all(rc, [
        "forceload add 44 56 84 84",
        "fill 46 -63 58 84 -63 82 minecraft:stone",
        "fill 46 -62 58 84 -38 82 minecraft:air",
        # tank walls: interior x=56..78, z=60..78, water y=-62..-51
        "fill 55 -62 59 79 -50 59 minecraft:stone_bricks",
        "fill 55 -62 79 79 -50 79 minecraft:stone_bricks",
        "fill 55 -62 59 55 -50 79 minecraft:stone_bricks",
        "fill 79 -62 59 79 -50 79 minecraft:stone_bricks",
        "fill 56 -62 60 78 -52 78 minecraft:water",
        # underwater obstacles
        "fill 62 -62 64 64 -56 66 minecraft:stone",
        "fill 70 -62 68 72 -57 70 minecraft:stone",
        "fill 60 -62 72 62 -58 74 minecraft:clay",
        "fill 74 -62 63 75 -58 64 minecraft:clay",
        "fill 67 -62 71 68 -55 72 minecraft:stone",
    ])
    cmds = []
    types = ["minecraft:cod", "minecraft:salmon", "minecraft:tropical_fish", "minecraft:pufferfish"]
    k = 0
    for x in range(57, 78, 2):
        for z in range(61, 78, 2):
            if (62 <= x <= 64 and 64 <= z <= 66) or (70 <= x <= 72 and 68 <= z <= 70) or (60 <= x <= 62 and 72 <= z <= 74) \
                    or (74 <= x <= 75 and 63 <= z <= 64) or (67 <= x <= 68 and 71 <= z <= 72):
                continue
            t = types[k % len(types)]
            y = -59 + (k % 5)
            cmds.append(f"summon {t} {x + 0.5:.1f} {y} {z + 0.5:.1f} {{PersistenceRequired:1b}}")
            k += 1
            if k >= 40:
                break
        if k >= 40:
            break
    for i in range(6):
        cmds.append(f"summon minecraft:dolphin {58.5 + (i % 3) * 5.0:.1f} {-58} {62.5 + (i // 3) * 7.0:.1f} {{PersistenceRequired:1b}}")
    for i in range(4):
        cmds.append(f"summon minecraft:guardian {62.5 + (i % 2) * 8.0:.1f} {-58} {64.5 + (i // 2) * 8.0:.1f} {{PersistenceRequired:1b}}")
    # axolotls: Brain + AmphibiousPathNavigation (MoveToTargetSink / RandomStroll)
    for i in range(12):
        cmds.append(f"summon minecraft:axolotl {58.5 + (i % 4) * 4.5:.1f} {-59} {68.5 + (i // 4) * 3.0:.1f} {{PersistenceRequired:1b}}")
    # turtles: AmphibiousPathNavigation; 4 in water, 4 on the land strip west of the tank
    for i in range(4):
        cmds.append(f"summon minecraft:turtle {59.5 + i * 4.5:.1f} {-58} {76.5:.1f} {{PersistenceRequired:1b}}")
    for i in range(4):
        cmds.append(f"summon minecraft:turtle {48.5 + i * 1.6:.1f} {-62} {62.5 + i * 4.0:.1f} {{PersistenceRequired:1b}}")
    rcon_all(rc, cmds)
    return len(cmds)


def build_village_area(rc):
    rcon_all(rc, [
        "fill 82 -63 58 109 -63 84 minecraft:grass_block",
        "fill 82 -62 58 109 -38 84 minecraft:air",
    ])
    cmds = []
    # 30 composters as farmer job sites (POI), spaced 4 blocks
    grid_x = (85, 89, 93, 97, 101, 105)
    grid_z = (61, 65, 69, 73, 77)
    for x in grid_x:
        for z in grid_z:
            cmds.append(f"setblock {x} -62 {z} minecraft:composter")
    rcon_all(rc, cmds)
    return len(cmds)


def summon_jobless(rc):
    cmds = []
    k = 0
    for x in (88, 92, 96, 100):
        for z in (64, 68, 72, 76):
            fx = x + 0.5
            fz = z + 0.5
            cmds.append(f"summon minecraft:villager {fx:.2f} -62 {fz:.2f} {{PersistenceRequired:1b,Tags:[\"jo\"]}}")
            k += 1
    rcon_all(rc, cmds)
    return k


def summon_farmers(rc):
    cmds = []
    k = 0
    for x in (88, 92, 96, 100):
        for z in (64, 68, 72, 76):
            fx = x + 0.5 + 0.4
            fz = z + 0.5 - 0.4
            cmds.append(
                f"summon minecraft:villager {fx:.2f} -62 {fz:.2f} "
                "{PersistenceRequired:1b,Tags:[\"fe\"],VillagerData:{profession:\"minecraft:farmer\",level:2}}"
            )
            k += 1
            if k >= 12:
                break
        if k >= 12:
            break
    rcon_all(rc, cmds)
    return k


def main():
    pm.MODS["fasterentity"] = JAR
    pm.set_mods(False, None)
    args_path = pm.PROD / "user_jvm_args.txt"
    lines = [ln for ln in args_path.read_text(encoding="utf-8").splitlines() if "raycastVerify" not in ln]
    args_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    proc, log_f, log_path, ok, res = pm.start_server("ROUND17_VERIFY")
    if not ok:
        log(f"STARTUP FAILED: {res} | log={log_path}")
        try:
            proc.terminate(); proc.wait(timeout=8)
        except Exception:  # noqa: BLE001
            proc.kill()
        log_f.close()
        log("\n".join(log_path.read_text(encoding="utf-8", errors="replace").splitlines()[-40:]))
        raise SystemExit(1)
    rc = res
    try:
        rcon_all(rc, [
            "gamerule doMobSpawning false",
            "gamerule doDaylightCycle false",
            "gamerule doWeatherCycle false",
            "gamerule randomTickSpeed 0",
            "gamerule maxEntityCramming 0",
            "gamerule doFireTick false",
            "gamerule mobGriefing false",
            "difficulty normal",
            "weather clear",
            "time set 6000",
            "kill @e[type=!player]",
        ])
        time.sleep(0.5)
        aq = build_aquatic_area(rc)
        vil = build_village_area(rc)
        log(f"built test areas: aquatic spawns={aq}, village setup commands={vil}, composters=30")
        rc.cmd("fasterentity resetflags")
        rc.cmd("fasterentity stats reset")
        rc.cmd("fasterentity verify 100000")
        time.sleep(0.5)
        jo = summon_jobless(rc)
        log(f"jobless villagers spawned={jo}")
        time.sleep(2.5)
        log("after 2.5s: jo=%s" % rc.cmd("execute if entity @e[type=minecraft:villager,tag=jo]").strip())
        fe = summon_farmers(rc)
        log(f"farmers spawned={fe}")
        time.sleep(1.0)
        log("farmer sample: " + rc.cmd("data get entity @e[type=villager,tag=fe,limit=1] VillagerData").strip()[:160])
        log("counts: cod=%s dolphin=%s guardian=%s axolotl=%s turtle=%s villager=%s fe=%s jo=%s" % (
            rc.cmd("execute if entity @e[type=minecraft:cod]").strip(),
            rc.cmd("execute if entity @e[type=minecraft:dolphin]").strip(),
            rc.cmd("execute if entity @e[type=minecraft:guardian]").strip(),
            rc.cmd("execute if entity @e[type=minecraft:axolotl]").strip(),
            rc.cmd("execute if entity @e[type=minecraft:turtle]").strip(),
            rc.cmd("execute if entity @e[type=minecraft:villager]").strip(),
            rc.cmd("execute if entity @e[type=minecraft:villager,tag=fe]").strip(),
            rc.cmd("execute if entity @e[type=minecraft:villager,tag=jo]").strip(),
        ))
        for i in range(7):
            time.sleep(5)
            p = parse_perf(rc.cmd("fasterentity perf"))
            log(f"  t+{5 * (i + 1)}s perf={p}")
        raw = rc.cmd("fasterentity status")
        for line in raw.splitlines():
            if any(k in line for k in ("submitted=", "brainMob=", "acquirePoi=", "walk=", "checked=", "asyncPath=")):
                log("STATUS " + line)
        log("toggle brainBehaviors off: " + rc.cmd("fasterentity toggle brainBehaviors false").strip())
        time.sleep(1.0)
        log("toggle brainBehaviors on: " + rc.cmd("fasterentity toggle brainBehaviors true").strip())
        log("toggle brainMoveTo off/on: " + rc.cmd("fasterentity toggle brainMoveTo false").strip())
        time.sleep(1.0)
        rc.cmd("fasterentity toggle brainMoveTo true")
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
           if ("ERROR" in ln or "Exception" in ln or "Mixin" in ln or "不一致" in ln)
           and "mismatches=0" not in ln]
    log(f"error-like log lines: {len(bad)}")
    for ln in bad[:20]:
        log("  " + ln)
    log("VERIFY COMPLETE")


if __name__ == "__main__":
    main()
