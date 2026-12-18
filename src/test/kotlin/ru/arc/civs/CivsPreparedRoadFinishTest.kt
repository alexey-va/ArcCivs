package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class CivsPreparedRoadFinishTest : FunSpec({
    test("a clear path probes only its floor and headroom but grass and obstructions still change the result") {
        val h = PreparedRoadFinishFixture()
        MockBukkitTestRuntime.open().use { paper ->
            val reads = mutableListOf<Int>()
            val world = object : CivsWorksiteWorldFixture("road-probes") {
                override fun getBlockAt(x: Int, y: Int, z: Int) = super.getBlockAt(x, y, z).also { reads += y }
            }.also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val city = h.city.copy(worldId = world.uid)
            val target = h.target.copy(worldId = world.uid)
            val p = target.floor
            val road = CivsRoadWorld(paper.createSimplePlugin("RoadProbes"), { listOf(city) },
                { _, _, _ -> true }, { false })
            var healthy = 0
            fun probe() = road.captureRoadUpkeep(city, h.worker, target, null, emptySet(), null) { healthy++ }
            val floor = world.getBlockAt(p.x, p.y, p.z)
            val grass = world.getBlockAt(p.x, p.y + 1, p.z)
            val high = world.getBlockAt(p.x, p.y + CivsRoadMaintenance.MAX_CLEARANCE, p.z)
            floor.type = Material.DIRT_PATH
            reads.clear()
            probe() shouldBe null
            healthy shouldBe 1
            reads shouldBe (p.y..p.y + CivsRoadMaintenance.MAX_CLEARANCE).toList()

            high.type = Material.OAK_PLANKS
            probe() shouldBe null
            healthy shouldBe 1
            high.type = Material.AIR
            grass.type = Material.SHORT_GRASS
            requireNotNull(probe()).changes shouldBe listOf(
                CivPlanBlock(p.copy(y = p.y + 1), "minecraft:short_grass", "minecraft:air"))
            healthy shouldBe 1
            grass.type shouldBe Material.SHORT_GRASS
            grass.type = Material.AIR
            floor.type = Material.COARSE_DIRT
            requireNotNull(probe()).changes shouldBe listOf(
                CivPlanBlock(p, "minecraft:coarse_dirt", "minecraft:dirt_path"))
            healthy shouldBe 1
        }
    }

    test("a captured side lane can finish after the centre without another charge for the path") {
        val shoulder = CivPosition(1, 63, 1)
        val h = PreparedRoadFinishFixture(recorded = shoulder) { it == shoulder }
        h.target.preparedCentre shouldBe false
        h.observe()
        h.maintenance.admitDevelopment(h.city) shouldBe false
        h.tick++
        val work = requireNotNull(h.maintenance.plan(h.city, h.worker))
        work.changes shouldBe listOf(CivPlanBlock(shoulder, "minecraft:coarse_dirt", "minecraft:dirt_path"))
        work.inputs shouldBe mapOf("COBBLESTONE" to 1L)
        val after = CivsRoadMaintenance.complete(h.city, work, 3_000)
        CivRoadUpkeepReceipt(h.worker, h.city.stock, work, 3_000).validated(after)
        CivsEquipment.usableCount(after.workers.single(), "COBBLESTONE") shouldBe 63
        h.maintenance.upkeepRetired(after, h.target)
        h.maintenance.admitDevelopment(after) shouldBe true
        h.maintenance.developmentFinished(after.id)
        h.tick += 101
        h.before = "minecraft:dirt_path"
        h.maintenance.backfillSurfaces(after)
        h.maintenance.admitDevelopment(after) shouldBe true
    }

    test("a prepared shoulder needs its own support and cannot claim a held centre or a changed grade") {
        val p = CivPosition(1, 63, 1)
        val h = PreparedRoadFinishFixture(recorded = p) { it == p }
        h.target.preparedCap shouldBe true
        shouldThrow<IllegalArgumentException> { h.target.copy(requirePreparedCap = true).validated(h.city) }
        val route = requireNotNull(h.target.route)
        val recorded = CivAutonomousAccess.from(h.city, listOf(h.placement)).sharedRoadCaptures.getValue(h.target.source.id)
        recorded.preparedFor(route) shouldBe setOf(p)
        recorded.preparedFor(route.mapIndexed { i, point -> if (i == 1) point.copy(y = 65) else point }) shouldBe emptySet()
        val buried = PreparedRoadFinishFixture(recorded = p.copy(y = 62)) { it == p }
        buried.target.preparedCap shouldBe false
        buried.observe()
        buried.maintenance.admitDevelopment(buried.city) shouldBe true

        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("road-shoulder").also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val city = h.city.copy(worldId = world.uid)
            val target = h.target.copy(worldId = world.uid)
            val block = world.getBlockAt(p.x, p.y, p.z)
            val support = world.getBlockAt(p.x, p.y - 1, p.z)
            val centre = world.getBlockAt(0, p.y, p.z).also { it.type = Material.DIRT_PATH }
            var allowed = false
            val native = CivsRoadWorld(paper.createSimplePlugin("RoadShoulder"), { listOf(city) },
                { _, _, _ -> allowed }, { false })
            fun capture() = native.captureRoadUpkeep(city, h.worker, target)
            block.type = Material.COARSE_DIRT
            capture() shouldBe null
            allowed = true
            support.type = Material.AIR
            capture() shouldBe null
            support.type = Material.DIRT
            for (protected in listOf(Material.CHEST, Material.WATER)) {
                block.type = protected
                capture() shouldBe null
                block.type shouldBe protected
            }
            block.type = Material.COARSE_DIRT
            val work = requireNotNull(capture())
            work.changes shouldBe listOf(CivPlanBlock(p, "minecraft:coarse_dirt", "minecraft:dirt_path"))
            native.roadUpkeepPending(city, work) shouldBe true
            block.type = Material.DIRT_PATH
            native.validateRoadUpkeep(city, work)
            native.roadUpkeepPending(city, work) shouldBe false
            capture() shouldBe null
            centre.type shouldBe Material.DIRT_PATH
        }
    }

    test("one observed paid approach center uses the existing builder and charge before development") {
        val h = PreparedRoadFinishFixture()
        h.observe()
        h.maintenance.requirements(h.city) shouldBe emptyMap()
        h.maintenance.admitDevelopment(h.city) shouldBe false

        h.tick++
        val work = requireNotNull(h.maintenance.plan(h.city, h.worker))
        work.upkeep shouldBe h.target
        work.inputs shouldBe mapOf("COBBLESTONE" to 1L)
        work.changes.single().before shouldBe "minecraft:coarse_dirt"
        work.changes.single().after shouldBe "minecraft:dirt_path"
        val after = CivsRoadMaintenance.complete(h.city, work, 3_000)
        CivRoadUpkeepReceipt(h.worker, h.city.stock, work, 3_000).validated(after)
        CivsEquipment.usableCount(after.workers.single(), "COBBLESTONE") shouldBe 63
        h.maintenance.upkeepRetired(after, h.target)

        // A second prepared center remains available, but this order gets its turn.
        h.tick++
        h.maintenance.backfillSurfaces(after)
        h.maintenance.plan(after, after.workers.single()) shouldBe null
        h.maintenance.admitDevelopment(after) shouldBe true
    }

    test("the prepared-center priority expires or releases when its exact native before-image changes") {
        val stale = PreparedRoadFinishFixture()
        stale.observe()
        stale.maintenance.admitDevelopment(stale.city) shouldBe false
        stale.tick++
        stale.before = "minecraft:dirt"
        stale.maintenance.plan(stale.city, stale.worker) shouldBe null
        stale.maintenance.admitDevelopment(stale.city) shouldBe true

        val waiting = PreparedRoadFinishFixture()
        waiting.observe()
        waiting.maintenance.admitDevelopment(waiting.city) shouldBe false
        waiting.tick++
        requireNotNull(waiting.maintenance.plan(waiting.city, waiting.worker))
        waiting.tick = 600
        waiting.maintenance.admitDevelopment(waiting.city) shouldBe true
        waiting.maintenance.requirements(waiting.city) shouldBe emptyMap()
        waiting.maintenance.plan(waiting.city, waiting.worker) shouldBe null
    }

    test("an unrecorded shoulder, ordinary dirt, missing builder funds or active placement creates no priority") {
        val shoulder = PreparedRoadFinishFixture { it.x == 1 }
        shoulder.observe()
        shoulder.maintenance.admitDevelopment(shoulder.city) shouldBe true

        val wear = PreparedRoadFinishFixture()
        wear.before = "minecraft:dirt"
        wear.observe()
        wear.maintenance.admitDevelopment(wear.city) shouldBe true

        val unfunded = PreparedRoadFinishFixture()
        val empty = unfunded.city.copy(workers = listOf(unfunded.worker.copy(items = emptyList())))
        unfunded.maintenance.backfillSurfaces(empty)
        unfunded.maintenance.admitDevelopment(empty) shouldBe true

        val working = PreparedRoadFinishFixture()
        working.observe()
        val placing = working.city.copy(construction = CivConstruction(UUID(0, 8),
            working.target.source.id, 2, 1, 1, ConstructionPhase.PLACING, Stock()))
        working.maintenance.admitDevelopment(placing) shouldBe true
        working.maintenance.plan(placing, working.worker) shouldBe null
    }
})

private class PreparedRoadFinishFixture(recorded: CivPosition? = null, include: (CivPosition) -> Boolean = { it.x == 0 }) {
    private val base = roadAdmissionCity()
    private val route = (0..4).map { z -> CivPosition(0, 64, z) }
    private val site = base.buildings.last().copy(type = BuildingType.HOUSE, transit = null, entrance = route.last(),
        anchor = CivPosition(0, 63, 5), bounds = CivBox(CivPosition(0, 63, 5), CivPosition(3, 69, 8)))
    val city = base.copy(buildings = base.buildings.dropLast(1) + site)
    val worker = city.workers.single()
    private val recordedCaps = listOfNotNull(recorded?.let { CivPlanBlock(it, "minecraft:dirt", "minecraft:coarse_dirt") })
    val placement = CivPlacementPlan(site.id, city.id, city.worldId, site, emptyList(), capturedSha256 = "a".repeat(64),
        terrain = CivTerraformPlan(CivBox(CivPosition(-1, 63, -1), CivPosition(3, 69, 8)), recordedCaps, route, 63, 0, recordedCaps.size))
    private val network = CivsRoadMaintenance.prepare(city, listOf(placement),
        restrictTo = setOf(civsTerrainKey(0, 1), civsTerrainKey(0, 2), civsTerrainKey(1, 1)), proposeCuts = false)
        .let { network -> network.copy(targets = network.targets.filter { include(it.floor) }) }
    val target = network.targets.first()
    var tick = 0
    var before = "minecraft:coarse_dirt"
    private val native = mockk<CivsWorld>()
    val maintenance = CivsRoadMaintenance(native, registerSurface = { _, _ -> }) { tick }

    init {
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            val target = thirdArg<CivRoadUpkeep>()
            if (before == target.after) null else
                roadAdmissionWork(firstArg(), target).copy(changes = listOf(CivPlanBlock(target.floor, before, target.after)))
        }
        maintenance.publish(city, network)
    }

    fun observe() = maintenance.backfillSurfaces(city)
}
