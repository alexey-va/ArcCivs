package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import ru.arc.civs.BuildingType.BUILDER_HUT
import ru.arc.civs.BuildingType.DECORATION
import ru.arc.civs.BuildingType.FARM
import ru.arc.civs.BuildingType.FORESTER
import ru.arc.civs.BuildingType.QUARRY
import ru.arc.civs.BuildingType.TOWN_HALL

class CivsFoundingQuarryTest : FunSpec({
    test("a protected wall waits for the founding quarry without evicting the garden") { verifyQuarry(false) }
    test("a second road crosses only the open passage of the unpaid gate") { verifyQuarry(true) }

    test("the previous forester may keep an approved road through an unbuilt deferred gate") {
        verifyQuarry(true, target = FORESTER)
    }

    test("relocating the first unpaid farm preserves the adopted gate, garden and paid approaches") {
        verifyQuarry(false, target = FARM)
    }

    test("a blocked exit lets the first forester relocate before any walls are built") {
        verifyQuarry(false, target = FORESTER, obstacle = Obstacle.GATE)
    }

    test("closing a farm gate leaves the three paid approaches intact and opens another exit") {
        verifyQuarry(false, target = FARM, obstacle = Obstacle.GATE)
    }

    test("a blocked farm entrance does not discard an otherwise usable gate for the next parcel") {
        verifyQuarry(false, target = FARM, obstacle = Obstacle.ENTRANCE)
    }

    test("a blocked farm entrance and a blocked gate can be relocated together") {
        verifyQuarry(false, target = FARM, obstacle = Obstacle.BOTH)
    }

    test("a closed exit still allows late candidates within the original survey budget") {
        verifyQuarry(false, target = FARM, obstacle = Obstacle.LATE)
    }

    test("a missing founding control or an incomplete survey still blocks the deferred parcel") {
        shouldThrow<CivsRejection> { verifyQuarry(true, control = false) }
        shouldThrow<CivsRejection> { verifyQuarry(false, complete = false) }
    }
})

private enum class Obstacle { GATE, ENTRANCE, BOTH, LATE }

// The gate crosses the paid forester street. Widening the ring moves the gate into that same road.
private fun verifyQuarry(postConflict: Boolean, control: Boolean = true, complete: Boolean = true,
    target: BuildingType = QUARRY, obstacle: Obstacle? = null) {
    fun point(x: Int, z: Int, y: Int = 65) = CivPosition(x, y, z)
    fun box(x: Int, z: Int, u: Int, v: Int) = CivBox(point(x, z, 64), point(u, v, 64))
    val dimensions = mapOf(TOWN_HALL to box(-17, -29, 12, -1), BUILDER_HUT to box(-11, -15, 8, -1),
        DECORATION to box(-6, -11, 3, -1), FORESTER to box(-9, -21, 6, -1), QUARRY to box(-6, -23, 14, -1),
        FARM to box(-7, -13, 7, -1))
    val templates = dimensions.mapValues { (type, shape) ->
        val building = CivBuilding(UUID(383, type.ordinal.toLong()), type, 1, point(0, 0, 0), 0,
            if (type == DECORATION) CivsParks.SMALL_PARK else "civs/v2/nordic/fixture-$type/level1",
            CivBox(shape.min.copy(y = -1), shape.max.copy(y = 16)), point(0, 0, 1), BuildingPhase.SITE,
            control = if (type == QUARRY) point(0, -2, 1) else null)
        building to building.copy(level = type.maxLevel)
    }
    fun placed(type: BuildingType, x: Int, z: Int, rotation: Int) =
        CivsSettlementPlans.at(templates.getValue(type).first, point(x, z, 64), rotation)
    val hall = placed(TOWN_HALL, 0, 0, 0).copy(control = if (control) point(0, -2) else null)
    val hut = placed(BUILDER_HUT, -20, 13, 180)
    val park = placed(DECORATION, 6, 13, 180)
    val forester = placed(FORESTER, 62, -25, 90)
    val plots = listOf(hall, hut, park, forester).map { CivSettlementPlot(it, it.bounds) }
    val common = (0..13).map { point(0, it) }
    val roads = mapOf(hut.id to common + (1..20).map { point(-it, 13) },
        forester.id to common.take(6) + (1..3).map { point(it, 5) } + (4 downTo 3).map { point(3, it) } +
            (4..17).map { point(it, 3) } + (2 downTo -25).map { point(17, it) } + (18..62).map { point(it, -25) })
    val z = if (postConflict) 5 else 3
    val walls = listOf(box(-21, -32, -4, -32), box(-3, -32, 16, -32), box(-21, -31, -21, -8), box(-21, -7, -21, 10),
        box(-31, 10, -22, 10), box(-31, 11, -31, 30), box(-30, 30, 14, 30), box(14, 10, 14, 29),
        box(8, 10, 13, 10), box(8, z + 3, 8, 9), box(8, z - 3, 15, z - 3), box(16, -31, 16, z - 3))
    val routes = (roads + (park.id to common + (1..6).map { point(it, 13) })).mapKeys { it.key.toString() }
    val prior = CivSettlementPlan(1, 1, 40, plots, routes, walls, listOf(box(6, z - 2, 10, z + 2)), listOf(1),
        CivDeferredPerimeter("infrastructure", forester.id, forester.anchor))
    val city = settlementPlanCity().copy(style = "nordic", inventory = CivInventory(CivStorageMode.PHYSICAL),
        buildings = listOf(hall, hut.copy(phase = BuildingPhase.ACTIVE), forester.copy(phase = BuildingPhase.ACTIVE)),
        autonomy = CivAutonomy(layoutHalfWidth = 40, plan = prior), constructionQueue = emptyList())
    val flat = settlementPlanSurface(city)
    val columns = flat.columns.toMutableMap()
    fun pave(town: Settlement, route: List<CivPosition>) {
        for (p in route) for (x in p.x - 1..p.x + 1) for (z in p.z - 1..p.z + 1)
            if (town.buildings.none { CivsAutonomousGeometry.horizontalContains(it.bounds, point(x, z)) })
                columns[civsTerrainKey(x, z)] = CivTerrainSurfaceColumn(64, true, dirtPath = true)
    }
    if (obstacle != null && target == FARM) {
        // The forester and quarry already share the only way out of the ring.
        val saw = placed(FORESTER, 60, 3, 90)
        val pit = placed(QUARRY, 60, -24, 90)
        val farm = placed(FARM, 60, 36, 90)
        val existing = listOf(hall, hut, saw, pit)
        val trunk = common.take(4) + (1..50).map { point(it, 3) }
        fun branch(row: Int, turn: IntProgression) = trunk + turn.map { point(50, it) } + (51..60).map { point(it, row) }
        val paid = mapOf(hut.id to roads.getValue(hut.id), saw.id to branch(3, IntRange.EMPTY),
            pit.id to branch(-24, 2 downTo -24))
        val planned = (existing + farm).map { CivSettlementPlot(it, it.bounds) }
        val plan = prior.copy(plots = planned, deferredPerimeter = null,
            routes = (paid + (farm.id to branch(36, 4..36))).mapKeys { it.key.toString() })
        val town = city.copy(buildings = existing.map { it.copy(phase = BuildingPhase.ACTIVE) },
            autonomy = requireNotNull(city.autonomy).copy(plan = plan))
        CivsSettlementPlans.validate(town, plan)
        CivsRules.validate(town)
        CivsAutonomy.nextGoal(town)?.type shouldBe FARM
        paid.values.forEach { pave(town, it) }
        // No empty 15 × 13 parcel inside. Keep the paid paths and the southern exit clear.
        for (x in -35..35 step 10) for (row in -33..37 step 10) {
            val key = civsTerrainKey(x, row)
            if (columns[key]?.dirtPath != true) columns[key] = CivTerrainSurfaceColumn(64, false)
        }
        if (obstacle == Obstacle.ENTRANCE || obstacle == Obstacle.BOTH) columns[civsTerrainKey(0, 48)] = CivTerrainSurfaceColumn(64, false)
        val surveyed = flat.copy(columns = columns)
        val access = CivAutonomousAccess(paid).withSurveyedHallApron(town, surveyed)
        verifyRetries(town, templates, surveyed, access, planned.last(), emptyList(), obstacle)
        return
    }
    if (target == FORESTER) {
        // This approach predates the future gate posts. No wall or gate has been accepted yet.
        val intent = if (obstacle != null) {
            for (row in z - 2..z + 2) columns[civsTerrainKey(8, row)] = CivTerrainSurfaceColumn(64, false)
            prior.copy(deferredPerimeter = null, plots = plots.filterNot { it.isGarden() }, routes = routes - park.id.toString())
        } else prior
        val before = city.copy(buildings = city.buildings.filterNot { it.id == forester.id },
            autonomy = requireNotNull(city.autonomy).copy(plan = intent))
        val paid = CivAutonomousAccess(roads - forester.id)
        pave(before, roads.getValue(hut.id))
        val posts = CivsSettlementLayout.gateConnectionObstacles(CivsSettlementLayout.frame(before))
        val pending = checkNotNull(CivsSettlementPlans.next(before, FORESTER))
        verifyRetries(before, templates, flat.copy(columns = columns), paid, pending, posts, obstacle)
        return
    }
    roads.values.forEach { pave(city, it) }
    // The existing paid approach conflicts with future posts, or a distant unpaid wall sits on protected ground.
    if (!postConflict) columns[civsTerrainKey(-21, -25)] = CivTerrainSurfaceColumn(64, false)
    if (!complete) columns.remove(civsTerrainKey(-96, -96))
    val surface = flat.copy(columns = columns.toMap())
    roads.values.map { it.size } shouldBe listOf(34, 98)
    val access = CivAutonomousAccess(roads).withSurveyedHallApron(city, surface)
    val profile = CivsSettlementGrowth.profile(city)
    profile shouldBe listOf(TOWN_HALL, BUILDER_HUT, FORESTER, QUARRY)
    CivsAutonomy.nextGoal(city)?.type shouldBe QUARRY
    val grown = CivsSettlementPlans.prepareDevelopmentGrowth(city, templates - DECORATION, surface, access, profile, null, emptyList())
    val adopted = city.copy(autonomy = requireNotNull(city.autonomy).copy(plan = grown))
    val quarry = checkNotNull(CivsSettlementPlans.next(adopted, QUARRY))
    val site = quarry.building
    val road = grown.routes.getValue(site.id.toString())
    grown shouldBe prior.copy(revision = 2, plots = plots + quarry, routes = routes + (site.id.toString() to road),
        deferredPerimeter = CivDeferredPerimeter("infrastructure", site.id, site.anchor))
    CivsSettlementPlans.validate(adopted, grown)
    road.first() shouldBe hall.entrance
    road.last() shouldBe site.entrance
    val frame = CivsSettlementLayout.frame(adopted)
    val forbidden = frame.wallObstacles + CivsSettlementLayout.gateConnectionObstacles(frame) + plots.map { it.envelope }
    road.none { p -> forbidden.any { CivsAutonomousGeometry.horizontalContains(it, p) } } shouldBe true
    road.all { surface.at(it.x, it.z)?.natural == true } shouldBe true
    if (postConflict) verifyRetries(adopted, templates, surface, access, quarry, forbidden)
    if (target == FARM) {
        // After the quarry and hall open, the former wall obstruction is gone. Prove an ordinary ring.
        val active = adopted.copy(buildings = (city.buildings + site).map { it.copy(phase = BuildingPhase.ACTIVE) })
        val paid = access.copy(routes = roads + (site.id to road))
        columns[civsTerrainKey(-21, -25)] = flat.columns.getValue(civsTerrainKey(-21, -25))
        pave(active, road)
        val surveyed = flat.copy(columns = columns)
        val plan = CivsSettlementPlans.prepareDevelopmentGrowth(active, templates - DECORATION, surveyed, paid,
            CivsSettlementGrowth.profile(active), null, emptyList())
        plan.deferredPerimeter shouldBe null
        plan.gates shouldBe grown.gates
        plan.plots.single { it.isGarden() }.building shouldBe park
        val town = active.copy(autonomy = requireNotNull(active.autonomy).copy(plan = plan))
        val farm = checkNotNull(CivsSettlementPlans.next(town, FARM))
        verifyRetries(town, templates, surveyed, paid, farm, forbidden + quarry.envelope)
    }
}

private fun verifyRetries(city: Settlement, templates: Map<BuildingType, Pair<CivBuilding, CivBuilding>>,
    surface: CivTerrainSurface, access: CivAutonomousAccess, plot: CivSettlementPlot, forbidden: List<CivBox>,
    obstacle: Obstacle? = null) {
    val plan = requireNotNull(CivsSettlementPlans.current(city))
    val site = plot.building
    val road = plan.routes.getValue(site.id.toString())
    val world = mockk<CivsWorld>()
    val catalog = mockk<CivsBlueprints>()
    val blueprint = CivBlueprint(site.copy(phase = BuildingPhase.CONSTRUCTING), city.worldId, mockk(),
        emptyList(), emptyList(), byteArrayOf())
    every { catalog.autonomousSource(any(), any()) } answers { templates.getValue(arg<BuildingType>(1)).first.schematicId }
    every { catalog.autonomousAlternatives(any(), any()) } returns emptyList()
    every { catalog.maximumLevel(any()) } answers { firstArg<CivBuilding>().type.maxLevel }
    every { catalog.prepareEntry(any(), any(), any(), any(), any(), any()) } answers {
        val source = templates.values.first { it.first.schematicId == firstArg<String>() }.first
        val placed = CivsSettlementPlans.at(source, arg(3), arg(5), arg(1))
        CompletableFuture.completedFuture(blueprint.copy(building = placed.copy(phase = BuildingPhase.CONSTRUCTING)))
    }
    every { catalog.prepareUpgrade(any(), any(), any()) } answers {
        CompletableFuture.completedFuture(blueprint.copy(building = firstArg<CivBuilding>().copy(level = arg(1))))
    }
    every { world.autonomousHeightField(any(), any(), any(), any(), markWaterTop = any()) } returns
        CompletableFuture.completedFuture(surface)
    every { world.autonomousRoute(any(), any(), any(), any(), any(), any()) } returns CompletableFuture.completedFuture(Unit)
    every { world.captureAutonomousSite(any(), any(), any(), any(), any(), any()) } returns
        CompletableFuture.completedFuture(mockk<CivPlacementPlan>())
    val paid = access.roadColumns(city)
    var rejectOnce = false
    var checkObstruction = obstacle == null
    every { world.captureTerraform(any(), any(), any(), any()) } answers {
        val draft = arg<CivTerraformDraft>(1)
        draft.columns.none { !it.preserve && civsTerrainKey(it.x, it.z) in paid } shouldBe true
        val blocked = if (checkObstruction && obstacle != null && obstacle != Obstacle.ENTRANCE)
            draft.columns.firstOrNull { it.x == 8 && it.z in 2..4 && it.retainsClearance } else null
        if (blocked != null) {
            val hit = shouldThrow<CivsRejection> {
                blocked.checkRetainedClearance(CivTerraformCell(CivPosition(8, 65, blocked.z),
                    "minecraft:stone", safe = false, solid = true, passable = false))
            }
            CompletableFuture.failedFuture(hit)
        } else if (checkObstruction && obstacle == Obstacle.LATE &&
            (draft.building.bounds.min.x < 24 || draft.building.bounds.min.z < 24))
            CompletableFuture.failedFuture(CivsRejection("autonomy-terrain"))
        else if (checkObstruction && obstacle != Obstacle.GATE && site.type == FARM && draft.building.anchor.x == site.anchor.x &&
            draft.building.anchor.z == site.anchor.z)
            // Exclude every height of the old farm while leaving the gate usable.
            CompletableFuture.failedFuture(CivsRejection("autonomy-terrain"))
        else if (rejectOnce) {
            rejectOnce = false
            CompletableFuture.failedFuture(CivsRejection("autonomy-no-path"))
        } else CompletableFuture.completedFuture(CivTerraformPlan(draft.building.bounds, emptyList(), draft.route, draft.groundY, 0, 0))
    }
    CivsAutonomousPlacement(catalog, world, Executor(Runnable::run),
        loadAccess = { CompletableFuture.completedFuture(access) }).use { planner ->
        if (obstacle != null) {
            if (site.type == FARM) {
                planner.reserved(city, plot).join().terrain?.route shouldBe road
                checkObstruction = true
            }
            val refusal = runCatching { planner.reserved(city, plot).join() }.exceptionOrNull()?.let(CivsDiagnostics::rejection)
            refusal?.reason shouldBe "autonomy-no-site"
            val design = planner.search(city, site.type, 1, site.id, captureVolume = true, initialPlan = plan).join()
            val route = requireNotNull(design.terrain).route
            val next = planner.plan(city, design).join()
            if (obstacle == Obstacle.ENTRANCE) {
                next.gates shouldBe plan.gates
                next.walls shouldBe plan.walls
                route.any { it.x == 8 && it.z in 2..4 } shouldBe true
            } else {
                route.none { it.x == 8 && it.z in 2..4 } shouldBe true
                next.gates.any { gate ->
                    gate !in plan.gates && route.any { CivsAutonomousGeometry.horizontalContains(gate, it) }
                } shouldBe true
            }
            access.routes.forEach { (id, paidRoute) -> next.routes[id.toString()] shouldBe paidRoute }
            val current = city.copy(autonomy = requireNotNull(city.autonomy).copy(plan = next))
            val replacement = next.plots.single { it.building.id == site.id }
            planner.reserved(current, replacement).join().terrain?.route shouldBe route
            return
        }
        if (site.type == FARM) {
            val gate = plan.gates.single()
            road.any { CivsAutonomousGeometry.horizontalContains(gate, it) } shouldBe true
            val refusal = runCatching { planner.reserved(city, plot).join() }.exceptionOrNull()?.let(CivsDiagnostics::rejection)
            refusal?.reason shouldBe "autonomy-no-site"
            refusal?.values?.get("autonomy-terrain") shouldBe "1"
            val design = planner.search(city, FARM, 1, site.id, captureVolume = true, initialPlan = plan).join()
            val route = requireNotNull(design.terrain).route
            route.first() shouldBe city.buildings.first { it.type == TOWN_HALL }.entrance
            route.last() shouldBe design.blueprint.building.entrance
            route.any { CivsAutonomousGeometry.horizontalContains(gate, it) } shouldBe true
            route.none { p -> forbidden.any { CivsAutonomousGeometry.horizontalContains(it, p) } } shouldBe true
            val next = planner.plan(city, design).join()
            val replacement = next.plots.single { it.building.id == site.id }
            replacement.building shouldBe design.blueprint.building.copy(phase = BuildingPhase.SITE)
            next shouldBe plan.copy(revision = plan.revision + 1, plots = plan.plots.map { if (it == plot) replacement else it },
                routes = plan.routes + (site.id.toString() to route))
            val current = city.copy(autonomy = requireNotNull(city.autonomy).copy(plan = next))
            planner.reserved(current, replacement).join().terrain?.route shouldBe route
            return
        }
        planner.reserved(city, plot).join().terrain?.route shouldBe road
        if (site.type == FORESTER) {
            road.any { p -> forbidden.any { CivsAutonomousGeometry.horizontalContains(it, p) } } shouldBe true
            return
        }
        val queued = city.copy(buildings = city.buildings + site, constructionQueue = listOf(site.id))
        planner.prepareExisting(queued, blueprint).join().terrain?.route shouldBe road
        rejectOnce = true
        val retry = requireNotNull(planner.prepareExisting(queued, blueprint).join().terrain).route
        fun checkRoute(route: List<CivPosition>) {
            route.isNotEmpty() shouldBe true
            route.filter { p -> forbidden.any { CivsAutonomousGeometry.horizontalContains(it, p) } } shouldBe emptyList()
        }
        checkRoute(retry)
        // The pending gate can predate the recovery or become deferred by this same attempt.
        for (intent in listOf(plan, plan.copy(deferredPerimeter = null))) {
            val before = city.copy(autonomy = requireNotNull(city.autonomy).copy(plan = intent))
            val recovered = planner.search(before, QUARRY, 1, site.id, captureVolume = true, initialPlan = intent).join()
            val replacement = planner.plan(before, recovered).join()
            (replacement.routes - site.id.toString()) shouldBe (plan.routes - site.id.toString())
            replacement.deferredPerimeter?.plotId shouldBe site.id
            checkRoute(replacement.routes.getValue(site.id.toString()))
        }
    }
}
