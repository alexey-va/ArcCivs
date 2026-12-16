package ru.arc.civs

import com.google.gson.Gson
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID
import kotlin.math.abs

class CivsTownGridTest : FunSpec({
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
                entry.after shouldBe CivsStreetStairs.BED
                if (p in journal.platformEdgeCells.orEmpty()) CivsStreetGrading.valid(draft.building, road, entry) shouldBe true
            }
            val border = edits.getValue(CivPosition(x, 64, 6))
            border.after shouldBe "minecraft:andesite"
            CivsStreetGrading.valid(draft.building, road, border.copy(after = CivsStreetStairs.BED)) shouldBe false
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
