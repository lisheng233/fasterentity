#!/usr/bin/env python3
"""Finish setting up the standalone Forge 1.20.1-47.4.23 test server for the huizai sect scenario.

Reuses the installed server in _test/hy_server (libraries/ + forge server jar).
Copies the modpack's mods (minus client-only jars), configs, kubejs; adds ExFakePlayer.
"""
import json
import shutil
import sys
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
SRC = Path(r"D:\programs\mc\.minecraft\versions\The Immortal Path Of Yvanchu 1.20.1-1.0pre")
SRV = BASE / "_test" / "hy_server"
EXFP = BASE.parent / "1.20.1exfakeplayer" / "build" / "libs" / "exfakeplayer-0.2.0.jar"

CLIENT_ONLY = {
    "1.20.1-damage_number-2.0.5-all.jar",
    "BetterAdvancements-Forge-1.20.1-0.6.0.73.jar",
    "Controlling-forge-1.20.1-12.0.2.jar",
    "EnchantmentDescriptions-Forge-1.20.1-17.1.21.jar",
    "ImmediatelyFast-Forge-1.5.5+1.20.4.jar",
    "JEI SlashBlade-1.0.6.jar",
    "JustEnoughResources-1.20.1-1.4.0.247.jar",
    "MouseTweaks-forge-mc1.20.1-2.25.1.jar",
    "Neat-1.20.1-41-FORGE.jar",
    "Searchables-forge-1.20.1-1.0.3.jar",
    "TconPlanner-1.20.1-forge-1.8.0.jar",
    "appleskin-forge-mc1.20.1-2.5.1.jar",
    "catalogue-forge-1.20.1-1.8.0.jar",
    "clientsort-forge-3.82.2+1.20.1.jar",
    "configured-forge-1.20.1-2.2.3.jar",
    "dynamic-fps-3.11.4+minecraft-1.20.0-forge.jar",
    "embeddium-0.3.31+mc1.20.1.jar",
    "entityculling-forge-1.12.2-mc1.20.1.jar",
    "fism+1.20.1-forge-1.0.6.jar",
    "jecharacters-1.20.1-forge-4.6.12.jar",
    "jei-1.20.1-forge-15.71.0.224.jar",
    "oculus-mc1.20.1-1.8.0.jar",
    "sodiumdynamiclights-forge-1.0.10-1.20.1.jar",
    "sodiumoptionsapi-forge-1.0.10-1.20.1.jar",
    "tconjei-1.20.1-1.6.1.jar",
    "titlechangerforge-1.0.2.jar",
    "trashslot-forge-1.20.1-15.1.5.jar",
    "xaerominimap-forge-1.20.1-26.6.0.jar",
    "xaeroworldmap-forge-1.20.1-1.47.0.jar",
}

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


def main():
    mods = SRV / "mods"
    if mods.exists():
        shutil.rmtree(mods)
    mods.mkdir(parents=True)
    skipped = []
    for jar in sorted((SRC / "mods").glob("*.jar")):
        if jar.name in CLIENT_ONLY:
            skipped.append(jar.name)
            continue
        shutil.copy2(jar, mods / jar.name)
    shutil.copy2(EXFP, mods / EXFP.name)
    print(f"mods copied: {len(list(mods.glob('*.jar')))}; skipped client-only: {len(skipped)}")
    print("skipped:", ", ".join(skipped))

    for name in ["config", "defaultconfigs", "kubejs"]:
        s, d = SRC / name, SRV / name
        if s.exists():
            if d.exists():
                shutil.rmtree(d)
            shutil.copytree(s, d)
            print("copied", name)

    (SRV / "config").mkdir(exist_ok=True)
    (SRV / "config" / "fasterentity-common.toml").write_text(FASTERAI_TOML, encoding="utf-8", newline="\n")
    ftb = SRV / "config" / "ftbbackups2.json"
    if ftb.exists():
        t = ftb.read_text(encoding="utf-8")
        t = t.replace('"enabled": true,', '"enabled": false,', 1)
        ftb.write_text(t, encoding="utf-8", newline="\n")
    spark = SRV / "config" / "spark" / "config.json"
    if spark.exists():
        try:
            d = json.loads(spark.read_text(encoding="utf-8"))
            d["backgroundProfiler"] = False
            spark.write_text(json.dumps(d, indent=2), encoding="utf-8", newline="\n")
        except Exception as e:
            print("spark cfg", e)

    (SRV / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    (SRV / "user_jvm_args.txt").write_text(
        "-Xms4G\n-Xmx6G\n-XX:+UseG1GC\n-XX:G1NewSizePercent=20\n-XX:G1ReservePercent=20\n-XX:MaxGCPauseMillis=50\n",
        encoding="utf-8", newline="\n")

    props = (BASE / "run" / "server.properties").read_text(encoding="utf-8").splitlines()
    out = []
    seen = set()
    want = {
        "level-name": "world",
        "level-seed": "12345",
        "enable-rcon": "true",
        "rcon.port": "25576",
        "rcon.password": "fasterentity",
        "online-mode": "false",
        "max-tick-time": "-1",
        "function-permission-level": "4",
        "spawn-npcs": "false",
        "spawn-monsters": "false",
        "spawn-animals": "false",
        "allow-nether": "false",
        "generate-structures": "false",
        "simulation-distance": "10",
        "view-distance": "6",
        "level-type": r"minecraft\:flat",
        "generator-settings": r'{"layers"\:[{"block"\:"minecraft\:bedrock","height"\:1}],"biome"\:"minecraft\:plains"}',
        "server-port": "25566",
        "motd": "FasterEntity huizai sect test",
    }
    for line in props:
        if "=" in line and not line.startswith("#"):
            k = line.split("=", 1)[0]
            if k in want:
                line = f"{k}={want[k]}"
                seen.add(k)
        out.append(line)
    for k, v in want.items():
        if k not in seen:
            out.append(f"{k}={v}")
    (SRV / "server.properties").write_text("\n".join(out) + "\n", encoding="utf-8", newline="\n")
    print("server files ready at", SRV)
    print("exfakeplayer:", EXFP.exists(), EXFP)


if __name__ == "__main__":
    main()
