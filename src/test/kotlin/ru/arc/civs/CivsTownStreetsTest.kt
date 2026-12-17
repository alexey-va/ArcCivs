package ru.arc.civs

import com.google.gson.Gson
import com.google.gson.JsonParser
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import kotlin.math.abs

class CivsTownStreetsTest : FunSpec({
    val town = settlementPlanCity().copy(autonomy = CivAutonomy(layoutHalfWidth = 56),
        inventory = CivInventory(CivStorageMode.PHYSICAL))
    val flat = settlementPlanSurface(town)
    val builder = BuildingType.BUILDER_HUT
    val templates = settlementPlanTemplates()
    fun ground(height: (Int, Int) -> Int) = flat.copy(columns = flat.columns.mapValues { (key, c) ->
        val y = height((key shr 32).toInt(), key.toInt())
        if (y == c.groundY) c else CivTerrainSurfaceColumn(y, true)
    })
    fun first(city: Settlement = town, surface: CivTerrainSurface = flat,
        inspect: (CivRouteSearchStats) -> Unit = {}) =
        CivsSettlementPlans.prepare(city, templates, surface, CivAutonomousAccess(),
            profile = listOf(BuildingType.TOWN_HALL, builder), inspectRoute = inspect)
    fun build(plan: CivSettlementPlan, surface: CivTerrainSurface = flat,
        protected: Set<Long> = emptySet()): CivTerraformDraft {
        val site = plan.plots.single { it.building.type == builder }.building
        val city = town.copy(autonomy = town.autonomy!!.copy(plan = plan, layoutHalfWidth = plan.halfWidth),
            buildings = town.buildings + site, constructionQueue = listOf(site.id))
        return CivsAutonomousTerraform.draft(city, CivTerraformOption(site.copy(phase = BuildingPhase.CONSTRUCTING), 0),
            surface, reservedRoute = plan.routes.getValue(site.id.toString()), reservedShoulders = protected)
    }

    test("the survey selects a common spine, two cross arms, or the gentle side of a hill") {
        val square = ground { _, d -> 64 + (d - 12).coerceIn(0, 6) }
        val terrace = ground { x, d -> 64 + maxOf(d - 12, -x - 3).coerceIn(0, 6) }
        val samples = listOf(flat to CivsTownStreets.Pattern.AVENUE, square to CivsTownStreets.Pattern.SQUARE,
            terrace to CivsTownStreets.Pattern.TERRACE)
        for ((surface, expected) in samples) {
            val streets = requireNotNull(CivsTownStreets.plan(town, surface))
            streets.pattern shouldBe expected
            (streets.bays(templates.getValue(builder).first, templates.getValue(builder).second).size in 1..24) shouldBe true
            val plan = first(surface = surface)
            plan shouldBe first(surface = surface)
            val site = plan.plots.single { it.building.type == builder }.building
            val path = plan.routes.getValue(site.id.toString())
            path.take(9) shouldBe (0..8).map { CivPosition(0, 65, it) }
            val front = CivsAutonomousGeometry.frontage(site)
            for (i in 1..3) path[path.lastIndex - i] shouldBe site.entrance.copy(
                x = site.entrance.x + i * front.x, z = site.entrance.z + i * front.z)
            if (expected == CivsTownStreets.Pattern.AVENUE) (site.entrance.z >= 20) shouldBe true
            else (abs(site.entrance.x) >= 14) shouldBe true
            if (expected == CivsTownStreets.Pattern.TERRACE) (site.entrance.x > 0) shouldBe true
        }
        CivsTownStreets.plan(town.copy(inventory = null), flat) shouldBe null
        CivsTownStreets.plan(town.copy(autonomy = null), flat) shouldBe null
    }

    test("on both hillside templates the garden and board share the hall grade before either stair flight") {
        val board = CivsSettlementPlans.at(planBoardFixtureBuilding(), CivPosition(-3, 0, -3), 0)
            .copy(phase = BuildingPhase.CONSTRUCTING)
        val garden = CivBuilding(java.util.UUID(982, 1), BuildingType.DECORATION, 1, CivPosition(0, 0, 0), 0,
            CivsParks.SMALL_PARK, CivBox(CivPosition(-6, -1, -11), CivPosition(3, 5, -1)),
            CivPosition(0, 1, 0), BuildingPhase.CONSTRUCTING)
        val buildings = templates + (BuildingType.PLAN_BOARD to (board to board)) + (BuildingType.DECORATION to (garden to garden))
        for (oneSided in listOf(false, true)) {
            val slope = ground { x, z ->
                64 + if (oneSided) maxOf(z - 13, -x - 3).coerceIn(0, 5) else (z - 13).coerceIn(0, 4)
            }
            var searches = 0
            val plan = CivsSettlementPlans.prepare(town, buildings, slope, CivAutonomousAccess(), inspectRoute = { searches++ },
                profile = listOf(BuildingType.TOWN_HALL, builder, BuildingType.WAREHOUSE, BuildingType.PLAN_BOARD,
                    BuildingType.HOUSE, BuildingType.TAVERN) + List(5) { BuildingType.HOUSE })
            plan.plots.size shouldBe 12
            val depot = plan.plots.single { it.building.type == BuildingType.WAREHOUSE }.building
            val accessLane = plan.routes.getValue(depot.id.toString())
            // The alley leaves the hall once and stays straight right through
            // to the warehouse door. Houses on either side use the same street.
            val start = town.buildings.single().entrance
            val (x, _, z) = depot.entrance
            accessLane shouldBe (0..x).map { start.copy(x = it) } + (-1 downTo z).map { start.copy(x = x, z = it) }
            for (b in plan.plots.map { it.building }.filter { it.type == BuildingType.HOUSE }) {
                val route = plan.routes.getValue(b.id.toString())
                val front = CivsAutonomousGeometry.frontage(b)
                for (i in 1..3) route[route.lastIndex - i] shouldBe b.entrance.copy(
                    x = b.entrance.x + i * front.x, z = b.entrance.z + i * front.z)
                if (b.entrance.z < 0) route.first() shouldBe depot.entrance
            }
            searches shouldBe 0
            // An earlier corner already paid for the column just past its turn. The
            // next house must begin its climb beyond that shoulder, in either layout.
            val grades = mutableMapOf<Long, CivPosition>()
            for (plot in plan.plots) {
                val route = plan.routes[plot.building.id.toString()] ?: continue
                for (p in route) grades[civsTerrainKey(p.x, p.z)]?.let { it shouldBe p.copy(y = p.y - 1) }
                for ((key, floor) in CivsAutonomousTerraform.roadProfile(route)) grades.putIfAbsent(key, floor)
            }
            val wings = listOf(BuildingType.PLAN_BOARD, BuildingType.DECORATION).map { type ->
                plan.plots.single { it.building.type == type }.building
            }
            for (building in wings) {
                building.entrance.y shouldBe town.buildings.first().entrance.y
                building.rotation shouldBe 180
                plan.routes.getValue(building.id.toString()).map { it.y }.distinct() shouldBe listOf(65)
            }
            (wings.first().entrance.x * wings.last().entrance.x < 0) shouldBe true
        }
    }

    fun terrace(hall: CivBuilding, sign: Int): CivTerrainSurface {
        val front = CivsAutonomousGeometry.frontage(hall)
        return ground { x, z ->
            val side = x * front.z - z * front.x
            val depth = x * front.x + z * front.z
            64 + maxOf(depth - 13, -sign * side - 3).coerceIn(0, 5)
        }
    }

    test("rear streets follow the gentle flank in all orientations and cannot squeeze past a reserved shoulder") {
        val local = town.buildings.single().copy(anchor = CivPosition(0, 0, 0), entrance = CivPosition(0, 1, 0),
            bounds = CivBox(CivPosition(-4, 0, -8), CivPosition(4, 12, -1)))
        for (rotation in listOf(0, 90, 180, 270)) for (sign in listOf(1, -1)) {
            val hall = CivsSettlementPlans.at(local, town.center, rotation)
            val city = town.copy(buildings = listOf(hall))
            val front = CivsAutonomousGeometry.frontage(hall)
            fun at(x: Int, z: Int) = hall.entrance.copy(x = x * front.z + z * front.x, z = z * front.z - x * front.x)
            val slope = terrace(hall, sign)
            val streets = requireNotNull(CivsTownStreets.plan(city, slope))
            streets.pattern shouldBe CivsTownStreets.Pattern.TERRACE
            val pair = templates.getValue(BuildingType.WAREHOUSE)
            fun bays(owner: Settlement, fixed: Map<Long, CivPosition> = emptyMap()) =
                streets.lanes(owner, pair.first, pair.second, fixed)
            val lanes = bays(city)
            lanes.size shouldBe 1
            val entry = at(sign * 7, -22)
            val site = CivsSettlementPlans.at(pair.first, entry.copy(y = 64), rotation)
            val route = requireNotNull(streets.route(site, slope, emptyMap(), lanes = lanes))
            route shouldBe (0..7).map { at(it * sign, 0) } + (-1 downTo -22).map { at(sign * 7, it) }
            val blocked = at(sign * 6, -8)
            val obstruction = templates.getValue(BuildingType.HOUSE).first.copy(bounds = CivBox(blocked, blocked))
            bays(city.copy(buildings = listOf(hall, obstruction))).isEmpty() shouldBe true
            val parallel = (-1 downTo -12).map { at(sign * 5, it) }.associateBy { civsTerrainKey(it.x, it.z) }
            bays(city, parallel).isEmpty() shouldBe true
            // A crossing or the original lane itself is safe to share.
            val crossing = (4..12).map { at(sign * it, -8) }.associateBy { civsTerrainKey(it.x, it.z) }
            bays(city, crossing).size shouldBe 1
            bays(city, route.associateBy { civsTerrainKey(it.x, it.z) }).size shouldBe 1
            val pin = at(sign * 7, -10)
            val key = civsTerrainKey(pin.x, pin.z)
            streets.route(site, slope, mapOf(key to pin.copy(y = 66)), lanes = lanes) shouldBe null
            val flooded = slope.copy(columns = slope.columns + (key to CivTerrainSurfaceColumn(64, true, waterTopY = 65)))
            streets.route(site, flooded, emptyMap(), lanes = lanes) shouldBe null
        }
    }

    test("a large first house on a terrace can face the side lane just beyond the hall corner") {
        val local = town.buildings.single().copy(anchor = CivPosition(0, 0, 0), entrance = CivPosition(0, 1, 0),
            bounds = CivBox(CivPosition(-11, 0, -22), CivPosition(11, 13, -1)))
        val compact = templates.getValue(BuildingType.HOUSE).first
        val house = compact.copy(bounds = CivBox(CivPosition(-10, 0, -16), CivPosition(7, 10, -1)))
        requireNotNull(CivsTownStreets.plan(town, flat)).supportsLanes(house, 0) shouldBe false
        for (rotation in listOf(0, 90, 180, 270)) for (sign in listOf(1, -1)) {
            val hall = CivsSettlementPlans.at(local, town.center, rotation)
            val city = town.copy(buildings = listOf(hall))
            val front = CivsAutonomousGeometry.frontage(hall)
            fun at(x: Int, z: Int) = hall.entrance.copy(x = x * front.z + z * front.x, z = z * front.z - x * front.x)
            val slope = terrace(hall, sign)
            val streets = requireNotNull(CivsTownStreets.plan(city, slope, house to house))
            streets.pattern shouldBe CivsTownStreets.Pattern.TERRACE
            streets.supportsLanes(compact, 0) shouldBe false
            streets.supportsLanes(house, 0) shouldBe true
            val lanes = streets.lanes(city, house, house, emptyMap())
            val (door, turn) = lanes.single().bay
            door shouldBe at(sign * 17, -23)
            val site = CivsSettlementPlans.at(house, door.copy(y = 64), turn * 90)
            val route = requireNotNull(streets.route(site, slope, emptyMap(), lanes = lanes))
            route shouldBe (0..14).map { at(sign * it, 0) } + (1..23).map { at(sign * 14, -it) } +
                (15..17).map { at(sign * it, -23) }
            val block = at(sign * 14, -11)
            val hut = CivsSettlementPlans.at(templates.getValue(builder).first, block.copy(y = 64), rotation)
            streets.lanes(city.copy(buildings = listOf(hall, hut)), house, house, emptyMap()).isEmpty() shouldBe true
        }
    }

    test("four hall orientations reserve direct short entrances without calling the path search") {
        val local = town.buildings.single().copy(anchor = CivPosition(0, 0, 0), entrance = CivPosition(0, 1, 0),
            bounds = CivBox(CivPosition(-4, 0, -8), CivPosition(4, 12, -1)))
        for (rotation in listOf(0, 90, 180, 270)) {
            val hall = CivsSettlementPlans.at(local, town.center, rotation)
            var searched = 0
            val plan = first(town.copy(buildings = listOf(hall))) { searched++ }
            val route = plan.routes.values.single()
            val front = CivsAutonomousGeometry.frontage(hall)
            for (i in 0..18) route[i] shouldBe hall.entrance.copy(x = i * front.x, z = i * front.z)
            (route.size in 25..30) shouldBe true
            searched shouldBe 0
        }
    }

    test("a continuous stair flight must match all paid rows and avoid water, short humps and unknown columns") {
        val streets = requireNotNull(CivsTownStreets.plan(town, flat))
        val site = first().plots.single { it.building.type == builder }.building
        val foot = CivsAutonomousGeometry.atHeight(site, 67)
        val route = requireNotNull(streets.route(foot, flat, emptyMap()))
        val steps = route.zipWithNext().mapIndexedNotNull { i, (a, b) -> i.takeIf { a.y != b.y } }
        steps shouldBe (steps.first()..steps.first() + 2).toList()
        val key = civsTerrainKey(0, 12)
        val pin = CivPosition(0, 66, 12)
        requireNotNull(streets.route(foot, flat, mapOf(key to pin), emptySet()))[12] shouldBe pin
        streets.route(foot, flat, mapOf(key to pin)) shouldBe null
        val buried = flat.copy(columns = flat.columns + (key to CivTerrainSurfaceColumn(66, true)))
        streets.route(site, buried, mapOf(key to pin.copy(y = 65))) shouldBe null
        val spur = civsTerrainKey(site.entrance.x.compareTo(0), site.entrance.z)
        val paved = flat.copy(columns = flat.columns + (spur to CivTerrainSurfaceColumn(64, false, dirtPath = true)))
        streets.route(site, paved, emptyMap()) shouldBe null
        requireNotNull(streets.route(site, paved, emptyMap(), setOf(spur))).last() shouldBe site.entrance
        val raised = paved.copy(columns = paved.columns + (spur to CivTerrainSurfaceColumn(65, false, dirtPath = true)))
        streets.route(site, raised, emptyMap(), setOf(spur)) shouldBe null
        streets.route(foot, flat, mapOf(key to pin.copy(y = 64))) shouldBe null
        streets.route(site, flat, mapOf(key to pin)) shouldBe null
        for (blocked in listOf(CivTerrainSurfaceColumn(64, false), CivTerrainSurfaceColumn(64, true, loaded = false),
            CivTerrainSurfaceColumn(64, true, waterTopY = 65), CivTerrainSurfaceColumn(71, true))) {
            streets.route(site, flat.copy(columns = flat.columns + (key to blocked)), emptyMap()) shouldBe null
        }
    }

    test("an actual terrace capture keeps a five-wide avenue across turf, low cover and a protected block") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
                val world = CivsWorksiteWorldFixture("town-avenue").also(paper.server::addWorld)
                for (cx in -2..2) for (cz in -2..2) world.loadChunk(cx, cz)
                for (x in -20..20) for (z in -2..34) world.getBlockAt(x, 64, z).type = Material.GRASS_BLOCK
                world.getBlockAt(2, 65, 6).type = Material.SHORT_GRASS
                world.getBlockAt(2, 65, 7).blockData = org.bukkit.Bukkit.createBlockData("minecraft:snow[layers=1]")
                world.getBlockAt(-2, 65, 5).blockData = org.bukkit.Bukkit.createBlockData("minecraft:snow[layers=2]")
                world.getBlockAt(-2, 65, 8).type = Material.BARREL
                world.getBlockAt(2, 65, 10).type = Material.DIRT
                world.getBlockAt(2, 66, 10).type = Material.FERN
                val plan = first()
                val draft = build(plan, ground { x, z -> if (x == 2 && z == 10) 65 else 64 })
                val site = plan.plots.single { it.building.type == builder }.building
                val city = town.copy(worldId = world.uid, buildings = town.buildings + site,
                    constructionQueue = listOf(site.id), autonomy = town.autonomy!!.copy(plan = plan))
                val scheduler = TestTaskScheduler()
                val tasks = LifecycleTaskScope(scheduler, true)
                val subject = CivsWorld(paper.createSimplePlugin("TownStreetCapture"), tasks, { 0L }) { listOf(city) }
                try {
                    val capture = subject.captureTerraform(city, draft, Runnable::run, site)
                    repeat(1000) { if (!capture.isDone) scheduler.tick() }
                    capture.isDone shouldBe true
                    val terrain = capture.join()
                    val edits = terrain.blocks.associate { it.position to it.after }
                    for (z in 1..13) for (x in listOf(-2, 2)) {
                        val p = CivPosition(x, 64, z)
                        if (x == -2 && (z == 5 || z == 8)) edits.keys.none { it.x == x && it.z == z } shouldBe true
                        else {
                            io.kotest.assertions.withClue("walk at $p") { edits[p] shouldBe "minecraft:andesite" }
                            (p in terrain.platformEdgeCells.orEmpty()) shouldBe true
                        }
                    }
                    edits[CivPosition(2, 65, 6)] shouldBe "minecraft:air"
                    edits[CivPosition(2, 65, 7)] shouldBe "minecraft:air"
                    edits[CivPosition(2, 66, 10)] shouldBe "minecraft:air"
                    edits[CivPosition(2, 65, 10)] shouldBe "minecraft:air"
                    world.getBlockAt(-2, 65, 8).type shouldBe Material.BARREL
                    world.getBlockAt(2, 64, 6).type shouldBe Material.GRASS_BLOCK
                } finally {
                    subject.close()
                    tasks.close()
                }
            }
        }
    }

    fun measuredGrading(draft: CivTerraformDraft, surface: CivTerrainSurface): CivTerraformPlan {
        val cells = buildMap {
            for (column in draft.columns) for (y in column.supportY..maxOf(column.groundY, column.surfaceY) + 2) {
                val floor = requireNotNull(surface.at(column.x, column.z)).groundY
                val p = CivPosition(column.x, y, column.z)
                put(p, CivTerraformCell(p, if (y <= floor) "minecraft:dirt" else "minecraft:air", true, y <= floor, y > floor))
            }
        }
        return CivsAutonomousTerraform.materialize(draft, cells)
    }

    test("a new road includes shallow voids below the original roof in its paid terrain plan") {
        val surface = ground { _, _ -> 64 }
        val draft = build(first(), surface)
        val gaps = mapOf(CivPosition(0, 64, 8) to 3, CivPosition(1, 64, 8) to 5)
        val cells = buildMap {
            for (c in draft.columns) for (y in c.supportY..maxOf(c.groundY, c.surfaceY) + 2) {
                val p = CivPosition(c.x, y, c.z)
                val depth = gaps[p.copy(y = 64)] ?: 0
                val open = y > 64 || 64 - y in 1..depth
                put(p, CivTerraformCell(p, if (open) "minecraft:air" else "minecraft:stone", true, !open, open))
            }
        }
        val road = CivsAutonomousTerraform.materialize(draft, cells).blocks
        val edit = road.associateBy { it.position }
        for ((p, depth) in gaps) {
            edit[p]?.after shouldBe "minecraft:dirt_path"
            for (i in 1..depth) {
                val fill = requireNotNull(edit[p.copy(y = p.y - i)])
                fill.before shouldBe "minecraft:air"
                fill.after shouldBe if (i <= 2) "minecraft:dirt" else "minecraft:stone"
                (road.indexOf(fill) < road.indexOf(edit[p])) shouldBe true
            }
            edit[p.copy(y = p.y - depth - 1)] shouldBe null
        }
        // A protected cavern never becomes a reason to excavate or replace a player's block.
        val under = CivPosition(1, 62, 8)
        val protected = cells + (under to CivTerraformCell(under, "minecraft:barrel", false, false, false))
        val retained = CivsAutonomousTerraform.materialize(draft, protected).blocks
        retained.none { it.position.x == 1 && it.position.z == 8 && it.position.y < 64 } shouldBe true
    }

    test("a thin snow layer cannot leave a two-block grass bank beside the landing") {
        val surface = ground { x, z -> if (abs(x) >= 2 && z in 6..10) 62 else 64 }
        val draft = build(first(), surface)
        val cells = buildMap {
            for (c in draft.columns) for (y in c.supportY..maxOf(c.groundY, c.surfaceY) + 2) {
                val p = CivPosition(c.x, y, c.z)
                val base = surface.at(c.x, c.z)!!.groundY
                val state = when {
                    y <= base -> "minecraft:dirt"
                    y == base + 1 && base == 62 -> "minecraft:snow[layers=1]"
                    else -> "minecraft:air"
                }
                put(p, CivTerraformCell(p, state, true, y <= base, y > base))
            }
        }
        val terrain = CivsAutonomousTerraform.materialize(draft, cells)
        val edits = terrain.blocks.associateBy { it.position }
        for (dir in listOf(-1, 1)) {
            val step = CivPosition(dir * 3, 63, 7)
            val verge = CivPosition(dir * 2, 64, 7)
            edits[verge]?.after shouldBe "minecraft:andesite"
            edits[verge.copy(y = 63)]?.after shouldBe "minecraft:dirt"
            edits[step]?.after shouldBe "minecraft:grass_block[snowy=false]"
            for (p in listOf(verge, verge.copy(y = 63), step)) {
                (p in terrain.platformEdgeCells.orEmpty()) shouldBe true
                CivsStreetGrading.valid(draft.building, draft.route, edits.getValue(p)) shouldBe true
            }
        }
        val bank = CivPosition(2, 63, 7)
        val protected = cells + (bank to cells.getValue(bank).copy(safe = false))
        CivsAutonomousTerraform.materialize(draft, protected).blocks.none {
            it.position.z == 7 && it.position.x >= 2
        } shouldBe true
    }

    test("a seven block hollow or bank has one common stair and a level crossing, with graded cheeks") {
        val founding = town.copy(buildings = town.buildings.map { it.copy(phase = BuildingPhase.SITE) })
        for (sign in listOf(-1, 1)) {
            val slope = ground { x, d -> if (d in 2..33 && abs(x) < 28) 64 + sign * 7 else 64 }
            val plan = first(founding, slope)
            val site = plan.plots.single { it.building.type == builder }.building
            val route = plan.routes.getValue(site.id.toString())
            route.take(10) shouldBe (0..9).map { i -> CivPosition(0, 65 + sign * (i - 3).coerceIn(0, 3), i) }
            val queued = founding.copy(buildings = founding.buildings + site, constructionQueue = listOf(site.id),
                autonomy = founding.autonomy!!.copy(plan = plan))
            val draft = CivsAutonomousTerraform.draft(queued,
                CivTerraformOption(site.copy(phase = BuildingPhase.CONSTRUCTING), 0), slope, reservedRoute = route)
            val journal = measuredGrading(draft, slope)
            val edge = journal.blocks.filter { it.position in journal.platformEdgeCells.orEmpty() }
            edge.isNotEmpty() shouldBe true
            edge.all { CivsAutonomousTerraform.validPlatformEdgeCell(site, it, false, route = route) } shouldBe true
            // No stone strip floating beside the flight and no vertical wall on either side.
            for (side in listOf(-1, 1)) for (x in 2..7) {
                val at = CivPosition(side * x, 64 + (x - 1) * sign, 4)
                val cell = edge.single { it.position == at }
                cell.after shouldBe "minecraft:grass_block[snowy=false]"
                CivsStreetGrading.valid(site, route, cell) shouldBe true
                CivsStreetGrading.valid(site, route, cell.copy(after = "minecraft:andesite")) shouldBe false
            }
            // The higher landing of the second flight can have a mandatory bank.
            // That bank already supports the walk, but must still taper back to the meadow.
            for (d in 6..8) for (side in listOf(-1, 1)) for (x in 3..5) {
                val at = CivPosition(side * x, 64 + (x + 1) * sign, d)
                io.kotest.assertions.withClue("landing at $at") {
                    edge.singleOrNull { it.position == at }?.after shouldBe "minecraft:grass_block[snowy=false]"
                }
            }
            val armed = requireNotNull(CivsTownStreets.plan(queued, flat))
            armed.route(site, slope, emptyMap()) shouldBe route
        }
        val short = ground { _, d -> if (d in 7..9) 57 else 64 }
        requireNotNull(CivsTownStreets.plan(founding, short)).courtY shouldBe 65
    }

    test("opening an offset hall never moves an already paid street flight, even without the optional sidewalks") {
        val hall = town.buildings.single()
        val siteInfo = JsonParser.parseString("""{
            "schematicId":"fixture/hall","level":1,"type":"TOWN_HALL",
            "schematicBounds":{"min":[-4,0,-8],"max":[4,12,-1]},
            "hallApproach":{"axis":1,"rows":["minecraft:cobblestone"]}
        }""").asJsonObject
        val founding = town.copy(buildings = listOf(hall.copy(phase = BuildingPhase.SITE)))
        val origin = CivPlacementPlan(hall.id, town.id, town.worldId, hall, emptyList(), "b".repeat(64))
        CivsWorksiteLayouts.installCatalog(mapOf(hall.schematicId to siteInfo))
        try {
            for (sign in listOf(-1, 1)) {
                val slope = ground { x, d -> if (d in 2..33 && abs(x) < 28) 64 + sign * 7 else 64 }
                val plan = first(founding, slope)
                val site = plan.plots.single { it.building.type == builder }.building
                val route = plan.routes.getValue(site.id.toString())
                val queued = founding.copy(buildings = founding.buildings + site, constructionQueue = listOf(site.id),
                    autonomy = founding.autonomy!!.copy(plan = plan))
                val draft = CivsAutonomousTerraform.draft(queued,
                    CivTerraformOption(site.copy(phase = BuildingPhase.CONSTRUCTING), 0), slope, reservedRoute = route)
                val terrain = measuredGrading(draft, slope)
                val active = queued.copy(buildings = listOf(hall, site.copy(phase = BuildingPhase.ACTIVE)),
                    constructionQueue = emptyList())
                val bare = terrain.copy(blocks = terrain.blocks.filterNot { it.position in terrain.platformEdgeCells.orEmpty() },
                    platformEdgeCells = null)
                for (ground in listOf(terrain, bare)) {
                    val journal = CivPlacementPlan(site.id, town.id, town.worldId, site.copy(phase = BuildingPhase.CONSTRUCTING),
                        emptyList(), "a".repeat(64), ground)
                    val planned = CivsStreetStairs.batches(journal, town.style, 0).flatMap { it.stair!!.cells }
                    planned.size shouldBe 21
                    val paid = listOf(origin, journal)
                    val access = CivAutonomousAccess.from(active, paid)
                    val approach = requireNotNull(access.hallApproach(active))
                    val copy = Gson().fromJson(Gson().toJson(approach.witness), CivHallApproach::class.java)
                    access.hallApproach(active, copy)?.surfaces shouldBe approach.surfaces
                    approach.travel(route) shouldBe route
                    approach.surfaces.keys.filter { it.z == -1 }.map { it.x }.sorted() shouldBe listOf(0, 1, 2)
                    approach.surfaces.keys.filter { it.z == 1 }.map { it.x }.sorted() shouldBe listOf(-1, 0, 1)
                    val jobs = CivsRoadMaintenance.prepare(active, paid).jobs.filter { it.stairRow != null }
                    jobs.flatMap { it.stairRow!!.lanes(it) }.associate { it.floor to it.after } shouldBe
                        planned.associate { it.position to it.after }
                }
            }
        } finally { CivsWorksiteLayouts.installCatalog(emptyMap()) }
    }

    test("the builder queue keeps all 21 treads of a measured seven-step hill including the bend") {
        val surface = ground { x, d -> 64 + when {
            d !in 2..38 || abs(x) >= 38 -> 0
            d > 14 -> -1
            abs(x) >= 5 -> 14
            else -> 7
        } }
        val founding = town.copy(buildings = town.buildings.map { it.copy(phase = BuildingPhase.SITE) })
        val plan = first(founding, surface)
        val lot = plan.plots.single { it.building.type == builder }
        val site = lot.building
        val queued = founding.copy(buildings = founding.buildings + site, constructionQueue = listOf(site.id),
            autonomy = founding.autonomy!!.copy(plan = plan))
        val draft = CivsAutonomousTerraform.draft(queued,
            CivTerraformOption(site.copy(phase = BuildingPhase.CONSTRUCTING, bounds = lot.envelope), 0), surface,
            reservedRoute = plan.routes.getValue(site.id.toString()))
        val journal = measuredGrading(draft, surface)
        val placement = CivPlacementPlan(site.id, town.id, town.worldId, site.copy(phase = BuildingPhase.CONSTRUCTING),
            emptyList(), capturedSha256 = "a".repeat(64), terrain = journal)
        val active = town.copy(buildings = town.buildings.map { it.copy(phase = BuildingPhase.ACTIVE) } +
            site.copy(phase = BuildingPhase.ACTIVE), autonomy = town.autonomy!!.copy(plan = plan))
        val jobs = CivsRoadMaintenance.prepare(active, listOf(placement)).jobs
            .filter { it.routeOverride == null && "_stairs[" in it.after }
        val route = plan.routes.getValue(site.id.toString())
        val risers = route.zipWithNext().filter { (a, b) -> a.y != b.y }
        risers.size shouldBe 7
        jobs.size shouldBe risers.size
        for ((a, b) in risers) {
            val high = if (a.y > b.y) a else b
            val expected = (-1..1).map { i ->
                CivPosition(high.x + i * (b.z - a.z), high.y - 1, high.z - i * (b.x - a.x))
            }
            val row = jobs.single { it.floor == expected[1] }
            val lanes = requireNotNull(row.stairRow).lanes(row)
            lanes.map { it.floor }.toSet() shouldBe expected.toSet()
            lanes.map { it.after }.distinct() shouldBe listOf(row.after)
        }
    }

    test("replacing one rejected lot in saved 34-site order keeps the other old reservations") {
        val board = CivsSettlementPlans.at(planBoardFixtureBuilding(), CivPosition(-3, 0, -3), 0)
            .copy(phase = BuildingPhase.CONSTRUCTING)
        val current = town.copy(radius = 128, autonomy = town.autonomy!!.copy(layoutHalfWidth = 72))
        val terrain = settlementPlanSurface(current)
        val maps = templates + (BuildingType.PLAN_BOARD to (board to board))
        val legacy = CivsSettlementPlans.prepare(current, maps, terrain, CivAutonomousAccess())
        val original = legacy.plots.single { it.building.type == builder }.building
        original.entrance shouldBe CivPosition(-14, 65, 4)
        legacy.plots.single { it.building.type == BuildingType.PLAN_BOARD }.building.entrance shouldBe CivPosition(8, 65, 6)
        val savedOrder = legacy.plots.map { it.building.type }
        (savedOrder != CivsAutonomy.completeProfile) shouldBe true
        fun west(p: CivPosition) = p.copy(x = p.x - 1)
        val shifted = original.copy(anchor = west(original.anchor), entrance = west(original.entrance),
            bounds = CivBox(west(original.bounds.min), west(original.bounds.max)))
        val walk = legacy.routes.getValue(original.id.toString()) + shifted.entrance
        val resumed = CivsSettlementPlans.prepare(current.copy(buildings = current.buildings + shifted),
            maps, terrain, CivAutonomousAccess(mapOf(shifted.id to walk)), profile = savedOrder)
        resumed.routes[shifted.id.toString()] shouldBe walk
        val others = legacy.plots.filter { it.building.id != original.id }.associate { it.building.id to it.building.entrance }
        others.size shouldBe 33
        resumed.plots.filter { it.building.id != original.id }.associate { it.building.id to it.building.entrance } shouldBe others
    }

    test("a new branch cannot refill a paid neighbouring lane along a lowered older street") {
        val previous = first()
        val built = previous.plots.single { it.building.type == builder }.building.copy(phase = BuildingPhase.ACTIVE)
        val door = built.entrance
        val s = door.x.compareTo(0)
        for (drop in listOf(1, 2)) {
            val historic = (0..6).map { CivPosition(0, 65, it) } + listOf(CivPosition(s, 65, 6), CivPosition(2 * s, 65, 6)) +
                (7..door.z).map { z ->
                    CivPosition(2 * s, 65 - minOf(drop, (z - 9).coerceAtLeast(0), (17 - z).coerceAtLeast(0)), z)
                } + (3..abs(door.x)).map { CivPosition(it * s, 65, door.z) }
            val adopted = previous.copy(routes = previous.routes + (built.id.toString() to historic))
            val old = town.copy(buildings = town.buildings + built, autonomy = town.autonomy!!.copy(plan = adopted))
            CivsSettlementPlans.validate(old, adopted)
            val floors = CivsAutonomousTerraform.roadProfile(historic)
            val retained = CivAutonomousAccess(mapOf(built.id to historic))
            val input = ground { x, z -> floors[civsTerrainKey(x, z)]?.y ?: 64 }.let { surface ->
                surface.copy(columns = surface.columns + listOf(-24, -19, -13, 13, 19, 24).associate {
                    civsTerrainKey(it, 2) to CivTerrainSurfaceColumn(64, false)
                })
            }
            val forecast = CivsSettlementPlans.prepareDevelopmentGrowth(civsPlanBoardCapture(old), templates, input, retained,
                listOf(BuildingType.TOWN_HALL, builder, BuildingType.HOUSE), null, emptyList())
            forecast.routes.getValue(built.id.toString()) shouldBe historic
            val home = forecast.plots.single { it.building.type == BuildingType.HOUSE }.building
            val signed = forecast.routes.getValue(home.id.toString())
            val city = old.copy(buildings = old.buildings + home, constructionQueue = listOf(home.id),
                autonomy = old.autonomy!!.copy(plan = forecast, layoutHalfWidth = forecast.halfWidth))
            val draft = CivsAutonomousTerraform.draft(city, CivTerraformOption(home.copy(phase = BuildingPhase.CONSTRUCTING), 0),
                input, retained, reservedRoute = signed)
            draft.columns.none { !it.preserve && civsTerrainKey(it.x, it.z) in floors } shouldBe true
            val journal = measuredGrading(draft, input)
            journal.blocks.none { civsTerrainKey(it.position.x, it.position.z) in floors } shouldBe true
        }
    }

    test("a cross street rounds the entire outside of the five-wide turn on a dry four-block ledge") {
        val slope = ground { x, z ->
            if (x in -2..2 && z in 9..10 && (abs(x) == 2 || z == 10)) 68 else 64 + (z - 12).coerceIn(0, 6)
        }
        val plan = first(surface = slope)
        val draft = build(plan, slope)
        val turn = draft.route[9]
        abs(turn.x) shouldBe 1
        val outer = -turn.x
        val journal = measuredGrading(draft, slope)
        val cells = journal.blocks.associateBy { it.position }
        for ((i, d) in listOf(2 to 9, 2 to 10, 1 to 10, 0 to 10)) {
            val p = CivPosition(i * outer, 64, d)
            cells[p]?.after shouldBe "minecraft:andesite"
            (p in journal.platformEdgeCells.orEmpty()) shouldBe true
            for (y in 64..68)
                CivsStreetGrading.valid(draft.building, draft.route, cells.getValue(p.copy(y = y))) shouldBe true
        }
        val reserved = build(plan, slope, setOf(civsTerrainKey(2 * outer, 10)))
        reserved.columns.none { it.x == 2 * outer && it.z == 10 } shouldBe true
    }

    test("the far hillside meets both sides of a three-wide rising street without adding curbs or more reads") {
        val terrain = ground { x, z -> if (abs(x) in 29..49 && z in 2..14) 69 else 64 }
        for (dir in listOf(-1, 1)) {
            val route = (0..8).map { CivPosition(0, 65, it) } +
                (1..48).map { CivPosition(it * dir, 65 + (it - 36).coerceIn(0, 5), 8) }
            val building = templates.getValue(builder).first.copy(entrance = route.last(),
                bounds = CivBox(CivPosition(-6, 65, 16), CivPosition(6, 75, 25)))
            val lanes = CivsAutonomousTerraform.roadProfile(route)
            fun sample(limit: Long, lock: Long? = null, axis: Long? = null): CivTerraformDraft {
                val columns = lanes.mapValuesTo(linkedMapOf()) { (_, p) ->
                    val ground = requireNotNull(terrain.at(p.x, p.z)).groundY
                    CivTerraformColumn(p.x, p.z, p.y, p.y, ground, supportY = minOf(p.y, ground))
                }
                val reads = CivsStreetGrading.append(town, route, terrain, columns, emptyMap(), limit,
                    reservedAxis = { it == axis }) { p, _ ->
                    civsTerrainKey(p.x, p.z) == lock
                }
                (reads <= minOf(640L, limit)) shouldBe true
                return CivTerraformDraft(building, columns.values.toList(), route, 69)
            }
            val draft = sample(4096)
            val journal = measuredGrading(draft, terrain)
            val byPos = journal.blocks.associateBy { it.position }
            for (p in journal.platformEdgeCells.orEmpty()) {
                val cell = byPos.getValue(p)
                CivsStreetGrading.valid(building, route, cell) shouldBe true
                if (abs(p.x) > 24) {
                    (cell.after == CivsEntrancePath.GRASS || cell.after == "minecraft:air") shouldBe true
                    CivsStreetGrading.valid(building, route, cell.copy(after = "minecraft:andesite")) shouldBe false
                }
            }
            for (x in 34..39) for (sign in listOf(-1, 1)) {
                val y = route[x + 8].y - 1
                val verge = CivPosition(x * dir, y + 1, 8 + sign * 2)
                byPos[verge]?.after shouldBe CivsEntrancePath.GRASS
                byPos[verge.copy(y = 69)]?.after shouldBe "minecraft:air"
            }
            val guarded = sample(640, axis = civsTerrainKey(dir * 36, 10)).columns
            guarded.none { abs(it.x - dir * 36) <= 1 && it.z >= 10 } shouldBe true
            guarded.any { it.x == dir * 36 && it.z == 6 && it.streetEdge != null } shouldBe true
            guarded.any { it.x == dir * 34 && it.z == 10 && it.streetEdge != null } shouldBe true
            sample(0).columns.none { it.streetEdge != null } shouldBe true
            sample(640, civsTerrainKey(dir * 36, 10)).columns.none { it.x == dir * 36 && it.z >= 10 } shouldBe true
        }
    }

    test("a descending cross street tapers snowy banks through the last turn without widening its stairs") {
        val surface = ground { x, z -> if (abs(x) in 9..19 && z in 1..8) 66 else 64 }
        for (dir in listOf(-1, 1)) {
            val route = (0..8).map { CivPosition(0, 65, it) } +
                (1..13).map { CivPosition(dir * it, (73 - it).coerceIn(62, 65), 8) } +
                (9..10).map { CivPosition(dir * 13, 62, it) }
            val site = templates.getValue(builder).first.copy(entrance = route.last(),
                bounds = CivBox(CivPosition(-18, 60, 11), CivPosition(18, 72, 22)))
            val lanes = CivsAutonomousTerraform.roadProfile(route)
            fun capture(remaining: Long, lock: Long? = null): CivTerraformDraft {
                val columns = lanes.mapValuesTo(linkedMapOf()) { (_, p) ->
                    CivTerraformColumn(p.x, p.z, p.y, p.y, surface.at(p.x, p.z)!!.groundY)
                }
                val reads = CivsStreetGrading.append(town, route, surface, columns, emptyMap(), remaining) { p, _ ->
                    civsTerrainKey(p.x, p.z) == lock || p.z >= 11
                }
                (reads <= minOf(remaining, 640L)) shouldBe true
                return CivTerraformDraft(site, columns.values.toList(), route, 61)
            }
            val draft = capture(4096)
            val added = draft.columns.filter { it.streetEdge != null }
            val cells = buildMap {
                for (c in draft.columns) for (y in c.supportY..maxOf(c.groundY, c.surfaceY) + 2) {
                    val p = CivPosition(c.x, y, c.z)
                    val data = when {
                        y <= c.surfaceY -> "minecraft:dirt"
                        y == c.surfaceY + 1 && c.streetEdge != null -> "minecraft:snow[layers=1]"
                        else -> "minecraft:air"
                    }
                    put(p, CivTerraformCell(p, data, true, y <= c.surfaceY, y > c.surfaceY))
                }
            }
            val journal = CivsAutonomousTerraform.materialize(draft, cells)
            val edits = journal.blocks.associateBy { it.position }
            for (p in journal.platformEdgeCells.orEmpty()) CivsStreetGrading.valid(site, route, edits.getValue(p)) shouldBe true
            for (u in 2..6) {
                val shoulder = CivPosition(dir * 11, 61 + u - 2, 8 - u)
                val corner = CivPosition(dir * (13 + u), 61 + u - 2, 8)
                for (p in listOf(shoulder, corner)) {
                    edits[p]?.after shouldBe CivsEntrancePath.GRASS
                    edits[p.copy(y = 67)]?.after shouldBe "minecraft:air"
                    CivsStreetGrading.valid(site, route, edits.getValue(p).copy(after = "minecraft:andesite")) shouldBe false
                }
            }
            added.none { civsTerrainKey(it.x, it.z) in lanes } shouldBe true
            val toe = CivPosition(dir * 11, 67, 6)
            val denied = cells + (toe to cells.getValue(toe).copy(safe = false))
            CivsAutonomousTerraform.materialize(draft, denied).blocks.none { it.position.x == toe.x && it.position.z <= toe.z } shouldBe true
            capture(640, civsTerrainKey(dir * 15, 8)).columns.none { dir * it.x >= 15 && it.z == 8 } shouldBe true
            val tight = capture(30).columns.filter { it.streetEdge != null }
            tight.isNotEmpty() shouldBe true
            tight.all { abs(it.x) <= 2 && it.streetEdge?.surface == "minecraft:andesite" } shouldBe true
        }
    }

    test("a bank may meet only the exact floor of the unbuilt garden beyond a shared stair") {
        val branch = (0..8).map { CivPosition(0, 65, it) } + (1..13).map { CivPosition(it, (73 - it).coerceIn(62, 65), 8) }
        val doorstep = branch + listOf(CivPosition(13, 62, 9), CivPosition(13, 62, 10))
        val garden = CivsHallGarden.template.copy(entrance = CivPosition(18, 65, 8))
        val arm = branch + (14..18).map { CivPosition(it, maxOf(62, it + 47), 8) }
        fun cuts(points: List<CivPosition>, owner: Settlement = town, other: List<CivPosition> = emptyList()): List<CivPosition> {
            val plan = CivSettlementPlan(1, 1, 56, listOf(CivSettlementPlot(garden, garden.bounds)),
                mapOf(garden.id.toString() to points, "other" to other), emptyList(), emptyList())
            return CivsStreetGrading.gardenContinuation(owner.copy(autonomy = owner.autonomy!!.copy(plan = plan)), doorstep)
        }
        val floors = arm.takeLast(4).map { it.copy(y = it.y - 1) }
        cuts(arm) shouldBe floors
        cuts(arm, other = listOf(arm.last())) shouldBe floors.dropLast(1)
        cuts(arm.dropLast(2) + arm.last().copy(y = 64)) shouldBe floors.take(2)
        cuts(arm, town.copy(buildings = town.buildings + garden)) shouldBe emptyList()
        cuts(arm.drop(1)) shouldBe emptyList()
    }

    test("a queued avenue gets two supported stone walks and grass banks only at first construction") {
        val plan = first()
        val rough = ground { x, z -> if (z in 5..10 && abs(x) in 2..6) 64 + 5 * x.compareTo(0) else 64 }
        val draft = build(plan, rough)
        val edges = draft.columns.filter { it.streetEdge != null }
        (edges.sumOf { maxOf(it.groundY, it.surfaceY) - it.supportY + 3 } in 1..640) shouldBe true
        edges.none { it.z > draft.building.entrance.z } shouldBe true
        fun captured(column: CivTerraformColumn, y: Int): CivTerraformCell {
            val floor = requireNotNull(rough.at(column.x, column.z)).groundY
            return CivTerraformCell(CivPosition(column.x, y, column.z),
                if (y <= floor) "minecraft:dirt" else "minecraft:air", true, y <= floor, y > floor)
        }
        val cells = draft.columns.flatMap { c ->
            (c.supportY..maxOf(c.surfaceY, c.groundY) + 2).map { y -> captured(c, y) }
        }.associateBy { it.position }
        fun finish(input: Map<CivPosition, CivTerraformCell>) = CivsAutonomousTerraform.materialize(draft, input)
            .blocks.associate { it.position to it.after }
        val after = finish(cells)
        val journal = CivsAutonomousTerraform.materialize(draft, cells)
        val signed = requireNotNull(journal.platformEdgeCells)
        for (block in journal.blocks) if (block.position in signed) {
            CivsAutonomousTerraform.validPlatformEdgeCell(draft.building, block, false, route = draft.route) shouldBe true
        }
        val sidewalk = journal.blocks.single { it.position == CivPosition(2, 64, 7) }
        (sidewalk.position in signed) shouldBe true
        val built = draft.building.copy(phase = BuildingPhase.ACTIVE)
        val completed = town.copy(buildings = town.buildings + built)
        val receipt = CivPlacementPlan(built.id, town.id, town.worldId, built, emptyList(), "a".repeat(64), journal)
        val footprints = CivAutonomousAccess.from(completed, listOf(receipt)).roadColumns(completed)
        (civsTerrainKey(2, 7) in footprints) shouldBe true
        (civsTerrainKey(3, 7) in footprints) shouldBe false
        val old = receipt.copy(terrain = journal.copy(platformEdgeCells = null))
        (civsTerrainKey(2, 7) in CivAutonomousAccess.from(completed, listOf(old)).roadColumns(completed)) shouldBe false
        CivsStreetGrading.valid(draft.building, draft.route.drop(9), sidewalk) shouldBe false
        CivsStreetGrading.valid(draft.building, draft.route, sidewalk.copy(position = CivPosition(2, 65, 7))) shouldBe false
        CivsStreetGrading.valid(draft.building, draft.route, sidewalk.copy(before = "minecraft:glass")) shouldBe false
        for (x in -1..1) after[CivPosition(x, 64, 7)] shouldBe "minecraft:dirt_path"
        for (sign in listOf(-1, 1)) {
            after[CivPosition(2 * sign, 64, 7)] shouldBe "minecraft:andesite"
            for (i in 3..6)
                after[CivPosition(i * sign, 64 + (i - 2) * sign, 7)] shouldBe "minecraft:grass_block[snowy=false]"
        }
        val blocked = CivPosition(-2, 62, 7)
        val denied = finish(cells + (blocked to cells.getValue(blocked).copy(safe = false)))
        denied.keys.none { it.x <= -2 && it.z == 7 } shouldBe true
        denied[CivPosition(2, 64, 7)] shouldBe "minecraft:andesite"
        val protected = build(plan, rough, setOf(civsTerrainKey(-2, 7)))
        protected.columns.none { it.x <= -2 && it.z == 7 && it.streetEdge != null } shouldBe true
        val legacy = CivsAutonomousTerraform.draft(town, CivTerraformOption(draft.building, 0), rough,
            reservedRoute = draft.route)
        legacy.columns.none { it.streetEdge != null } shouldBe true
    }
})
