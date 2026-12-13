package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Bukkit
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class CivsRoadVergeTest : FunSpec({
    fun paid(height: Int, world: UUID = UUID(394, 2)): Pair<Settlement, CivPlacementPlan> {
        val (city, saved) = groundStreet(height, world)
        val start = CivsRoadMaintenance.prepare(city, listOf(saved)).targets.single { it.routeOverride != null }
        return CivsRules.validate(city.copy(roadRouteOverrides = start.overrides())) to saved
    }

    test("only a proved raised shelf offers one outward slope per column, outside all reserved routes") {
        val (city, saved) = paid(1)
        val access = CivAutonomousAccess.from(city, listOf(saved))
        fun targets(a: CivAutonomousAccess) = CivsRoadMaintenance.prepare(city, a).targets.filter { it.verge != null }
        val verge = targets(access)
        verge.distinctBy { it.floor.x to it.floor.z } shouldBe verge
        verge.all { it.floor.x !in -1..1 } shouldBe true
        verge.filter { it.floor.z == 9 }.map { it.floor }.sortedBy { it.x } shouldBe
            listOf(-4, -3, -2, 2, 3, 4).map { CivPosition(it, 64 + kotlin.math.abs(it), 9) }
        val edge = verge.single { it.floor == CivPosition(2, 66, 9) }
        edge.validated(city)
        CivsRoadGrounds.needsProof(city, edge) shouldBe true
        CivsRoadGrounds.current(city, access, edge) shouldBe true
        val parcel = CivBox(CivPosition(2, 60, 9), CivPosition(4, 70, 9))
        val reserved = access.copy(reservedFortificationPorts = listOf(parcel))
        val crossed = access.copy(routes = access.routes + (UUID(394, 8) to
            (2..12).map { CivPosition(3, 65, it) }))
        val stale = CivAutonomousAccess.from(city, listOf(saved.copy(capturedSha256 = "c".repeat(64))))
        for (blocked in listOf(reserved, crossed, stale)) {
            targets(blocked).none { it.floor == edge.floor } shouldBe true
            CivsRoadGrounds.current(city, blocked, edge) shouldBe false
        }
        shouldThrowAny { edge.copy(floor = edge.floor.copy(y = 65)).validated(city) }
        shouldThrowAny { edge.copy(verge = edge.verge!!.copy(x = 3)).validated(city) }
        val (other, plan) = paid(-1)
        CivsRoadMaintenance.prepare(other, listOf(plan)).targets.none { it.verge != null } shouldBe true
    }

    test("native cut keeps turf and a soil cap over stone, fails closed, replays and charges only once") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("verge", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material in setOf(Material.GRASS_BLOCK, Material.PODZOL))
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            val (city, saved) = paid(1, world.uid)
            val worker = city.workers.single()
            val network = CivsRoadMaintenance.prepare(city, listOf(saved))
            val target = network.targets.single { it.verge != null && it.floor == CivPosition(2, 66, 9) }
            var deniedY: Int? = null
            val native = CivsRoadWorld(paper.createSimplePlugin("RoadVerge"), { listOf(city) },
                { _, block, _ -> block.y != deniedY }, { false })
            for (x in -1..0) for (z in 0..1) world.loadChunk(x, z)
            for (x in -1..1) for (z in 6..13) {
                world.getBlockAt(x, 64, z).type = Material.COARSE_DIRT
                world.getBlockAt(x, 65, z).type = Material.DIRT_PATH
            }
            fun column(y: Int, type: Material) { world.getBlockAt(2, y, 9).type = type }
            fun capture() = native.captureRoadUpkeep(city, worker, target)
            capture() shouldBe null
            for (y in 65..68) column(y, Material.DIRT)
            column(69, Material.GRASS_BLOCK)
            world.getBlockAt(-1, 65, 10).type = Material.COBBLESTONE
            capture() shouldBe null
            world.getBlockAt(-1, 65, 10).type = Material.DIRT_PATH
            val first = requireNotNull(capture())
            first.changes.size shouldBe 4
            first.changes.first() shouldBe CivPlanBlock(target.floor, "minecraft:dirt", CivsEntrancePath.GRASS)
            deniedY = 68
            capture() shouldBe null
            shouldThrowAny { native.validateRoadUpkeep(city, first) }
            deniedY = null
            for (block in listOf(Material.BIRCH_LOG, Material.WATER, Material.OAK_FENCE, Material.CHEST, Material.STONE)) {
                column(68, block)
                capture() shouldBe null
                shouldThrowAny { native.validateRoadUpkeep(city, first) }
            }
            column(68, Material.DIRT)
            for (block in listOf(Material.WATER, Material.BIRCH_LOG, Material.TORCH, Material.POPPY, Material.WILDFLOWERS,
                Material.TALL_GRASS, Material.LARGE_FERN, Material.FERN, Material.ROSE_BUSH)) {
                column(70, block)
                capture() shouldBe null
                shouldThrowAny { native.validateRoadUpkeep(city, first) }
            }
            column(70, Material.SHORT_GRASS)
            column(71, Material.POPPY)
            capture() shouldBe null
            column(71, Material.AIR)
            val trimmed = requireNotNull(capture())
            trimmed.changes shouldBe first.changes + CivPlanBlock(CivPosition(2, 70, 9), "minecraft:short_grass", "minecraft:air")
            deniedY = 70
            capture() shouldBe null
            shouldThrowAny { native.validateRoadUpkeep(city, trimmed) }
            deniedY = null
            world.getBlockAt(3, 68, 9).type = Material.WATER
            capture() shouldBe null
            world.getBlockAt(3, 68, 9).type = Material.AIR
            column(66, Material.STONE)
            column(69, Material.PODZOL)
            world.getBlockAt(3, 66, 9).type = Material.DIRT
            val proposed = requireNotNull(capture())
            val work = proposed.copy(inputs = CivsRoadMaintenance.inputs(city, proposed))
            work.upkeep!!.floor shouldBe CivPosition(2, 67, 9)
            work.upkeep.after shouldBe "minecraft:podzol[snowy=false]"
            work.inputs shouldBe mapOf("COBBLESTONE" to 1L)
            work.outputs.isEmpty() shouldBe true
            work.durationMillis shouldBe 3_000L
            val adapter = mockk<CivsWorld>()
            var tick = 0
            var probes = 0
            every { adapter.captureRoadUpkeep(any(), any(), any(), any()) } answers {
                check(++probes <= 8)
                native.captureRoadUpkeep(firstArg(), secondArg(), thirdArg())
            }
            val queue = CivsRoadMaintenance(adapter) { tick }
            val ordinary = network.targets.filter { it.verge != null && it.floor.x == -2 }.take(8)
            ordinary.size shouldBe 8
            queue.publish(city, network.copy(targets = ordinary + target))
            queue.admitDevelopment(city) shouldBe true
            queue.developmentFinished(city.id)
            queue.plan(city, worker) shouldBe null
            probes shouldBe 8
            tick++
            probes = 0
            queue.plan(city, worker) shouldBe work
            queue.rejectStanding(city, worker, work) shouldBe true
            val after = CivsRoadMaintenance.complete(city, work, 3_000L)
            CivsEquipment.usableCount(after.workers.single(), "COBBLESTONE") shouldBe 63
            after.roadRouteOverrides shouldBe city.roadRouteOverrides
            val receipt = CivRoadUpkeepReceipt(worker, city.stock, work, 3_000L)
            val tx = CivInventoryTransaction(UUID(394, 3), city.id, city.revision, after, emptyList(),
                worldChanges = work.changes, upkeep = receipt).validated()
            val gson = Gson()
            val replay = requireNotNull(gson.fromJson(gson.toJson(tx), CivInventoryTransaction::class.java).validated().upkeep)
            replay.before(after) shouldBe city
            shouldThrowAny { receipt.copy(work = work.copy(inputs = emptyMap())).validated(after) }
            shouldThrowAny { receipt.copy(work = work.copy(changes = work.changes.dropLast(2))).validated(after) }
            val flower = work.changes.last().copy(before = "minecraft:poppy")
            shouldThrowAny { receipt.copy(work = work.copy(changes = work.changes.dropLast(1) + flower)).validated(after) }
            shouldThrowAny { native.validateRoadUpkeep(city, work.copy(changes = work.changes.dropLast(1))) }
            for (change in replay.work.changes.asReversed()) {
                val p = change.position
                world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(change.after), false)
                if (change.before == "minecraft:short_grass") {
                    column(71, Material.BIRCH_LOG)
                    shouldThrowAny { native.validateRoadUpkeep(city, replay.work) }
                    column(71, Material.AIR)
                }
                native.validateRoadUpkeep(city, replay.work)
            }
            world.getBlockAt(2, 70, 9).type shouldBe Material.AIR
            world.getBlockAt(2, 66, 9).type shouldBe Material.STONE
            capture() shouldBe null
        }
    }
})
