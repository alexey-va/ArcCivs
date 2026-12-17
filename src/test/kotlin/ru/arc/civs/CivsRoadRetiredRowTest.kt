package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Material
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation

class CivsRoadRetiredRowTest : FunSpec({
    test("the first grade job lowers both stair rows and the entire short crest without a jump") {
        withRoadCrest { lowerCrest() }
    }

    test("a previously lowered centre is completed on both wings before ordinary finishing") {
        withRoadCrest(split = true) { lowerCrest() }
    }

    test("moving a flight keeps the landing and all three ascending lanes together") {
        for (split in listOf(false, true)) withRoadCrest(split, shift = true) { shiftFlight() }
    }

    test("the actual receipt must clear the passage and support every tread") {
        for (shift in listOf(false, true)) withRoadCrest(split = true, shift = shift) {
            val work = next()
            if (shift) world.getBlockAt(5, 65, 8).type = Material.AIR
            else world.getBlockAt(5, 66, 8).type = Material.DIRT
            val target = requireNotNull(work.upkeep)
            access.captureRoadUpkeep(city, city.workers.single(), target) shouldBe null
            shouldThrow<CivsRejection> { access.validateRoadUpkeep(city, work) }
        }
    }

    test("the last paid row can be finished from its own end of a long crest") {
        withRoadCrest(split = true, length = 8) { lastWing() }
    }

    test("reversing a descent does not separate the new staircase from its lower landing") {
        for (split in listOf(false, true)) withRoadCrest(split, shift = true, reverse = true) { shiftFlight() }
    }

    test("a second road owning a shoulder cannot open single-column jobs in a shared cut") {
        withRoadCrest(split = true) { sharedShoulder() }
    }

    test("a branch sharing the paid crest keeps the row in both queues and pays only for unfinished columns") {
        withRoadCrest { sharedBranch() }
    }

    test("parallel paths one block apart do not join at the crest") {
        withRoadCrest(split = true) { sharedShoulder(7) }
    }

    test("a finished wing in a temporarily unloaded chunk is retryable on recovery") {
        withRoadCrest(split = true, axis = 15) { retryFinishedWing() }
    }

    test("a retry stance must stay clear of the receipt centre even when it was finished earlier") {
        withRoadCrest(split = true) { remainingStance() }
    }

    test("waiting builders do not finish the old bed immediately before a cut removes it") {
        withRoadCrest { waitingBed(4..5) }
        withRoadCrest(shift = true, reverse = true) { waitingBed(11..11) }
    }

    test("a protected wing cannot be bypassed by lowering just the centre") {
        withRoadCrest {
            val work = next()
            val denied = CivsRoadWorld(plugin, { listOf(city) },
                { _, block, _ -> block.x != 3 || block.z != 7 }, { false })
            noPartialCut { denied.captureRoadUpkeep(city, city.workers.single(), it) }
            shouldThrow<CivsRejection> { denied.validateRoadUpkeep(city, work) }
        }
    }

    test("foreign blocks on either lip prevent a partial cut even after an old single-column payment") {
        for (split in listOf(false, true)) withRoadCrest(split) {
            val work = next()
            for (x in listOf(3, 6)) {
                val wing = world.getBlockAt(x, 65, 9)
                val original = wing.blockData
                wing.type = Material.BARREL
                noPartialCut { access.captureRoadUpkeep(city, city.workers.single(), it) }
                shouldThrow<CivsRejection> { access.validateRoadUpkeep(city, work) }
                wing.setBlockData(original, false)
            }
        }
    }
})

private fun withRoadCrest(split: Boolean = false, shift: Boolean = false, length: Int = 4,
    reverse: Boolean = false, axis: Int = 8, check: RoadCrest.() -> Unit) {
    failOnUnsupportedMockBukkitOperation {
        MockBukkitTestRuntime.open().use { paper ->
            RoadCrest(paper, split, shift, length + 2, reverse, axis).use { it.check() }
        }
    }
}

private class RoadCrest(paper: MockBukkitTestRuntime, private val split: Boolean,
    private val shift: Boolean, private val end: Int, private val reverse: Boolean, private val axis: Int) : AutoCloseable {
    val plugin = paper.createSimplePlugin("RoadCrest")
    val world = CivsWorksiteWorldFixture("road-crest", ground = Material.DIRT, collisionForData = { data ->
        if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
            roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
    }).also(paper.server::addWorld)
    private fun along(x: Int) = if (reverse) 16 - x else x
    private val route = (0..axis).map { CivPosition(0, 65 + if (reverse) minOf(3, it) else 0, it) } +
        (1..15).map { x ->
            val feet = if (!shift) (if (x in 3..end) 66 else 65)
                else when (along(x)) { 1, 2 -> 65; 3 -> 66; 4, 5 -> 67; else -> 68 }
            CivPosition(x, feet, axis)
        }
    private val flat = route.map { if (shift && it.x > 0) it.copy(y = 65 + (along(it.x) - 3).coerceIn(0, 3)) else
        if (shift) it else it.copy(y = 65) }
    private val plan: CivPlacementPlan
    val city: Settlement
    private val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
    val access: CivsWorld
    private val planner: CivsRoadMaintenance
    private var tick = 0

    init {
        for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
        val (base, saved) = groundStreet(0, world.uid)
        val house = saved.building.copy(anchor = CivPosition(19, 64, axis), rotation = 90, entrance = route.last(),
            bounds = CivBox(CivPosition(16, 64, axis - 3), CivPosition(22, 70, axis + 3)))
        val profile = CivsAutonomousTerraform.roadProfile(route)
        val caps = profile.values.map { CivPlanBlock(it, "minecraft:dirt", "minecraft:coarse_dirt") }
        plan = saved.copy(building = house, terrain = CivTerraformPlan(
            CivBox(CivPosition(-2, 60, -2), CivPosition(16, 70, axis + 2)), caps, route, 64, 0, caps.size))
        city = CivsRules.validate(base.copy(buildings = base.buildings.dropLast(1) + house,
            // The chosen Auto3 terrace was already recorded on both observations.
            roadRouteOverrides = if (split || shift && !reverse) mapOf(house.id.toString() to CivRoadRouteOverride(route, flat)) else null))
        for (x in -3..17) for (z in -2..axis + 3) world.getBlockAt(x, 64, z).type = Material.GRASS_BLOCK
        for (p in profile.values) {
            for (y in 64 until p.y) world.getBlockAt(p.x, y, p.z).type = Material.DIRT
            val surface = when {
                shift && along(p.x) in listOf(3, 4, 6) -> CivsSettlementLayout.pathStair(city.style, if (reverse) 1 else -1, 0)
                reverse -> if (p.x == 11) "minecraft:coarse_dirt" else "minecraft:dirt_path"
                p.x == 3 -> CivsSettlementLayout.pathStair(city.style, -1, 0)
                p.x == end -> CivsSettlementLayout.pathStair(city.style, 1, 0)
                p.x in 4 until end || p.x == 8 && p.z == 8 -> "minecraft:coarse_dirt"
                else -> "minecraft:dirt_path"
            }
            world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(surface), false)
        }
        if (split) {
            world.getBlockAt(along(3), 65, axis).type = Material.AIR
            world.getBlockAt(along(3), 64, axis).type = Material.DIRT_PATH
        }
        access = CivsWorld(plugin, tasks, { 0L }) { listOf(city) }
        planner = CivsRoadMaintenance(access) { tick }
        planner.publish(city, CivsRoadMaintenance.prepare(city, listOf(plan)))
    }

    fun next(): CivWorldWork {
        repeat(24) {
            tick++
            planner.plan(city, city.workers.single())?.let { return it }
            planner.backfillSurfaces(city)
        }
        error("No road maintenance scheduled")
    }

    fun noPartialCut(capture: (CivRoadUpkeep) -> CivWorldWork?) {
        val jobs = CivsRoadMaintenance.prepare(city, listOf(plan)).jobs
        // Finishing the existing upper landing is harmless. No alternate job may cut it down.
        jobs.mapNotNull(capture).flatMap { it.changes }.filter {
            it.position.x in 3..6 && it.position.z in 7..9 &&
                (it.position.y == 64 || it.after == "minecraft:air" || "_stairs[" in it.before)
        } shouldBe emptyList()
    }

    private fun walkableLanes() = (7..9).filter { z ->
        val lane = (1..8).map { x -> CivPosition(x, if (world.getBlockAt(x, 65, z).type.isAir) 65 else 66, z) }
        roadHalfStepWalk(world, lane) != null && roadHalfStepWalk(world, lane.asReversed()) != null
    }

    fun lastWing() {
        for (x in 3..end) for (z in 7..9) if (x != end || z != 7) {
            world.getBlockAt(x, 65, z).type = Material.AIR
            world.getBlockAt(x, 64, z).type = Material.DIRT_PATH
        }
        val work = next()
        work.changes.map { it.position }.toSet() shouldBe setOf(CivPosition(end, 65, 7), CivPosition(end, 64, 7))
        work.inputs shouldBe mapOf("COBBLESTONE" to 1L)
        access.validateRoadUpkeep(city, work)
    }

    fun waitingBed(rows: IntRange) {
        val network = CivsRoadMaintenance.prepare(city, listOf(plan))
        val strip = CivsAutonomousTerraform.roadProfile(route).values.filter { it.x in rows && it.z in 7..9 }
        network.jobs.any { it.routeOverride != null && it.stairRow?.levelCut == true } shouldBe true
        // Ordinary finishing remains available if a native obstacle vetoes the cut.
        network.jobs.any { it.floor in strip && it.preparedCap } shouldBe true
        network.waitingRepairs.none { it.floor in strip } shouldBe true
        network.waitingRepairs.any { it.floor !in strip } shouldBe true
    }

    fun sharedBranch() {
        // A pre-row receipt already lowered one column. Its two wings are still high.
        val opening = next()
        val grade = requireNotNull(opening.upkeep).copy(stairRow = null)
        val old = opening.copy(upkeep = grade, focus = grade.floor, inputs = mapOf("COBBLESTONE" to 1L),
            changes = opening.changes.filter { it.position.x == grade.floor.x && it.position.z == grade.floor.z }
                .sortedBy { it.position.y })
        val paid = CivsRoadMaintenance.complete(city, old, 3_000)
        val receipt = CivRoadUpkeepReceipt(city.workers.single(), city.stock, old, 3_000)
        val gson = Gson()
        val saved = gson.fromJson(gson.toJson(receipt.detached()), CivRoadUpkeepReceipt::class.java)
        saved.validated(paid)
        for ((p, _, finish) in old.changes) world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(finish), false)

        // The second house follows the paid road and turns across its right wing.
        val branch = flat.takeWhile { it.x <= 4 } + (9..18).map { CivPosition(4, 65, it) }
        val other = plan.building.copy(id = java.util.UUID(389, 106), anchor = CivPosition(4, 64, 22), rotation = 180,
            bounds = CivBox(CivPosition(1, 64, 19), CivPosition(7, 70, 25)), entrance = branch.last())
        val second = plan.copy(id = other.id, building = other, terrain = CivTerraformPlan(
            CivBox(CivPosition(-2, 60, -2), CivPosition(9, 70, 25)), emptyList(), branch, 64, 0, 0))
        val shared = CivsRules.validate(paid.copy(buildings = paid.buildings + other))
        val plans = listOf(plan, second)
        fun checkRow(current: Settlement): CivRoadUpkeep {
            val network = CivsRoadMaintenance.prepare(current, plans)
            fun strip(p: CivPosition) = p.x in 3..6 && p.z in 7..9
            network.targets.any { strip(it.floor) && it.source == other } shouldBe true
            val row = network.jobs.single { strip(it.floor) }
            network.waitingRepairs.filter { strip(it.floor) } shouldBe listOf(row)
            row.source shouldBe plan.building
            row.stairRow?.levelCut shouldBe true
            row.validated(current)
            return row
        }
        val row = checkRow(shared)
        checkRow(shared.copy(buildings = paid.buildings.dropLast(1) + other + plan.building))
        val worker = shared.workers.single()
        val raw = requireNotNull(access.captureRoadUpkeep(shared, worker, row))
        val repair = raw.copy(inputs = CivsRoadMaintenance.inputs(shared, raw))
        repair.changes.none { it.position.x == grade.floor.x && it.position.z == grade.floor.z } shouldBe true
        repair.inputs shouldBe mapOf("COBBLESTONE" to 11L)
        val after = CivsRoadMaintenance.complete(shared, repair, 6_000)
        CivsEquipment.usableCount(after.workers.single(), "COBBLESTONE") shouldBe 52
        CivRoadUpkeepReceipt(worker, shared.stock, repair, 6_000).validated(after)
        for ((p, _, finish) in repair.changes) {
            world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(finish), false)
            access.validateRoadUpkeep(shared, repair)
        }
        walkableLanes() shouldBe listOf(7, 8, 9)
        access.captureRoadUpkeep(after, after.workers.single(), checkRow(after)) shouldBe null
        saved.validated(paid)
    }

    fun sharedShoulder(z: Int = 6) {
        val route = (0..z).map { CivPosition(0, 65, it) } + (1..10).map { CivPosition(it, 65, z) } +
            (z - 1 downTo -4).map { CivPosition(10, 65, it) } + (11..20).map { CivPosition(it, 65, -4) }
        val other = plan.building.copy(id = java.util.UUID(389, 105), anchor = CivPosition(24, 64, -4),
            bounds = CivBox(CivPosition(21, 64, -7), CivPosition(27, 70, -1)), entrance = route.last())
        val caps = if (z == 7) emptyList() else CivsAutonomousTerraform.roadProfile(route).values.map {
            CivPlanBlock(it, "minecraft:dirt", "minecraft:coarse_dirt")
        }
        val second = plan.copy(id = other.id, building = other, terrain = CivTerraformPlan(
            CivBox(CivPosition(-2, 60, -6), CivPosition(21, 70, 8)), caps, route, 64, 0, caps.size))
        val shared = CivsRules.validate(city.copy(buildings = city.buildings.dropLast(1) + other + plan.building))
        val network = CivsRoadMaintenance.prepare(shared, listOf(second, plan))
        fun strip(p: CivPosition) = p.x in 3..6 && p.z in 7..9
        network.targets.any { strip(it.floor) && it.source == other } shouldBe true
        network.jobs.none { strip(it.floor) } shouldBe true
        network.waitingRepairs.none { strip(it.floor) } shouldBe true
        network.reportedSurfaces.none { (p, work) -> strip(p) && work.stairRow?.levelCut != true } shouldBe true
    }

    fun retryFinishedWing() {
        for (x in 3..6) {
            world.getBlockAt(x, 65, 16).type = Material.AIR
            world.getBlockAt(x, 64, 16).type = Material.DIRT_PATH
        }
        val work = next()
        work.changes.all { it.position.z shr 4 == 0 } shouldBe true
        val (p, _, finish) = work.changes.first()
        world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(finish), false)
        world.unloadChunk(0, 1)
        shouldThrow<CivsRejection> { access.validateRoadUpkeep(city, work) }.message shouldBe "chunks-unloaded"
        world.isChunkLoaded(0, 1) shouldBe false
        world.loadChunk(0, 1)
        access.validateRoadUpkeep(city, work)
    }

    fun remainingStance() {
        for (x in 3..6) for (z in 7..9) if (x != 5 || z != 7) {
            world.getBlockAt(x, 64, z).type = Material.DIRT_PATH
            world.getBlockAt(x, 65, z).type = Material.AIR
        }
        val job = CivsRoadMaintenance.prepare(city, listOf(plan)).jobs.first { it.stairRow?.levelCut == true }
        val native = CivsRoadWorld(plugin, { listOf(city) }, { _, _, _ -> true }, { false })
        val blocked = setOf(CivPosition(7, 65, 8), CivPosition(5, 65, 10))
        val raw = requireNotNull(native.captureRoadUpkeep(city, city.workers.single(), job, null, blocked))
        val work = raw.copy(inputs = CivsRoadMaintenance.inputs(city, raw))
        val after = CivsRoadMaintenance.complete(city, work, 3_000)
        CivRoadUpkeepReceipt(city.workers.single(), city.stock, work, 3_000).validated(after)
    }

    fun shiftFlight() {
        val work = next()
        val flight = (4..5).flatMap { x -> (7..9).map { CivPosition(along(x), 64 + x - 3, it) } }.toSet()
        val landing = (7..9).filterNot { split && it == 8 }.map { CivPosition(along(3), 64, it) }.toSet()
        val stair = CivsSettlementLayout.pathStair(city.style, if (reverse) 1 else -1, 0)
        work.changes.filter { it.after == stair }.map { it.position }.toSet() shouldBe flight
        work.changes.filter { it.after == CivsRoadFork.PATH }.map { it.position }.toSet() shouldBe landing
        work.inputs shouldBe mapOf("COBBLESTONE" to (flight.size + landing.size).toLong())
        val after = CivsRoadMaintenance.complete(city, work, 3_000)
        CivRoadUpkeepReceipt(city.workers.single(), city.stock, work, 3_000).validated(after)
        for ((p, _, finish) in work.changes) {
            world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(finish), false)
            access.validateRoadUpkeep(city, work)
        }
        access.roadUpkeepPending(city, work) shouldBe false
        for (z in 7..9) {
            val lane = (1..8).map { CivPosition(along(it), 65 + (it - 3).coerceIn(0, 3), z) }
            (roadHalfStepWalk(world, lane) != null && roadHalfStepWalk(world, lane.asReversed()) != null) shouldBe true
        }
    }

    fun lowerCrest() {
        walkableLanes() shouldBe if (split) listOf(7, 9) else listOf(7, 8, 9)
        val work = next()
        val floors = (3..6).flatMap { x -> (7..9).map { CivPosition(x, 64, it) } }
            .filterNot { split && it == CivPosition(3, 64, 8) }
        val changes = floors.flatMap { floor ->
            val cap = floor.copy(y = 65)
            listOf(CivPlanBlock(floor, "minecraft:dirt", "minecraft:dirt_path"),
                CivPlanBlock(cap, world.getBlockAt(cap.x, cap.y, cap.z).blockData.asString, "minecraft:air"))
        }
        work.changes.filter { "_stairs[" in it.before }.map { it.position }.toSet() shouldBe
            floors.filter { it.x == 3 || it.x == 6 }.map { it.copy(y = 65) }.toSet()
        work.changes.size shouldBe changes.size
        work.changes.toSet() shouldBe changes.toSet()
        work.inputs shouldBe mapOf("COBBLESTONE" to floors.size.toLong())
        val after = CivsRoadMaintenance.complete(city, work, 3_000)
        val receipt = CivRoadUpkeepReceipt(city.workers.single(), city.stock, work, 3_000)
        val gson = Gson()
        val saved = gson.fromJson(gson.toJson(receipt.detached()), CivRoadUpkeepReceipt::class.java)
        saved.before(after) shouldBe city
        saved.validated(after)
        CivAutonomousAccess.from(after, listOf(plan)).routes.getValue(plan.building.id) shouldBe flat
        val missingWing = work.changes.filterNot { it.position == CivPosition(3, 65, 7) }
        shouldThrow<CivsRejection> { access.validateRoadUpkeep(city, saved.work.copy(changes = missingWing)) }
        access.roadUpkeepPending(city, saved.work) shouldBe true
        for ((p, _, finish) in saved.work.changes) {
            world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(finish), false)
            access.validateRoadUpkeep(city, saved.work)
        }
        access.roadUpkeepPending(city, saved.work) shouldBe false
        walkableLanes() shouldBe listOf(7, 8, 9)
        val fresh = CivsRoadMaintenance.prepare(after, listOf(plan))
        val remaining = fresh.jobs.mapNotNull { access.captureRoadUpkeep(after, after.workers.single(), it) }
        remaining.flatMap { it.changes }.map { it.position } shouldBe listOf(CivPosition(8, 64, 8))
    }

    override fun close() {
        access.close()
        tasks.close()
    }
}
