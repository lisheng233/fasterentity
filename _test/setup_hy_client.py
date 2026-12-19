#!/usr/bin/env python3
"""Prepare an isolated gameDir for the 秽灾宗门 test, cloned from the modpack instance.

Outputs under _test/huizai_client/:
  mods/, config/, kubejs/, ... copied from the instance (instance itself untouched)
  config/fasterentity-common.toml  -> threads=16, maxRadius=64, all flags on
  saves/yvhuizai/              -> fresh bedrock-only superflat world with datapack yvtest
"""
import json
import re
import shutil
import sys
import time
from pathlib import Path

import nbtlib
from nbtlib.tag import Byte, Compound, Double, Float, Int, List, Long, String

BASE = Path(__file__).resolve().parent.parent
SRC = Path(r"D:\programs\mc\.minecraft\versions\The Immortal Path Of Yvanchu 1.20.1-1.0pre")
DST = BASE / "_test" / "huizai_client"

FASTERAI_TOML = """# FasterEntity test config: 16 worker threads, all optimizations on, maxRadius=64.
[general]
\tlogStartupStatus = true

[ai]
\tgoalSelectorOptimization = true
\tbrainOptimization = true
\tfastEntityDataAccess = true
\tfastEntityLookup = true
\tfastEntityBroadphase = true
\tfastChunkLookup = true
\tfastEntityBlockCache = true
\tfastBlockCollisions = true
\tfastFluidCheck = true
\tfastLadderCheck = true
\tfastUnobservedTracking = true
\tlineOfSightCacheTicks = 1

[asyncPathfinding]
\tenabled = true
\tbrainMoveTo = true
\tthreads = 16
\tmaxRadius = 64
\tmaxStaleTicks = 40
\tmaxPendingTasks = 512
\tmaxSnapshotSections = 256
\tverify = false
"""

PACK_MCMETA = """{
  "pack": {
    "pack_format": 15,
    "description": "Yvanchu huizai sect test"
  }
}
"""


def write(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="\n")


def make_world_dirs(world, pack):
    for d in ["data", "datapacks", "playerdata", "region", "poi", "entities"]:
        (world / d).mkdir(parents=True, exist_ok=True)
    fn = pack / "data" / "yvtest" / "functions"
    tags = pack / "data" / "minecraft" / "tags" / "functions"
    write(pack / "pack.mcmeta", PACK_MCMETA)
    write(tags / "load.json", json.dumps({"values": ["yvtest:load"]}, indent=2))
    write(tags / "tick.json", json.dumps({"values": ["yvtest:tick"]}, indent=2))
    return fn


def write_smoke_pack(fn):
    write(fn / "load.mcfunction", "\n".join([
        "gamerule doMobSpawning false",
        "gamerule doDaylightCycle false",
        "gamerule doWeatherCycle false",
        "gamerule randomTickSpeed 0",
        "gamerule maxEntityCramming 0",
        "gamerule doFireTick false",
        "gamerule mobGriefing false",
        "gamerule sendCommandFeedback true",
        "gamerule logAdminCommands true",
        "gamerule commandBlockOutput true",
        "gamerule keepInventory true",
        "difficulty normal",
        "weather clear",
        "time set 18000",
        "scoreboard objectives add yvt dummy",
        "scoreboard players set #stage yvt 0",
        "scoreboard players set #timer yvt 0",
        "say [yvtest] load complete - level0",
    ]) + "\n")
    write(fn / "tick.mcfunction", "\n".join([
        "execute if score #stage yvt matches 0 if entity @a[limit=1] run function yvtest:s0_join",
        "execute if score #stage yvt matches 1 run function yvtest:s1_wait",
        "execute if score #stage yvt matches 2 run function yvtest:s2_wait",
    ]) + "\n")
    write(fn / "s0_join.mcfunction", "\n".join([
        "scoreboard players set #stage yvt 1",
        "scoreboard players set #timer yvt 0",
        "gamemode creative @a",
        "tp @a 0 -63 0 0 0",
        "say [yvtest] player joined, teleported to 0 -63 0",
        "fasterentity status",
        "huizai level get minecraft:overworld",
    ]) + "\n")
    write(fn / "s1_wait.mcfunction", "\n".join([
        "scoreboard players add #timer yvt 1",
        "execute if score #timer yvt matches 40 run function yvtest:s1_build",
    ]) + "\n")
    write(fn / "s1_build.mcfunction", "\n".join([
        "scoreboard players set #stage yvt 2",
        "scoreboard players set #timer yvt 0",
        "say [yvtest] zongmen spawn wild shengdi zhengdao Taixu - start",
        "execute as @a[limit=1] at @s run zongmen spawn wild shengdi zhengdao Taixu",
        "say [yvtest] zongmen spawn wild - returned",
    ]) + "\n")
    write(fn / "s2_wait.mcfunction", "\n".join([
        "scoreboard players add #timer yvt 1",
        "execute if score #timer yvt matches 20 run function yvtest:s2_after",
    ]) + "\n")
    write(fn / "s2_after.mcfunction", "\n".join([
        "scoreboard players set #stage yvt 3",
        "gamemode spectator @a",
        "tp @a 0 10 60 0 10",
        "fill -49 -60 -49 49 -55 -48 minecraft:air",
        "fill -49 -60 48 49 -55 49 minecraft:air",
        "fill -49 -60 -49 -48 -55 49 minecraft:air",
        "fill 48 -60 -49 49 -55 49 minecraft:air",
        "say [yvtest] walls cleared",
        "huizai level set minecraft:overworld 7",
        "huizai level get minecraft:overworld",
        "fasterentity status",
        "save-all flush",
        "say [yvtest] smoke setup phase complete",
    ]) + "\n")


def copy_tree(name):
    s = SRC / name
    d = DST / name
    if s.exists():
        if d.exists():
            shutil.rmtree(d)
        shutil.copytree(s, d)
        print("copied", name)


def main():
    if not SRC.exists():
        raise SystemExit("missing instance")
    if DST.exists():
        print("removing old", DST)
        shutil.rmtree(DST)
    DST.mkdir(parents=True)

    # Copy mods/config and lightweight pack data (not saves/backups/logs/xaero)
    for name in ["mods", "config", "defaultconfigs", "kubejs", "patchouli_books", "local",
                 "resourcepacks", "moonlight-global-datapacks"]:
        copy_tree(name)

    # FasterEntity config
    write(DST / "config" / "fasterentity-common.toml", FASTERAI_TOML)

    # Disable spark background profiler & FTB automatic backups in the clone
    spark_cfg = DST / "config" / "spark" / "config.json"
    if spark_cfg.exists():
        try:
            data = json.loads(spark_cfg.read_text(encoding="utf-8"))
            data["backgroundProfiler"] = False
            write(spark_cfg, json.dumps(data, indent=2))
        except Exception as e:
            print("spark config edit failed", e)
    ftb = DST / "config" / "ftbbackups2.json"
    if ftb.exists():
        txt = ftb.read_text(encoding="utf-8")
        txt2 = txt.replace('"enabled": true,', '"enabled": false,', 1)
        write(ftb, txt2)
        print("ftb backups disabled:", '"enabled": false' in txt2)

    # options.txt: no pause on focus loss, lower render/simulation distance, no sound, minimal particles
    opts = (SRC / "options.txt").read_text(encoding="utf-8").splitlines()
    repl = {
        "pauseOnLostFocus": "false",
        "renderDistance": "6",
        "simulationDistance": "10",
        "maxFps": "60",
        "enableVsync": "false",
        "graphicsMode": "0",
        "fullscreen": "false",
        "particles": "2",
        "entityShadows": "false",
        "soundCategory_master": "0.0",
        "skipMultiplayerWarning": "true",
        "onboardAccessibility": "false",
        "tutorialStep": "none",
        "autoJump": "false",
    }
    seen = set()
    out = []
    for line in opts:
        if ":" in line:
            k = line.split(":", 1)[0]
            if k in repl:
                line = f"{k}:{repl[k]}"
                seen.add(k)
        out.append(line)
    for k, v in repl.items():
        if k not in seen:
            out.append(f"{k}:{v}")
    write(DST / "options.txt", "\n".join(out) + "\n")

    # Fresh bedrock-only superflat world cloned from level.dat template
    world = DST / "saves" / "yvhuizai"
    world.mkdir(parents=True)
    n = nbtlib.load(SRC / "saves" / "test" / "level.dat")
    d = n["Data"]
    d["LevelName"] = String("yvhuizai")
    d["GameType"] = Int(1)
    d["Difficulty"] = Byte(2)
    d["hardcore"] = Byte(0)
    d["allowCommands"] = Byte(1)
    d["initialized"] = Byte(1)
    d["raining"] = Byte(0)
    d["thundering"] = Byte(0)
    d["Time"] = Long(18000)
    d["DayTime"] = Long(18000)
    d["SpawnX"] = Int(0)
    d["SpawnY"] = Int(-63)
    d["SpawnZ"] = Int(0)
    if "Player" in d:
        del d["Player"]
    wgs = d["WorldGenSettings"]
    wgs["seed"] = Long(12345)
    wgs["generate_features"] = Byte(0)
    wgs["bonus_chest"] = Byte(0)
    flat = Compound({
        "type": String("minecraft:flat"),
        "settings": Compound({
            "biome": String("minecraft:plains"),
            "features": Byte(0),
            "lakes": Byte(0),
            "layers": List[Compound]([Compound({"block": String("minecraft:bedrock"), "height": Int(1)})]),
            "structure_overrides": List[String]([]),
        }),
    })
    wgs["dimensions"]["minecraft:overworld"]["generator"] = flat
    packs = d["DataPacks"]
    enabled = [str(x) for x in packs["Enabled"]]
    if "file/yvtest" not in enabled:
        packs["Enabled"].append(String("file/yvtest"))
    packs["Disabled"] = List[String]([String(x) for x in packs["Disabled"] if str(x) != "file/yvtest"])
    import gzip
    with gzip.open(world / "level.dat", "wb") as _f:
        n.write(_f)
    shutil.copy2(world / "level.dat", world / "level.dat_old")

    pack = world / "datapacks" / "yvtest"
    fn = make_world_dirs(world, pack)
    write_smoke_pack(fn)

    print("huizai_client ready at", DST)
    print("world:", world)
    print("datapack:", pack)


if __name__ == "__main__":
    main()
