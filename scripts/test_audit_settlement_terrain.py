import json
import unittest

from audit_settlement_terrain import audit


def block(x, y, z, name="dirt_path", **props):
    return dict(x=x, y=y, z=z, name=name, properties=props)


def features(blocks, **options):
    return audit([{"blocks": blocks}], **options)["findings"]


def rim_layout():
    building = dict(type="TOWN_HALL", phase="ACTIVE", anchor={"y": 8},
                    actual_bounds={"min": {"x": -2, "z": 0}, "max": {"x": 1, "z": 1}})
    columns = [dict(x=x, z=z, loaded=True, natural=True, ground_y=y, dirt_path=False)
               for z, row in enumerate([[10, 11, 10, 8], [8]*4, [8]*4, [6, 4, 6, 7]], -1)
               for x, y in enumerate(row, -2)]
    return dict(buildings=[building], surface=dict(columns=columns), city=dict(name="private"))


class TerrainAuditTest(unittest.TestCase):
    def test_auto4_vegetated_curb_gaps_on_the_street_corner_and_board_mouth(self):
        for dx, dz in ((1, 0), (0, 1), (-1, 0), (0, -1)):
            def at(x, z, name="dirt_path", y=67):
                return block(x*dx-z*dz, y, x*dz+z*dx, name)
            def gaps(rows, **kwargs):
                return {(tuple(f["at"]), f["plant"], f["shape"]) for f in features(rows, **kwargs)
                        if f["kind"] == "vegetated_curb_gap"}
            # Relative to Auto4's oxeye daisy. The main street runs past a noticeboard.
            road = [at(x, z) for x in range(-6, 5) for z in (1, 2, 3)]
            road += [at(x, z) for x in (1, 2, 3) for z in (-5, -4, -3, -2, -1, 0, 4)]
            edge = [at(x, 0, "andesite") for x in (-6, -4, -3, -2, -1)]
            edge += [at(0, z, "andesite") for z in (-5, -4, -2, -1)]
            edge += [at(x, 4, "andesite") for x in (-2, -1, 4)]
            frame = [at(2, 5, "barrel", 68)]
            for x in (1, 2, 3):
                frame += [at(x, 5, "coarse_dirt"), at(x, 6, "stripped_spruce_log", 68),
                          at(x, 6, "smooth_sandstone", 69)]
            expected = set()
            for x, z, plant, shape in ((-5, 0, "bush", "straight"), (0, -3, "poppy", "straight"),
                                       (0, 0, "oxeye_daisy", "corner"), (0, 4, "bush", "board")):
                edge += [at(x, z, "grass_block"), at(x, z, plant, 68)]
                expected.add(((x*dx-z*dz, 67, x*dz+z*dx), plant, shape))
            routes = {"village": {"main": {"route": [[i*dx-2*dz, 68, i*dz+2*dx] for i in range(-6, 5)]},
                                  "cross": {"route": [[2*dx-i*dz, 68, 2*dz+i*dx] for i in range(-5, 5)]}}}
            self.assertEqual(gaps(road + edge + frame), expected)
            self.assertEqual(gaps(road + edge + frame, routes=routes), expected)
            # Paving ending beside a plant is insufficient without the measured board.
            self.assertEqual(gaps(road + edge + frame[:-1]), {f for f in expected if f[2] != "board"})

    def test_curb_gap_needs_a_plant_on_turf_and_a_full_flat_road_in_one_scan(self):
        def gaps(*scans, **kwargs):
            return [f for f in audit(scans, **kwargs)["findings"] if f["kind"] == "vegetated_curb_gap"]
        road = [block(x, 67, z) for x in (-1, 0, 1) for z in (1, 2, 3)]
        stones = [block(x, 67, 0, "andesite") for x in (-1, 1)]
        bush = [block(0, 67, 0, "grass_block"), block(0, 68, 0, "bush")]
        park = [block(0, 67, 0, "andesite"), block(0, 67, -1, "grass_block"), block(0, 68, -1, "bush")]
        full = dict(blocks=road + stones + bush)
        main = {"village": {"main": {"route": [[0, 68, 2]]}}}
        issue, = gaps(full, full)
        self.assertEqual(issue["also_in"], [2])
        for rows in (road + stones + park, road + stones + bush[:1], road + stones + bush[1:],
                     road + stones[:1] + bush, road + stones + bush + [block(0, 67, -1)],
                     road + stones + bush + [block(0, 68, -1, "oak_stairs")],
                     road[:-1] + [block(1, 67, 3, "oak_stairs")] + stones + bush,
                     road[:-1] + [block(1, 68, 3)] + stones + bush):
            self.assertFalse(gaps(dict(blocks=rows)))
            self.assertFalse(gaps(dict(blocks=rows), routes=main))
        self.assertFalse(gaps(dict(blocks=road + stones), dict(blocks=road + bush)))
        self.assertFalse(gaps(dict(full, origin={"y": 66}, yRadius=2)))

    def test_only_independent_plant_cover_can_interrupt_a_measured_curb(self):
        lane = [block(x, 67, z) for x in (-1, 0, 1) for z in (1, 2, 3)]
        edge = [block(x, 67, 0, "andesite" if x else "grass_block") for x in (-1, 0, 1)]
        moss = dict(bottom=True, east="none", north="none", south="none", west="none")

        def gaps(plant, **props):
            return [r["plant"] for r in features(lane + edge + [block(0, 68, 0, plant, **props)])
                    if r["kind"] == "vegetated_curb_gap"]

        for plant in ("wildflowers", "leaf_litter", "pink_petals", "moss_carpet", "lily_of_the_valley",
                      "tall_dry_grass", "sunflower", "large_fern", "firefly_bush"):
            self.assertEqual(gaps(plant), [plant])
        self.assertEqual(gaps("pale_moss_carpet", **moss), ["pale_moss_carpet"])
        for props in ({}, dict(moss, bottom=False), dict(moss, south="low"), dict(moss, west="tall")):
            self.assertFalse(gaps("pale_moss_carpet", **props))
        for name in ("potted_poppy", "wheat", "oak_sapling", "torch", "pale_hanging_moss"):
            self.assertFalse(gaps(name))

    def test_auto4_curb_at_the_noticeboard_needs_an_entrance_and_the_actual_frame(self):
        for dx, dz in ((1, 0), (0, 1), (-1, 0), (0, -1)):
            def at(i, lane, name, y=67):
                return block(dx*i-dz*lane, y, dz*i+dx*lane, name)
            def find(rows, **options):
                return [f for f in features(rows, **options) if f["kind"] == "curb_at_board"]
            approach = [at(i, lane, "coarse_dirt") for i in (-2, -1, 1) for lane in (-1, 0, 1)]
            frame = [at(1, 0, "barrel", 68)]
            for lane in (-1, 0, 1):
                frame += [at(2, lane, "stripped_spruce_log", 68), at(2, lane, "smooth_sandstone", 69)]
            curb = [at(0, lane, "andesite") for lane in (-1, 0, 1)]
            example = approach + frame + curb
            issue, = find(example)
            self.assertEqual(issue["at"], [0, 67, 0])
            self.assertEqual(issue["length"], 3)
            routes = {"village": {"board": {"route": [[dx*i, 68, dz*i] for i in (-2, -1, 0)]}}}
            self.assertEqual(find(example, routes=routes), [issue])
            self.assertFalse(find(example[:-1]))
            self.assertFalse(find(example[1:]))
            self.assertFalse(find(approach + curb + frame[:-1]))
            self.assertFalse(find(approach + curb + frame[1:]))
            self.assertFalse(find(approach + frame + [at(0, lane, "dirt_path") for lane in (-1, 0, 1)]))
            self.assertFalse(find(approach + frame + [at(0, lane, "andesite", 68) for lane in (-1, 0, 1)]))

    def test_auto2_eaves_three_blocks_above_a_path_are_not_offset_treads(self):
        steps = [block(0, 65, 0, "oak_stairs", facing="south"),
                 block(1, 65, 1, "cobblestone_stairs", facing="south")]
        court = [block(0, 62, -1), block(1, 62, 0), block(0, 62, 1)]
        self.assertFalse([f for f in features(steps + court) if f["kind"] == "offset_stairs"])
        for b in court:
            b["y"] = 64
        self.assertTrue([f for f in features(steps + court) if f["kind"] == "offset_stairs"])

    def test_auto4_curb_only_crosses_the_three_open_lanes(self):
        for dx, dz in ((1, 0), (0, 1)):
            def at(i, lane, name):
                return block(dx*i-dz*lane, 67, dz*i+dx*lane, name)
            def curbs(rows):
                return [f for f in features(rows) if f["kind"] == "curb_across_road"]
            # The outside pavement has a kerb, but no road on its other side.
            outer = [at(i, lane, "andesite") for i in range(-1, 2) for lane in (-2, 2)]
            entry = [at(i, lane, "coarse_dirt" if i < 0 else "dirt_path")
                     for i in (-1, 1) for lane in range(-1, 2)]
            bar = [at(0, lane, "andesite") for lane in (-1, 0, 1)]
            issue, = curbs(outer + entry + bar)
            self.assertEqual(issue["at"], [0, 67, 0])
            self.assertEqual(curbs(outer + entry + bar[1:]), [])
            self.assertEqual(curbs(outer + entry[:-1] + bar), [])
            self.assertEqual(curbs(outer + entry + [at(0, lane, "dirt_path") for lane in (-1, 0, 1)]), [])

    def test_auto4_high_banks_beside_complete_stairs_require_measured_soil_and_a_street_landing(self):
        for facing, (dx, dz) in {"north": (0, -1), "east": (1, 0), "south": (0, 1), "west": (-1, 0)}.items():
            def at(i, side, y, name, **props):
                return block(i*dx+side*dz, y, i*dz-side*dx, name, **props)
            def banks(rows, **kwargs):
                return [f for f in features(rows, **kwargs) if f["kind"] == "high_stair_bank"]
            flight = [at(i, side, 67+i, "oak_stairs", facing=facing)
                      for i in range(3) for side in (-1, 0, 1)]
            entry = [at(-1, side, 66, "dirt_path") for side in (-1, 0, 1)]
            shoulder = [at(i, -2, 70, "grass_block") for i in range(3)]
            wall = [at(i, 2, 71, "oak_planks") for i in range(3)]
            routes = {"village": {"lot": {"route": [[i*dx, 68+i, i*dz] for i in range(-1, 4)]}}}
            views = flight + entry + shoulder + wall
            issue, = banks(views, routes=routes)
            self.assertEqual((issue["max_step"], issue["length"]), (3, 2))
            self.assertEqual(banks(flight + shoulder), [])
            self.assertEqual(banks(flight + entry + wall), [])
            self.assertEqual(banks(flight + entry + [at(i, -2, 68+i, "grass_block") for i in range(3)]), [])
            clipped = {"origin": {"y": 66}, "yRadius": 4, "blocks": views}
            self.assertFalse(any(f["kind"] == "high_stair_bank" for f in audit([clipped])["findings"]))
            # Two different scans do not jointly prove a landing or a bank.
            scans = [dict(blocks=flight+entry), dict(blocks=flight+shoulder)]
            self.assertFalse(any(f["kind"] == "high_stair_bank" for f in audit(scans)["findings"]))

    def test_auto4_a_complete_flight_can_still_end_at_a_reverse_lip_and_a_trap(self):
        for facing, (dx, dz, reverse) in {"north": (0, -1, "south"), "east": (1, 0, "west"),
                                        "south": (0, 1, "north"), "west": (-1, 0, "east")}.items():
            def at(lane, i, y, name="coarse_dirt", **props):
                return block(i*dx+lane*dz, y, i*dz-lane*dx, name, **props)
            def issues(rows):
                return [f for f in features(rows) if f["kind"] in {"stair_notch", "stair_crest"}]
            road = [at(lane, i, 70+i, "oak_stairs", facing=facing)
                    for lane in (-1, 0, 1) for i in (-2, -1, 0)]
            rear = [at(lane, 3, 70) for lane in (-1, 0, 1)]
            lip = [at(lane, 1, 70, "oak_stairs", facing=reverse) for lane in (-1, 0, 1)]
            bad = [at(0, 2, 69, "dirt_path"), at(-1, 2, 70), at(1, 2, 70)]
            hits = issues(road + lip + bad + rear)
            self.assertCountEqual([h["kind"] for h in hits], ["stair_crest", "stair_notch"])
            hole = next(h for h in hits if h["kind"] == "stair_notch")
            self.assertEqual((hole["at"], len(hole["higher_neighbours"])), ([2*dx, 69, 2*dz], 3))
            self.assertFalse(issues(road + lip + bad[:1] + rear))
            self.assertCountEqual([h["kind"] for h in issues(road + lip + bad + rear[:1])], ["stair_crest"])
            self.assertCountEqual([h["kind"] for h in issues(road + lip[1:] + bad + rear)], ["stair_notch"])
            self.assertFalse(issues(road + lip + [at(lane, 2, 69, "oak_stairs", facing=reverse)
                                                 for lane in (-1, 0, 1)]))
            self.assertFalse(issues(road + rear + [at(lane, i, 70) for lane in (-1, 0, 1) for i in (1, 2)]))

    def test_three_lane_flight_catches_the_last_unfinished_tread_and_checks_the_same_row_again(self):
        # Auto1. Both landings are wider than three blocks at the junction.
        for facing, (dx, dz) in {"north": (0, -1), "east": (1, 0), "south": (0, 1), "west": (-1, 0)}.items():
            def at(lane, depth, y, name="dirt_path", **props):
                return block(depth*dx + lane*abs(dz), y, depth*dz + lane*abs(dx), name, **props)

            def defects(row):
                return [f for f in features(landings + row) if f["kind"] == "incomplete_stair_row"]

            landings = [at(lane, depth, 66 if depth < 0 else 67)
                        for lane in range(-2, 3) for depth in (-1, 1)]
            steps = [at(i, 0, 67, "spruce_stairs", facing=facing) for i in (-1, 0, 1)]
            for gap in (-1, 0, 1):
                pair = [step for i, step in enumerate(steps, -1) if i != gap]
                low = at(gap, 0, 66)
                finding, = defects(pair + [low, at(-2, 0, 67), at(2, 0, 67)])
                self.assertEqual((finding["aligned"], finding["facing"], finding["gaps"]),
                                 (2, facing, [[low["x"], 66, low["z"]]]))
                self.assertEqual(defects(pair), [])
            self.assertEqual(defects(steps + [at(-2, 0, 67), at(2, 0, 67)]), [])

    def test_row_checks_material_direction_height_and_both_landings_without_guessing_past_a_wall(self):
        steps = [block(0, 9, z, "oak_stairs", facing="east") for z in (-1, 0)]
        lower = [block(-1, 8, z) for z in (-1, 0, 1)]
        upper = [block(1, 10, z, "oak_stairs", facing="east") for z in (-1, 0, 1)]
        for bad in (block(0, 9, 1), block(0, 9, 1, "oak_stairs", facing="north"),
                    block(0, 9, 1, "spruce_stairs", facing="east"),
                    block(0, 8, 1, "oak_stairs", facing="east"),
                    block(0, 9, 1, "oak_stairs", facing="east", shape="inner_right")):
            hit, = features(steps + lower + upper + [bad])
            self.assertEqual((hit["kind"], hit["aligned"]), ("incomplete_stair_row", 2))
        for other in (block(0, 9, 1, "oak_stairs", facing="east"), block(0, 9, 1, "oak_stairs"),
                      block(0, 9, 1, "birch_planks"), block(0, 9, 1, "grass_block")):
            self.assertEqual(features(steps + lower + upper + [other]), [])
        gap = block(0, 8, 1)
        self.assertEqual(features(steps + lower[:-1] + upper + [gap]), [])
        self.assertEqual(features(steps + lower + upper[:-1] + [gap]), [])
        self.assertEqual(audit([dict(blocks=steps + lower + [gap]), dict(blocks=upper)])["findings"], [])

    def test_a_single_tread_needs_measured_three_wide_pavement_and_visible_verges(self):
        landings = [block(x, 8 + int(x > 0), z) for x in (-1, 1) for z in range(-1, 2)]
        verges = [block(-1, 8, z, "grass_block") for z in (-2, 2)]
        for lane in (-1, 0, 1):
            step = block(0, 9, lane, "oak_stairs", facing="east")
            ground = [block(0, 9, z) for z in range(-1, 2) if z != lane]
            row = landings + [step] + ground
            hit, = features(row + verges)
            self.assertEqual((hit["kind"], hit["aligned"], hit["gaps"]),
                             ("incomplete_stair_row", 1, [[0, 9, z] for z in range(-1, 2) if z != lane]))
            self.assertEqual(features(row + verges[:1]), [])
            self.assertEqual(features(row + [verges[0], block(-1, 8, 2)]), [])

    def test_notch_at_join_with_one_open_side_and_solid_floor(self):
        sides = [block(-1, 8, 0), block(1, 7, 0), block(0, 8, -1), block(0, 8, 1)]
        low = block(0, 7, 0)
        notch, = features(sides + [low])
        self.assertEqual((notch["kind"], notch["at"], len(notch["higher_neighbours"])),
                         ("road_notch", [0, 7, 0], 3))
        for top in [block(0, 8, 0), block(0, 8, 0, "oak_stairs", facing="west")]:
            self.assertEqual(features(sides + [low, top]), [])

    def test_an_old_tread_behind_the_notch_does_not_hide_the_two_high_shoulders(self):
        # Auto1, relative to (12256, 66, 9658). The builder paved one cell too far west.
        for facing, (dx, dz) in {"west": (-1, 0), "south": (0, 1)}.items():
            old = block(dx, 8, dz, "spruce_stairs", facing=facing)
            path = [block(0, 7, 0, "coarse_dirt"), block(-dx, 7, -dz, "coarse_dirt")]
            edges = [block(dz, 8, dx, "coarse_dirt"), block(-dz, 8, -dx, "coarse_dirt")]
            notch, = features(path + edges + [old])
            self.assertEqual((notch["kind"], notch["at"], notch["stair"]),
                             ("stair_notch", [0, 7, 0], [dx, 8, dz]))
            self.assertEqual(features(path + edges[:1] + [old]), [])
            self.assertEqual(features(path + edges + [block(dx, 8, dz, "spruce_stairs")]), [])
            self.assertEqual(features(path + edges + [old, block(0, 8, 0, "spruce_stairs", facing=facing)]), [])

    def test_missing_air_clipped_roof_or_park_are_not_holes(self):
        sides = [block(-1, 8, 0), block(1, 8, 0), block(0, 8, -1), block(0, 8, 1)]
        for center in ([], [block(0, 7, 0, "grass_block")], [block(0, 7, 0, "air")],
                       [block(0, 7, 0), block(0, 8, 0, "oak_planks")]):
            self.assertEqual(features(sides + center), [])
        low = block(0, 7, 0)
        partial = dict(blocks=sides + [low], origin=dict(y=4.2), yRadius=4)
        out = audit([partial, dict(blocks=sides), dict(blocks=[low])])
        self.assertEqual(out["findings"], [])
        self.assertEqual(out["scans"][0]["clipped_columns"], 4)
        self.assertTrue(all(scan["notch_checks"] == 0 for scan in out["scans"]))

    def test_auto1_partly_paved_shoulder_still_has_one_recessed_tread(self):
        # A later pass lowered the south lane at 12256,9659. One high side alone
        # is ambiguous unless both flanks of the old tread still carry the upper street.
        for dx, dz, facing in ((-1, 0, "west"), (0, 1, "south")):
            path = [block(0, 66, 0, "coarse_dirt"), block(-dx, 66, -dz, "coarse_dirt"),
                    block(dx, 67, dz, "spruce_stairs", facing=facing), block(2*dx, 67, 2*dz),
                    block(dz, 67, dx, "coarse_dirt"), block(-dz, 66, -dx)]
            flanks = [block(dx + s*dz, 67, dz + s*dx, "coarse_dirt") for s in (-1, 1)]
            def notches(blocks):
                return [f for f in features(blocks) if f["kind"] == "stair_notch"]
            hit, = notches(path + flanks)
            self.assertEqual((hit["at"], hit["stair"]), ([0, 66, 0], [dx, 67, dz]))
            self.assertEqual(notches(path + flanks[:1]), [])
            self.assertEqual(notches(path[:-1] + flanks), [])
            self.assertEqual(notches(path + flanks + [block(0, 67, 0, "spruce_stairs", facing=facing)]), [])

    def test_repeated_views_of_one_nine_block_drop_do_not_count_as_two_road_defects(self):
        low = [block(12972, 76, z, "coarse_dirt") for z in range(9344, 9353)]
        high = [block(12973, 78, z) for z in range(9344, 9353)]
        report = audit([dict(blocks=b) for b in (low, high, low + high, high + low, low + high[:-2])])
        self.assertEqual(len(report["scans"]), 5)
        edge, shorter = report["findings"]
        self.assertEqual((edge["kind"], edge["length"], edge["scan"], edge["also_in"]), ("road_ledge", 9, 3, [4]))
        self.assertEqual((shorter["length"], shorter["scan"]), (7, 5))

    def test_vertical_joins_are_grouped_without_spanning_unknown_columns(self):
        pair = [block(x, 8 + x*2, z) for x in (0, 1) for z in range(-4, 5)]
        edge, = features(pair)
        self.assertEqual((edge["kind"], edge["length"], edge["max_step"]), ("road_ledge", 9, 2))
        self.assertEqual(edge["end"], [0, 8, 4])
        self.assertEqual([f["length"] for f in features([b for b in pair if b["z"] != 0])], [4, 4])
        crossing = [block(x, 9+x, z, "oak_stairs", facing="east") for x in (0, 1) for z in range(-4, 5)]
        self.assertEqual(features(crossing), [])

    def test_offset_stairs_and_solid_wooden_landing_not_a_bridge(self):
        first = block(1, 9, 0, "oak_stairs", facing="east")
        second = block(0, 9, 1, "oak_stairs", facing="east")
        path = [block(-2, 8, 1), block(0, 8, 0), block(1, 9, 1)]
        wood = block(-1, 8, 1, "oak_planks")
        before = features(path + [first, second, wood, block(-1, 7, 1, "dirt")])
        self.assertCountEqual([f["kind"] for f in before], ["plank_landing", "offset_stairs"])
        self.assertEqual(features(path[:-1] + [first, second]), [])
        after = [first, block(1, 9, 1, "oak_stairs", facing="east"), block(-1, 8, 1), block(0, 8, 1)]
        self.assertEqual(features(path[:-1] + after), [])
        for support in [[], [block(-1, 7, 1, "water")], [block(-1, 7, 1, "oak_planks")]]:
            self.assertEqual(features(path + [second, wood] + support), [])
        other = block(1, 9, 0, "oak_stairs", facing="south")
        self.assertEqual(features(path + [second, other]), [])
        del second["properties"]
        report = audit([dict(blocks=path + [first, second])])
        self.assertEqual(report["findings"], [])
        self.assertEqual(report["scans"][0]["stairs_without_facing"], 1)

    def test_staged_finish_and_route_override_do_not_expose_private_fields(self):
        road = [block(-8, 6, 0, "coarse_dirt"), block(-7, 6, 0)]
        routes = {"village-a": {"owner": {"route": [[83, 7, 74]], "override": {"route": [[-8, 7, 0]]}}},
                  "village-b": {"owner": {"route": [[2, 7, 5]]}}}
        with self.assertRaises(ValueError):
            features(road, routes=routes)
        self.assertEqual(features(road, routes=routes, city="village-b"), [])
        report = audit([dict(terrain={"blocks": road, "messages": ["private"]})],
                       routes=routes, city="village-a")
        seam, = report["findings"]
        self.assertEqual((seam["kind"], seam["evidence"]), ("unfinished_seam", "construction_stage"))
        for hidden in ["private", "owner", "village-a", "village-b"]:
            self.assertNotIn(hidden, json.dumps(report))
        self.assertEqual(features(road + [block(-8, 7, 0)]), [])

    def test_raw_and_compact_native_layout_identify_both_cut_and_exposure(self):
        layout = rim_layout()
        report = audit([], layout)
        cut, drop = [f for f in report["findings"] if f["kind"] in {"platform_cut", "platform_drop"}]
        self.assertEqual((cut["kind"], cut["face"], cut["length"], cut["max_step"]),
                         ("platform_cut", "north", 3, 3))
        self.assertEqual((drop["kind"], drop["face"], drop["at"], drop["max_step"]),
                         ("platform_drop", "south", [-1, 8, 1], 4))
        self.assertNotIn("private", json.dumps(report))
        keys = ["ground_y", "natural", "dirt_path"]
        rows = [[b[k] for k in keys] for b in layout["surface"]["columns"]]
        layout["surface"] = dict(bounds=dict(min_x=-2, max_x=1, min_z=-1, max_z=2),
                                 rows=rows, keys=keys, coverage=dict(unloaded=0))
        self.assertEqual(audit([], layout), report)
        for row in rows:
            row[0] = min(9, max(7, row[0]))
        self.assertEqual(audit([], layout)["findings"], [])
        layout["surface"]["coverage"]["unloaded"] = 1
        with self.assertRaises(ValueError):
            audit([], layout)

    def test_both_rays_are_smooth_but_the_diagonal_corner_is_open(self):
        layout = rim_layout()
        columns = layout["surface"]["columns"]
        for b in columns:
            b["ground_y"] = 7 if b["z"] == 2 else 8
        columns.extend(dict(x=-3, z=z, loaded=True, natural=True, ground_y=y, dirt_path=False)
                       for z, y in [(0, 7), (1, 7), (2, 4)])
        corner, = audit([], layout)["findings"]
        self.assertEqual((corner["kind"], corner["at"], corner["max_step"]),
                         ("platform_corner", [-3, 4, 2], 3))
        self.assertCountEqual(corner["sides"], [[-3, 7, 1], [-2, 7, 2]])
        columns[-1]["loaded"] = False
        unobserved = audit([], layout)
        self.assertEqual((unobserved["corner_checks"], unobserved["findings"]), (0, []))
        columns[-1].update(loaded=True, ground_y=6)
        rounded = audit([], layout)
        self.assertEqual((rounded["corner_checks"], rounded["findings"]), (1, []))
        # A patch of just the first diagonal can leave two new notches one step farther out.
        columns.extend(dict(x=x, z=z, loaded=True, natural=True, ground_y=y, dirt_path=False)
                       for x, z, y in [(-4, 1, 6), (-2, 3, 6), (-4, 2, 4), (-3, 3, 4)])
        self.assertCountEqual([f["at"] for f in audit([], layout)["findings"]], [[-4, 4, 2], [-3, 4, 3]])
        for b in columns[-2:]:
            b["ground_y"] = 5
        self.assertEqual(audit([], layout)["findings"], [])

    def test_edge_seam_one_row_beyond_rim_allows_variable_terrace_width(self):
        layout = rim_layout()
        columns = layout["surface"]["columns"]
        for b in columns:
            b["ground_y"] = (7 if b["z"] == 2 and b["x"] < 0 else 8)
        columns.extend(dict(x=x, z=3, loaded=True, natural=True, ground_y=y, dirt_path=False)
                       for x, y in [(-2, 6), (-1, 6), (0, 8), (1, 7)])
        seam, = audit([], layout)["findings"]
        self.assertEqual((seam["kind"], seam["face"], seam["at"], seam["adjacent"]),
                         ("platform_seam", "south", [-1, 6, 3], [0, 8, 3]))
        intermediate = next(b for b in columns if (b["x"], b["z"]) == (-1, 2))
        intermediate["loaded"] = False
        self.assertEqual(audit([], layout)["findings"], [])
        intermediate["loaded"] = True
        columns[-3]["ground_y"] = 7
        self.assertEqual(audit([], layout)["findings"], [])

    def test_non_active_building_water_and_missing_columns_are_not_edge_evidence(self):
        layout = rim_layout()
        layout["buildings"][0]["phase"] = "SITE"
        self.assertEqual(audit([], layout)["findings"], [])
        layout["buildings"][0]["phase"] = "ACTIVE"
        for b in layout["surface"]["columns"]:
            if b["z"] == -1:
                b["water_top_y"] = 11
            if b["z"] == 2:
                b["loaded"] = False
        self.assertEqual(audit([], layout)["findings"], [])


if __name__ == "__main__":
    unittest.main()
