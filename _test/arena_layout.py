#!/usr/bin/env python3
"""Deterministic 48x48 stress arena layout for FasterEntity.

Coordinate convention: arena interior x,z in [0,47]; north (low z) is up.
World: superflat with a single bedrock layer at y=-64.
  - H = 1 base floor (grass at y=-63, feet y=-62)
  - H = 2..4 plains-like hills/terraces (grass/stone, feet y=-61..-59)
  - H = 0 trench (bedrock visible at y=-64, feet y=-63)
  - pond: water at y=-63 (feet y=-63)
  - perimeter stone_bricks wall at x=-1 / x=48 / z=-1 / z=48, y=-63..-53
"""
import random

SIZE = 48
BASE_BLOCK_Y = -64          # bedrock layer
FLOOR_BLOCK_Y = -63         # base grass layer
WALL_TOP_Y = -53

# (x1, z1, x2, z2, height_increment) applied in order (later layers sit on top)
HILLS = [
    (3, 3, 17, 15, 2, "minecraft:grass_block"),
    (5, 5, 14, 12, 3, "minecraft:stone"),
    (7, 6, 11, 10, 4, "minecraft:grass_block"),
    (34, 2, 44, 12, 2, "minecraft:grass_block"),
    (37, 5, 41, 9, 3, "minecraft:stone"),
    (27, 25, 44, 42, 2, "minecraft:grass_block"),
    (31, 29, 41, 39, 3, "minecraft:stone"),
    (34, 32, 38, 36, 4, "minecraft:grass_block"),
    (2, 31, 14, 44, 2, "minecraft:grass_block"),
    (5, 35, 11, 41, 3, "minecraft:stone"),
]

TRENCHES = [(19, 16, 20, 30)]
PONDS = [(22, 20, 26, 24)]

FENCES = [
    (22, 6, 27, 6),
    (36, 18, 41, 18),
    (10, 24, 15, 24),
    (18, 36, 18, 42),
    (42, 21, 44, 21),
]

COBBLE_WALLS = [
    (22, 12, 28, 12),
    (16, 34, 22, 34),
    (30, 16, 33, 16),
    (3, 27, 7, 27),
]

PILLARS = [
    (18, 7, 19, 8),
    (31, 21, 32, 22),
    (7, 25, 8, 26),
    (39, 19, 40, 20),
]


def cells_in_rect(x1, z1, x2, z2):
    for x in range(min(x1, x2), max(x1, x2) + 1):
        for z in range(min(z1, z2), max(z1, z2) + 1):
            yield x, z


def layout():
    """Returns (height, kind, obstacle) maps for interior cells."""
    height = {(x, z): 1 for x in range(SIZE) for z in range(SIZE)}
    kind = {(x, z): "." for x in range(SIZE) for z in range(SIZE)}
    obstacle = set()

    for x1, z1, x2, z2, h, _block in HILLS:
        for x, z in cells_in_rect(x1, z1, x2, z2):
            height[(x, z)] = max(height[(x, z)], h)
            kind[(x, z)] = str(h - 1)  # '1'..'3' = blocks above base (H=2..4)
    for x1, z1, x2, z2 in TRENCHES:
        for x, z in cells_in_rect(x1, z1, x2, z2):
            height[(x, z)] = 0
            kind[(x, z)] = "t"
    for x1, z1, x2, z2 in PONDS:
        for x, z in cells_in_rect(x1, z1, x2, z2):
            height[(x, z)] = 0
            kind[(x, z)] = "~"
    for x1, z1, x2, z2 in FENCES:
        for x, z in cells_in_rect(x1, z1, x2, z2):
            obstacle.add((x, z))
            kind[(x, z)] = "f"
    for x1, z1, x2, z2 in COBBLE_WALLS:
        for x, z in cells_in_rect(x1, z1, x2, z2):
            obstacle.add((x, z))
            kind[(x, z)] = "w"
    for x1, z1, x2, z2 in PILLARS:
        for x, z in cells_in_rect(x1, z1, x2, z2):
            obstacle.add((x, z))
            kind[(x, z)] = "P"

    # sanity: obstacles must sit on base ground H=1
    for (x, z) in obstacle:
        if height[(x, z)] != 1:
            raise ValueError(f"obstacle at {(x, z)} is not on base H=1 (H={height[(x, z)]})")
    return height, kind, obstacle


def feet_y(h):
    # bedrock top at y=-63 -> feet y = -63 + H
    return -63 + h


def free_spawn_cells(height, kind, obstacle):
    cells = []
    for (x, z), h in height.items():
        if (x, z) in obstacle or kind[(x, z)] in ("~", "t"):
            continue
        cells.append((x, z, feet_y(h), kind[(x, z)]))
    return cells


def arena_commands():
    """Commands to build/rebuild the arena in a fresh bedrock-only superflat world."""
    cmds = []
    # base floor + clear anything above
    cmds.append(f"fill 0 {FLOOR_BLOCK_Y} 0 {SIZE - 1} {FLOOR_BLOCK_Y} {SIZE - 1} minecraft:grass_block")
    cmds.append(f"fill 0 {FLOOR_BLOCK_Y + 1} 0 {SIZE - 1} {BASE_BLOCK_Y + 12} {SIZE - 1} minecraft:air")
    # perimeter walls
    cmds.append(f"fill -1 {FLOOR_BLOCK_Y} -1 -1 {WALL_TOP_Y} {SIZE} minecraft:stone_bricks")
    cmds.append(f"fill {SIZE} {FLOOR_BLOCK_Y} -1 {SIZE} {WALL_TOP_Y} {SIZE} minecraft:stone_bricks")
    cmds.append(f"fill 0 {FLOOR_BLOCK_Y} -1 {SIZE - 1} {WALL_TOP_Y} -1 minecraft:stone_bricks")
    cmds.append(f"fill 0 {FLOOR_BLOCK_Y} {SIZE} {SIZE - 1} {WALL_TOP_Y} {SIZE} minecraft:stone_bricks")
    # hills/terraces (bottom-up order as listed)
    for x1, z1, x2, z2, h, block in HILLS:
        y = FLOOR_BLOCK_Y + (h - 1)
        cmds.append(f"fill {x1} {y} {z1} {x2} {y} {z2} {block}")
    # trenches -> uncover bedrock
    for x1, z1, x2, z2 in TRENCHES:
        cmds.append(f"fill {x1} {FLOOR_BLOCK_Y} {z1} {x2} {FLOOR_BLOCK_Y} {z2} minecraft:air")
    # ponds -> one-deep water on bedrock
    for x1, z1, x2, z2 in PONDS:
        cmds.append(f"fill {x1} {FLOOR_BLOCK_Y} {z1} {x2} {FLOOR_BLOCK_Y} {z2} minecraft:water")
    # obstacles
    for x1, z1, x2, z2 in FENCES:
        cmds.append(f"fill {x1} {FLOOR_BLOCK_Y + 1} {z1} {x2} {FLOOR_BLOCK_Y + 1} {z2} minecraft:oak_fence")
    for x1, z1, x2, z2 in COBBLE_WALLS:
        cmds.append(f"fill {x1} {FLOOR_BLOCK_Y + 1} {z1} {x2} {FLOOR_BLOCK_Y + 2} {z2} minecraft:cobblestone_wall")
    for x1, z1, x2, z2 in PILLARS:
        cmds.append(f"fill {x1} {FLOOR_BLOCK_Y + 1} {z1} {x2} {FLOOR_BLOCK_Y + 3} {z2} minecraft:stone_bricks")
    return cmds


def choose_spawn_cells(height, kind, obstacle, villagers=50, zombies=1000, seed=20261218):
    free = free_spawn_cells(height, kind, obstacle)
    rng = random.Random(seed)

    # 1) villagers: greedy Poisson-like spread, prefer cells with min spacing >= 5
    villager_cells = []
    candidates = free[:]
    rng.shuffle(candidates)
    for min_dist in (7, 6, 5, 4, 3):
        villager_cells = []
        for cell in candidates:
            x, z = cell[0], cell[1]
            if all((x - vx) ** 2 + (z - vz) ** 2 >= min_dist * min_dist for vx, vz, _, _ in villager_cells):
                villager_cells.append(cell)
                if len(villager_cells) == villagers:
                    break
        if len(villager_cells) == villagers:
            break
    if len(villager_cells) != villagers:
        raise RuntimeError(f"only placed {len(villager_cells)} villagers")

    chosen = {(c[0], c[1]) for c in villager_cells}
    remaining = [c for c in free if (c[0], c[1]) not in chosen]
    rng.shuffle(remaining)
    if len(remaining) < zombies:
        raise RuntimeError(f"not enough free cells: need {zombies}, have {len(remaining)}")
    zombie_cells = remaining[:zombies]
    return villager_cells, zombie_cells, free


def spawn_commands(villager_cells, zombie_cells):
    """Interleave villagers and zombies roughly spatially for a uniform initial fill."""
    entries = []
    for (x, z, y, _k) in villager_cells:
        entries.append((x, z, f"summon minecraft:villager {x + 0.5} {y} {z + 0.5} "
                              "{PersistenceRequired:1b,ActiveEffects:[{Id:11b,Amplifier:4b,Duration:200000,ShowParticles:0b}]}"))
    for (x, z, y, _k) in zombie_cells:
        entries.append((x, z, "summon minecraft:zombie %.1f %d %.1f {PersistenceRequired:1b}" % (x + 0.5, y, z + 0.5)))
    entries.sort(key=lambda e: (e[1], e[0]))
    return [e[2] for e in entries]


def ascii_map(height, kind):
    lines = []
    for z in range(SIZE):
        lines.append("".join(kind[(x, z)] for x in range(SIZE)))
    return "\n".join(lines)


if __name__ == "__main__":
    height, kind, obstacle = layout()
    v, zc, free = choose_spawn_cells(height, kind, obstacle)
    print(f"free spawn cells: {len(free)}; villagers: {len(v)}; zombies: {len(zc)}")
    counts = {}
    for c in free:
        counts[c[3]] = counts.get(c[3], 0) + 1
    print("free cell kinds ('.'=base, '1'-'3'=hill levels above base):", counts)
    print(ascii_map(height, kind))
