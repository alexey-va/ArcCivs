package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Bukkit
import org.bukkit.Material
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor

class CivsRoadCurbTest : FunSpec({
    test("a signed outside sidewalk gives the crossing one complete paid job") {
        withCurb { finishCrossing() }
    }

    test("a signed straight noticeboard exit opens as one paid row and never touches the barrel base") {
        withCurb(board = true) { requireBoardEntrance(); finishCrossing() }
        withCurb(board = true) { setLane(1, Material.DIRT_PATH); finishCrossing() }
        withCurb(board = true) { rejectUnprovedCrossing() }
    }

    test("the straight board job preserves all legacy STREET pages even when the repair is elsewhere") {
        withCurb(board = true, prepared = true) { checkStreetPages() }
    }

    test("a finished middle lane is checked and never charged twice") {
        withCurb {
            setLane(1, Material.DIRT_PATH)
            finishCrossing()
        }
    }

    test("one remaining wing has the whole row as its witness") {
        withCurb {
            setLane(0, Material.DIRT_PATH)
            setLane(1, Material.DIRT_PATH)
            finishCrossing()
        }
    }

    test("a receipt cannot omit a closed lane or rely on a finished lane without support") {
        withCurb(prepared = true) { checkEveryLane() }
    }

    test("the restored four-row crest next door still permits exactly this crossing") {
        withCurb(graded = true) { finishCrossing() }
    }

    test("a spare worker can pay while an unrelated waiting order keeps its entire stone budget") {
        withCurb(graded = true) { repairWhileWaiting() }
    }

    test("the active through street can have its own earlier prepared caps") {
        withCurb(graded = true, prepared = true) { repairWhileWaiting() }
    }

    test("the paid crossing opens before the next plot even when the ordinary cursor never runs") {
        withCurb(graded = true) { continuousGrowth() }
    }

    test("an observer alone cannot hold a plot for an unaffordable crossing") {
        withCurb { observeUnfundedCrossing() }
    }

    test("a scout cannot reassign an idle worker when one stone cannot pay for the crossing") {
        withCurb { unfundedIdleCrossing() }
    }

    test("an unaffordable crossing yields to development on every turn") {
        withCurb { admitDevelopment() }
    }

    test("an ordinary repair can pass an unaffordable crossing without starting construction") {
        withCurb { repairCheaperColumn() }
    }

    test("a missing or foreign capture cannot release isolated paid work") {
        withCurb { rejectUnprovedCrossing() }
    }

    test("one denied, unsupported or foreign lane vetoes the whole crossing") {
        withCurb { rejectBlockedCrossing() }
    }
})

private fun withCurb(graded: Boolean = false, prepared: Boolean = false, board: Boolean = false, check: RoadCurb.() -> Unit) {
    failOnUnsupportedMockBukkitOperation {
        MockBukkitTestRuntime.open().use { paper ->
            RoadCurb(paper, graded, prepared, board).use { it.check() }
        }
    }
}

private class RoadCurb(private val paper: MockBukkitTestRuntime, graded: Boolean, prepared: Boolean, private val board: Boolean) : AutoCloseable {
    private val plugin = paper.createSimplePlugin("RoadCurb")
    private val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
    private val world = CivsWorksiteWorldFixture("curb", ground = Material.DIRT, collisionForData = { data ->
        if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
            roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
    }).also(paper.server::addWorld)
    private val floors = if (board) (-1..1).map { CivPosition(it, 64, 10) } else (7..9).map { CivPosition(2, 64, it) }
    private val city: Settlement
    private val plans: List<CivPlacementPlan>
    private val native: CivsWorld
    private val network: CivRoadUpkeepNetwork
    private var tick = 0

    init {
        for (x in -2..1) for (z in -1..1) world.loadChunk(x, z)
        val (town, plan) = groundStreet(0, world.uid)

        // The first street turned left and paved the outside of its bend.
        // The second turned right, across three of those four sidewalk blocks.
        fun street(source: CivBuilding, side: Int): CivPlacementPlan {
            if (board && side == 1) {
                val route = (0..10).map { CivPosition(0, 65, it) }
                val sign = source.copy(type = BuildingType.PLAN_BOARD, level = 1, anchor = CivPosition(0, 64, 10), rotation = 180,
                    bounds = CivBox(CivPosition(-5, 64, 11), CivPosition(5, 71, 13)), entrance = route.last(),
                    control = CivPosition(0, 65, 11), schematicId = CivsPlanBoardBlueprint.SCHEMATIC_ID)
                val bed = if (prepared) floors.map { CivPlanBlock(it, "minecraft:dirt", CivsStreetStairs.BED) } else emptyList()
                return plan.copy(id = sign.id, building = sign,
                    terrain = CivTerraformPlan(CivBox(CivPosition(-5, 62, -1), sign.bounds.max), bed, route, 64, 0, 0))
            }
            val flat = (0..8).map { CivPosition(0, 65, it) } + (1..15).map { CivPosition(it * side, 65, 8) }
            val route = if (graded && side == 1) flat.map { if (it.x in 3..6) it.copy(y = 66) else it } else flat
            val x = side * 19
            val building = source.copy(anchor = CivPosition(x, 64, 8), rotation = if (side == 1) 90 else 270,
                bounds = CivBox(CivPosition(x - 3, 64, 5), CivPosition(x + 3, 70, 11)), entrance = route.last())
            val caps = CivsAutonomousTerraform.roadProfile(route).values.filter { floor ->
                if (floor in floors) side == 1 && prepared else side == -1 || floor.x > 2
            }.map { CivPlanBlock(it, "minecraft:dirt", "minecraft:coarse_dirt") }
            val sidewalk = if (board) floors.map { CivPlanBlock(it, "minecraft:dirt", "minecraft:andesite") }
            else if (side == -1) (6..9).map {
                CivPlanBlock(CivPosition(2, 64, it), "minecraft:dirt", "minecraft:andesite")
            } else emptyList()
            val terrain = CivTerraformPlan(CivBox(CivPosition(-16, 60, -2), CivPosition(16, 70, 11)),
                caps + sidewalk, route, 64, 0, caps.size + sidewalk.size,
                platformEdgeCells = sidewalk.mapTo(hashSetOf()) { it.position })
            return plan.copy(id = building.id, building = building, terrain = terrain)
        }

        plans = listOf(street(town.buildings[1], -1), street(town.buildings[2], 1))
        val original = requireNotNull(plans.last().terrain).route
        val flat = original.map { it.copy(y = 65) }
        val overrides = if (graded) mapOf(plans.last().id.toString() to CivRoadRouteOverride(original, flat)) else null
        city = CivsRules.validate(town.copy(buildings = listOf(town.buildings.first()) + plans.map { it.building },
            roadRouteOverrides = overrides))

        for (x in -16..16) for (z in -1..11) world.getBlockAt(x, 64, z).type = Material.GRASS_BLOCK
        for (street in plans) {
            val route = requireNotNull(street.terrain).route.map { it.copy(y = 65) }
            for (p in CivsAutonomousTerraform.roadProfile(route).values) block(p).type = Material.DIRT_PATH
        }
        for (z in 6..9) world.getBlockAt(2, 64, z).type = Material.ANDESITE
        if (board) {
            for (floor in floors) block(floor).type = Material.ANDESITE
            for (x in listOf(-2, 2)) world.getBlockAt(x, 64, 10).type = Material.ANDESITE
            world.getBlockAt(0, 64, 11).type = Material.COARSE_DIRT
            world.getBlockAt(0, 65, 11).type = Material.BARREL
        }
        val access = CivAutonomousAccess.from(city, plans)
        check(floors.all { civsTerrainKey(it.x, it.z) in access.pavedWalks })
        native = CivsWorld(plugin, tasks, { 0L }) { listOf(city) }
        network = CivsRoadMaintenance.prepare(city, access)
    }

    private fun block(p: CivPosition) = world.getBlockAt(p.x, p.y, p.z)

    fun setLane(lane: Int, material: Material) {
        block(floors[lane]).type = material
    }

    private fun capture(roads: CivRoadUpkeepNetwork = network) = roads.jobs.filter { it.floor in floors }
        .mapNotNull { native.captureRoadUpkeep(city, city.workers.single(), it) }

    private fun transaction(id: Long, town: Settlement, work: CivWorldWork): CivInventoryTransaction {
        val after = CivsRoadMaintenance.complete(town, work, 3_000)
        val receipt = CivRoadUpkeepReceipt(town.workers.first(), town.stock, work, 3_000)
        return CivInventoryTransaction(UUID(415, id), town.id, town.revision, after, emptyList(),
            worldChanges = work.changes, upkeep = receipt).validated()
    }

    fun checkStreetPages() {
        val hall = city.buildings.first()
        val retained = plans.first().copy(id = hall.id, building = hall, terrain = null)
        val donor = plans.first()
        val beforeGrouping = donor.copy(terrain = requireNotNull(donor.terrain).copy(platformEdgeCells = null))
        val prior = listOf(retained, beforeGrouping, plans.last())
        val current = plans + retained
        val window = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95)
        for (w in listOf(window, window.copy(landings = true), window.copy(landings = true, sharedRoutes = true))) {
            val original = CivsPlatformEdge.source(city, hall, w, prior)
            original.lanes.containsAll(floors) shouldBe true
            val regrouped = CivsPlatformEdge.source(city, hall, w, current)
            regrouped.lanes shouldBe original.lanes
            regrouped.proof shouldBe original.proof
        }
        network.jobs.count { it.stairRow?.curb != null && it.floor in floors } shouldBe 1
        finishCrossing()
    }

    fun requireBoardEntrance() {
        val offer = requireNotNull(network.stairRows?.at(floors[1]))
        val sign = offer.source
        val route = requireNotNull(offer.route)
        CivsRoadCurb.crossing(offer) shouldBe true
        for (turn in listOf(0, 90, 270))
            CivsRoadCurb.crossing(offer.copy(source = sign.copy(rotation = turn))) shouldBe false
        for (p in listOf(CivPosition(1, 65, 9), CivPosition(0, 66, 10), CivPosition(0, 64, 10))) {
            CivsRoadCurb.crossing(offer.copy(source = sign.copy(entrance = p), route = route.dropLast(1) + p)) shouldBe false
        }
        val access = CivAutonomousAccess.from(city, plans)
        val witness = access.sharedRoadCaptures.getValue(sign.id)
        val targets = requireNotNull(offer.stairRow).lanes(offer)
        CivsRoadCurb.jobs(city, access, targets).size shouldBe 1
        for (bad in listOf(witness.copy(sameLevel = false), witness.copy(route = route.dropLast(1)))) {
            val altered = access.copy(sharedRoadCaptures = access.sharedRoadCaptures + (sign.id to bad))
            CivsRoadCurb.jobs(city, altered, targets) shouldBe emptyList()
        }
    }

    fun finishCrossing() {
        val planner = CivsRoadMaintenance(native) { tick }
        planner.publish(city, network)
        val unfinished = floors.filter { block(it).type == Material.ANDESITE }
        val builder = city.workers.single()
        val work = (1..64).firstNotNullOfOrNull {
            tick += 20
            val offered = planner.plan(city, builder)
            if (offered != null && offered.upkeep?.floor !in floors) planner.invalidate(builder.id)
            offered?.takeIf { it.upkeep?.floor in floors }
        }
        requireNotNull(work)
        work.changes shouldBe unfinished.map { CivPlanBlock(it, "minecraft:andesite", "minecraft:dirt_path") }
        work.inputs shouldBe mapOf("COBBLESTONE" to unfinished.size.toLong())
        native.roadUpkeepPending(city, work) shouldBe true

        val gson = Gson()
        val tx = transaction(1, city, work)
        val saved = gson.fromJson(gson.toJson(tx), CivInventoryTransaction::class.java).validated()
        val quoted = requireNotNull(saved.upkeep).work
        verifyCaptures(saved, plans)
        val changed = plans.first().copy(capturedSha256 = "b".repeat(64))
        shouldThrow<CompletionException> { verifyCaptures(saved, listOf(changed, plans.last())) }
        shouldThrow<CompletionException> { verifyCaptures(saved, listOf(plans.last())) }
        val outside = CivPlanBlock(CivPosition(2, 64, 6), "minecraft:andesite", "minecraft:dirt_path")
        shouldThrow<IllegalArgumentException> {
            CivsRoadMaintenance.complete(city, work.copy(changes = work.changes + outside), 3_000)
        }

        val reopened = CivsRoadMaintenance.prepare(city, plans)
        reopened.stairRows?.at(floors[1]) shouldBe quoted.upkeep
        native.validateRoadUpkeep(city, quoted)
        for ((p, _, target) in work.changes) {
            block(p).setBlockData(Bukkit.createBlockData(target), false)
            native.validateRoadUpkeep(city, quoted)
        }
        native.roadUpkeepPending(city, work) shouldBe false
        capture(reopened) shouldBe emptyList()
        block(outside.position).type shouldBe Material.ANDESITE
        if (board) {
            for (x in listOf(-2, 2)) world.getBlockAt(x, 64, 10).type shouldBe Material.ANDESITE
            world.getBlockAt(0, 64, 11).type shouldBe Material.COARSE_DIRT
            world.getBlockAt(0, 65, 11).type shouldBe Material.BARREL
            return
        }
        for (z in 7..9) {
            val lane = (1..3).map { CivPosition(it, 65, z) }
            (roadHalfStepWalk(world, lane) != null && roadHalfStepWalk(world, lane.reversed()) != null) shouldBe true
        }
    }

    private fun await(result: CompletableFuture<*>) {
        repeat(10) { if (!result.isDone) paper.performTicks(1) }
        check(result.isDone)
        result.join()
    }

    private fun verifyCaptures(tx: CivInventoryTransaction, saved: List<CivPlacementPlan>) {
        val store = mockk<CivsStore>()
        every { store.planGeneration(any()) } returns 0L
        every { store.loadRetainedPlanSource(any()) } answers {
            val plan = saved.singleOrNull { it.id == firstArg<UUID>() }
            CompletableFuture.completedFuture(plan?.let(CivRetainedPlanSource::from))
        }
        val authority = mockk<CivsService>()
        every { authority.tracked<Any>() } answers { CompletableFuture<Any>() }
        val records = CivsCityRecords({ mapOf(tx.cityId to tx.after) }, hashSetOf(), hashSetOf(),
            { false }, { false }, { null }, { 0L }, { 0 })
        val owner = CivsCityPlans(authority, records, tasks, store, Executor(Runnable::run), mockk(relaxed = true))
        await(owner.verifyHallCaptures(tx, replay = true))
    }

    private fun withStone(worker: CivWorker, amount: Int) = CivsEquipment.replace(worker, List(CivsEquipment.SLOTS) {
        if (it == CivsEquipment.BAG) CivResidentItem("COBBLESTONE", amount) else null
    })

    private fun oneStonePlanner(): Pair<Settlement, CivsRoadMaintenance> {
        val town = city.copy(workers = listOf(withStone(city.workers.single(), 1)))
        val planner = CivsRoadMaintenance(native, paymentPossible = { current, cost ->
            CivsRoadMaintenance.paymentPossible(current, supplyObservation(current), cost)
        }) { tick }
        planner.publish(town, network)
        return town to planner
    }

    fun repairCheaperColumn() {
        val (town, planner) = oneStonePlanner()
        val column = CivPosition(7, 64, 8)
        block(column).type = Material.COARSE_DIRT
        var progressed = false
        repeat(64) {
            tick += 20
            if (planner.plan(town, town.workers.single())?.upkeep?.floor == column) progressed = true
        }
        progressed shouldBe true
        planner.requirements(town).values.none { (it["COBBLESTONE"] ?: 0L) >= 3L } shouldBe true
    }

    fun continuousGrowth() {
        val builder = withStone(city.workers.single(), 3)
        val town = city.copy(workers = listOf(builder))
        val planner = CivsRoadMaintenance(native) { tick }
        planner.publish(town, network)
        // The farm is done, the warehouse is already waiting; no idle tick between plots.
        val work = (1..64).firstNotNullOfOrNull {
            tick += 20
            planner.admitDevelopment(town) shouldBe false
            planner.plan(town, builder)
        }
        checkNotNull(work)
        work.upkeep?.floor shouldBe floors[1]
        work.inputs shouldBe mapOf("COBBLESTONE" to 3L)
        val tx = transaction(74, town, work)
        CivsEquipment.usableCount(tx.after.workers.single(), "COBBLESTONE") shouldBe 0
        work.changes.forEach { block(it.position).type = Material.DIRT_PATH }
        planner.upkeepRetired(tx.after, requireNotNull(work.upkeep))
        repeat(64) {
            tick += 20
            if (planner.admitDevelopment(tx.after)) return
            planner.plan(tx.after, tx.after.workers.single()) shouldBe null
        }
        error("a completed crossing kept the next plot waiting")
    }

    fun observeUnfundedCrossing() {
        val (town, planner) = oneStonePlanner()
        planner.backfillSurfaces(town)
        planner.admitDevelopment(town) shouldBe true
        planner.requirements(town) shouldBe emptyMap()
        floors.map { block(it).type } shouldBe List(3) { Material.ANDESITE }
    }

    fun unfundedIdleCrossing() {
        val worker = CivsEquipment.replace(city.workers.single().copy(assignment = null), List(CivsEquipment.SLOTS) { null })
        val hall = city.buildings.first().let { it.copy(control = it.anchor) }
        val town = CivsRules.validate(city.copy(workers = listOf(worker), buildings = listOf(hall) + city.buildings.drop(1)))
        fun observation(count: Long) = supplyObservation(town, mapOf(hall.id to mapOf("COBBLESTONE" to count)))
        var observed = observation(1)
        val planner = CivsRoadMaintenance(native, paymentPossible = { current, cost ->
            CivsRoadMaintenance.paymentPossible(current, observed, cost)
        }) { tick }
        CivsRoadMaintenance.paymentPossible(town, observed, 1) shouldBe true
        CivsRoadMaintenance.paymentPossible(town, observed, 3) shouldBe false
        planner.publish(town, CivsRoadMaintenance.prepare(town, plans))
        repeat(24) {
            tick += 100
            planner.backfillSurfaces(town)
            planner.maintenanceAssignment(town) { true } shouldBe null
            planner.admitDevelopment(town) shouldBe true
            planner.developmentFinished(town.id)
        }
        observed = observation(3)
        val claim = (1..64).firstNotNullOfOrNull {
            tick += 100
            planner.backfillSurfaces(town)
            planner.maintenanceAssignment(town) { true }
        }
        claim shouldBe (worker.id to requireNotNull(city.workers.single().assignment))
        // Storage can change between the scout and the resident assignment.
        observed = observation(1)
        planner.maintenanceAssignment(town) { true } shouldBe null
        planner.admitDevelopment(town) shouldBe true
        planner.developmentFinished(town.id)
        setLane(0, Material.DIRT_PATH)
        setLane(1, Material.DIRT_PATH)
        val cheaper = (1..64).firstNotNullOfOrNull {
            tick += 100
            planner.backfillSurfaces(town)
            planner.maintenanceAssignment(town) { true }
        }
        cheaper shouldBe claim
    }

    fun admitDevelopment() {
        val (town, planner) = oneStonePlanner()
        val builder = town.workers.single()
        repeat(30) {
            tick += 20
            val offered = planner.plan(town, builder)
            if (offered != null && offered.upkeep?.floor !in floors) planner.invalidate(builder.id)
            planner.backfillSurfaces(town)
            planner.admitDevelopment(town) shouldBe true
            planner.requirements(town) shouldBe emptyMap()
            planner.developmentFinished(town.id)
        }
    }

    fun repairWhileWaiting() {
        val building = plans.last().building.copy(id = UUID(0, 10), phase = BuildingPhase.CONSTRUCTING,
            anchor = CivPosition(21, 64, -21), entrance = CivPosition(21, 65, -22),
            bounds = CivBox(CivPosition(19, 63, -21), CivPosition(25, 82, -14)))
        val order = CivConstruction(UUID(0, 11), building.id, 1, 629, 188, ConstructionPhase.WAITING_MATERIALS,
            Stock(), plannedBuilding = building, batches = CivConstructionBatches(629, 16, true),
            materials = mapOf("COBBLESTONE" to 10L, "SPRUCE_LOG" to 1L),
            payment = CivConstructionPayment(awaiting = mapOf("SPRUCE_LOG" to 1)),
            blocksPlaced = 665, blocksRequired = 1573)
        val first = withStone(city.workers.single(), 9)
        val second = withStone(first.copy(id = UUID(0, 63), name = "Builder B"), 4)
        val buildings = city.buildings.map {
            when (it.type) {
                BuildingType.BUILDER_HUT, BuildingType.TOWN_HALL -> it.copy(level = 3, control = it.anchor)
                else -> it
            }
        }
        val town = CivsRules.validate(city.copy(buildings = buildings + building, workers = listOf(first, second),
            construction = order))
        val site = CivConstructionSite(order.id, building, emptySet())

        fun offer(state: Settlement, accepted: CivConstructionSite, available: Boolean = true): CivWorldWork? {
            val planner = CivsRoadMaintenance(native, constructionSite = { _, _ -> accepted }) { tick }
            planner.publish(state, CivsRoadMaintenance.prepare(state, plans))
            return (1..80).firstNotNullOfOrNull {
                tick += 20
                val work = state.workers.firstNotNullOfOrNull { worker -> planner.plan(state, worker) }
                planner.backfillSurfaces(state) { id -> available && id == first.id }
                work?.takeIf { it.upkeep?.floor in floors }
            }
        }

        val work = requireNotNull(offer(town, site))
        work.upkeep?.waitingBatch shouldBe CivRoadWaitingBatch(order.id, order.workDone)
        work.inputs shouldBe mapOf("COBBLESTONE" to 3L)
        val tx = transaction(2, town, work)
        tx.after.workers.map { CivsEquipment.usableCount(it, "COBBLESTONE") } shouldBe listOf(6, 4)
        tx.after.construction shouldBe order
        verifyCaptures(tx, plans)
        offer(town, site, available = false) shouldBe null

        val short = town.copy(workers = listOf(withStone(first, 8), second))
        offer(short, site) shouldBe null
        shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(short, work, 3_000) }

        setLane(1, Material.DIRT_PATH)
        offer(town, site.copy(approachColumns = setOf(civsTerrainKey(2, 8)))) shouldBe null
        val remaining = requireNotNull(offer(town, site))
        remaining.changes.size shouldBe 2
        verifyWaitingSite(town, order, transaction(3, town, remaining))
    }

    private fun verifyWaitingSite(town: Settlement, order: CivConstruction, tx: CivInventoryTransaction) {
        val building = requireNotNull(order.plannedBuilding)
        val terrain = requireNotNull(plans.last().terrain).copy(bounds = building.bounds,
            route = listOf(building.entrance), blocks = emptyList(), platformEdgeCells = null)
        val orderPlan = plans.last().copy(id = order.id, building = building, terrain = terrain)
        val store = mockk<CivsStore>()
        val runtime = CivsConstructionRuntime(mockk(), tasks, mockk(), mockk(), store, Executor(Runnable::run),
            mockk(), mockk(), mockk(), mockk(), { mapOf(town.id to town) }, emptySet(), emptySet(), { true },
            { false }, { true }, mockk(), mockk(), mockk(), mockk(), {}, { 0L })

        fun replay(plan: CivPlacementPlan) {
            runtime.resetSites()
            every { store.loadPlan(order.id) } returns CompletableFuture.completedFuture(plan)
            await(runtime.verifyRoadSite(tx))
        }

        replay(orderPlan)
        // The finished centre is absent from the debit, but still belongs to the crossing.
        val obstruction = CivPlanBlock(floors[1], "minecraft:dirt", "minecraft:coarse_dirt")
        val blocked = orderPlan.copy(terrain = terrain.copy(blocks = listOf(obstruction)))
        civsConstructionSite(blocked).outside(requireNotNull(tx.upkeep).work) shouldBe true
        shouldThrow<CompletionException> { replay(blocked) }
    }

    fun checkEveryLane() {
        val work = capture().single()
        val partial = work.copy(changes = work.changes.drop(1))
        shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, partial) }
        native.roadUpkeepPending(city, partial) shouldBe false
        setLane(1, Material.DIRT_PATH)
        val wings = capture().single()
        wings.changes.size shouldBe 2
        world.getBlockAt(2, 63, 8).type = Material.AIR
        capture() shouldBe emptyList()
        shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, wings) }
    }

    fun rejectUnprovedCrossing() {
        val donor = plans.first()
        val terrain = requireNotNull(donor.terrain)
        val missingEdge = terrain.copy(platformEdgeCells = terrain.platformEdgeCells.orEmpty() - floors.first())
        val missingBlock = terrain.copy(blocks = terrain.blocks.filterNot { it.position == floors.first() })
        for (fault in listOf(donor.copy(adminPlacement = true), donor.copy(capturedSha256 = null),
                donor.copy(terrain = missingEdge), donor.copy(terrain = missingBlock))) {
            capture(CivsRoadMaintenance.prepare(city, listOf(fault, plans.last()))) shouldBe emptyList()
        }
        capture(CivsRoadMaintenance.prepare(city, listOf(donor))) shouldBe emptyList()
    }

    fun rejectBlockedCrossing() {
        val work = capture().single()
        val target = requireNotNull(work.upkeep)
        val denied = CivsRoadWorld(plugin, { listOf(city) }, { _, block, _ -> block.x != 2 || block.z != 7 }, { false })
        denied.captureRoadUpkeep(city, city.workers.single(), target) shouldBe null
        shouldThrow<CivsRejection> { denied.validateRoadUpkeep(city, work) }
        for (bad in listOf(Material.BARREL, Material.DIRT, Material.STONE, Material.AIR)) {
            setLane(2, bad)
            capture() shouldBe emptyList()
            shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, work) }
        }
        setLane(2, Material.ANDESITE)
        world.getBlockAt(2, 63, 7).type = Material.AIR
        capture() shouldBe emptyList()
        world.getBlockAt(2, 63, 7).type = Material.DIRT
        world.getBlockAt(2, 65, 7).type = Material.SHORT_GRASS
        capture() shouldBe emptyList()
    }

    override fun close() {
        native.close()
        tasks.close()
    }
}
