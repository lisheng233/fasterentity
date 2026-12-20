#!/usr/bin/env python3
"""Recreate the standalone Forge 1.20.1-47.3.0 production test server for v1.1.0 paired tests.

prod-test/ contains:
  - libraries/ copied from ../.audit/server/libraries
  - mods/fasterentity-1.1.0.jar only (no spark / other mods)
  - config/fasterentity-common.toml: threads=16, all optimizations on, maxRadius=64
  - world/datapacks/stress: build_arena + spawn_all (1000 zombies + 50 res-V villagers)
    + spawn_brain (1000 res-V villagers + 50 zombies) + spawn_brain_calm (1000 villagers)
"""
import random
import shutil
import sys
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(BASE / "_test"))
from arena_layout import (  # noqa: E402
    layout, free_spawn_cells, choose_spawn_cells, spawn_commands, arena_commands, feet_y,
)

PROD = BASE / "prod-test"
AUDIT = BASE.parent / ".audit" / "server"
JAR = BASE / "build" / "libs" / "fasterentity-1.1.0.jar"
PACK_MCMETA = """{
  "pack": {
    "pack_format": 15,
    "description": "FasterEntity stress arena (48x48)"
  }
}
"""
CONFIG_TOML = """# FasterEntity test config: 16 worker threads, all optimizations on, maxRadius=64.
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
\tfastBlockRaycast = true
\tfastFluidCheck = true
\tfastLadderCheck = true
\tfastUnobservedTracking = true
\tlineOfSightCacheTicks = 1

[asyncPathfinding]
\tenabled = true
\tbrainMoveTo = true
\tbrainBehaviors = true
\tthreads = 16
\tmaxRadius = 64
\tmaxStaleTicks = 40
\tmaxPendingTasks = 512
\tmaxSnapshotSections = 256
\tverify = false
"""


def write_fn(path, commands, header):
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(header + "\n")
        for c in commands:
            f.write(c + "\n")
    print(f"  wrote {path} ({len(commands)} commands)")


def brain_spawn_commands(height, kind, obstacle, villagers=1000, zombies=50, seed=20261218):
    """Shuffle all free cells deterministically; first `villagers` -> res-V villagers, next `zombies` -> zombies."""
    free = free_spawn_cells(height, kind, obstacle)
    if len(free) < villagers + zombies:
        raise RuntimeError(f"not enough free cells: {len(free)} < {villagers + zombies}")
    rng = random.Random(seed)
    cells = free[:]
    rng.shuffle(cells)
    v_cells = cells[:villagers]
    z_cells = cells[villagers:villagers + zombies]
    entries = []
    for (x, z, y, _k) in v_cells:
        cmd = ("summon minecraft:villager %.1f %d %.1f "
               "{PersistenceRequired:1b,ActiveEffects:[{Id:11b,Amplifier:4b,Duration:200000,ShowParticles:0b}]}"
               % (x + 0.5, y, z + 0.5))
        entries.append((x, z, cmd))
    for (x, z, y, _k) in z_cells:
        entries.append((x, z, "summon minecraft:zombie %.1f %d %.1f {PersistenceRequired:1b}" % (x + 0.5, y, z + 0.5)))
    entries.sort(key=lambda e: (e[1], e[0]))
    return [e[2] for e in entries], v_cells, z_cells


def main():
    if PROD.exists():
        print(f"removing existing {PROD}")
        shutil.rmtree(PROD)
    PROD.mkdir(parents=True)
    if not JAR.exists():
        raise SystemExit(f"missing jar: {JAR}")

    # libraries
    lib_src = AUDIT / "libraries"
    lib_dst = PROD / "libraries"
    print(f"copying libraries {lib_src} -> {lib_dst}")
    shutil.copytree(lib_src, lib_dst)

    # eula / jvm args / server.properties
    (PROD / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    shutil.copy2(AUDIT / "user_jvm_args.txt", PROD / "user_jvm_args.txt")
    props_src = (BASE / "run" / "server.properties").read_text(encoding="utf-8")
    props_lines = []
    seen = set()
    for line in props_src.splitlines():
        if line.startswith("level-name="):
            line = "level-name=world"
        elif line.startswith("level-seed="):
            line = "level-seed=12345"
        elif line.startswith("enable-rcon="):
            line = "enable-rcon=true"
        elif line.startswith("rcon.port="):
            line = "rcon.port=25576"
        elif line.startswith("rcon.password="):
            line = "rcon.password=fasterentity"
        elif line.startswith("spawn-animals="):
            line = "spawn-animals=true"
        key = line.split("=", 1)[0] if "=" in line and not line.startswith("#") else None
        if key:
            seen.add(key)
        props_lines.append(line)
    if "level-name" not in seen:
        props_lines.append("level-name=world")
    (PROD / "server.properties").write_text("\n".join(props_lines) + "\n", encoding="utf-8")

    # mods + config
    (PROD / "mods").mkdir()
    shutil.copy2(JAR, PROD / "mods" / JAR.name)
    (PROD / "config").mkdir()
    (PROD / "config" / "fasterentity-common.toml").write_text(CONFIG_TOML, encoding="utf-8")

    # datapack
    pack = PROD / "world" / "datapacks" / "stress"
    fn_dir = pack / "data" / "stress" / "functions"
    pack.mkdir(parents=True)
    (pack / "pack.mcmeta").write_text(PACK_MCMETA, encoding="utf-8")

    height, kind, obstacle = layout()
    write_fn(fn_dir / "build_arena.mcfunction", arena_commands(), "# 48x48 arena geometry (arena_layout.arena_commands)")

    v50, z1000, free = choose_spawn_cells(height, kind, obstacle)  # default: 50 villagers + 1000 zombies, seed 20261218
    print(f"spawn_all: free={len(free)} villagers={len(v50)} zombies={len(z1000)}")
    write_fn(fn_dir / "spawn_all.mcfunction", spawn_commands(v50, z1000),
             "# 50 Resistance-V villagers + 1000 zombies (arena_layout.choose_spawn_cells seed 20261218)")

    cmds_brain, vb, zb = brain_spawn_commands(height, kind, obstacle, 1000, 50, 20261218)
    write_fn(fn_dir / "spawn_brain.mcfunction", cmds_brain,
             "# 1000 Resistance-V villagers + 50 zombies (shuffled free cells seed 20261218)")
    cmds_calm, vc, _ = brain_spawn_commands(height, kind, obstacle, 1000, 0, 20261218)
    write_fn(fn_dir / "spawn_brain_calm.mcfunction", cmds_calm,
             "# 1000 Resistance-V villagers (shuffled free cells seed 20261218)")

    print("prod-test setup complete:")
    for p in sorted((PROD / "world" / "datapacks" / "stress").rglob("*")):
        if p.is_file():
            print(f"  {p.relative_to(PROD)}")


if __name__ == "__main__":
    main()
