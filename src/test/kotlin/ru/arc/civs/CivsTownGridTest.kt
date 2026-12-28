package ru.arc.civs

import com.google.gson.Gson
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID
import kotlin.math.abs

internal object TownGridFixture {
    // Offset entrance from the 31 by 35 birch hall. The old layout sent a
    // service road between a wing of its garden and the building.
    val sizes = mapOf(
        BuildingType.HOUSE to CivsQuarterPacking.Size(14, 16, 6),
        BuildingType.BUILDER_HUT to CivsQuarterPacking.Size(15, 18, 8),
        BuildingType.WAREHOUSE to CivsQuarterPacking.Size(21, 22, 10),
        BuildingType.TAVERN to CivsQuarterPacking.Size(22, 16, 10),
        BuildingType.GUARD_TOWER to CivsQuarterPacking.Size(11, 12, 5),
        BuildingType.UNIVERSITY to CivsQuarterPacking.Size(17, 18, 9),
        BuildingType.SMELTERY to CivsQuarterPacking.Size(16, 18, 11),
        BuildingType.CRUSHER to CivsQuarterPacking.Size(16, 17, 9),
        BuildingType.BLACKSMITH to CivsQuarterPacking.Size(20, 17, 5),
        BuildingType.FORESTER to CivsQuarterPacking.Size(17, 15, 6),
        BuildingType.QUARRY to CivsQuarterPacking.Size(18, 14, 10),
        BuildingType.FARM to CivsQuarterPacking.Size(13, 18, 6),
    )
    val hall = settlementPlanCity().buildings.single().copy(anchor = CivPosition(0, 0, 0), entrance = CivPosition(0, 1, 0),
        bounds = CivBox(CivPosition(-4, 0, -35), CivPosition(26, 13, -1)), control = CivPosition(1, 1, -2))
    val grid = requireNotNull(CivsQuarterPacking.plan(hall, sizes))
    val town = settlementPlanCity().copy(autonomy = CivAutonomy(layoutHalfWidth = 56),
        inventory = CivInventory(CivStorageMode.PHYSICAL), buildings = listOf(CivsSettlementPlans.at(hall, CivPosition(0, 64, 0), 0)))
    fun shape(type: BuildingType): CivBuilding {
        val s = sizes.getValue(type)
        return hall.copy(type = type, schematicId = "fixture/$type", phase = BuildingPhase.CONSTRUCTING,
            bounds = CivBox(CivPosition(-s.door, 0, -s.depth), CivPosition(s.width - s.door - 1, 8, -1)))
    }
}

class CivsTownGridTest : FunSpec({
    val hall = TownGridFixture.hall
    val grid = TownGridFixture.grid
    val town = TownGridFixture.town
    val sizes = TownGridFixture.sizes
    fun shape(type: BuildingType) = TownGridFixture.shape(type)
    fun founding(city: Settlement = town): CivSettlementPlan {
        val hut = shape(BuildingType.BUILDER_HUT)
        val garden = CivsHallGarden.template
        val templates = mapOf(hall.type to (hall to hall), hut.type to (hut to hut), garden.type to (garden to garden))
        return CivsSettlementPlans.prepareDevelopmentGrowth(city, templates, settlementPlanSurface(city),
            CivAutonomousAccess(), listOf(hall.type, hut.type), null, emptyList(), grid)
    }

    test("a rectangle owns four whole sides, shared streets and short perpendicular entries in every rotation") {
        grid.validate()
        grid.lots.filter { it.type == BuildingType.HOUSE }.groupingBy { it.district }.eachCount().values.sorted() shouldBe
            listOf(4, 6, 6)
        for (rotation in 0..3) {
            val b = CivsSettlementPlans.at(hall, CivPosition(-31, 69, 107), rotation * 90)
            val front = CivsAutonomousGeometry.frontage(b)
            val blocks = CivsTownBlocks(b, grid)
            fun local(p: CivPosition): Pair<Int, Int> {
                val x = p.x - b.entrance.x
                val z = p.z - b.entrance.z
                return (x * front.z - z * front.x) to (x * front.x + z * front.z)
            }
            val edges = mutableSetOf<Pair<Pair<Int, Int>, Pair<Int, Int>>>()
            for ((type, count) in CivsAutonomy.completeProfile.groupingBy { it }.eachCount()) {
                if (type !in sizes) continue
                val skeleton = shape(type)
                val sites = if (type in CivsSettlementLayout.exteriorTypes)
                    (0 until count).flatMap { blocks.addresses(skeleton, skeleton, it) }
                else blocks.addresses(skeleton, skeleton, 0)
                sites.size shouldBe count
                for (site in sites) {
                    val line = blocks.walks(site).first()
                    line.first() shouldBe b.entrance
                    line.last() shouldBe site.entry
                    line.distinct().size shouldBe line.size
                    val target = skeleton.copy(entrance = site.entry, rotation = site.turns * 90)
                    blocks.approaches(target).first() shouldBe line
                    val points = line.map(::local)
                    val apron = if (type in CivsSettlementLayout.exteriorTypes) 0 else 2
                    for ((j, edge) in points.zipWithNext().withIndex()) {
                        val (p, q) = edge
                        abs(p.first - q.first) + abs(p.second - q.second) shouldBe 1
                        if (j in 8 until points.lastIndex - apron)
                            (p.first == q.first && p.first in grid.x || p.second == q.second && p.second in grid.z) shouldBe true
                        edges += edge
                        edges += q to p
                    }
                }
            }
            for (x in grid.x) for (z in grid.z.first() until grid.z.last()) ((x to z) to (x to z + 1) in edges) shouldBe true
            for (z in grid.z) for (x in grid.x.first() until grid.x.last()) ((x to z) to (x + 1 to z) in edges) shouldBe true
        }
    }

    test("big leftover plots have an accessible street front and never occupy a house or its upgrade margin") {
        val blocks = CivsTownBlocks(hall, grid)
        val all = grid.lots + grid.parks
        grid.parks.any { it.maxX - it.minX + 1 == 46 && it.maxZ - it.minZ + 1 == 18 } shouldBe true
        grid.parks.any { it.district == 4 } shouldBe true
        for (lot in grid.parks) {
            val width = lot.maxX - lot.minX + 1
            val depth = lot.maxZ - lot.minZ + 1
            (width * depth in 84..1200) shouldBe true
            val template = CivsTownGreen.template(lot)
            val door = blocks.address(lot, template)
            val placed = CivsSettlementPlans.at(template, door.entry.copy(y = 0), door.turns * 90)
            blocks.isQuarterGarden(placed) shouldBe true
            val walk = blocks.walks(door).first()
            val existing = walk.dropLast(2).mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
            blocks.walkToGarden(walk, existing, emptyMap()) shouldBe true
            existing.remove(civsTerrainKey(walk[2].x, walk[2].z))
            blocks.walkToGarden(walk, existing, emptyMap()) shouldBe false
            for (other in all) if (other != lot) {
                (lot.minX > other.maxX + 2 || lot.maxX + 2 < other.minX ||
                    lot.minZ > other.maxZ + 2 || lot.maxZ + 2 < other.minZ) shouldBe true
            }
        }
        CivsQuarterPacking.openFrontages(grid, BuildingType.BAKERY, CivsQuarterPacking.Size(9, 9, 4))
            .isNotEmpty() shouldBe true
    }

    test("only a new autonomous catalogue town may enter the grid planner") {
        val b = town.buildings.single().copy(schematicId = "civs/v2/birch/hall/entry/level1")
        val fresh = town.copy(buildings = listOf(b))
        CivsQuarterPacking.startsTownGrid(fresh) shouldBe true
        CivsQuarterPacking.startsTownGrid(town) shouldBe false
        CivsQuarterPacking.startsTownGrid(fresh.copy(inventory = null)) shouldBe false
        CivsQuarterPacking.startsTownGrid(fresh.copy(autonomy = null)) shouldBe false
        CivsQuarterPacking.startsTownGrid(fresh.copy(autonomy = CivAutonomy(plan = founding().copy(grid = null)))) shouldBe false
        CivsQuarterPacking.startsTownGrid(fresh.copy(buildings = listOf(b, shape(BuildingType.HOUSE)))) shouldBe false
    }

    test("the accepted grid and costed garden reservations survive a cold reload, corrupt axes do not") {
        val plan = founding()
        plan.plots.size shouldBe 4
        plan.plots.count { it.isGarden() } shouldBe 2
        plan.routes.size shouldBe 3
        val saved = town.copy(autonomy = CivAutonomy(plan = plan, layoutHalfWidth = plan.halfWidth))
        val gson = Gson()
        val copy = gson.fromJson(gson.toJson(saved), Settlement::class.java)
        CivsSettlementPlans.current(copy) shouldBe plan
        civsPlanBoardLayoutKey(saved) shouldBe civsPlanBoardLayoutKey(copy)
        val frame = CivsSettlementLayout.frame(copy)
        frame.gates.map { it.passage } shouldBe plan.gates
        frame.wallObstacles shouldBe plan.walls
        val bad = listOf(grid.copy(x = emptyList()), grid.copy(z = grid.z.reversed()),
            grid.copy(parks = listOf(grid.parks.first().copy(district = 9))),
            grid.copy(links = listOf(grid.links.first().copy(viaZ = 1000))))
        for (broken in bad) {
            val temporary = copy.copy(autonomy = CivAutonomy(plan = plan.copy(grid = broken)))
            CivsSettlementPlans.current(temporary) shouldBe null
        }
        val legacy = gson.toJsonTree(saved).asJsonObject.apply {
            getAsJsonObject("autonomy").getAsJsonObject("plan").remove("grid")
        }
        CivsSettlementPlans.current(gson.fromJson(legacy, Settlement::class.java)) shouldBe plan.copy(grid = null)
    }

    test("a final optional workshop cannot take the sixteenth home") {
        val plan = founding()
        val buildings = (CivsAutonomy.completeProfile - BuildingType.HOUSE).mapIndexed { i, t ->
            hall.copy(type = t, id = UUID(1, i.toLong()), level = minOf(t.maxLevel, 3), phase = BuildingPhase.ACTIVE)
        }
        val full = town.copy(buildings = buildings, autonomy = CivAutonomy(plan = plan, requestedWorkshop = BuildingType.BAKERY))
        CivsAutonomy.needsHomeSlots(full) shouldBe true
        CivsAutonomy.workshopGoal(full) shouldBe null
        CivsAutonomy.needsHomeSlots(full.copy(buildings = buildings.dropLast(1))) shouldBe false
    }

    test("facing doors three blocks apart share a landing before either road is closed") {
        // A university on the first side chose Y75, the crusher opposite could
        // only meet it at Y73. This used to leave a two-block gap in the street.
        val terrain = settlementPlanSurface(town)
        for (turn in 0..3) {
            val a = shape(BuildingType.UNIVERSITY).copy(entrance = CivPosition(-17, 75, -51), rotation = turn * 90)
            val front = CivsAutonomousGeometry.frontage(a)
            val u = a.entrance.x + 2 * front.x
            val v = a.entrance.z + 2 * front.z
            val neighbour = CivPosition(u + front.z * 3, 73, v - front.x * 3)
            val k = civsTerrainKey(neighbour.x, neighbour.z)
            val grade = CivsBlockGrade(terrain)
            grade.landing(CivPosition(u, 75, v), 75)
            grade.landing(neighbour, 73)
            val high = CivTerraformOption(a, 0)
            val shared = CivTerraformOption(a.copy(entrance = a.entrance.copy(y = 73)), 2)
            val options = listOf(high, shared)
            grade.fronts(options, emptyMap(), emptySet(), emptyMap()) shouldBe listOf(shared, high)
            // An existing receipt overrides the forecast. Never move another front door.
            grade.fronts(options, mapOf(k to neighbour.copy(y = 75)), setOf(k), emptyMap()) shouldBe options
            grade.fronts(options, emptyMap(), emptySet(), mapOf(k to neighbour.copy(y = 74))) shouldBe options
            val separated = CivsBlockGrade(terrain)
            separated.landing(CivPosition(u + front.z * 6, 73, v - front.x * 6), 73)
            separated.fronts(options, emptyMap(), emptySet(), emptyMap()) shouldBe options
        }
    }

    test("spare land never becomes a park on a sixteen block pedestal or at the bottom of a deep cut") {
        val garden = CivsSettlementPlans.at(CivsQuarterGarden.template(12, 10, 0), CivPosition(20, 64, 15), 0)
        val plain = settlementPlanSurface(town)
        fun choices(edge: Int, fixed: Boolean = false): List<Int> {
            val p = garden.bounds.min
            val surface = plain.copy(columns = plain.columns + (civsTerrainKey(p.x, p.z) to CivTerrainSurfaceColumn(edge, true)))
            return CivsAutonomousTerraform.gradedOptions(town, listOf(CivsAutonomousCandidate(garden)), surface,
                emptyMap(), 65, fixed = fixed) { _, _ -> }.map { it.building.anchor.y }
        }
        choices(64).contains(64) shouldBe true
        choices(61).contains(64) shouldBe true
        choices(69).contains(64) shouldBe true
        choices(60).contains(64) shouldBe false
        choices(70).contains(64) shouldBe false
        choices(48) shouldBe emptyList()
        choices(80) shouldBe emptyList()
        // A restart may rediscover a formerly accepted grade. The new
        // preference must not reject an already signed order.
        choices(48, fixed = true) shouldBe listOf(64)
    }

    test("a flower cannot interrupt the curb and both halves of a tall plant precede the stone") {
        val plan = founding()
        val shop = plan.plots.single { it.building.type == BuildingType.BUILDER_HUT }.building
        val initial = town.copy(autonomy = town.autonomy!!.copy(plan = plan, layoutHalfWidth = plan.halfWidth),
            buildings = town.buildings + shop, constructionQueue = listOf(shop.id))
        val road = plan.routes.getValue(shop.id.toString())
        val surface = settlementPlanSurface(initial)
        val draft = CivsAutonomousTerraform.draft(initial,
            CivTerraformOption(shop.copy(phase = BuildingPhase.CONSTRUCTING), 0), surface, reservedRoute = road)
        val cells = buildMap {
            for (c in draft.columns) for (y in c.supportY..maxOf(c.surfaceY, c.groundY) + 2) {
                val p = CivPosition(c.x, y, c.z)
                put(p, CivTerraformCell(p, if (y <= 64) "minecraft:dirt" else "minecraft:air", true, y <= 64, y > 64))
            }
        }
        val p = CivPosition(-2, 64, 6)
        val lower = p.copy(y = 65)
        val upper = p.copy(y = 66)
        fun paved(v: String, above: String = "air", safe: Boolean = true): List<CivPlanBlock> {
            val terrain = CivsAutonomousTerraform.materialize(draft, cells + mapOf(
                lower to cells.getValue(lower).copy(data = "minecraft:$v", safe = safe),
                upper to cells.getValue(upper).copy(data = "minecraft:$above")))
            return terrain.blocks.filter { it.position.x == p.x && it.position.z == p.z }.onEach {
                (it.position in terrain.platformEdgeCells.orEmpty()) shouldBe true
                CivsStreetGrading.valid(draft.building, road, it) shouldBe true
            }
        }
        val floor = CivPlanBlock(p, "minecraft:dirt", "minecraft:andesite")
        for (flower in listOf("bush", "oxeye_daisy", "poppy", "dandelion", "short_grass", "fern", "snow[layers=1]"))
            paved(flower) shouldBe listOf(CivPlanBlock(lower, "minecraft:$flower", "minecraft:air"), floor)
        val moss = "pale_moss_carpet[bottom=true,east=none,north=none,south=none,west=none]"
        val covers = buildList {
            add("moss_carpet")
            add(moss)
            for (direction in listOf("north", "east", "south", "west")) for (amount in 1..4) {
                add("leaf_litter[facing=$direction,segment_amount=$amount]")
                add("pink_petals[facing=$direction,flower_amount=$amount]")
                add("wildflowers[facing=$direction,flower_amount=$amount]")
            }
        }
        for (cover in covers)
            paved(cover) shouldBe listOf(CivPlanBlock(lower, "minecraft:$cover", "minecraft:air"), floor)
        for (bad in listOf(moss.replace("bottom=true", "bottom=false"), moss.replace("north=none", "north=low"),
            moss.replace("west=none", "west=tall"), "leaf_litter[facing=up,segment_amount=2]",
            "pink_petals[facing=south,flower_amount=0]", "wildflowers[facing=east,flower_amount=5]",
            "wildflowers[facing=east,flower_amount=1,waterlogged=true]", "pale_hanging_moss[tip=true]"))
            paved(bad) shouldBe emptyList()
        for (plant in listOf("large_fern", "tall_grass", "rose_bush")) {
            val base = "$plant[half=lower]"
            val tip = "$plant[half=upper]"
            paved(base, tip) shouldBe listOf(CivPlanBlock(upper, "minecraft:$tip", "minecraft:air"),
                CivPlanBlock(lower, "minecraft:$base", "minecraft:air"), floor)
            paved(base) shouldBe emptyList()
            paved(base, "peony[half=upper]") shouldBe emptyList()
            paved(tip) shouldBe emptyList()
        }
        paved("bush", safe = false) shouldBe emptyList()
        paved("poppy", "oak_leaves") shouldBe emptyList()
        for (obstacle in listOf("oak_sapling", "oak_log", "torch", "potted_poppy", "snow[layers=2]", "water"))
            paved(obstacle) shouldBe emptyList()
    }

    test("the planned three-wide cross street interrupts both curbs, including the outside of a turn") {
        val plan = founding()
        val shop = plan.plots.single { it.building.type == BuildingType.BUILDER_HUT }.building
        val initial = town.copy(autonomy = town.autonomy!!.copy(plan = plan, layoutHalfWidth = plan.halfWidth),
            buildings = town.buildings + shop, constructionQueue = listOf(shop.id))
        val road = plan.routes.getValue(shop.id.toString())
        val surface = settlementPlanSurface(initial)
        val draft = CivsAutonomousTerraform.draft(initial,
            CivTerraformOption(shop.copy(phase = BuildingPhase.CONSTRUCTING), 0), surface, reservedRoute = road)
        val cells = buildMap {
            for (c in draft.columns) for (y in c.supportY..maxOf(c.surfaceY, c.groundY) + 2) {
                val p = CivPosition(c.x, y, c.z)
                put(p, CivTerraformCell(p, if (y <= 64) "minecraft:dirt" else "minecraft:air", true, y <= 64, y > 64))
            }
        }
        val journal = CivsAutonomousTerraform.materialize(draft, cells)
        val edits = journal.blocks.associateBy { it.position }
        for (x in listOf(-2, 2)) {
            for (z in 7..9) {
                val p = CivPosition(x, 64, z)
                val entry = edits.getValue(p)
                entry.after shouldBe "minecraft:dirt_path"
                if (p in journal.platformEdgeCells.orEmpty()) CivsStreetGrading.valid(draft.building, road, entry) shouldBe true
            }
            val border = edits.getValue(CivPosition(x, 64, 6))
            border.after shouldBe "minecraft:andesite"
            CivsStreetGrading.valid(draft.building, road, border.copy(after = CivsStreetStairs.BED)) shouldBe false
            CivsStreetGrading.valid(draft.building, road, border.copy(after = CivsStreetStairs.PATH)) shouldBe false
        }
        // A later order leaves through the other side. Its three path blocks are
        // paid, although none of them is inside the builder's route profile.
        val outside = (-1..1).map { CivPosition(-2 * road[9].x, 64, 8 + it) }
        val active = initial.copy(buildings = town.buildings + shop.copy(phase = BuildingPhase.ACTIVE),
            constructionQueue = emptyList())
        val capture = CivPlacementPlan(shop.id, town.id, town.worldId, draft.building,
            listOf(CivPlanBlock(shop.bounds.min, "minecraft:air", "minecraft:stone")), "a".repeat(64), journal)
        val access = CivAutonomousAccess.from(active, listOf(capture))
        val surveyed = surface.copy(columns = surface.columns + journal.blocks.filter { it.after == CivsStreetStairs.PATH }
            .associate { civsTerrainKey(it.position.x, it.position.z) to CivTerrainSurfaceColumn(64, false, dirtPath = true) })
        val garden = CivsHallGarden.template
        val templates = sizes.keys.associateWith { val b = shape(it); b to b } +
            mapOf(hall.type to (hall to hall), garden.type to (garden to garden))
        val next = CivsSettlementPlans.prepareDevelopmentGrowth(active, templates, surveyed, access,
            listOf(hall.type, shop.type, BuildingType.HOUSE), null, emptyList(), grid)
        val house = next.plots.first { it.building.type == BuildingType.HOUSE }.building
        val branch = next.routes.getValue(house.id.toString())
        branch.contains(outside[1].copy(y = 65)) shouldBe true
        val queued = active.copy(autonomy = active.autonomy!!.copy(plan = next),
            buildings = active.buildings + house, constructionQueue = listOf(house.id))
        fun second(proof: CivAutonomousAccess) = CivsAutonomousTerraform.draft(queued,
            CivTerraformOption(house.copy(phase = BuildingPhase.CONSTRUCTING), 0), surveyed, proof, reservedRoute = branch)
        val continued = second(access)
        continued.columns.single { it.x == outside[1].x && it.z == outside[1].z }.preserve shouldBe true
        val unsigned = capture.copy(terrain = journal.copy(blocks = journal.blocks.filterNot { it.position in outside },
            platformEdgeCells = journal.platformEdgeCells.orEmpty() - outside.toSet()))
        for (invalid in listOf(unsigned, capture.copy(adminPlacement = true), capture.copy(capturedSha256 = null))) {
            val refusal = runCatching { second(CivAutonomousAccess.from(active, listOf(invalid))) }.exceptionOrNull()
            (refusal as? CivsRejection)?.reason shouldBe "autonomy-terrain"
        }
        // The new path is never evidence for breaking an old andesite curb.
        val donor = CivRetainedPlanSource.from(capture)
        outside.none { civsTerrainKey(it.x, it.z) in donor.pavedWalks } shouldBe true
    }

    test("a first order keeps the outside of its T but leaves each planned street and driveway three lanes") {
        val small = hall.copy(bounds = CivBox(CivPosition(-4, 0, -24), CivPosition(4, 13, -1)))
        val blocks = requireNotNull(CivsQuarterPacking.plan(small, sizes))
        val garden = CivsHallGarden.template
        val templates = sizes.keys.associateWith { val b = shape(it); b to b } +
            mapOf(small.type to (small to small), garden.type to (garden to garden))
        for (turn in 0..3) {
            val b = CivsSettlementPlans.at(small, CivPosition(0, 64, 0), turn * 90)
            val city = town.copy(buildings = listOf(b))
            val front = CivsAutonomousGeometry.frontage(b)
            fun at(x: Int, z: Int) = CivPosition(b.entrance.x + x * front.z + z * front.x, 64,
                b.entrance.z - x * front.x + z * front.z)
            val surface = settlementPlanSurface(city)
            for (type in listOf(BuildingType.BUILDER_HUT, BuildingType.HOUSE, BuildingType.QUARRY, BuildingType.FORESTER)) {
                val plan = CivsSettlementPlans.prepareDevelopmentGrowth(city, templates, surface,
                    CivAutonomousAccess(), listOf(small.type, type), null, emptyList(), blocks)
                val site = plan.plots.single { it.building.type == type }.building
                val initial = city.copy(autonomy = city.autonomy!!.copy(plan = plan, layoutHalfWidth = plan.halfWidth),
                    buildings = city.buildings + site, constructionQueue = listOf(site.id))
                val road = plan.routes.getValue(site.id.toString())
                // The built apron has width. Only street axes get the two extra side lanes.
                val standing = CivAutonomousAccess().standing(initial, site.id)
                val draft = CivsAutonomousTerraform.draft(initial,
                    CivTerraformOption(site.copy(phase = BuildingPhase.CONSTRUCTING), 0), surface, reservedRoute = road,
                    reservedShoulders = standing.keys)
                val cells = buildMap {
                    for (c in draft.columns) for (y in c.supportY..maxOf(c.surfaceY, c.groundY) + 2) {
                        val p = CivPosition(c.x, y, c.z)
                        put(p, CivTerraformCell(p, if (y <= 64) "minecraft:dirt" else "minecraft:air", true, y <= 64, y > 64))
                    }
                }
                val stones = CivsAutonomousTerraform.materialize(draft, cells).blocks
                    .filter { it.after == "minecraft:andesite" }.mapTo(hashSetOf()) { it.position }
                val future = plan.routes.values.flatMapTo(hashSetOf()) { CivsAutonomousTerraform.roadProfile(it).keys }
                stones.filter { civsTerrainKey(it.x, it.z) in future } shouldBe emptyList()
                for (x in listOf(-2, 2)) for (z in 1..6) (at(x, z) in stones) shouldBe true
                if (type == BuildingType.FORESTER) {
                    // A flower in the corner and one bush in a straight segment are not park entrances.
                    val cover = mapOf(at(-7, 6) to "minecraft:bush", at(-2, 6) to "minecraft:oxeye_daisy",
                        at(-2, 3) to "minecraft:poppy", at(-2, 10) to "minecraft:bush")
                    val parked = (-1..1).map { at(-22 + it, 6) }
                    val tree = at(-5, 6)
                    val loaded = cells.toMutableMap()
                    for ((floor, plant) in cover + parked.associateWith { "minecraft:bush" } + (tree to "minecraft:oak_sapling")) {
                        val above = floor.copy(y = floor.y + 1)
                        loaded[above] = CivTerraformCell(above, plant, true, false, true)
                    }
                    checkOldSidewalk(initial, draft, CivsAutonomousTerraform.materialize(draft, cells), cover, tree, parked)
                    val actual = CivsAutonomousTerraform.materialize(draft, loaded)
                    val changes = actual.blocks.associateBy { it.position }
                    for ((floor, plant) in cover) {
                        val above = floor.copy(y = floor.y + 1)
                        (floor in stones) shouldBe true
                        changes[above] shouldBe CivPlanBlock(above, plant, "minecraft:air")
                        changes[floor]?.after shouldBe "minecraft:andesite"
                        for (p in listOf(above, floor)) {
                            (p in actual.platformEdgeCells.orEmpty()) shouldBe true
                            CivsStreetGrading.valid(draft.building, road, changes.getValue(p)) shouldBe true
                        }
                        (actual.blocks.indexOf(changes.getValue(above)) < actual.blocks.indexOf(changes.getValue(floor))) shouldBe true
                    }
                    for (p in parked + tree) {
                        (p in changes) shouldBe false
                        (p.copy(y = p.y + 1) in changes) shouldBe false
                    }
                }
                for (i in -1..1) {
                    (at(i, 10) in stones) shouldBe true
                    for (x in listOf(-2, 2)) (at(x, 8 + i) in stones) shouldBe false
                    if (type == BuildingType.QUARRY) for (z in listOf(6, 10)) {
                        (at(blocks.x[2] + i, z) in stones) shouldBe false
                        for (offset in listOf(-2, 2)) (at(blocks.x[2] + offset, z) in stones) shouldBe true
                    }
                    if (type == BuildingType.FORESTER) {
                        (at(-16 + i, 10) in stones) shouldBe false // builder's future turn
                        (at(-22 + i, 6) in stones) shouldBe false // quarter park
                    }
                }
            }
        }
    }

    test("a reserved board paves its own three lanes while a later order preserves the signed sidewalk") {
        val template = CivsSettlementPlans.at(planBoardFixtureBuilding(), CivPosition(-3, 0, -3), 0)
            .copy(phase = BuildingPhase.SITE)
        for (turn in 0..3) {
            val b = CivsSettlementPlans.at(hall, CivPosition(0, 64, 0), turn * 90)
            val city = town.copy(buildings = listOf(b))
            val front = CivsAutonomousGeometry.frontage(b)
            fun at(x: Int, z: Int, y: Int = 64) = CivPosition(b.entrance.x + x * front.z + z * front.x, y,
                b.entrance.z - x * front.x + z * front.z)
            val plan = founding(city)
            val shop = plan.plots.single { it.building.type == BuildingType.BUILDER_HUT }.building
            val route = (0..10).map { at(0, it, 65) }
            val board = CivsSettlementPlans.at(template, at(0, 10), (turn + 2) % 4 * 90)
            val surface = settlementPlanSurface(city)
            fun planFor(sign: CivBuilding?, path: List<CivPosition> = route) = if (sign == null) plan else plan.copy(
                plots = plan.plots + CivSettlementPlot(sign, sign.bounds), routes = plan.routes + (sign.id.toString() to path))
            fun paving(intent: CivSettlementPlan, previous: CivPlacementPlan? = null): CivPlacementPlan {
                val owner = if (previous != null) board else shop
                val before = previous?.terrain?.blocks.orEmpty().associate { it.position to it.after }
                val existing = if (previous == null) city.buildings else city.buildings + shop.copy(phase = BuildingPhase.ACTIVE)
                val initial = city.copy(autonomy = city.autonomy!!.copy(plan = intent, layoutHalfWidth = intent.halfWidth),
                    buildings = existing + owner, constructionQueue = listOf(owner.id))
                val surveyed = surface.copy(columns = surface.columns + before.filterValues { it == CivsStreetStairs.PATH }.keys
                    .associate { civsTerrainKey(it.x, it.z) to CivTerrainSurfaceColumn(it.y, false, dirtPath = true) })
                val access = CivAutonomousAccess.from(initial, listOfNotNull(previous))
                val draft = CivsAutonomousTerraform.draft(initial,
                    CivTerraformOption(owner.copy(phase = BuildingPhase.CONSTRUCTING), 0), surveyed, access,
                    reservedRoute = intent.routes.getValue(owner.id.toString()))
                val cells = buildMap {
                    for (c in draft.columns) for (y in c.supportY..maxOf(c.surfaceY, c.groundY) + 2) {
                        val p = CivPosition(c.x, y, c.z)
                        val data = before[p] ?: if (y <= 64) "minecraft:dirt" else "minecraft:air"
                        put(p, CivTerraformCell(p, data, true, y <= 64, y > 64))
                    }
                }
                val journal = CivsAutonomousTerraform.materialize(draft, cells)
                return CivPlacementPlan(owner.id, city.id, city.worldId, draft.building,
                    listOf(CivPlanBlock(owner.bounds.min, "minecraft:air", "minecraft:stone")), "a".repeat(64), journal)
            }
            fun CivPlacementPlan.edits() = requireNotNull(terrain).blocks.associate { it.position to it.after }
            val olderStreet = paving(plan)
            val old = olderStreet.edits()
            val row = (-1..1).map { at(it, 10) }
            row.map(old::get) shouldBe List(3) { "minecraft:andesite" }
            val reserved = planFor(board)
            val later = paving(reserved, olderStreet)
            val compareLate = later.edits()
            // The late proposal preserves the existing signed stone. Only a paid curb job may remove it.
            row.map(compareLate::get) shouldBe List(3) { null }
            // One of the two historical ends is now part of the signed three-wide entrance.
            val gap = if (old[at(-3, 10)] == CivsRoadCurb.STONE) at(-2, 10) else at(2, 10)
            val before = requireNotNull(olderStreet.terrain)
            val incomplete = olderStreet.copy(terrain = before.copy(blocks = before.blocks.filter { it.position != gap },
                platformEdgeCells = before.platformEdgeCells.orEmpty() - gap))
            val current = city.copy(buildings = listOf(b, shop.copy(phase = BuildingPhase.ACTIVE),
                board.copy(phase = BuildingPhase.ACTIVE)), autonomy = city.autonomy!!.copy(plan = reserved))
            val root = olderStreet.copy(id = b.id, building = b.copy(phase = BuildingPhase.CONSTRUCTING), terrain = null)
            fun gaps(sign: CivPlacementPlan) = CivsPlatformEdge.source(current, b,
                CivPlatformEdgeWindow(CivPlatformEdgeFace.CURB, 0, 31), listOf(root, incomplete, sign))
            val curb = gaps(later)
            curb.lanes shouldBe listOf(gap)
            val witness = curb.curbNeighbors.getValue(gap).associate { it.position to it.state }
            row.map(witness::get) shouldBe List(3) { CivsStreetStairs.PATH }
            (gaps(later.copy(capturedSha256 = "f".repeat(64))).proof != curb.proof) shouldBe true
            val street = paving(reserved)
            val open = street.edits()
            row.map(open::get) shouldBe List(3) { null }
            val installed = paving(reserved, street).edits()
            row.map(installed::get) shouldBe List(3) { CivsStreetStairs.PATH }
            (open - row) shouldBe (old - row)
            for (p in listOf(at(-2, 10), at(2, 10))) open[p] shouldBe "minecraft:andesite"
            for (i in -1..1) open[at(i, 11)] shouldBe null
            val turned = board.copy(rotation = (board.rotation + 90) % 360)
            val high = board.copy(entrance = at(0, 10, 66))
            val offAxis = board.copy(entrance = at(1, 9, 65))
            for (bad in listOf(planFor(turned), planFor(high, route.dropLast(1) + high.entrance),
                planFor(offAxis, route.dropLast(1) + offAxis.entrance))) {
                val edits = paving(bad).edits()
                row.none { edits[it] == CivsStreetStairs.PATH } shouldBe true
            }
        }
    }

    test("a low back corner does not hold a rising avenue below both verges until the second doorway") {
        // Local east arm of a hillside settlement. Facing houses share one landing across x=29..36.
        val homes = listOf(CivTownLot(BuildingType.HOUSE, 5, 28, -14, 37, 5, 0),
            CivTownLot(BuildingType.HOUSE, 8, 28, 11, 37, 30, 2))
        val layout = CivTownGrid(listOf(-66, -39, 24, 67), listOf(-69, -42, 8, 67), homes,
            listOf(CivTownLink(34, 6, 34, 8), CivTownLink(31, 10, 31, 8)))
        layout.validate()
        val h = hall.copy(bounds = CivBox(CivPosition(-12, 0, -21), CivPosition(13, 16, -1)))
        for (rotation in 0..3) {
            val b = CivsSettlementPlans.at(h, CivPosition(0, 67, 0), rotation * 90)
            val front = CivsAutonomousGeometry.frontage(b)
            fun at(x: Int, z: Int = 8) = CivPosition(b.entrance.x + x * front.z + z * front.x, 68,
                b.entrance.z - x * front.x + z * front.z)
            fun key(p: CivPosition) = civsTerrainKey(p.x, p.z)
            val line = (0..8).map { at(0, it) } + (1..76).map { at(it) }
            val target = shape(BuildingType.QUARRY).copy(entrance = at(76).copy(y = 75))
            val ground = settlementPlanSurface(town).columns.toMutableMap()
            for (x in 0..76) for (z in 6..10) {
                val y = when (x) {
                    in 17..25 -> 66
                    28 -> 68
                    29, 30 -> 69
                    in 31..38 -> 70
                    in 39..69 -> 71
                    in 70..72 -> 72
                    in 73..75 -> 73
                    76 -> 74
                    else -> 67
                }
                ground[key(at(x, z))] = CivTerrainSurfaceColumn(y, true)
            }
            for (z in 0..5) ground[key(at(0, z))] = CivTerrainSurfaceColumn(67, true)
            val samples = listOf(66, 67, 66, 68, 70, 68, 69, 71, 71, 69, 70, 70, 70, 70, 71, 70, 71, 74).iterator()
            for (plot in homes) for (x in listOf(28, 32, 37))
                for (z in listOf(plot.minZ, (plot.minZ + plot.maxZ) / 2, plot.maxZ))
                    ground[key(at(x, z))] = CivTerrainSurfaceColumn(samples.next(), true)
            fun road(pins: Map<Long, CivPosition> = emptyMap()): List<CivPosition> {
                val grade = CivsTownBlocks(b, layout).grade(CivTerrainSurface(-64, 320, ground), 68)
                return requireNotNull(grade.street(line, target, 68, pins, emptySet(), emptyMap()))
            }
            val path = road()
            path.take(11) shouldBe line.take(11)
            path.drop(8 + 29).take(8).map { it.y }.distinct() shouldBe listOf(69)
            val floors = CivsAutonomousTerraform.roadProfile(path).mapValues { it.value.y }
            for ((low, high) in path.zipWithNext()) {
                (high.y - low.y in 0..1) shouldBe true
                if (high.y == low.y) continue
                val dx = low.x - high.x
                val dz = low.z - high.z
                for (lane in -1..1) {
                    val floor = CivPosition(high.x + lane * dz, high.y - 1, high.z - lane * dx)
                    CivsSettlementLayout.pathPavement(floor, floors, town.style) shouldBe CivsSettlementLayout.pathStair(town.style, dx, dz)
                }
            }
            val paid = at(34).copy(y = 67)
            road(mapOf(key(paid) to paid))[8 + 34] shouldBe paid
            ground[key(at(34, 6))] = CivTerrainSurfaceColumn(66, true)
            road()[8 + 34] shouldBe paid
        }
    }

    test("a four-row bump past a level junction disappears before surveying the first stair") {
        val line = (0..8).map { CivPosition(0, 65, it) } + (1..28).map { CivPosition(it, 65, 8) }
        val target = shape(BuildingType.QUARRY).copy(entrance = line.last())
        fun road(land: IntRange, lift: Int, pin: Int? = null): List<CivPosition> {
            val dirt = line.associate { p ->
                civsTerrainKey(p.x, p.z) to CivTerrainSurfaceColumn(if (p.x in land) 64 + lift else 64, true)
            }
            val grade = CivsBlockGrade(CivTerrainSurface(-64, 320, dirt))
            grade.landing(line[8], 65)
            val fixed = if (pin == null) emptyMap() else mapOf(civsTerrainKey(pin, 8) to CivPosition(pin, 65 + lift, 8))
            return requireNotNull(grade.street(line, target, 65, fixed, fixed.keys, emptyMap()))
        }
        // The eleven-sample median sees a full rise at x=3 and a return at x=7.
        for (lift in listOf(-5, -4, -3, -2, -1, 1, 2, 3, 4, 5)) {
            road(1..6, lift) shouldBe line
            road(10..15, lift) shouldBe line
        }
        for (lift in listOf(1, -1)) {
            road(1..6, lift, 5)[13].y shouldBe 65 + lift
            road(1..19, lift)[18].y shouldBe 65 + lift
        }
    }

    test("a straight gate crosses a partially thawed inlet without taking a detour or a short dip") {
        val blocks = CivsTownBlocks(town.buildings.single(), grid)
        val gate = blocks.frame(town.center).gates.single { it.side == 1 && it.center.z == 8 }
        val x = gate.center.x
        val line = (0..8).map { CivPosition(0, 65, it) } + (1..x + 5).map { CivPosition(it, 65, 8) }
        val target = shape(BuildingType.QUARRY).copy(entrance = line.last())
        val plain = settlementPlanSurface(town)
        fun street(points: List<CivPosition> = line, col: CivTerrainSurfaceColumn? = null,
            u: Int = x, shape: CivBuilding = target): List<CivPosition>? {
            val data = plain.copyColumns()
            if (col != null) data.put(civsTerrainKey(u, 8), col)
            else for (offset in -4..3) for (dz in -1..1) {
                val frozen = dz == 0 && offset in listOf(-3, -2, 2)
                data.put(civsTerrainKey(x + offset, 8 + dz),
                    if (frozen) CivTerrainSurfaceColumn(62, true)
                    else CivTerrainSurfaceColumn(62, false, waterTopY = 62))
            }
            return blocks.grade(CivTerrainSurface(-64, 320, data), 65)
                .street(points, shape, 65, emptyMap(), emptySet(), emptyMap())
        }
        street() shouldBe line
        val water = CivTerrainSurfaceColumn(62, false, waterTopY = 62)
        street(col = water, u = x + 3) shouldBe line
        street(col = water.copy(waterBottomY = 57)) shouldBe line
        street(col = water.copy(waterTopY = null)) shouldBe null
        street(col = water.copy(loaded = false)) shouldBe null
        street(col = water.copy(topY = 63)) shouldBe null
        street(col = water.copy(dirtPath = true)) shouldBe null
        street(col = water.copy(groundY = 66, topY = 66, waterTopY = 66)) shouldBe null
        street(col = water, u = x - 7) shouldBe null
        street(col = water, shape = target.copy(type = BuildingType.HOUSE)) shouldBe null
        val short = line.dropLast(4)
        street(short, water, shape = target.copy(entrance = short.last())) shouldBe null
    }

    test("thawed gate foundations fill from real bearing without acquiring the strips reserved for posts") {
        val plan = founding()
        val city = town.copy(autonomy = town.autonomy!!.copy(plan = plan, layoutHalfWidth = plan.halfWidth))
        val blocks = CivsTownBlocks(city.buildings.single(), grid)
        val frame = blocks.frame(city.center, plan)
        val gate = frame.gates.single { it.side == 1 && it.center.z == 8 }
        val cx = gate.center.x
        val route = (0..8).map { CivPosition(0, 65, it) } + (1..cx + 6).map { CivPosition(it, 65, 8) }
        val entrance = route.last()
        val anchor = entrance.copy(x = entrance.x + 1, y = 64)
        val goal = shape(BuildingType.QUARRY).copy(id = UUID(1, 2), entrance = entrance, anchor = anchor,
            bounds = CivBox(anchor, anchor.copy(y = 69)), control = null, rotation = 90)
        val flat = settlementPlanSurface(city)
        val wet = flat.copyColumns()
        for (u in -4..3) for (v in -2..2) {
            wet.put(civsTerrainKey(cx + u, 8 + v), CivTerrainSurfaceColumn(62, false, waterTopY = 62))
        }
        val surface = CivTerrainSurface(-64, 320, wet)
        val masks = frame.wallObstacles + CivsSettlementLayout.gateConnectionObstacles(frame)
        val post = CivPosition(cx, 64, 6)
        fun draft(extra: List<CivBox> = emptyList(), paid: Set<Long> = emptySet(),
            terrain: CivTerrainSurface = surface, line: List<CivPosition> = route) =
            CivsAutonomousTerraform.draft(city, CivTerraformOption(goal, 0), terrain,
                additionalObstacles = masks + extra, reservedRoute = line, protectedRoadColumns = paid)
        val work = draft()
        val profile = CivsAutonomousTerraform.roadProfile(work.route)
        val footprint = work.columns.filter { it.x in cx - 6..cx + 6 && it.z in 6..10 }
        footprint.size shouldBe 49
        footprint.count { civsTerrainKey(it.x, it.z) in profile } shouldBe 39
        val data = buildMap {
            for (c in work.columns) for (y in c.supportY..maxOf(c.surfaceY, c.groundY) + 2) {
                val p = CivPosition(c.x, y, c.z)
                val block = when {
                    !surface.at(c.x, c.z)!!.openWater() -> if (y <= 64) "dirt" else "air"
                    y <= 38 -> "stone"
                    y <= 62 -> "water"
                    else -> "air"
                }
                put(p, CivTerraformCell(p, "minecraft:$block", true, block == "dirt" || block == "stone", block == "air"))
            }
        }
        val terrain = CivsAutonomousTerraform.materialize(work, data)
        terrain.blocks.map { it.position }.distinct().size shouldBe terrain.blocks.size
        for (u in -2..2) for (v in -2..2) {
            val changes = terrain.blocks.filter { it.position.x == cx + u && it.position.z == 8 + v }
            changes.map { it.position.y } shouldBe (39..64).toList()
            changes.last().after shouldBe if (abs(v) == 2) "minecraft:grass_block[snowy=false]" else CivsStreetStairs.BED
        }
        val hidden = post.copy(y = 38)
        val bottomless = data.toMutableMap()
        for (y in 36..38) {
            val p = hidden.copy(y = y)
            bottomless[p] = CivTerraformCell(p, "minecraft:water", true, false, false)
        }
        fun refused(f: () -> Any) = (runCatching(f).exceptionOrNull() as? CivsRejection)?.reason
        refused { CivsAutonomousTerraform.materialize(work, bottomless) } shouldBe "autonomy-foundation"
        refused { draft(listOf(CivBox(post, post))) } shouldBe "building-overlap"
        refused { draft(paid = setOf(civsTerrainKey(post.x, post.z))) } shouldBe "building-overlap"

        val blocked = surface.copyColumns()
        blocked.put(civsTerrainKey(cx, 9), CivTerrainSurfaceColumn(64, false))
        refused { draft(terrain = CivTerrainSurface(-64, 320, blocked)) } shouldBe "autonomy-no-path"
        val rail = post.copy(y = 63)
        val obstruction = data + (rail to CivTerraformCell(rail, "minecraft:rail", true, false, false))
        refused { CivsAutonomousTerraform.materialize(work, obstruction) } shouldBe "autonomy-terrain"

        // A dogleg just outside the opening still owns its diagonal shoulder.
        // The middle lane can be perfectly dry while one post is in water.
        val side = flat.copyColumns()
        side.put(civsTerrainKey(cx + 2, 10), CivTerrainSurfaceColumn(62, false, waterTopY = 62))
        val inlet = CivTerrainSurface(-64, 320, side)
        val bent = route.dropLast(3) + (3..5).map { CivPosition(cx + it, 65, 9) } + route.takeLast(2)
        val grader = blocks.grade(inlet, 65)
        grader.street(route, goal, 65, emptyMap(), emptySet(), emptyMap()) shouldBe route
        grader.street(bent, goal, 65, emptyMap(), emptySet(), emptyMap()) shouldBe null
        refused { draft(terrain = inlet, line = bent) } shouldBe "autonomy-no-path"
    }
    test("a paid obstruction cannot be bypassed off the grid or by a jump") {
        val blocks = CivsTownBlocks(town.buildings.single(), grid)
        val house = shape(BuildingType.HOUSE)
        val lot = blocks.addresses(house, house, 0).last()
        val target = house.copy(entrance = lot.entry, rotation = lot.turns * 90)
        val route = blocks.walks(lot).first()
        val terrain = settlementPlanSurface(town)
        val grade = blocks.grade(terrain, 65)
        grade.street(route, target, 65, emptyMap(), emptySet(), emptyMap()) shouldBe route
        val key = civsTerrainKey(route[8].x, route[8].z)
        val raised = mapOf(key to route[8].copy(y = 68))
        blocks.approaches(target).all { grade.street(it, target, 65, raised, setOf(key), emptyMap()) == null } shouldBe true
    }
})

// The first generation omitted the whole column when a flower was in the way.
// Rebuild its missing entries from the two paid ends and the retained street.
private fun checkOldSidewalk(initial: Settlement, draft: CivTerraformDraft, paid: CivTerraformPlan,
    plants: Map<CivPosition, String>, tree: CivPosition, park: List<CivPosition>) {
    val hall = initial.buildings.single { it.type == BuildingType.TOWN_HALL }
    val shop = draft.building.copy(phase = BuildingPhase.ACTIVE)
    val town = initial.copy(buildings = listOf(hall, shop), constructionQueue = emptyList())
    val w = CivPlatformEdgeWindow(CivPlatformEdgeFace.CURB, 0, CivsCurbGaps.LIMIT - 1)
    val missing = plants.keys + tree
    val old = paid.copy(blocks = paid.blocks.filterNot { it.position in missing },
        platformEdgeCells = paid.platformEdgeCells.orEmpty() - missing)
    val source = CivPlacementPlan(hall.id, town.id, town.worldId, hall.copy(phase = BuildingPhase.CONSTRUCTING),
        listOf(CivPlanBlock(hall.anchor, "minecraft:air", "minecraft:stone")), "a".repeat(64))
    val order = source.copy(id = shop.id, building = draft.building, terrain = old, capturedSha256 = "b".repeat(64))
    fun find(city: Settlement = town, issued: CivPlacementPlan = order) =
        CivsPlatformEdge.source(city, hall, w, listOf(source, issued))
    val found = find()
    found.lanes.toSet() shouldBe missing
    found.lanes.none { it in park } shouldBe true
    val witnesses = found.curbNeighbors.values.flatten().associate { it.position to it.state }
    val blocks = CivsCurbGaps.samples(found).associateWith { p ->
        val below = p.copy(y = p.y - 1)
        val state = when {
            p in witnesses -> witnesses.getValue(p)
            p in missing -> CivsEntrancePath.GRASS
            below in plants -> plants.getValue(below)
            below == tree -> "minecraft:oak_sapling"
            p.y < tree.y -> "minecraft:dirt"
            else -> "minecraft:air"
        }
        CivPlatformEdgeCell(state, p.y <= tree.y, p.y > tree.y, true)
    }
    val receipt = requireNotNull(CivsPlatformEdge.plan(town, hall, w, found, blocks))
    receipt.validated(town)
    receipt.verifyRims(hall, found)
    receipt.profiles.flatten().toSet() shouldBe plants.keys
    receipt.cells.size shouldBe 8
    for ((a, b) in receipt.cells.chunked(2)) {
        a shouldBe CivPlanBlock(b.position.copy(y = b.position.y + 1), plants.getValue(b.position), "minecraft:air")
        b.after shouldBe CivsRoadCurb.STONE
    }
    val finished = blocks + receipt.cells.associate { it.position to blocks.getValue(it.position).copy(data = it.after) }
    CivsPlatformEdge.plan(town, hall, w, found, finished) shouldBe null
    val page = plants.keys.first()
    val tip = page.copy(y = page.y + 2)
    val base = page.copy(y = page.y + 1)
    val high = blocks + mapOf(base to blocks.getValue(base).copy(data = "minecraft:tall_grass[half=lower]"),
        tip to blocks.getValue(tip).copy(data = "minecraft:tall_grass[half=upper]"))
    val tall = requireNotNull(CivsPlatformEdge.plan(town, hall, w, found, high))
    tall.validated(town)
    tall.verifyRims(hall, found)
    tall.cells.size shouldBe 9
    val clipped = high + (tip to blocks.getValue(tip))
    (page in requireNotNull(CivsPlatformEdge.plan(town, hall, w, found, clipped)).profiles.flatten()) shouldBe false
    val stale = found.curbNeighbors.values.flatten().associate { it.position to blocks.getValue(it.position).copy(data = "minecraft:dirt") }
    CivsPlatformEdge.plan(town, hall, w, found, blocks + stale) shouldBe null
    find(issued = order.copy(capturedSha256 = null)).lanes shouldBe emptyList()
    find(issued = order.copy(adminPlacement = true)).lanes shouldBe emptyList()
    val missingFlower = receipt.copy(cells = receipt.cells.drop(1))
    runCatching { missingFlower.validated(town) }.isFailure shouldBe true
    runCatching { receipt.copy(witnesses = receipt.witnesses.dropLast(1)).verifyRims(hall, found) }.isFailure shouldBe true
    val portal = plants.keys.first()
    val autonomy = requireNotNull(town.autonomy)
    val plan = requireNotNull(autonomy.plan)
    val reserved = plan.copy(routes = plan.routes + ("later" to listOf(portal.copy(y = portal.y + 1))))
    (portal in find(town.copy(autonomy = autonomy.copy(plan = reserved))).lanes) shouldBe false
    val footprint = listOf(portal.copy(y = portal.y + 1))
    val far = listOf(portal.copy(x = portal.x + 10, y = portal.y + 1))
    for (grade in listOf(CivRoadRouteOverride(footprint, far), CivRoadRouteOverride(far, footprint))) {
        val staleOwner = town.copy(roadRouteOverrides = mapOf(UUID(12, 73).toString() to grade))
        (portal in find(staleOwner).lanes) shouldBe false
    }
    find(issued = order.copy(building = order.building.copy(phase = BuildingPhase.SITE))).lanes shouldBe emptyList()
}
