#!/usr/bin/env python3
"""Pin surveyed v2 farm beds without changing the catalog recipe or its immutable building IDs.

Run with --library /path/to/private/library [--verify]. Only coordinates and hashes enter Git.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
from runpy import run_path
import sys

worksites = run_path(str(Path(__file__).with_name("generate-worksites.py")))
state_at, inside, EMPTY = (worksites[key] for key in ("state_at", "inside", "EMPTY"))
payload_path = run_path(str(Path(__file__).with_name("assemble-catalog.py")))["payload_path"]
curator = run_path(str(Path(__file__).with_name("curate-catalog.py")))
Scene, name = curator["Scene"], curator["name"]


def check_access(row, snapshot, farm):
    # Block-level route proof with operable doors/gates. Native collision and protection still apply.
    palette = snapshot["palette"]
    lookup = {state: i for i, state in enumerate(palette)}
    clear = {"minecraft:" + b for b in ("short_grass", "tall_grass", "fern", "dandelion", "poppy", "torch", "wall_torch")}
    registry = {name(s): {"boundingBox": "empty" if name(s) in clear else "block"} for s in palette}
    scene = Scene(row["size"], palette, (lookup[s] for s in snapshot["cells"]), row["origin"], {"blocks": registry})
    if row["worksite"]["farm"] != curator["worksite"](scene, "FARM", row["level"], None)["farm"]:
        return False  # Never pin a hand-edited field as the default to be replaced.
    reached, _ = scene.reachable()
    feet = {tuple(scene.relative(p)) for p in reached}
    assert tuple(farm["workEntry"]) in feet and all((x, y + 1, z) in feet for x, y, z in farm["soilCells"]), row["schematicId"]
    return True


def embedded_farm(row, snapshot):
    """Only surveyed beds. A hut, pond or isolated decorative crop is not a field."""
    style, role, level = row["style"], row["family"].split("/")[-1], row["level"]
    # Keep one contiguous, irrigated bed across upgrades, within the original 80-plot limit.
    # x, y, z, width, depth, entrance, irrigation, expected plot count
    if style in {"medievaloak", "medievaldarkoak", "medievalbirch", "medievalspruce"} and role == "farmer":
        y = 1 if level == 1 else 0
        x, z, width, depth, entry, sources, expected = 7, -12, 9, 9, (6, -8), [
            (a, b) for b in (-9, -7) for a in (10, 12)], 72
        center = {"min": [10, y, -9], "max": [12, y + 2, -7]}
    else:
        center = None
        profiles = {
            ("antique", "farmer"): (6, 0, -17, 5, 11, (5, -12), [(8, -15), (8, -9)], 52),
            ("cavern", "farmer"): (9, 0, -13, 9, 9, (7, -9), [(13, -9)], 80),
            ("caledonia", "alfarmer"): (10, 0, -12, 7, 7, (9, -9),
                                        [(a, b) for b in (-12, -6) for a in (10, 16)], 41),
            ("functional-fantasy", "farmer"): (-17, 0, -13, 9, 9, (-7, -9),
                                               [(-13, -10), (-14, -9), (-12, -9), (-13, -8)], 76),
            ("frontier", "farmer"): (-13, 0, -32, 8, 9, (-9, -22), [(-9, -28)], 71),
        }
        if (style, role) not in profiles or style == "antique" and level == 1:
            return None
        x, y, z, width, depth, entry, sources, expected = profiles[style, role]
    water = [[a, y, b] for a, b in sources]
    covered = all("waterlogged=true" in state_at(snapshot, p) for p in water)
    assert covered or all(state_at(snapshot, p) == "minecraft:water[level=0]" for p in water)
    soil = []
    for b in range(z, z + depth):
        for a in range(x, x + width):
            p = [a, y, b]
            if center and inside(p, center) or state_at(snapshot, p).split("[")[0] not in {
                    "minecraft:farmland", "minecraft:dirt", "minecraft:grass_block"}:
                continue
            if any(state_at(snapshot, [a, y + dy, b]).split("[")[0] not in EMPTY for dy in (1, 2)):
                continue
            assert any(max(abs(a - w[0]), abs(b - w[2])) <= 4 for w in water)
            soil.append(p)
    assert len(soil) == expected, (row["schematicId"], len(soil))
    entrance = [entry[0], y + 1, entry[1]]
    entries = [entrance] + ([[11, y + 1, -13]] if center else [])
    gates = [p for p in entries if "_fence_gate[" in state_at(snapshot, p)]
    field = {"soilCells": soil, "irrigationCells": water, "irrigationExisting": True,
             "workEntry": entrance, "gateCells": gates}
    if covered:
        field["coveredIrrigation"] = True
    if center:
        field.update(preservedCenter=center, alternateEntry=entries[1])
    return field


def farm_overrides(library, atelier):
    sys.path.insert(0, str(atelier))
    from sponge import read_schematic
    catalog = json.loads((library / "civs/v2/catalog.json").read_text())
    profiles = []
    for row in catalog["entries"] + catalog.get("retainedEntries", []):
        if row.get("type") != "FARM" or row["verdict"] != "READY":
            continue
        identifier = row["schematicId"]
        blob = payload_path(library, identifier).read_bytes()
        assert hashlib.sha256(blob).hexdigest() == row["sha256"], identifier
        snapshot = read_schematic(blob)
        assert snapshot["size"] == row["size"] and snapshot["worldEditOffset"] == [-v for v in row["origin"]]
        field = embedded_farm(row, snapshot)
        if field is None or not check_access(row, snapshot, field):
            continue
        old = row["worksite"]["farm"]
        profile = next((p for p in profiles if p["before"] == old and p["farm"] == field), None)
        if profile is None:
            profile = {"before": old, "farm": field, "sources": {}}
            profiles.append(profile)
        profile["sources"][identifier] = row["sha256"]
    return profiles


def main():
    root = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--library", type=Path, required=True)
    parser.add_argument("--atelier", type=Path, default=root.parent / "ruscrafting-ops/scripts/location-atelier")
    parser.add_argument("--output", type=Path, default=root / "src/main/resources/farm-beds.json")
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args()
    profiles = farm_overrides(args.library, args.atelier.resolve())
    payload = "[\n" + ",\n".join(json.dumps(p, separators=(",", ":")) for p in profiles) + "\n]\n"
    if args.verify:
        assert args.output.read_text() == payload, "Regenerate stale farm beds"
    else:
        args.output.write_text(payload)
    print(json.dumps({"farms": sum(len(p["sources"]) for p in profiles), "profiles": len(profiles)}))


if __name__ == "__main__":
    main()
