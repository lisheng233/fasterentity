#!/usr/bin/env python3
"""Map SRG method names in spark analyzer output to Mojang names using build/createMcpToSrg/output.tsrg."""
import re
import sys
from pathlib import Path

BASE = Path(__file__).resolve().parent.parent
TSRG = BASE / "build" / "createMcpToSrg" / "output.tsrg"

def load():
    by_cls = {}
    global_map = {}
    cls = None
    for line in open(TSRG, encoding="utf-8"):
        if not line.startswith(("\t", " ")):
            line = line.strip()
            if line:
                parts = line.split()
                cls = parts[-1] if len(parts) > 1 else parts[0]
            continue
        p = line.strip().split()
        if len(p) >= 3 and p[-1].startswith(("m_", "f_")):
            simple = cls.split("/")[-1]
            by_cls.setdefault((simple, p[-1]), p[0])
            global_map.setdefault(p[-1], []).append(p[0])
    return by_cls, global_map

BY_CLS, GLOBAL = load()
PAT = re.compile(r"([A-Za-z0-9_$]+)\.(m_\d+_|f_\d+_)\b")

def replace(m):
    simple, srg = m.group(1), m.group(2)
    name = BY_CLS.get((simple, srg))
    if name:
        return f"{simple}.{name}"
    g = GLOBAL.get(srg)
    if g:
        return f"{simple}.{g[0]}"
    return m.group(0)

def main():
    src = Path(sys.argv[1])
    dst = Path(sys.argv[2]) if len(sys.argv) > 2 else None
    out = PAT.sub(replace, src.read_text(encoding="utf-8", errors="replace"))
    if dst:
        dst.write_text(out, encoding="utf-8")
    else:
        sys.stdout.buffer.write(out.encode("utf-8"))

if __name__ == "__main__":
    main()
