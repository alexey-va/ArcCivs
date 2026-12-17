#!/usr/bin/env python3
"""Find sites worth revisiting in player block-scans and a Civs layout terrain export.

Each scan is independent. A step measures adjacent block Y. Reachability needs a
walk, and coarse dirt may be a paid job in progress. Coordinates are XYZ, scan
and building indices start at 1. Never use findings as edit instructions.
"""
import argparse
import json
from collections import Counter, defaultdict
from math import floor
from pathlib import Path


PAVEMENT = {"coarse_dirt", "dirt_path"}
SOIL = {"grass_block", "coarse_dirt", "dirt", "stone", "gravel", "podzol", "rooted_dirt"}
FACING = {"north": (0, -1), "east": (1, 0), "south": (0, 1), "west": (-1, 0)}
# Four rises and one possible shelf. Match CivsSlopeContour.REACH.
SHOULDER = 5
PLANTS = {"short_grass", "tall_grass", "short_dry_grass", "tall_dry_grass", "fern", "large_fern",
          "wildflowers", "pink_petals", "leaf_litter", "moss_carpet", "dandelion", "poppy", "bush",
          "firefly_bush", "dead_bush", "oxeye_daisy", "open_eyeblossom", "closed_eyeblossom",
          "blue_orchid", "allium", "azure_bluet", "red_tulip", "orange_tulip", "white_tulip",
          "pink_tulip", "cornflower", "lily_of_the_valley", "rose_bush", "peony", "sunflower", "lilac"}
COVER = PLANTS | {"air", "cave_air", "void_air", "torch"}
FLAT_MOSS = {"bottom": True, **dict.fromkeys(FACING, "none")}


def corridor(layout, routes, city):
    """Scope to the three-wide footprint. A planned Y never replaces a measured Y."""
    name = layout.get("city", {}).get("name")
    if city and name and city != name:
        raise ValueError("city does not match layout")
    if routes is None:
        paths = [route["positions"] for route in layout.get("access_routes", [])]
    else:
        town = city or name or (next(iter(routes)) if len(routes) == 1 else None)
        if town not in routes:
            raise ValueError("select one city from the routes file with --city")
        paths = [(owner.get("override") or {}).get("route") or owner["route"]
                 for owner in routes[town].values()]
    area = set()
    for path in paths:
        for p in path:
            x, z = (p["x"], p["z"]) if isinstance(p, dict) else (p[0], p[2])
            area.update((x + dx, z + dz) for dx in (-1, 0, 1) for dz in (-1, 0, 1))
    if routes is not None and not area:
        raise ValueError("selected city has no measured routes")
    return area


def xyz(block):
    return [block["x"], block["y"], block["z"]]


def runs(pairs, kind, evidence):
    """Collapse contiguous parallel joins; keep the worst observed pair in each run."""
    groups = defaultdict(list)
    for a, b in pairs:
        dx, dz = b["x"] - a["x"], b["z"] - a["z"]
        groups[dx, dz, a["x"] if dx else a["z"]].append((a["z"] if dx else a["x"], a, b))
    for key in sorted(groups):
        samples = sorted(groups[key], key=lambda item: item[0])
        first = 0
        for i in range(len(samples)):
            if i + 1 < len(samples) and samples[i + 1][0] == samples[i][0] + 1:
                continue
            _, a, b = max(samples[first:i + 1], key=lambda s: abs(s[1]["y"] - s[2]["y"]))
            yield dict(kind=kind, evidence=evidence, at=xyz(a), adjacent=xyz(b),
                       max_step=abs(a["y"] - b["y"]), length=i - first + 1,
                       start=xyz(samples[first][1]), end=xyz(samples[i][1]))
            first = i + 1


def roads(scan, area):
    scan = scan.get("terrain", scan)
    if scan.get("error"):
        raise ValueError("unsuccessful block-scan")
    top, material, border, plants = {}, {}, {}, {}
    ceiling = None
    if "yRadius" in scan:
        ceiling = floor(scan["origin"]["y"]) + scan["yRadius"]
    for block in scan["blocks"]:
        x, y, z = xyz(block)
        p = x, z
        name = block["name"]
        flat_moss = name == "pale_moss_carpet" and block.get("properties") == FLAT_MOSS
        if name in COVER or flat_moss:
            if (name in PLANTS or flat_moss) and (ceiling is None or y < ceiling):
                plants[x, y-1, z] = name
            continue
        if area and p not in area:
            # A noticeboard or a side entrance behind the curb may lie beyond the mask.
            # Keep their blocks as evidence only. They are never road candidates.
            if (name in {"stripped_spruce_log", "smooth_sandstone", "barrel"}
                    or name in PAVEMENT or name.endswith("_stairs")):
                material[x, y, z] = name
            # Keep only immediate neighbours as evidence. They are never road candidates.
            if any((x+dx, z+dz) in area for dx, dz in FACING.values()) and (p not in border or border[p]["y"] < y):
                border[p] = block
            continue
        material[x, y, z] = name
        if p not in top or top[p]["y"] < y:
            top[p] = block
    # Unknown columns and clipped columns are not pits. Never fill gaps using another scan.
    clipped = {p for p, b in top.items() if ceiling is not None and b["y"] >= ceiling}
    for p in clipped:
        del top[p]
    if ceiling is not None:
        border = {p: b for p, b in border.items() if b["y"] < ceiling}
    paved = {p: b for p, b in top.items() if b["name"] in PAVEMENT}
    stairs = {p: b for p, b in top.items() if b["name"].endswith("_stairs")}
    findings, ledges, seams = [], [], []
    checked = 0
    for (x, z), block in sorted(top.items()):
        if block["name"] not in PAVEMENT and not (area and block["name"] == "dirt"):
            continue
        neighbours = [paved.get((x + dx, z + dz)) for dx, dz in FACING.values()]
        if all(neighbours):
            checked += 1
            high = [q for q in neighbours if q["y"] > block["y"]]
            if len(high) >= 3:
                findings.append(dict(kind="road_notch", evidence="blocks", at=xyz(block),
                                     higher_neighbours=[xyz(q) for q in high]))
        if block["name"] not in PAVEMENT:
            continue
        for side in (paved.get((x + 1, z)), paved.get((x, z + 1))):
            if side is None:
                continue
            if abs(side["y"] - block["y"]) >= 2:
                ledges.append((block, side))
            elif side["name"] != block["name"]:
                seams.append((block, side) if block["name"] == "coarse_dirt" else (side, block))
    findings.extend(runs(ledges, "road_ledge", "blocks"))
    findings.extend(runs(seams, "unfinished_seam", "construction_stage"))
    findings.extend(crossing_curbs(top, paved, material))
    findings.extend(vegetated_curbs(plants, top, border, paved, material))
    findings.extend(stair_checks(stairs, top, material, paved, area, border))
    unknown = sum((b.get("properties") or {}).get("facing") not in FACING for b in stairs.values())
    coverage = dict(observed_columns=len(top), clipped_columns=len(clipped), notch_checks=checked,
                    road_tops=dict(Counter(b["name"] for b in paved.values())),
                    stairs=len(stairs), stairs_without_facing=unknown)
    return coverage, findings


def incomplete_stair_rows(straight, top, paved):
    """Look across a flight, including an empty middle between two aligned treads.

    Both three-wide landings must be visible in this scan. Allow another stair
    on either landing, but require pavement to distinguish a street from a roof.
    """
    complete, possible = set(), {}
    for (x, z), (y, facing) in straight.items():
        dx, dz = FACING[facing]
        sx, sz = abs(dz), abs(dx)
        name = top[x, z]["name"]
        for offset in (-1, 0, 1):
            row = tuple((x + i*sx, z + i*sz) for i in range(offset-1, offset+2))
            matching = tuple(p for p in row if straight.get(p) == (y, facing) and top[p]["name"] == name)
            if len(matching) == 3:
                complete.update(row)
                continue
            gaps = [p for p in row if p not in matching]
            if any(p not in top or top[p]["y"] not in (y-1, y) for p in gaps):
                continue
            if any(p not in paved and not (top[p]["name"].endswith("_stairs")
                    and (top[p].get("properties") or {}).get("facing") in FACING) for p in gaps):
                continue
            low = [(a-dx, b-dz) for a, b in row]
            high = [(a+dx, b+dz) for a, b in row]
            if not any(p in paved for p in low + high):
                continue
            if not all(p in paved and paved[p]["y"] == y-1 or straight.get(p) == (y-1, facing) for p in low):
                continue
            if not all(p in paved and paved[p]["y"] == y or straight.get(p) == (y+1, facing) for p in high):
                continue
            if len(matching) == 1:
                # One tread does not establish a width. Require a bounded path
                # and two visible pavement cells, never infer them from air.
                a, b = low[1]
                edges = [(a + sign*2*sx, b + sign*2*sz) for sign in (-1, 1)]
                if not all(p in paved for p in low + gaps) or not all(
                        p in top and top[p]["name"] in SOIL - PAVEMENT for p in edges):
                    continue
            # At a wide junction both edges can be paved. Prefer the actual
            # recess or a conflicting stair over a flush shoulder.
            rank = (sum(top[p]["y"] for p in gaps), sum(p in paved for p in gaps), row)
            if matching not in possible or rank < possible[matching][0]:
                possible[matching] = rank, dict(kind="incomplete_stair_row", evidence="review",
                    at=xyz(top[matching[0]]), facing=facing, material=name, aligned=len(matching),
                    gaps=[xyz(top[p]) for p in gaps])
    for group in sorted(possible, key=lambda g: (-len(g), g)):
        if complete.isdisjoint(group):
            yield possible[group][1]
            complete.update(group)


def stair_crests(straight, top, paved):
    """Look for a three-wide rise immediately followed by a descent, without a landing."""
    for (x, z), (y, facing) in sorted(straight.items()):
        # Inspect a pair from one side only. Both outer rows must be observed.
        if facing not in ("east", "south"):
            continue
        dx, dz = FACING[facing]
        reverse = "west" if dx else "north"
        def row(i):
            return [(x+i*dx+l*dz, z+i*dz-l*dx) for l in (-1, 0, 1)]
        if not (all(straight.get(p) == (y, facing) for p in row(0))
                and all(straight.get(p) == (y, reverse) for p in row(1))):
            continue
        if not any(p in paved for p in row(-1) + row(2)):
            continue
        if all((p in paved and paved[p]["y"] in (y-1, y)) or straight.get(p) == (y-1, direction)
               for i, direction in ((-1, facing), (2, reverse)) for p in row(i)):
            yield dict(kind="stair_crest", evidence="review", at=xyz(top[x, z]),
                       adjacent=xyz(top[x+dx, z+dz]), facing=facing)


def faces_board(strip, y, u, v, material):
    """The control sits over the middle lane, immediately before the timber/sandstone frame."""
    x, z = strip[1]
    return (material.get((x+u, y+1, z+v)) == "barrel"
            and all(material.get((a+u, y, b+v)) in PAVEMENT
                    and material.get((a+2*u, y+1, b+2*v)) == "stripped_spruce_log"
                    and material.get((a+2*u, y+2, b+2*v)) == "smooth_sandstone"
                    for a, b in strip))


def vegetated_curbs(plants, top, border, paved, material):
    """A plant on turf interrupts an observed level edge. Never extrapolate a free end."""
    def surface(p):
        return top.get(p) or border.get(p)

    for (x, y, z), plant in sorted(plants.items()):
        ground = surface((x, z))
        if not ground or ground["y"] != y or ground["name"] != "grass_block":
            continue

        def flat(p):
            return p in paved and paved[p]["y"] == y

        def curb(p):
            b = surface(p)
            return b and b["y"] == y and b["name"] == "andesite"

        for dx, dz in FACING.values():
            def at(side, depth):
                return x+dx*depth-dz*side, z+dz*depth+dx*side

            if not all(flat(at(s, i)) for s in (-1, 0, 1) for i in (1, 2, 3)):
                continue
            if curb(at(-1, 0)) and curb(at(1, 0)):
                a, b = at(0, -1)
                back = (material.get((a, y+h, b), "") for h in (-1, 0, 1))
                if any(name in PAVEMENT or name.endswith("_stairs") for name in back):
                    continue
                shape = "straight"
            else:
                # A corner must turn along a second full street, or frame a verified board mouth.
                sign = 1 if curb(at(-1, 0)) else -1
                strip = [at(sign*i, 0) for i in (1, 2, 3)]
                if not (curb(at(-sign, 0)) and curb(at(-2*sign, 0)) and all(map(flat, strip))):
                    continue
                if (curb(at(0, -1)) and curb(at(0, -2))
                        and all(flat(at(sign*i, j)) for i in (1, 2, 3) for j in (-1, -2))):
                    shape = "corner"
                elif curb(at(4*sign, 0)) and faces_board(strip, y, -dx, -dz, material):
                    shape = "board"
                else:
                    continue
            yield dict(kind="vegetated_curb_gap", evidence="review", at=xyz(ground), plant=plant, shape=shape)
            break


def crossing_curbs(top, paved, material):
    """Distinguish a through road from a three-wide entrance terminating at a board."""
    for (x, z), centre in sorted(top.items()):
        if centre["name"] != "andesite":
            continue
        y = centre["y"]
        for dx, dz in ((1, 0), (0, 1)):
            strip = [(x-lane*dz, z+lane*dx) for lane in (-1, 0, 1)]
            if not all(p in top and top[p]["name"] == "andesite" and top[p]["y"] == y for p in strip):
                continue
            sides = [(a+direction*dx, b+direction*dz) for a, b in strip for direction in (-1, 1)]
            if all(p in paved and paved[p]["y"] == y for p in sides):
                yield dict(kind="curb_across_road", evidence="blocks", at=xyz(centre),
                           start=xyz(top[strip[0]]), end=xyz(top[strip[2]]), length=3)
                continue
            for direction in (-1, 1):
                u, v = direction * dx, direction * dz
                approach = ((a-i*u, b-i*v) for a, b in strip for i in (1, 2))
                if faces_board(strip, y, u, v, material) and all(p in paved and paved[p]["y"] == y for p in approach):
                    yield dict(kind="curb_at_board", evidence="blocks", at=xyz(centre),
                               start=xyz(top[strip[0]]), end=xyz(top[strip[2]]), length=3)
                    break


def high_stair_banks(straight, top, paved, border):
    """Trace complete rows uphill from a measured landing, never from a stair-shaped roof."""
    checked, banks = set(), []
    for (x, z), (y, facing) in sorted(straight.items()):
        dx, dz = FACING[facing]
        row = [(x+side*dz, z-side*dx) for side in (-1, 0, 1)]
        if not all((a-dx, b-dz) in paved and paved[a-dx, b-dz]["y"] == y-1 for a, b in row):
            continue
        while (x, z) not in checked and all(straight.get(p) == (y, facing) and
                                            top[p]["name"] == top[x, z]["name"] for p in row):
            checked.add((x, z))
            for sign in (-1, 1):
                p = (x+2*sign*dz, z-2*sign*dx)
                side = top.get(p) or border.get(p)
                if side and side["name"] in SOIL - PAVEMENT and side["y"] > y+1:
                    banks.append((top[row[1+sign]], side))
            x, y, z = x+dx, y+1, z+dz
            row = [(a+dx, b+dz) for a, b in row]
    yield from runs(banks, "high_stair_bank", "blocks")


def stair_checks(stairs, top, material, paved, area, border):
    straight = {}
    for p, stair in stairs.items():
        props = stair.get("properties") or {}
        if (props.get("shape", "straight") == "straight" and props.get("half", "bottom") == "bottom"
                and props.get("waterlogged") not in (True, "true") and props.get("facing") in FACING):
            straight[p] = stair["y"], props["facing"]
    yield from incomplete_stair_rows(straight, top, paved)
    yield from stair_crests(straight, top, paved)
    yield from high_stair_banks(straight, top, paved, border)
    for (x, z), step in sorted(straight.items()):
        stair = stairs[x, z]
        height, facing = step
        dx, dz = FACING[facing]
        foot = top.get((x - dx, z - dz))
        # A paid single tread behind the gap is no longer counted as pavement above.
        if foot and foot["name"] in PAVEMENT and foot["y"] == height - 1:
            approach = paved.get((x - 2*dx, z - 2*dz))
            edges = [paved.get((x - dx + sign*dz, z - dz + sign*dx)) for sign in (-1, 1)]
            if approach and approach["y"] in (foot["y"], height) and all(edges):
                high = [edge for edge in edges if edge["y"] == height]
                notch = len(high) == 2
                if notch and approach["y"] == height:
                    high.append(approach)
                # One of the two shoulders can already be paved at the lower grade.
                # Require the entire upper row and the landing behind the displaced tread.
                if len(high) == 1 and approach["y"] == foot["y"] and min(edge["y"] for edge in edges) == foot["y"]:
                    upper = [paved.get((x + sign*dz, z - sign*dx)) for sign in (-1, 1)]
                    upper.append(paved.get((x + dx, z + dz)))
                    notch = all(b and b["y"] == height for b in upper)
                if notch:
                    yield dict(kind="stair_notch", evidence="review", at=xyz(foot), stair=xyz(stair),
                               higher_neighbours=[xyz(edge) for edge in high])
        if (foot and foot["name"].endswith("_planks") and foot["y"] == height - 1
                and material.get((x - dx, foot["y"] - 1, z - dz)) in SOIL
                and (x - 2*dx, z - 2*dz) in paved):
            yield dict(kind="plank_landing", evidence="review", at=xyz(foot), stair=xyz(stair))
        # A roof edge may overhang a path in plan view. A landing must actually meet it.
        if not area and not any(p in paved and paved[p]["y"] in (height - 1, height)
                                for p in ((x + u, z + v) for u, v in FACING.values())):
            continue
        # Compare adjacent lanes once. Both corners of the square must be observed:
        # a partial scan cannot exclude an aligned step in the same row.
        sx, sz = abs(dz), abs(dx)
        across = x + sx, z + sz
        if across not in top or straight.get(across) == step:
            continue
        for sign in (-1, 1):
            along = x + sign*dx, z + sign*dz
            diagonal = along[0] + sx, along[1] + sz
            if along in top and straight.get(along) != step and straight.get(diagonal) == step:
                yield dict(kind="offset_stairs", evidence="blocks", at=xyz(stair),
                           adjacent=xyz(stairs[diagonal]), facing=facing)


def surface_columns(surface):
    if "columns" in surface:
        yield from surface["columns"]
        return
    # The compact local projection stores dense rows with X changing fastest.
    box, keys, rows = surface["bounds"], surface["keys"], surface["rows"]
    width = box["max_x"] - box["min_x"] + 1
    if width <= 0 or len(rows) != width * (box["max_z"] - box["min_z"] + 1):
        raise ValueError("incomplete layout projection")
    if "loaded" not in keys and surface["coverage"]["unloaded"] != 0:
        raise ValueError("partial layout needs per-column loaded flags")
    for i, row in enumerate(rows):
        if len(row) != len(keys):
            raise ValueError("missing column fields")
        yield dict(zip(keys, row), x=box["min_x"] + i % width, z=box["min_z"] + i // width)


def corner_checks(ground, x, z, dx, dz, grade):
    """Only inspect outer diagonals reached from both sides of a continuous terrace."""
    rim = ground.get((x, z))
    if not rim or rim["y"] != grade:
        return
    smooth = {(0, 0): rim}
    for depth in range(1, SHOULDER + 1):
        for i in range(depth + 1):
            j = depth - i
            point = ground.get((x + dx*i, z + dz*j))
            if not point:
                continue
            sides = ([smooth.get((i - 1, j))] if i else []) + ([smooth.get((i, j - 1))] if j else [])
            if not all(sides):
                continue
            steps = [s["y"] - point["y"] for s in sides]
            if max(map(abs, steps)) <= 1:
                smooth[i, j] = point
            if i and j:
                yield point, sides, steps


def platforms(layout):
    ground, findings = {}, []
    if not layout.get("surface"):
        raise ValueError("capture a layout with terrain")
    for row in surface_columns(layout["surface"]):
        if (row.get("loaded", True) and row["natural"] and not row["dirt_path"]
                and row.get("water_top_y") is None and row["ground_y"] is not None):
            x, z = row["x"], row["z"]
            ground[x, z] = dict(x=x, y=row["ground_y"], z=z)
    counts = dict(platform_checks=0, platform_join_checks=0, corner_checks=0)
    for index, building in enumerate(layout["buildings"], 1):
        if building["phase"] != "ACTIVE" or building["type"] in {"ROAD", "WALL", "GATE", "DECORATION", "QUARRY"}:
            continue
        bounds = building["actual_bounds"]
        lo, hi = bounds["min"], bounds["max"]
        grade = building["anchor"]["y"]
        # A corner can have two smooth side profiles but a missing diagonal join.
        for x, dx in ((lo["x"], -1), (hi["x"], 1)):
            for z, dz in ((lo["z"], -1), (hi["z"], 1)):
                for diagonal, sides, steps in corner_checks(ground, x, z, dx, dz, grade):
                    counts["corner_checks"] += 1
                    if min(steps) >= 2 or max(steps) <= -2:
                        findings.append(dict(kind="platform_corner", building_index=index, evidence="layout_review",
                                             at=xyz(diagonal), sides=[xyz(s) for s in sides],
                                             max_step=max(map(abs, steps))))
        for face, (dx, dz) in FACING.items():
            axis = "x" if dz else "z"
            edge = hi if dx + dz > 0 else lo
            cuts, fills, joins, previous = [], [], [], []
            for i in range(lo[axis], hi[axis] + 1):
                x, z = (i, edge["z"]) if dz else (edge["x"], i)
                inside = ground.get((x, z))
                if not inside or inside["y"] != grade:
                    previous = []
                    continue
                # Follow adjacent rays through the grading band. Stop at
                # the first cliff or unknown column, without expecting uniform widths.
                ray = [inside]
                for d in range(1, SHOULDER + 1):
                    point = ground.get((x + dx*d, z + dz*d))
                    if not point:
                        break
                    ray.append(point)
                    if d == 1:
                        counts["platform_checks"] += 1
                        if abs(point["y"] - grade) >= 2:
                            (cuts if point["y"] > grade else fills).append((inside, point))
                    if abs(point["y"] - ray[-2]["y"]) >= 2:
                        break
                for a, b in zip(previous[1:], ray[1:]):
                    counts["platform_join_checks"] += 1
                    if abs(a["y"] - b["y"]) >= 2:
                        joins.append((a, b))
                        break
                previous = ray
            for pairs, kind in ((cuts, "platform_cut"), (fills, "platform_drop"), (joins, "platform_seam")):
                findings.extend(dict(f, building_index=index, face=face)
                                for f in runs(pairs, kind, "layout_review"))
    return counts, findings


def audit(scans, layout=None, routes=None, city=None):
    area = corridor(layout or {}, routes, city)
    result = {"scope": "route_footprint" if area else "materials_only", "scans": [], "findings": []}
    seen = {}
    for index, scan in enumerate(scans, 1):
        coverage, features = roads(scan, area)
        result["scans"].append(coverage)
        # Never combine partial observations. Merge only identical, independently proved defects.
        for feature in features:
            key = json.dumps(feature, sort_keys=True)
            if key in seen:
                seen[key].setdefault("also_in", []).append(index)
            else:
                seen[key] = dict(feature, scan=index)
                result["findings"].append(seen[key])
    if layout is not None:
        coverage, edges = platforms(layout)
        result.update(coverage)
        result["findings"].extend(edges)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scans", type=Path, nargs="*", help="one block-scan JSON per file, in order")
    parser.add_argument("--layout", type=Path, help="debug layout with terrain (raw or dense local projection)")
    parser.add_argument("--routes", type=Path, help="optional city -> owner -> route/override.route (feet XYZ)")
    parser.add_argument("--city", help="select city in --routes when not supplied by --layout")
    parser.add_argument("--output", type=Path, help="write JSON here instead of stdout")
    args = parser.parse_args()
    if not args.scans and not args.layout:
        parser.error("provide scans or --layout")

    def read(path):
        return json.loads(path.read_text(encoding="utf-8")) if path else None

    try:
        report = audit((read(p) for p in args.scans), read(args.layout), read(args.routes), args.city)
    except (ValueError, KeyError, TypeError, IndexError) as error:
        parser.error(f"invalid capture or layout: {error}")
    output = json.dumps(report, indent=2)
    if args.output:
        args.output.write_text(output + "\n", encoding="utf-8")
    else:
        print(output)


if __name__ == "__main__":
    main()
