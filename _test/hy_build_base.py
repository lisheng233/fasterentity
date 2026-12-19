#!/usr/bin/env python3
"""Build the huizai sect scene base world in hy_server/world_base (fresh bedrock superflat).

Prereq:
  - hy_server installed Forge 1.20.1-47.4.23 server + mods/configs from modpack
    (see setup_hy_server.py) + fixed fasterentity-1.1.0.jar + exfakeplayer-0.2.0.jar
  - hy_datapack/ contains the hy datapack functions (clear_walls, summon_horde)
"""
import shutil
import subprocess
import sys
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
TEST = BASE / "_test"
SRV = TEST / "hy_server"
sys.path.insert(0, str(TEST))
from hy_paired_trials import ARGS, Rcon, count, parse_perf, parse_status  # noqa: E402


def main():
    # fresh world with hy datapack before first start
    world = SRV / "world"
    if (SRV / "world_base").exists():
        shutil.rmtree(SRV / "world_base")
    if world.exists():
        shutil.rmtree(world)
    (world / "datapacks").mkdir(parents=True)
    shutil.copytree(TEST / "hy_datapack", world / "datapacks" / "hy")

    log_file = SRV / "logs" / "base_build.log"
    log_file.parent.mkdir(parents=True, exist_ok=True)
    log_f = open(log_file, "wb")
    proc = subprocess.Popen(ARGS, cwd=str(SRV), stdout=log_f, stderr=subprocess.STDOUT)
    rc = None
    end = time.time() + 120
    while time.time() < end and proc.poll() is None:
        if log_file.exists() and "RCON running" in log_file.read_text(encoding="utf-8", errors="replace"):
            try:
                rc = Rcon(timeout=15)
                break
            except Exception:  # noqa: BLE001
                pass
        time.sleep(1.0)
    if not rc:
        proc.kill(); log_f.close(); raise SystemExit("server startup failed")
    try:
        cmds = [
            "forceload add -80 -80 95 159",
            "gamerule doMobSpawning false", "gamerule doDaylightCycle false",
            "gamerule doWeatherCycle false", "gamerule randomTickSpeed 0",
            "gamerule maxEntityCramming 0", "gamerule doFireTick false",
            "gamerule mobGriefing false", "gamerule keepInventory true",
            "gamerule doImmediateRespawn true", "gamerule sendCommandFeedback true",
            "difficulty normal", "weather clear", "time set 18000",
            "efp spawn builder 0 -63 0",
            "execute as builder at @s run zongmen spawn wild shengdi zhengdao Taixu",
            "efp remove builder",
            "function hy:clear_walls",
            # 修正 spawnWildSect 把 NPC 刷在 3 层台基内部的位置
            "execute as @e[type=diguoshidai:zhengdao_xiushi] at @s run tp @s ~ ~3 ~",
            "huizai level set minecraft:overworld 7",
            "save-all flush",
        ]
        for c in cmds:
            out = rc.cmd(c).strip().replace("\n", " | ")
            print(f"> {c} => {out[:160]}", flush=True)
        print("counts:", {t: count(rc, t) for t in
                          ("yvanchuhuizai:xiesui", "yvanchuhuizai:huiwang", "yvanchuhuizai:huizai_node",
                           "diguoshidai:zhengdao_xiushi")})
    finally:
        rc.close()
        time.sleep(1)
        proc.kill(); proc.wait(timeout=10)
        log_f.close()
    shutil.copytree(world, SRV / "world_base")
    print("saved", SRV / "world_base")


if __name__ == "__main__":
    main()
