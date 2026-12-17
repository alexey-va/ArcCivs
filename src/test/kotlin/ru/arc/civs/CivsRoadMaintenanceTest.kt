package ru.arc.civs

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.type.Slab
import org.bukkit.block.data.type.Stairs
import org.bukkit.util.BoundingBox
import org.mockbukkit.mockbukkit.block.data.BlockDataMock
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.BukkitTaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.nio.file.Files
import java.nio.file.Path

class CivsFlatSideEntranceTest : FunSpec({
    test("only the last two level lateral steps shorten an apron in either direction at every rotation") {
        val hut = upkeepCity().buildings[1]
        for (rotation in listOf(0, 90, 180, 270)) for (sign in listOf(-1, 1)) {
            val source = hut.copy(rotation = rotation)
            val front = CivsAutonomousGeometry.frontage(source)
            val door = source.entrance
            fun at(side: Int, depth: Int = 0, dy: Int = 0) = CivPosition(
                door.x + front.z * sign * side + front.x * depth, door.y + dy,
                door.z - front.x * sign * side + front.z * depth)
            val route = listOf(at(2), at(1), door)
            val full = CivsAutonomousGeometry.approach(source)
            CivsAutonomousGeometry.approach(source, route) shouldBe full.take(6)
            CivsAutonomousGeometry.approach(source.copy(type = BuildingType.TOWN_HALL), route) shouldBe full
            for (preserved in listOf(route.take(2), route.takeLast(2), listOf(at(2, dy = -1), at(1), door),
                listOf(at(1, 1), at(1), door), listOf(at(0, 2), at(0, 1), door)))
                CivsAutonomousGeometry.approach(source, preserved) shouldBe full
        }
    }

    test("a flat side street ends at the builder door without a raised six block spur") {
        val base = upkeepCity()
        val hut = base.buildings[1].copy(rotation = 180, anchor = CivPosition(0, 67, 6), entrance = CivPosition(0, 68, 6),
            bounds = CivBox(CivPosition(-10, 66, 7), CivPosition(6, 90, 20)))
        val city = base.copy(style = "nordic", buildings = listOf(base.buildings.first(), hut))
        val route = (5 downTo 0).map { CivPosition(it, 68, 6) }
        val plan = upkeepApproach(city, hut, route)
        val network = CivsRoadMaintenance.prepare(city, listOf(plan))
        val standing = CivAutonomousAccess.from(city, listOf(plan)).standing(city, base.buildings.first().id)
        val apron = CivsAutonomousGeometry.approach(hut)
        apron.size shouldBe 12 // Planning without a connected street still reserves the full approach.
        network.targets.filter { it.floor.y == 67 && it.floor.copy(y = 68) in apron }
            .map { it.floor.copy(y = 68) }.toSet() shouldBe apron.take(6).toSet()
        for (feet in apron) standing[civsTerrainKey(feet.x, feet.z)] shouldBe feet.takeIf { it.z >= 5 }
        route.forEach { standing[civsTerrainKey(it.x, it.z)] shouldBe it }
        for (target in network.targets) target.validated(city)
    }
})

class CivsRoadBendTest : FunSpec({
    // Auto3 at (12974, 9354). The hut protects the south edge, leaving two walking lanes.
    val route = listOf(79, 79, 79, 78, 77, 77, 77, 77, 77, 77, 78, 79, 79)
        .mapIndexed { i, y -> CivPosition(i - 12, y, -12) } +
        (-11..0).map { CivPosition(0, 79, it) } + (1..7).map { CivPosition(it, 80, 0) }
    val base = upkeepCity()
    val hut = base.buildings[1].copy(rotation = 180, anchor = route.last().copy(y = 79), entrance = route.last(),
        bounds = CivBox(CivPosition(1, 75, 1), CivPosition(13, 91, 13)))
    val town = base.copy(style = "medievaloak", buildings = listOf(base.buildings.first(), hut))
    val plan = upkeepApproach(town, hut, route)

    fun pay(city: Settlement, world: CivsWorksiteWorldFixture, native: CivsRoadWorld, target: CivRoadUpkeep): Settlement {
        val worker = city.workers.single()
        val captured = requireNotNull(native.captureRoadUpkeep(city, worker, target)) { "${target.floor} -> ${target.after}" }
        val job = captured.copy(inputs = CivsRoadMaintenance.inputs(city, captured))
        if (target.forkPartner != null && target.stairRow == null) {
            job.changes.single().position shouldBe target.floor
            job.changes.single().after shouldBe target.after
        }
        val next = CivsRoadMaintenance.complete(city, job, 3_000)
        val receipt = CivRoadUpkeepReceipt(worker, city.stock, job, 3_000)
        Gson().fromJson(Gson().toJson(receipt), CivRoadUpkeepReceipt::class.java).validated(next)
        for (change in job.changes.asReversed()) {
            val p = change.position
            val block = world.getBlockAt(p.x, p.y, p.z)
            block.blockData.asString shouldBe change.before
            block.setBlockData(Bukkit.createBlockData(change.after), false)
            native.validateRoadUpkeep(city, job)
        }
        return Gson().fromJson(Gson().toJson(next), Settlement::class.java)
    }

    test("the two open lanes climb together on the straight beyond the Auto3 turn") {
        val targets = CivsRoadMaintenance.prepare(town, listOf(plan)).targets
        val repair = targets.singleOrNull { it.routeOverride != null && it.floor == CivPosition(1, 78, 0) }
        val paid = town.copy(roadRouteOverrides = repair?.overrides())
        val final = CivsRoadMaintenance.prepare(paid, listOf(plan), proposeCuts = false).targets
            .filter { it.floor.z in -1..0 && it.floor.x in 0..3 }
        final.filter { "_stairs[" in it.after }.map { it.floor }.toSet() shouldBe
            setOf(CivPosition(2, 79, -1), CivPosition(2, 79, 0))
        final.filter { "_stairs[" in it.after }.map { it.after }.distinct() shouldBe
            listOf("minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]")
        final.filter { it.floor.x != 2 }.map { it.after }.distinct() shouldBe listOf("minecraft:dirt_path")
        requireNotNull(repair).routeOverride!!.changed() shouldBe listOf(25)
    }

    test("the old plank patch at the lower turn becomes a path") {
        CivsRoadMaintenance.prepare(town, listOf(plan), proposeCuts = false).targets
            .single { it.floor == CivPosition(0, 78, 0) }.after shouldBe "minecraft:dirt_path"
    }

    // A real development request stops the ordinary surface cursor. Check selection through
    // the same bounded builder queue as a town that has a new plot ready after the warehouse.
    fun beforeNextPlot(city: Settlement, plugin: org.bukkit.plugin.Plugin, network: CivRoadUpkeepNetwork,
                       expected: CivPosition) {
        LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
            CivsWorld(plugin, tasks, { 0L }) { listOf(city) }.use { native ->
                var tick = 0
                val queue = CivsRoadMaintenance(native) { tick }
                queue.publish(city, network)
                queue.admitDevelopment(city) shouldBe false
                repeat(8) {
                    tick++
                    val work = queue.plan(city, city.workers.single())
                    if (work != null) {
                        work.upkeep?.floor shouldBe expected
                        queue.admitDevelopment(city) shouldBe false
                        if (work.upkeep?.forkPartner != null) {
                            // An upgrade can enter the queue without changing a building's phase.
                            // Neither a retained selection nor the other treads may then hold it.
                            val upgrade = city.copy(constructionQueue = listOf(city.buildings.first().id))
                            repeat(8) {
                                tick++
                                val next = queue.plan(upgrade, upgrade.workers.single())
                                next?.upkeep?.forkPartner shouldBe null
                                if (next != null) return
                            }
                            queue.admitDevelopment(upgrade) shouldBe true
                        }
                        return
                    }
                }
            }
        }
        error("No builder selected for $expected while the next plot waits")
    }

    fun replayAuto1(withFarm: Boolean) {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("auto1-step", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            // Origin (12257, 9658). Both paid streets meet on the upper lane at (12255, 9658).
            val lower = (-11..0).map { z -> CivPosition(0, if (z == -11) 69 else if (z < -8) 68 else 67, z) } +
                listOf(CivPosition(-1, 67, 0), CivPosition(-2, 68, 0), CivPosition(-3, 68, 0)) +
                (-3 downTo -21).map { CivPosition(it, 68, 1) }
            val upper = (0 downTo -2).map { CivPosition(it, 69, -11) } + CivPosition(-2, 69, -10) +
                (-9..1).map { CivPosition(-2, 68, it) } + (-3 downTo -5).map { CivPosition(it, 68, 1) } +
                (2..10).map { CivPosition(-5, 69, it) }
            val builder = hut.copy(entrance = lower.last(), anchor = lower.last().copy(y = 67), rotation = 270,
                bounds = CivBox(CivPosition(-33, 65, -5), CivPosition(-22, 80, 7)))
            val quarry = base.buildings.last().copy(type = BuildingType.QUARRY, transit = null, rotation = 180,
                schematicId = "fixture/quarry", entrance = upper.last(), anchor = upper.last().copy(y = 68),
                bounds = CivBox(CivPosition(-15, 65, 11), CivPosition(5, 80, 31)))
            val original = upper.mapIndexed { i, p -> if (i in 19..20) p.copy(y = p.y + 1) else p }
            val saved = CivRoadRouteOverride(original, upper)
            val worker = CivsEquipment.replace(town.workers.single(),
                MutableList<CivResidentItem?>(CivsEquipment.SLOTS) { null }.also { it[CivsEquipment.BAG] = CivResidentItem("COBBLESTONE", 7) })
            var city = base.copy(worldId = world.uid, style = "nordic", inventory = CivInventory(CivStorageMode.PHYSICAL), stock = Stock(),
                workers = listOf(worker), buildings = listOf(base.buildings.first(), builder, quarry),
                roadRouteOverrides = mapOf(quarry.id.toString() to saved))
            val plans = mutableListOf(upkeepApproach(city, builder, lower).copy(capturedSha256 = "a".repeat(64)),
                upkeepApproach(city, quarry, original).copy(capturedSha256 = "b".repeat(64)))
            if (withFarm) {
                // The farm opened after the quarry. Its road follows the high lane past the T, then turns away.
                val farmRoad = upper.takeWhile { it.z <= 1 } + (-6 downTo -14).map { CivPosition(it, 68, 1) }
                val farm = quarry.copy(id = UUID(0, 4), type = BuildingType.FARM, schematicId = "fixture/farm",
                    rotation = 270, entrance = farmRoad.last(), anchor = farmRoad.last().copy(y = 67),
                    bounds = CivBox(CivPosition(-20, 66, -4), CivPosition(-15, 80, 8)))
                city = city.copy(buildings = city.buildings + farm)
                plans += upkeepApproach(city, farm, farmRoad).copy(capturedSha256 = "c".repeat(64))
            }
            val plugin = paper.createSimplePlugin("Auto1Step")
            val native = CivsRoadWorld(plugin, { listOf(city) }, { _, _, _ -> true }, { false })
            fun at(p: CivPosition) = world.getBlockAt(p.x, p.y, p.z)
            for (x in -4..1) for (z in -3..2) {
                for (y in 63..65) world.getBlockAt(x, y, z).type = Material.DIRT
                world.getBlockAt(x, 66, z).type = if (x < -1) Material.DIRT else Material.COARSE_DIRT
                if (x < -1 || x == -1 && z != 0) world.getBlockAt(x, 67, z).type = Material.COARSE_DIRT
            }
            val south = "minecraft:spruce_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]"
            for (x in -7..-3) for (z in 0..6) {
                val y = if (z >= 3 || z == 2 && x in -6..-5) 68 else 67
                for (ground in 63 until y) world.getBlockAt(x, ground, z).type =
                    if (z == 2 && ground == 67) Material.COARSE_DIRT else Material.DIRT
                val top = when {
                    x == -5 && z == 2 || x in setOf(-6, -4) && z == 3 -> south
                    x == -6 && z == 2 || z == 0 -> "minecraft:coarse_dirt"
                    else -> "minecraft:dirt_path"
                }
                world.getBlockAt(x, y, z).blockData = Bukkit.createBlockData(top)
            }
            val steps = listOf(0, -1, 1).map { CivPosition(-1, 67, it) }
            val west = "minecraft:spruce_stairs[facing=west,half=bottom,shape=straight,waterlogged=false]"
            fun targets() = CivsRoadMaintenance.prepare(city, plans).targets
            fun flight() = targets().filter { it.forkPartner != null }
            fun capture(target: CivRoadUpkeep) = native.captureRoadUpkeep(city, city.workers.single(), target)
            if (withFarm) {
                val farm = plans.last()
                val unsigned = plans.dropLast(1) + farm.copy(capturedSha256 = null)
                CivsRoadMaintenance.prepare(city, unsigned).targets.none { it.forkPartner != null } shouldBe true
                val across = upper.take(15) + listOf(CivPosition(-1, 67, 1), CivPosition(-1, 67, 2),
                    CivPosition(-2, 68, 2), CivPosition(-3, 68, 2)) + (-3 downTo -14).map { CivPosition(it, 68, 1) }
                val turn = upkeepApproach(city, farm.building, across).copy(capturedSha256 = farm.capturedSha256)
                val crossed = plans.dropLast(1) + turn
                for (order in listOf(city.buildings, city.buildings.reversed())) {
                    CivsRoadMaintenance.prepare(city.copy(buildings = order), crossed).targets.none { it.forkPartner != null } shouldBe true
                }
                val otherGrade = farm.terrain!!.route.map { p ->
                    if (p.x == -2 && p.z == -1) p.copy(y = p.y + 1) else p
                }
                val different = upkeepApproach(city, farm.building, otherGrade).copy(capturedSha256 = farm.capturedSha256)
                CivsRoadMaintenance.prepare(city, plans.dropLast(1) + different).targets.none { it.forkPartner != null } shouldBe true
                val old = flight().first().detached()
                for (changed in listOf(unsigned, crossed, plans.dropLast(1), plans.dropLast(1) + different)) {
                    val altered = CivAutonomousAccess.from(city, changed)
                    CivsRoadFork.current(city, altered, CivsRoadMaintenance.prepare(city, altered), old) shouldBe false
                }
                // A separate maintenance pass has already paved the south shoulder one level lower.
                at(steps.last()).type = Material.AIR
                at(steps.last().copy(y = 66)).type = Material.DIRT_PATH
            }
            flight().map { it.floor } shouldBe steps
            flight().map { it.after }.distinct() shouldBe listOf(west)
            // Auto1 subsequently paid for one old tread behind the gap at (12255, 67, 9658).
            val previous = CivPosition(-2, 67, 0)
            at(previous).blockData = Bukkit.createBlockData(west)
            val displaced = targets().single { it.floor == previous }
            displaced.after shouldBe "minecraft:dirt_path"
            if (withFarm) beforeNextPlot(city, plugin, CivsRoadMaintenance.prepare(city, plans), previous)
            city = pay(city, world, native, displaced)
            at(previous).type shouldBe Material.DIRT_PATH
            capture(displaced) shouldBe null
            if (withFarm) beforeNextPlot(city, plugin, CivsRoadMaintenance.prepare(city, plans), steps.first())
            val obstructed = steps.last().copy(y = 69)
            at(obstructed).type = Material.STONE
            flight().all { capture(it) == null } shouldBe true
            at(obstructed).type = Material.AIR
            val southSupport = at(steps.last().copy(y = 66))
            if (withFarm) {
                southSupport.type = Material.DIRT
                capture(flight().first()) shouldBe null
                southSupport.type = Material.DIRT_PATH
                // A stale shared approach must release the city before a pending receipt can block it.
                val target = flight().first()
                CivsRoadGrounds.needsProof(city, target) shouldBe false
                val captured = requireNotNull(capture(target))
                val work = captured.copy(inputs = CivsRoadMaintenance.inputs(city, captured))
                val after = CivsRoadMaintenance.complete(city, work, 3_000)
                val receipt = CivRoadUpkeepReceipt(city.workers.single(), city.stock, work, 3_000)
                val tx = CivInventoryTransaction(UUID(397, 1), city.id, city.revision, after, emptyList(),
                    worldChanges = work.changes, upkeep = receipt).validated()
                assertRoadProofRejectedBeforeSave(paper, plugin, city, tx)
            }
            fun verifyBase() {
                steps.forEach { p ->
                    val lowPath = withFarm && p == steps.last()
                    val expected = when {
                        !lowPath -> Material.COARSE_DIRT
                        at(p).blockData.asString == west -> Material.DIRT
                        else -> Material.DIRT_PATH
                    }
                    at(p.copy(y = 66)).type shouldBe expected
                    if (!lowPath && p != steps.first()) at(p).type.isAir shouldBe false
                }
            }
            verifyBase()
            capture(flight().last()) shouldBe null
            val order = if (withFarm) listOf(0, 2, 1) else steps.indices.toList()
            for ((i, lane) in order.withIndex()) {
                val target = flight()[lane]
                val step = steps[lane]
                target.floor shouldBe step
                city = pay(city, world, native, target)
                // Neighbour physics can turn a covered dirt path into ordinary dirt.
                if (withFarm && step == steps.last()) southSupport.type = Material.DIRT
                verifyBase()
                at(steps.first()).blockData.asString shouldBe west
                capture(flight().first()) shouldBe null
                CivsEquipment.usableCount(city.workers.single(), "COBBLESTONE") shouldBe 5 - i
            }
            for (z in -1..1) {
                val row = listOf(CivPosition(0, 67, z), CivPosition(-1, 68, z), CivPosition(-2, 68, z))
                (roadHalfStepWalk(world, row) != null && roadHalfStepWalk(world, row.reversed()) != null) shouldBe true
            }
            targets().filter { it.floor.x == -1 && it.floor.z in -1..1 }.all { it.after == west && capture(it) == null } shouldBe true
            targets().none { it.floor.x == -2 && it.floor.z in -1..1 && "_stairs[" in it.after } shouldBe true
            if (withFarm) {
                val retained = CivAutonomousAccess.from(city, plans)
                val network = CivsRoadMaintenance.prepare(city, retained)
                flight().all { CivsRoadFork.current(city, retained, network, it) } shouldBe true
                retained.routes[UUID(0, 4)] shouldBe plans.last().terrain!!.route
                CivsEquipment.usableCount(city.workers.single(), "COBBLESTONE") shouldBe 3
                return@use
            }

            // The quarry already paid for the two-row hump immediately behind the displaced middle tread.
            val centre = CivPosition(-5, 67, 2)
            val bend = targets().singleOrNull { it.routeOverride != null && it.floor == centre }
            bend?.routeOverride?.changed() shouldBe listOf(18, 19, 20)
            for (p in listOf(centre, centre.copy(x = -6), CivPosition(-5, 68, 3))) {
                val target = targets().single { it.floor == p }
                city = pay(city, world, native, target)
            }
            for (x in -6..-4) {
                val row = (1..4).map { z -> CivPosition(x, if (z <= 2) 68 else 69, z) }
                at(CivPosition(x, 68, 2)).type shouldBe Material.AIR
                at(CivPosition(x, 68, 3)).blockData.asString shouldBe south
                (roadHalfStepWalk(world, row) != null && roadHalfStepWalk(world, row.reversed()) != null) shouldBe true
            }
            city.roadRouteOverrides!!.getValue(quarry.id.toString()).originalRoute shouldBe original
            CivsEquipment.usableCount(city.workers.single(), "COBBLESTONE") shouldBe 0
        }
    }

    test("Auto1 fills the middle notch first and can resume the same solid row after a single paid tread") {
        replayAuto1(false)
    }

    test("Auto1 still repairs the three treads after a farm reuses the quarry lane") {
        replayAuto1(true)
    }

    fun replayAuto3(withMine: Boolean) {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("auto3-bend", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val low = route.take(10) + (-11..-3).map { CivPosition(-3, 77, it) } + (-4 downTo -8).map { CivPosition(it, 77, -3) }
            val forester = base.buildings.last().copy(type = BuildingType.FORESTER, transit = null, rotation = 270,
                schematicId = "fixture/forest", entrance = low.last(), anchor = low.last().copy(y = 76),
                bounds = CivBox(CivPosition(-16, 75, -7), CivPosition(-9, 86, 1)))
            val worker = CivsEquipment.replace(town.workers.single(),
                MutableList<CivResidentItem?>(CivsEquipment.SLOTS) { null }.also { it[CivsEquipment.BAG] = CivResidentItem("COBBLESTONE", 64) })
            var city = town.copy(worldId = world.uid, inventory = CivInventory(CivStorageMode.PHYSICAL), stock = Stock(),
                workers = listOf(worker), buildings = town.buildings + forester)
            val plans = mutableListOf(plan.copy(worldId = world.uid, capturedSha256 = "a".repeat(64)),
                upkeepApproach(city, forester, low).copy(capturedSha256 = "b".repeat(64)))
            if (withMine) {
                // Both paid lower routes turn west at (12971, 9351) before separating.
                val shared = low.dropLast(1) + (-2..12).map { CivPosition(-7, 77, it) }
                val mine = forester.copy(id = UUID(0, 4), type = BuildingType.QUARRY, schematicId = "fixture/quarry",
                    rotation = 180, entrance = shared.last(), anchor = shared.last().copy(y = 76),
                    bounds = CivBox(CivPosition(-14, 74, 13), CivPosition(-1, 84, 22)))
                city = city.copy(buildings = city.buildings + mine)
                plans += upkeepApproach(city, mine, shared).copy(capturedSha256 = "c".repeat(64))
            }
            val before = Gson().toJson(plans)
            fun at(p: CivPosition) = world.getBlockAt(p.x, p.y, p.z)
            val east = "minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]"
            for (x in -7..7) for (z in -9..3) {
                val y = when {
                    x < -1 && z <= -2 -> 76
                    x < -1 -> 77
                    x >= 2 || x == 1 && z >= 0 -> 79
                    else -> 78
                }
                for (i in 74 until y) world.getBlockAt(x, i, z).type = Material.DIRT
                val surface = when {
                    x == 0 && z == 0 -> "minecraft:oak_planks"
                    x == 1 && z == 0 || x == 2 && z == -1 -> east
                    x >= 1 && z >= 1 || x >= 2 && z < -1 || x < -1 && z > -2 -> CivsEntrancePath.GRASS
                    x < -1 || x in setOf(3, 5) && z == 0 -> "minecraft:coarse_dirt"
                    else -> "minecraft:dirt_path"
                }
                world.getBlockAt(x, y, z).blockData = Bukkit.createBlockData(surface)
            }
            var denied: CivPosition? = null
            val plugin = paper.createSimplePlugin("Auto3Bend")
            val native = CivsRoadWorld(plugin, { listOf(city) },
                { _, block, _ -> CivPosition(block.x, block.y, block.z) != denied }, { false })
            fun targets() = CivsRoadMaintenance.prepare(city, plans).targets
            fun work(target: CivRoadUpkeep) = native.captureRoadUpkeep(city, city.workers.single(), target)
            fun pay(target: CivRoadUpkeep) { city = pay(city, world, native, target) }
            val bend = targets().single { it.floor == CivPosition(1, 78, 0) && it.routeOverride != null }
            denied = CivPosition(2, 79, -1)
            work(bend) shouldBe null
            denied = null
            pay(bend)
            val corner = targets().single { it.floor == CivPosition(0, 78, 0) }
            at(corner.floor).type = Material.SPRUCE_PLANKS
            work(corner) shouldBe null
            at(corner.floor).type = Material.OAK_PLANKS
            val straight = targets().single { it.floor == CivPosition(3, 79, 0) }
            at(straight.floor).type = Material.OAK_PLANKS
            work(straight) shouldBe null
            at(straight.floor).type = Material.COARSE_DIRT
            fun jobs() = CivsRoadMaintenance.prepare(city, plans).jobs
            for (p in listOf(CivPosition(0, 78, 0), CivPosition(2, 79, 0), CivPosition(3, 79, 0), CivPosition(5, 79, 0))) {
                val target = jobs().single { it.floor == p }
                if (p.x == 2) {
                    // This paid road ends against the hut at z=1. The northern lane is already a stair.
                    requireNotNull(target.stairRow).lanes(target).map { it.floor }.toSet() shouldBe
                        setOf(p.copy(z = -1), p)
                    requireNotNull(work(target)).changes.single().position shouldBe p
                }
                pay(target)
            }
            for (z in -1..0) {
                val row = (0..5).map { x -> CivPosition(x, if (x < 2) 79 else 80, z) }
                at(CivPosition(2, 79, z)).blockData.asString shouldBe east
                (roadHalfStepWalk(world, row) != null && roadHalfStepWalk(world, row.reversed()) != null) shouldBe true
            }
            val passage = (-4..-2).flatMap { z -> listOf(CivPosition(-2, 77, z), CivPosition(-1, 78, z)) }
            fun stairs() = targets().filter { it.forkPartner != null }
            stairs().map { it.floor }.toSet() shouldBe passage.toSet()
            val first = stairs().first()
            val last = passage.last()
            val support = last.copy(y = last.y - 1)
            at(support).type = Material.AIR
            work(first) shouldBe null
            at(support).type = Material.DIRT
            denied = last
            work(first) shouldBe null
            denied = null
            if (withMine) beforeNextPlot(city, plugin, CivsRoadMaintenance.prepare(city, plans), first.floor)
            val rows = jobs().filter { it.forkPartner != null }
            rows.size shouldBe 2
            for (target in rows) {
                val changes = requireNotNull(work(target)).changes
                changes.map { it.position }.toSet() shouldBe passage.filter { it.x == target.floor.x }.toSet()
                changes.map { it.after }.distinct().size shouldBe 1
                pay(target)
            }
            for (z in -4..-2) {
                val row = listOf(-3 to 77, -2 to 78, -1 to 79, 0 to 79).map { (x, y) -> CivPosition(x, y, z) }
                (roadHalfStepWalk(world, row) != null && roadHalfStepWalk(world, row.reversed()) != null) shouldBe true
            }
            val retained = CivAutonomousAccess.from(city, plans)
            retained.routes[forester.id] shouldBe low
            if (withMine) retained.routes[UUID(0, 4)] shouldBe plans.last().terrain!!.route
            retained.routes[hut.id] shouldBe route.toMutableList().also { it[25] = CivPosition(1, 79, 0) }
            val network = CivsRoadMaintenance.prepare(city, retained)
            stairs().all { CivsRoadFork.current(city, retained, network, it) && work(it) == null } shouldBe true
            CivsEquipment.usableCount(city.workers.single(), "COBBLESTONE") shouldBe 53
            Gson().toJson(plans) shouldBe before
        }
    }

    test("repairing the two paid streets leaves a straight stair at the hut and one cross street at the lower bend") {
        replayAuto3(false)
    }

    test("Auto3 still connects the upper street after the mine shares the forester bend") {
        replayAuto3(true)
    }
})

class CivsRoadMaintenanceTest : FunSpec({
    test("one preparation validates adopted fallback once for every forecourt and nested standing query") {
        val base = upkeepCity()
        val siteId = "civs/v2/fixture/forecourt-validation"
        val site = JsonParser.parseString("""{"schematicId":"$siteId","level":1,"type":"HOUSE",
            "schematicBounds":{"min":[-3,-2,-7],"max":[3,8,-1]},
            "forecourt":["minecraft:dirt_path","minecraft:dirt_path","minecraft:dirt_path"]}""").asJsonObject
        val houses = listOf(0, 12).mapIndexed { index, x -> base.buildings.last().copy(
            id = UUID(316, index.toLong()), type = BuildingType.HOUSE, schematicId = siteId, transit = null,
            anchor = CivPosition(x, 64, 10), entrance = CivPosition(x, 65, 10),
            bounds = CivBox(CivPosition(x - 3, 62, 3), CivPosition(x + 3, 72, 9))) }
        val plan = CivSettlementPlan(1, 0, 48, emptyList(), mapOf(base.buildings.first().id.toString() to
            listOf(CivPosition(0, 65, 5), CivPosition(0, 65, 6))), emptyList(),
            listOf(CivBox(CivPosition(40, 64, 40), CivPosition(44, 64, 44))), listOf(0))
        val city = base.copy(buildings = base.buildings.dropLast(1) + houses, autonomy = CivAutonomy(plan = plan))
        val plans = houses.map { house -> upkeepApproach(city, house,
            (20 downTo 10).map { CivPosition(house.entrance.x, 65, it) }) }
        CivsSettlementPlans.current(city) shouldBe plan
        val access = CivAutonomousAccess.from(city, plans)
        val before = Gson().toJson(city to access)
        CivsWorksiteLayouts.installCatalog(mapOf(siteId to site))
        mockkObject(CivsSettlementPlans)
        try {
            val network = CivsRoadMaintenance.prepare(city, access, proposeCuts = false)
            verify(exactly = 1) { CivsSettlementPlans.current(city) }
            for (house in houses) {
                val expected = CivsWorksiteLayouts.forecourt(house).keys.filterTo(hashSetOf()) {
                    house != houses.first() || it.z != 7
                }
                network.targets.filter { it.source.id == house.id && it.floor.z in 7..9 }
                    .associate { it.floor to it.after } shouldBe expected.associateWith { "minecraft:dirt_path" }
            }
            Gson().toJson(city to access) shouldBe before
        } finally {
            unmockkObject(CivsSettlementPlans)
            CivsWorksiteLayouts.installCatalog(emptyMap())
        }
    }

    test("a straight entrance shares its grades with residents and preserves legacy receipts for its side approach") {
        val base = upkeepCity()
        val source = base.buildings.last().copy(type = BuildingType.HOUSE, rotation = 180, transit = null,
            anchor = CivPosition(0, 67, 6), entrance = CivPosition(0, 68, 6),
            bounds = CivBox(CivPosition(-10, 66, 7), CivPosition(6, 90, 20)))
        val city = base.copy(style = "nordic", buildings = base.buildings.dropLast(1) + source)
        val route = (0..6).map { CivPosition(2, 67, it) } + listOf(CivPosition(1, 68, 6), source.entrance)
        val plans = listOf(upkeepApproach(city, source, route))
        val before = Gson().toJson(city to plans)
        val network = CivsRoadMaintenance.prepare(city, plans)
        val apron = CivsAutonomousGeometry.approach(source).map { civsTerrainKey(it.x, it.z) }.toSet()
        val targets = network.targets.filter { civsTerrainKey(it.floor.x, it.floor.z) in apron }
        targets.size shouldBe 12
        val access = CivAutonomousAccess.from(city, plans)
        val reserved = access.standing(city, city.buildings[1].id)
        targets.forEach { target ->
            reserved[civsTerrainKey(target.floor.x, target.floor.z)] shouldBe target.floor.copy(y = target.floor.y + 1)
            target.route shouldBe route
            target.routeOverride shouldBe null
            target.validated(city)
            Gson().fromJson(Gson().toJson(target), CivRoadUpkeep::class.java).validated(city)
        }
        val centre = targets.single { it.floor.x == 0 && it.floor.z == 5 }
        centre.after shouldBe "minecraft:spruce_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]"
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use {
            val straight = Bukkit.createBlockData(centre.after)
            for (corner in listOf("outer_left", "outer_right")) {
                val reshaped = Bukkit.createBlockData(centre.after.replace("straight", corner))
                CivsRoadMaintenance.sameSurface(centre, reshaped, straight) shouldBe false
            }
            CivsRoadMaintenance.sameSurface(centre, straight, straight) shouldBe true
        }
        val legacy = centre.copy(after = "minecraft:spruce_stairs[facing=west,half=bottom,shape=outer_left,waterlogged=false]",
            neighbours = centre.neighbours.map { if (it.x == 1) it.copy(y = 66) else it })
        Gson().fromJson(Gson().toJson(legacy), CivRoadUpkeep::class.java).validated(city)
        val travel = CivsPaths.RetainedRoads.from(city, access)
        (CivPosition(0, 67, 5) in travel) shouldBe true
        (CivPosition(2, 66, 6) in travel) shouldBe false
        access.routes.getValue(source.id) shouldBe route
        val missing = targets.single { it.floor.x == -1 && it.floor.z == 3 }
        missing.floor.y shouldBe 66
        shouldThrow<IllegalArgumentException> { missing.copy(floor = missing.floor.copy(y = 67)).validated(city) }
        shouldThrow<IllegalArgumentException> { missing.copy(floor = missing.floor.copy(x = -2)).validated(city) }
        Gson().toJson(city to plans) shouldBe before
    }

    test("a straight entrance does not displace an overlapping road, parcel or another paid approach") {
        val base = upkeepCity()
        val source = base.buildings.last().copy(type = BuildingType.HOUSE, rotation = 180, transit = null,
            anchor = CivPosition(0, 67, 6), entrance = CivPosition(0, 68, 6),
            bounds = CivBox(CivPosition(-3, 66, 7), CivPosition(3, 74, 13)))
        val own = (0..6).map { CivPosition(2, 67, it) } + listOf(CivPosition(1, 68, 6), source.entrance)
        val shared = CivPosition(1, 67, 5)
        val road = base.buildings.last().copy(id = UUID(0, 520), anchor = shared,
            bounds = CivBox(shared.copy(y = 66), shared), entrance = shared, transit = listOf(shared))
        val parcel = source.copy(id = UUID(0, 521), entrance = CivPosition(-8, 67, 5),
            bounds = CivBox(CivPosition(-7, 66, 5), shared.copy(y = 75)))
        val other = parcel.copy(bounds = CivBox(CivPosition(-12, 66, 6), CivPosition(-8, 75, 9)))
        for (neighbour in listOf(road, parcel, other)) {
            val city = base.copy(buildings = base.buildings.dropLast(1) + listOf(source, neighbour))
            val plans = mutableListOf(upkeepApproach(city, source, own))
            if (neighbour == other)
                plans += upkeepApproach(city, other, (shared.x downTo other.entrance.x).map { CivPosition(it, 67, 5) })
            if (neighbour == road) plans += CivPlacementPlan(road.id, city.id, city.worldId, road,
                listOf(CivPlanBlock(shared.copy(y = 66), "minecraft:stone", "minecraft:cobblestone")))
            val targets = CivsRoadMaintenance.prepare(city, plans, proposeCuts = false).targets
            targets.none { it.source == source && it.floor == shared && it.after.contains("_stairs") } shouldBe true
            val access = CivAutonomousAccess.from(city, plans)
            access.entrancePath(city, source, own) shouldBe null
            (CivPosition(2, 66, 6) in CivsPaths.RetainedRoads.from(city, access)) shouldBe true
        }
    }

    test("ordinary road repair finishes each whole canonical apron before another entrance or distant shoulders") {
        val base = upkeepCity()
        val houses = listOf(10, 0).mapIndexed { index, x ->
            base.buildings.last().copy(id = UUID(0, 30L + index), type = BuildingType.HOUSE, rotation = 180,
                anchor = CivPosition(x, 63, 5), entrance = CivPosition(x, 64, 4), transit = null,
                bounds = CivBox(CivPosition(x - 2, 63, 5), CivPosition(x + 2, 69, 8)), schematicId = "fixture/house")
        }
        val city = base.copy(buildings = base.buildings.dropLast(1) + houses)
        val plans = houses.map { house ->
            upkeepApproach(city, house, (0..4).map { z -> CivPosition(house.entrance.x, 64, z) })
        }
        val before = Gson().toJson(city to plans)
        val network = CivsRoadMaintenance.prepare(city, plans)
        val aprons = houses.associate { house -> house.id to (1..4).flatMap { z ->
            (-1..1).map { dx -> CivPosition(house.entrance.x + dx, 63, z) }
        }.toSet() }
        houses.forEach { house ->
            CivsAutonomousGeometry.approach(house).map { it.copy(y = 63) }.toSet() shouldBe aprons.getValue(house.id)
            network.targets.filter { it.source.id == house.id && it.floor in aprons.getValue(house.id) }
                .map { it.floor }.toSet() shouldBe aprons.getValue(house.id)
        }
        val expected = houses.flatMap { house -> (-1..4).flatMap { z ->
            (-1..1).map { dx -> CivPosition(house.entrance.x + dx, 63, z) }
        } }.toSet()
        network.targets.size shouldBe 36
        network.targets.map { it.floor }.toSet() shouldBe expected
        network.targets.forEach { target ->
            target.route shouldBe plans.single { it.building.id == target.source.id }.terrain!!.route
            target.routeOverride shouldBe null
            target.validated(city)
        }
        val apronFloors = aprons.values.flatten().toSet()
        val nonApron = network.targets.filter { it.floor !in apronFloors }
        nonApron.map { it.floor } shouldBe listOf(
            CivPosition(10, 63, 0), CivPosition(0, 63, 0),
            CivPosition(9, 63, 0), CivPosition(10, 63, -1), CivPosition(11, 63, 0),
            CivPosition(-1, 63, 0), CivPosition(0, 63, -1), CivPosition(1, 63, 0),
            CivPosition(9, 63, -1), CivPosition(11, 63, -1), CivPosition(-1, 63, -1), CivPosition(1, 63, -1))
        Gson().toJson(city to plans) shouldBe before
        withClue("ordered source IDs: ${network.targets.map { it.source.id }}") {
            network.targets.take(24).map { it.source.id } shouldBe houses.flatMap { house -> List(12) { house.id } }
        }
        network.targets.take(24).map { it.floor }.toSet() shouldBe apronFloors
        network.targets.drop(24) shouldBe nonApron
    }

    test("ordinary road repair reaches a building entrance before distant damaged approach columns") {
        val (city, plans) = upkeepShoulderCrossing()
        val worker = city.workers.single()
        val native = mockk<CivsWorld>()
        val maintenance = CivsRoadMaintenance(native, currentTick = { 0 })
        maintenance.publish(city, CivsRoadMaintenance.prepare(city, plans))
        every { native.captureRoadUpkeep(any(), any(), any()) } answers {
            val target = thirdArg<CivRoadUpkeep>()
            CivWorldWork(worker.id, worker.completedCycles, requireNotNull(worker.assignment),
                target.floor.copy(x = target.floor.x + 1, y = target.floor.y + 1),
                listOf(CivPlanBlock(target.floor, "minecraft:grass_block[snowy=false]", target.after)),
                status = "repairing-road", focus = target.floor, upkeep = target)
        }

        val entry = city.buildings[1].entrance.let { it.copy(y = it.y - 1) }
        requireNotNull(maintenance.plan(city, worker)).upkeep?.floor shouldBe entry
        verify(exactly = 1) { native.captureRoadUpkeep(any(), any(), any()) }
    }

    test("background surface observations cannot starve a builder's pending ordinary road repair") {
        var tick = 0
        val base = upkeepCity()
        val road = base.buildings.last().copy(bounds = CivBox(CivPosition(0, 63, 0), CivPosition(15, 65, 0)),
            transit = (0..15).map { CivPosition(it, 64, 0) })
        val city = base.copy(buildings = base.buildings.dropLast(1) + road)
        val plan = CivPlacementPlan(road.id, city.id, city.worldId, road, road.transit!!.map {
            CivPlanBlock(it.copy(y = it.y - 1), "minecraft:stone", "minecraft:cobblestone")
        })
        val network = CivsRoadMaintenance.prepare(city, listOf(plan))
        network.targets.size shouldBe 16
        val pending = network.targets[8]
        pending.validated(city)
        val before = Gson().toJson(city to network)
        val worker = city.workers.single()
        val native = mockk<CivsWorld>()
        val probes = mutableListOf<Pair<Int, CivPosition>>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            val target = thirdArg<CivRoadUpkeep>()
            probes += tick to target.floor
            if (target == pending) CivWorldWork(worker.id, worker.completedCycles, worker.assignment!!,
                target.floor.copy(x = target.floor.x + 1, y = target.floor.y + 1),
                listOf(CivPlanBlock(target.floor, "minecraft:grass_block[snowy=false]", target.after)),
                status = "repairing-road", focus = target.floor, upkeep = target) else null
        }
        val maintenance = CivsRoadMaintenance(native, registerSurface = { _, _ -> }, currentTick = { tick })
        maintenance.publish(city, network)
        val selected = mutableListOf<CivWorldWork>()
        repeat(4) {
            tick++
            maintenance.plan(city, worker)?.let(selected::add)
            tick++
            maintenance.backfillSurfaces(city)
        }
        probes.filter { it.first % 2 == 0 }.any { it.second == pending.floor } shouldBe true
        probes.groupBy { it.first }.values.all { it.size <= 8 } shouldBe true
        withClue("native probes per tick: $probes") {
            selected.any { it.upkeep == pending } shouldBe true
        }
        Gson().toJson(city to network) shouldBe before
    }

    val reports = listOf(Material.AIR, Material.WATER, Material.CHEST, Material.DIRT_PATH).map { it to false } +
        (Material.AIR to true)
    for ((surface, prepared) in reports)
    test("a reported $surface on the paid road earns only the ordinary native repair, prepared=$prepared") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("road-report").also(paper.server::addWorld)
            for (x in -1..2) for (z in -1..1) world.loadChunk(x, z)
            val base = upkeepCity().copy(worldId = world.uid, stock = Stock(), inventory = CivInventory(CivStorageMode.PHYSICAL))
            val (city, saved) = if (prepared) upkeepReportedCentre(base) else upkeepReportedRoad(base)
            val network = CivsRoadMaintenance.prepare(city, listOf(saved))
            for (target in network.targets) with(target.floor) {
                world.getBlockAt(x, y, z).blockData = Bukkit.createBlockData(target.after)
            }
            val missing = if (prepared) network.targets.single { it.preparedCentre } else network.targets.last()
            missing.requirePreparedCap shouldBe false
            (network.targets.indexOf(missing) >= 8) shouldBe true
            val floor = missing.floor.let { world.getBlockAt(it.x, it.y, it.z) }.also { it.type = surface }
            val worker = city.workers.single()
            val plugin = paper.createSimplePlugin("RoadReport")
            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                CivsWorld(plugin, tasks, { 0L }) { listOf(city) }.use { native ->
                    val maintenance = CivsRoadMaintenance(native, currentTick = { 0 })
                    maintenance.publish(city, network)
                    maintenance.reportMissingSurface(city, missing.floor)
                    maintenance.requirements(city) shouldBe emptyMap()
                    val work = maintenance.plan(city, worker)
                    floor.type shouldBe surface
                    if (surface == Material.AIR) {
                        val captured = requireNotNull(work)
                        captured.upkeep?.floor shouldBe missing.floor
                        captured.changes shouldBe listOf(CivPlanBlock(missing.floor, "minecraft:air", missing.after))
                        captured.inputs shouldBe mapOf("COBBLESTONE" to 1L)
                        captured.outputs shouldBe emptyMap()
                        native.validateRoadUpkeep(city, captured)
                        shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(city, captured, 3_000) }
                        val equipped = CivsEquipment.replace(worker, MutableList<CivResidentItem?>(CivsEquipment.SLOTS) { null }
                            .also { it[CivsEquipment.BAG] = CivResidentItem("COBBLESTONE", 1) })
                        val completed = CivsRoadMaintenance.complete(city.copy(workers = listOf(equipped)), captured, 3_000)
                        CivsEquipment.usableCount(completed.workers.single(), "COBBLESTONE") shouldBe 0
                        completed.workers.single().skills shouldBe worker.skills
                    } else {
                        work shouldBe null
                        maintenance.requirements(city) shouldBe emptyMap()
                    }
                }
            }
        }
    }

    test("road reports share the ordinary quota, deduplicate and leave the cursor moving") {
        val (city, saved) = upkeepReportedRoad(upkeepCity())
        val network = CivsRoadMaintenance.prepare(city, listOf(saved))
        val floors = network.targets.map { it.floor }
        val worker = city.workers.single()
        var tick = 0
        val probes = mutableListOf<CivPosition>()
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any()) } answers {
            probes += thirdArg<CivRoadUpkeep>().floor
            null
        }
        val maintenance = CivsRoadMaintenance(native, currentTick = { tick })
        maintenance.publish(city, network)
        maintenance.reportMissingSurface(city, floors[24].copy(y = floors[24].y + 1))
        repeat(5) { maintenance.reportMissingSurface(city, floors[24]) }
        maintenance.reportMissingSurface(city, floors[31])
        probes shouldBe emptyList()

        fun planAt(at: Int): List<CivPosition> {
            tick = at
            probes.clear()
            maintenance.plan(city, worker) shouldBe null
            return probes.toList()
        }

        planAt(0) shouldBe listOf(floors[0], floors[24]) + floors.subList(1, 7)
        maintenance.reportMissingSurface(city, floors[24])
        maintenance.reportMissingSurface(city, floors[31])
        planAt(1) shouldBe floors.subList(7, 15)

        tick = 500
        maintenance.reportMissingSurface(city, floors[24])
        // A newly prepared network replaces the observation, even if its layout is equal.
        maintenance.publish(city, CivsRoadMaintenance.prepare(city, listOf(saved)))
        planAt(500) shouldBe floors.subList(15, 23)

        maintenance.reportMissingSurface(city, floors[31])
        planAt(1_000) shouldBe floors.subList(23, 31)

        tick = 1_001
        maintenance.reportMissingSurface(city, floors[0])
        planAt(1_001) shouldBe listOf(floors[31]) + floors.subList(0, 7)
    }

    for (adjacent in listOf(false, true))
    test("waiting towns check road reports with one probe each, adjacent=$adjacent") {
        var tick = 0
        val native = mockk<CivsWorld>()
        val probes = mutableListOf<Triple<Int, UUID, CivPosition>>()
        every { native.captureRoadUpkeep(any(), any(), any()) } answers {
            probes += Triple(tick, firstArg<Settlement>().id, thirdArg<CivRoadUpkeep>().floor)
            null
        }
        val maintenance = CivsRoadMaintenance(native, currentTick = { tick })
        val towns = (0L..1L).map { index ->
            val base = upkeepCity()
            val (city, saved) = upkeepReportedRoad(base.copy(id = UUID(82, index), worldId = UUID(83, index),
                workers = listOf(base.workers.single().copy(id = UUID(84, index)))))
            val network = CivsRoadMaintenance.prepare(city, listOf(saved))
            maintenance.publish(city, network)
            city to network.targets.map { it.floor }
        }
        towns.forEach { (city, _) -> maintenance.plan(city, city.workers.single()) shouldBe null }
        val warmProbes = probes.groupingBy { it.second }.eachCount()
        warmProbes shouldBe mapOf(towns.first().first.id to 8)
        probes.clear()
        for ((city, floors) in towns) {
            val ordinary = warmProbes[city.id] ?: 0
            maintenance.reportMissingSurface(city, floors[if (adjacent) ordinary + 1 else 24])
        }
        for (frame in 1..3) {
            tick = frame
            towns.forEach { (city, _) -> maintenance.plan(city, city.workers.single()) shouldBe null }
        }
        probes.groupingBy { it.first }.eachCount() shouldBe mapOf(1 to 2, 2 to 2, 3 to 2)
        for ((city, floors) in towns) {
            val ordinary = warmProbes[city.id] ?: 0
            val expected = if (adjacent) floors.subList(ordinary, ordinary + 3)
                else listOf(floors[ordinary], floors[24], floors[ordinary + 1])
            probes.filter { it.second == city.id }.map { it.third } shouldBe expected
        }
    }

    test("a cleanup receipt keeps pending cleanup ahead of drained healthy and transient checks while grades retry first") {
        val (city, plans) = upkeepGradeCleanupFixture()
        val network = CivsRoadMaintenance.prepare(city, plans)
        val grades = network.jobs.filter { it.routeOverride != null }
        val cleanup = network.targets.filter { it.wallCleanup != null }
        (grades.isNotEmpty() && cleanup.size >= 5) shouldBe true
        (grades + cleanup).forEach { it.validated(city) }
        val (healthy0, healthy1, transient, first, pending) = cleanup.take(5)
        val capturable = mutableSetOf(first, pending)
        var tick = 0
        val probes = mutableListOf<Pair<Int, CivRoadUpkeep>>()
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            val target = thirdArg<CivRoadUpkeep>()
            val builder = secondArg<CivWorker>()
            probes += tick to target
            if (target !in capturable) null else CivWorldWork(builder.id, builder.completedCycles, builder.assignment!!,
                target.floor.copy(x = target.floor.x + 1, y = target.floor.y + 1),
                listOf(CivPlanBlock(target.floor, target.wallCleanup!!.authored.after, target.after)),
                status = "repairing-road", focus = target.floor, upkeep = target)
        }
        val maintenance = CivsRoadMaintenance(native, currentTick = { tick })
        maintenance.publish(city, network)
        fun nextWork(snapshot: Settlement): CivWorldWork {
            repeat(network.targets.size + 1) {
                tick++
                maintenance.plan(snapshot, snapshot.workers.single())?.let { return it }
            }
            error("No cleanup selected within one finite pass")
        }
        fun labels(targets: List<CivRoadUpkeep>) = targets.map { target -> when (target) {
            healthy0 -> "H0"
            healthy1 -> "H1"
            transient -> "T"
            first -> "A"
            pending -> "B"
            else -> if (target in grades) "G${grades.indexOf(target)}" else "C${cleanup.indexOf(target)}"
        } }

        val firstWork = nextWork(city)
        firstWork.upkeep shouldBe first
        probes.map { it.second } shouldBe grades + listOf(healthy0, healthy1, transient, first)
        val afterFirst = CivsRoadMaintenance.complete(city, firstWork, 3_000)
        CivRoadUpkeepReceipt(city.workers.single(), city.stock, firstWork, 3_000).validated(afterFirst)
        capturable.remove(first)
        maintenance.upkeepRetired(afterFirst, first)

        val nextStart = probes.size
        val pendingWork = nextWork(afterFirst)
        pendingWork.upkeep shouldBe pending
        val afterReceiptProbes = probes.drop(nextStart).map { it.second }
        withClue("gradeCount=${grades.size}, targetCount=${network.targets.size}, after A probes=${labels(afterReceiptProbes)}, expected=${labels(grades + pending)}") {
            (afterReceiptProbes == grades + pending) shouldBe true
        }
        val afterPending = CivsRoadMaintenance.complete(afterFirst, pendingWork, 6_000)
        CivRoadUpkeepReceipt(afterFirst.workers.single(), afterFirst.stock, pendingWork, 6_000).validated(afterPending)
        capturable.remove(pending)
        maintenance.upkeepRetired(afterPending, pending)
        capturable.add(transient)

        val retryStart = probes.size
        nextWork(afterPending).upkeep shouldBe transient
        val retried = probes.drop(retryStart).map { it.second }
        retried.count { it == transient } shouldBe 1
        retried.filter { it.wallCleanup != null }.groupingBy { it }.eachCount().values.all { it == 1 } shouldBe true
        probes.groupBy { it.first }.values.all { it.size <= 8 } shouldBe true
    }

    test("terrain grades precede wall cleanup both on admission and after a cleanup receipt rebuilds the queue") {
        val (city, plans) = upkeepGradeCleanupFixture()
        val auto4Start = CivPosition(12562, 70, 10386)
        val worker = city.workers.single()
        val source = plans.first().building
        val route = plans.first().terrain!!.route
        val network = CivsRoadMaintenance.prepare(city, plans)
        val grades = network.jobs.filter { it.routeOverride != null }
        val cleanup = network.targets.filter { it.wallCleanup != null }
        (grades.isNotEmpty() && cleanup.isNotEmpty()) shouldBe true
        grades.forEach { it.validated(city) }
        cleanup.forEach { it.validated(city) }
        network.jobs.indexOf(grades.last()) shouldBe grades.lastIndex
        (network.jobs.indexOf(grades.last()) < network.jobs.indexOf(cleanup.first())) shouldBe true
        network.targets.take(grades.size) shouldBe grades.map { it.copy(stairRow = null) }

        var tick = 0
        var gradeAvailable = false
        val probes = mutableListOf<CivRoadUpkeep>()
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            val target = thirdArg<CivRoadUpkeep>()
            val builder = secondArg<CivWorker>()
            probes += target
            if (target.routeOverride != null && !gradeAvailable) null
            else if (target.routeOverride == null && target.wallCleanup == null) null
            else CivWorldWork(builder.id, builder.completedCycles, builder.assignment!!,
                target.floor.copy(x = target.floor.x + 1, y = target.floor.y + 1),
                listOf(CivPlanBlock(target.floor, target.wallCleanup?.authored?.after ?: "minecraft:dirt", target.after)),
                status = "repairing-road", focus = target.floor, upkeep = target)
        }
        val maintenance = CivsRoadMaintenance(native, registerSurface = { _, _ -> }, currentTick = { tick })
        maintenance.publish(city, network)
        var work: CivWorldWork? = null
        repeat(4) { if (work == null) { tick++; work = maintenance.plan(city, worker) } }
        probes.first() shouldBe grades.first()
        val wallWork = requireNotNull(work)
        (wallWork.upkeep!!.wallCleanup != null) shouldBe true
        val after = CivsRoadMaintenance.complete(city, wallWork, 3_000)
        CivRoadUpkeepReceipt(worker, city.stock, wallWork, 3_000).validated(after)
        maintenance.upkeepRetired(after, wallWork.upkeep!!)
        gradeAvailable = true
        probes.clear()
        tick++
        val resumed = requireNotNull(maintenance.plan(after, after.workers.single()))
        resumed.upkeep shouldBe grades.first()
        probes.single() shouldBe grades.first()

        // Once a terrace is committed, its remaining grade columns still precede cosmetic work.
        val committed = city.copy(roadRouteOverrides = mapOf(source.id.toString() to grades.first().routeOverride!!))
        val retained = CivsRoadMaintenance.prepare(committed, plans).targets
        val oldProfile = CivsAutonomousTerraform.roadProfile(route)
        val changedFloors = CivsAutonomousTerraform.roadProfile(grades.first().routeOverride!!.route)
            .filter { (key, p) -> oldProfile[key]?.y != p.y }.values.toSet()
        val finish = retained.filter { it.routeOverride == null && it.wallCleanup == null && it.floor in changedFloors }
        (finish.isNotEmpty()) shouldBe true
        val firstCleanup = retained.indexOfFirst { it.wallCleanup != null }
        (firstCleanup >= 0 && finish.all { retained.indexOf(it) < firstCleanup }) shouldBe true
        val flushPoints = listOf(CivPosition(12562, 70, 10391), CivPosition(12562, 71, 10398))
        for (actual in flushPoints) {
            val local = actual.copy(x = actual.x - auto4Start.x, z = actual.z - auto4Start.z)
            val target = retained.single { it.floor == local && it.source.id == source.id }
            oldProfile[civsTerrainKey(local.x, local.z)] shouldBe local
            (retained.indexOf(target) < firstCleanup) shouldBe true
            if (actual.z == 10391) target.after shouldBe
                "minecraft:oak_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]"
            else target.after shouldBe "minecraft:dirt_path"
        }
        val banks = retained.filter { it.source.id == source.id && it.terraceBank() }
        (banks.isNotEmpty()) shouldBe true
        banks.all { retained.indexOf(it) < firstCleanup } shouldBe true
    }

    test("an Auto1 crossing shoulder keeps its owner's straight descent despite a second lower neighbour") {
        val (city, plans, floor) = upkeepShoulderCrossing()
        val before = Gson().toJson(city to plans)
        val target = CivsRoadMaintenance.prepare(city, plans).targets.single { it.floor == floor }
        target.source.id shouldBe city.buildings[1].id
        target.neighbours.toSet() shouldBe setOf(CivPosition(2, 66, 0), CivPosition(0, 67, 0),
            CivPosition(1, 66, 1), CivPosition(1, 68, -1))
        target.after shouldBe "minecraft:spruce_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]"
        target.validated(city)
        Gson().fromJson(Gson().toJson(target), CivRoadUpkeep::class.java).validated(city)
        // The old null-ordered shoulder finish is still a valid persisted witness after the calculation changes.
        val legacy = Gson().fromJson(Gson().toJson(target.copy(after = "minecraft:dirt_path")), CivRoadUpkeep::class.java)
        legacy.validated(city)
        Gson().toJson(city to plans) shouldBe before
    }

    test("a foreign paid centreline grade defers new shoulder work while old receipts remain recoverable") {
        val (city, plans, floor) = upkeepShoulderCrossing()
        val foreign = plans.last()
        val route = foreign.terrain!!.route.take(5) + listOf(CivPosition(3, 68, 1), CivPosition(2, 68, 1),
            CivPosition(1, 68, 1), CivPosition(1, 68, 2), CivPosition(2, 68, 2), CivPosition(3, 68, 2),
            CivPosition(4, 67, 2), CivPosition(5, 67, 2), CivPosition(6, 67, 2), CivPosition(7, 67, 2),
            CivPosition(7, 67, 3), foreign.building.entrance)
        val retained = plans.dropLast(1) + upkeepApproach(city, foreign.building, route)
        val before = Gson().toJson(city to retained)
        // Public prepare in .295 emitted this witness when east was the only lower global neighbour.
        val legacy = CivRoadUpkeep(city.id, city.worldId, city.owner, plans.first().id, plans.first().building, floor,
            "minecraft:spruce_stairs[facing=west,half=bottom,shape=straight,waterlogged=false]",
            plans.first().terrain!!.route, listOf(CivPosition(2, 66, 0), CivPosition(0, 67, 0),
                CivPosition(1, 67, 1), CivPosition(1, 68, -1)))
        legacy.validated(city)
        Gson().fromJson(Gson().toJson(legacy), CivRoadUpkeep::class.java).validated(city)
        shouldThrow<IllegalArgumentException> {
            legacy.copy(after = "minecraft:spruce_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]").validated(city)
        }
        val result = CivsRoadMaintenance.prepare(city, retained)
        result.targets.none { it.floor == floor } shouldBe true
        (result.deferredDescent != null) shouldBe true
        Gson().toJson(city to retained) shouldBe before
    }

    test("ordered shoulders reject conflicting own profiles and ambiguous perpendicular descents") {
        val floor = CivPosition(1, 67, 0)
        val ambiguous = listOf(CivPosition(0, 67, 1), CivPosition(0, 68, 0), CivPosition(0, 68, -1),
            CivPosition(1, 68, -1), CivPosition(2, 67, -1))
        CivsAutonomousTerraform.roadProfileContains(ambiguous, floor) shouldBe true
        CivsAutonomousTerraform.roadProfileContains(ambiguous, CivPosition(1, 66, 1)) shouldBe true
        CivsAutonomousTerraform.roadProfileContains(ambiguous, CivPosition(2, 66, 0)) shouldBe true
        CivsSettlementLayout.routeDownhill(floor, ambiguous) shouldBe null
        val conflicting = listOf(CivPosition(0, 68, 0), CivPosition(0, 67, 1), CivPosition(0, 67, 2),
            CivPosition(1, 68, 2), CivPosition(1, 68, 1))
        CivsAutonomousTerraform.roadProfileContains(conflicting, floor) shouldBe true
        CivsAutonomousTerraform.roadProfileContains(conflicting, CivPosition(1, 66, 1)) shouldBe false
        CivsSettlementLayout.routeDownhill(floor, conflicting) shouldBe null
        // Existing centreline ambiguity still has no preferred descent.
        CivsSettlementLayout.routeDownhill(CivPosition(0, 67, 0),
            listOf(CivPosition(-1, 67, 0), CivPosition(0, 68, 0), CivPosition(1, 67, 0))) shouldBe null
    }

    test("physical Auto road upkeep consumes one carried cobblestone without closed stock or production credit") {
        val base = upkeepCity()
        val worker = CivsEquipment.replace(base.workers.single(), MutableList<CivResidentItem?>(CivsEquipment.SLOTS) { null }
            .also { it[CivsEquipment.BAG] = CivResidentItem("COBBLESTONE", 2) })
        val city = CivsRules.validate(base.copy(stock = Stock(), inventory = CivInventory(CivStorageMode.PHYSICAL),
            workers = listOf(worker)))
        CivsRoadMaintenance.eligible(city) shouldBe true
        val work = upkeepWork(city).copy(inputs = mapOf("COBBLESTONE" to 1L))
        val after = CivsRoadMaintenance.complete(city, work, 3_000)
        after.stock shouldBe Stock()
        CivsEquipment.usableCount(after.workers.single(), "COBBLESTONE") shouldBe 1
        after.workers.single().skills shouldBe worker.skills
        after.workers.single().completedCycles shouldBe 1L
        val receipt = CivRoadUpkeepReceipt(worker, city.stock, work, 3_000)
        receipt.before(after) shouldBe city
        receipt.validated(after)
        Gson().fromJson(Gson().toJson(receipt), CivRoadUpkeepReceipt::class.java).validated(after)
        shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(city, work.copy(inputs = emptyMap()), 3_000) }
        shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(city.copy(
            workers = listOf(worker.copy(items = null, inventory = emptyMap()))), work, 3_000) }
        CivsRoadMaintenance.eligible(city.copy(autonomy = null)) shouldBe false
    }

    test("native upkeep requests supplies only after a damaged column is captured and drops stale worker requests") {
        var tick = 0
        val native = mockk<CivsWorld>()
        val maintenance = CivsRoadMaintenance(native) { tick }
        val city = upkeepCity().copy(stock = Stock(), inventory = CivInventory(CivStorageMode.PHYSICAL))
        val worker = city.workers.single()
        val work = upkeepWork(city)
        val road = city.buildings.last()
        val retained = CivPlacementPlan(road.id, city.id, city.worldId, road, work.changes)
        maintenance.publish(city, CivsRoadMaintenance.prepare(city, listOf(retained)))
        maintenance.requirements(city) shouldBe emptyMap()
        every { native.captureRoadUpkeep(any(), any(), any()) } returns null
        maintenance.plan(city, worker) shouldBe null
        maintenance.requirements(city) shouldBe emptyMap()
        tick++
        every { native.captureRoadUpkeep(any(), any(), any()) } returns work
        every { native.roadUpkeepPending(any(), any()) } returns true
        maintenance.plan(city, worker) shouldBe work.copy(inputs = mapOf("COBBLESTONE" to 1L))
        maintenance.requirements(city) shouldBe mapOf(worker.id to mapOf("COBBLESTONE" to 1L))
        maintenance.requirements(city.copy(workers = listOf(worker.copy(completedCycles = 1)))) shouldBe emptyMap()
        maintenance.requirements(city.copy(autonomy = CivAutonomy(paused = true))) shouldBe emptyMap()
        maintenance.requirements(city.copy(autonomy = null)) shouldBe emptyMap()
        maintenance.invalidate(worker.id)
        maintenance.requirements(city) shouldBe emptyMap()
    }

    test("native upkeep receipt binds the exact local hut debit and rejects unpaid or foreign supplies") {
        val city = upkeepCity().copy(stock = Stock(), inventory = CivInventory(CivStorageMode.PHYSICAL))
        val work = upkeepWork(city).copy(inputs = mapOf("COBBLESTONE" to 1L))
        val worker = city.workers.single()
        val hut = city.building(work.buildingId)!!
        val debit = CivInventorySlotChange(hut.anchor, "CHEST", 0, CivPlainItem("COBBLESTONE", 2), CivPlainItem("COBBLESTONE", 1))
        val after = CivsRoadMaintenance.complete(city, work, 3_000, nativePaid = true)
        val receipt = CivRoadUpkeepReceipt(worker, city.stock, work, 3_000)
        receipt.validated(after, listOf(debit))
        for (invalid in listOf(emptyList(), listOf(debit.copy(container = city.buildings.first().anchor)),
            listOf(debit.copy(after = null)), listOf(debit.copy(before = null, after = CivPlainItem("COBBLESTONE", 1))),
            listOf(debit.copy(before = CivPlainItem("STONE", 2), after = CivPlainItem("STONE", 1)))))
            shouldThrow<IllegalArgumentException> { receipt.validated(after, invalid) }
        shouldThrow<IllegalArgumentException> { receipt.validated(after.copy(stock = Stock(stone = 1)), listOf(debit)) }
    }

    test("Auto2 short saved hill is flattened once for compatible paid owners and survives exact receipt replay") {
        val originalRoute = listOf(64, 64, 64, 65, 66, 67, 67, 67, 66, 65, 64, 64, 64)
            .mapIndexed { z, y -> CivPosition(0, y, z) }
        val base = upkeepCity()
        val source = base.buildings.last().copy(type = BuildingType.HOUSE, anchor = CivPosition(0, 63, 20),
            bounds = CivBox(CivPosition(0, 63, 20), CivPosition(5, 69, 25)), entrance = originalRoute.last(), transit = null,
            schematicId = CivsBlueprints.schematicId(base.style, BuildingType.HOUSE, 1))
        val otherRoute = originalRoute + (1..5).map { CivPosition(it, 64, 12) }
        val other = source.copy(id = UUID(0, 40), type = BuildingType.FORESTER, anchor = CivPosition(30, 63, 20),
            bounds = CivBox(CivPosition(30, 63, 20), CivPosition(35, 69, 25)), entrance = otherRoute.last(),
            schematicId = CivsBlueprints.schematicId(base.style, BuildingType.FORESTER, 1))
        val town = base.copy(buildings = base.buildings.dropLast(1) + source + other)
        val plans = listOf(upkeepApproach(town, source, originalRoute), upkeepApproach(town, other, otherRoute))
        val retained = Gson().toJson(plans)
        val first = CivsRoadMaintenance.prepare(town, plans).targets.single { it.routeOverride != null }
        first.routeOverride!!.route.map { it.y } shouldBe List(13) { 64 }
        first.linkedRouteOverrides!!.keys shouldBe setOf(other.id.toString())
        first.after shouldBe "minecraft:dirt_path"
        val worker = town.workers.single()
        val work = CivWorldWork(worker.id, worker.completedCycles, worker.assignment!!, CivPosition(0, 64, 2),
            listOf(CivPlanBlock(first.floor, "minecraft:dirt", first.after)),
            status = "repairing-road", focus = first.floor, upkeep = first)
        val after = CivsRoadMaintenance.complete(town, work, 3_000)
        after.stock.stone shouldBe town.stock.stone - 1
        after.workers.single().skills shouldBe worker.skills
        after.roadRouteOverrides!!.keys shouldBe setOf(source.id.toString(), other.id.toString())
        val receipt = CivRoadUpkeepReceipt(worker, town.stock, work, 3_000)
        receipt.before(after) shouldBe town
        Gson().fromJson(Gson().toJson(receipt), CivRoadUpkeepReceipt::class.java).validated(after)
        CivsRules.validate(Gson().fromJson(Gson().toJson(after), Settlement::class.java)) shouldBe after
        CivAutonomousAccess.from(after, plans).routes.values.all { route -> route.all { it.y == 64 } } shouldBe true
        Gson().toJson(plans) shouldBe retained
        CivsRoadMaintenance.prepare(after, plans).targets.none { it.routeOverride != null } shouldBe true

        // A genuine crossing and an authored road keep their paid grade, even on the same small hill.
        val crossingRoute = (-3..5).map { CivPosition(it, 67, 6) }
        val crossing = other.copy(entrance = crossingRoute.last())
        val crossed = town.copy(buildings = town.buildings.dropLast(1) + crossing)
        CivsRoadMaintenance.prepare(crossed, listOf(plans.first(), upkeepApproach(crossed, crossing, crossingRoute)))
            .targets.none { it.routeOverride != null } shouldBe true
        val road = base.buildings.last().copy(id = UUID(0, 41), anchor = CivPosition(0, 66, 6),
            bounds = CivBox(CivPosition(0, 66, 6), CivPosition(0, 68, 6)), entrance = CivPosition(0, 67, 6),
            transit = listOf(CivPosition(0, 67, 6)))
        val withRoad = town.copy(buildings = town.buildings + road)
        val roadPlan = CivPlacementPlan(road.id, withRoad.id, withRoad.worldId, road,
            listOf(CivPlanBlock(road.anchor, "minecraft:stone", "minecraft:cobblestone")))
        CivsRoadMaintenance.prepare(withRoad, plans + roadPlan).targets.none { it.routeOverride != null } shouldBe true

        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("upkeep-short-hill", collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString)) roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val oldProfile = CivsAutonomousTerraform.roadProfile(originalRoute)
            val levels = oldProfile.mapValues { it.value.y }
            for (floor in oldProfile.values) {
                for (y in 64..floor.y) world.getBlockAt(floor.x, y, floor.z).type = Material.DIRT
                world.getBlockAt(floor.x, floor.y, floor.z).blockData = Bukkit.createBlockData(CivsSettlementLayout.pavement(floor, levels))
            }
            var city = town.copy(worldId = world.uid)
            val nativePlans = plans.map { it.copy(worldId = world.uid) }
            val nativeFirst = CivsRoadMaintenance.prepare(city, nativePlans).targets.single { it.routeOverride != null }
            val plugin = paper.createSimplePlugin("ShortHill")
            val bounds = CivBox(CivPosition(-3, 61, -2), CivPosition(3, 70, 14))
            fun cells() = (-3..3).flatMap { x -> (-2..14).flatMap { z -> (61..70).map { y ->
                mapOf("position" to CivPosition(x, y, z), "data" to world.getBlockAt(x, y, z).blockData.asString)
            } } }
            val before = cells()
            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                CivsWorld(plugin, tasks, { 0L }) { listOf(city) }.use { native ->
                    for (unsafe in listOf(Material.CHEST, Material.WATER, Material.GRAVEL, Material.OAK_PLANKS)) {
                        val p = CivPosition(1, 66, 6)
                        val old = world.getBlockAt(p.x, p.y, p.z).blockData
                        world.getBlockAt(p.x, p.y, p.z).type = unsafe
                        native.captureRoadUpkeep(city, city.workers.single(), nativeFirst) shouldBe null
                        world.getBlockAt(p.x, p.y, p.z).blockData = old
                    }
                    var count = 0
                    var tick = 0
                    val maintenance = CivsRoadMaintenance(native) { tick }
                    maintenance.publish(city, CivsRoadMaintenance.prepare(city, nativePlans))
                    maintenance.admitDevelopment(city) shouldBe false
                    var admitted = false
                    repeat(128) {
                        if (admitted) return@repeat
                        tick++
                        val current = maintenance.plan(city, city.workers.single())
                        maintenance.backfillSurfaces(city)
                        if (current == null) {
                            admitted = maintenance.admitDevelopment(city)
                            return@repeat
                        }
                        maintenance.admitDevelopment(city) shouldBe false
                        if (count == 1) repeat(2) {
                            // Walking has not applied the lower column; peak probes still have no standing position.
                            tick++
                            maintenance.plan(city, city.workers.single()) shouldBe current
                            maintenance.backfillSurfaces(city)
                        }
                        val updated = CivsRoadMaintenance.complete(city, current, 3_000L + count * 3_000L)
                        CivRoadUpkeepReceipt(city.workers.single(), city.stock, current, 3_000L + count * 3_000L).validated(updated)
                        current.changes.asReversed().forEach { change ->
                            val block = world.getBlockAt(change.position.x, change.position.y, change.position.z)
                            block.blockData = Bukkit.createBlockData(change.after)
                        }
                        native.validateRoadUpkeep(city, current)
                        city = updated
                        val upkeep = requireNotNull(current.upkeep)
                        if (upkeep.routeOverride != null) {
                            maintenance.awaitGradeNetwork(city)
                            maintenance.admitDevelopment(city) shouldBe false
                            val network = CivsRoadMaintenance.prepare(city, nativePlans)
                            val peak = network.targets.single { it.floor == CivPosition(0, 63, 6) }
                            native.captureRoadUpkeep(city, city.workers.single(), peak) shouldBe null
                            maintenance.publish(city, network)
                        } else {
                            // This is the existing inventory-retirement hook, after exact native application.
                            maintenance.upkeepRetired(city, upkeep)
                        }
                        count++
                    }
                    admitted shouldBe true
                    (count > 1) shouldBe true
                    city.stock.stone shouldBe town.stock.stone - count
                    val flat = requireNotNull(city.roadRouteOverrides)[source.id.toString()]!!.route
                    flat.all { it.y == 64 } shouldBe true
                    for (z in 3..9) for (x in -1..1) {
                        world.getBlockAt(x, 63, z).type shouldBe Material.DIRT_PATH
                        (64..67).all { y -> world.getBlockAt(x, y, z).type.isAir } shouldBe true
                    }
                    (roadHalfStepWalk(world, flat) != null) shouldBe true
                    (roadHalfStepWalk(world, flat.asReversed()) != null) shouldBe true
                    System.getenv("CIVS_ROAD_PREVIEW_OUT")?.let { directory ->
                        val out = Path.of(directory).also(Files::createDirectories)
                        Files.writeString(out.resolve("saved-short-hill.json"), GsonBuilder().setPrettyPrinting().create().toJson(mapOf(
                            "kind" to "production-algorithm-offline-fixture-not-live-acceptance", "bounds" to bounds,
                            "worldOffset" to CivPosition(-1868, 0, -2718), "originalRoute" to originalRoute, "route" to flat,
                            "before" to before, "after" to cells(), "paidColumns" to count)))
                    }
                }
            }
        }
    }

    test("a saved gate approach shares a short hill cut without changing gate transit or its immutable journal") {
        val original = listOf(64, 64, 64, 65, 66, 67, 67, 67, 66, 65, 64, 64, 64)
            .mapIndexed { z, y -> CivPosition(0, y, z) }
        val base = upkeepCity()
        val source = base.buildings.last().copy(type = BuildingType.FORESTER, anchor = CivPosition(0, 63, 40),
            bounds = CivBox(CivPosition(0, 63, 40), CivPosition(5, 72, 45)), entrance = original.last(), transit = null,
            schematicId = CivsBlueprints.schematicId(base.style, BuildingType.FORESTER, 1))
        val gateRoute = original + (1..5).map { CivPosition(it, 64, 12) }
        val gate = source.copy(id = UUID(0, 42), type = BuildingType.GATE, anchor = CivPosition(4, 63, 11),
            bounds = CivBox(CivPosition(4, 63, 11), CivPosition(8, 68, 15)), entrance = gateRoute.last(),
            schematicId = "fixture/gate", transit = (4..8).flatMap { x -> (11..15).map { z -> CivPosition(x, 64, z) } })
        val city = base.copy(buildings = base.buildings.dropLast(1) + source + gate)
        val plans = listOf(upkeepApproach(city, source, original), upkeepApproach(city, gate, gateRoute))
        val immutable = Gson().toJson(plans)
        val targets = CivsRoadMaintenance.prepare(city, plans).targets.filter { it.routeOverride != null }
        targets.size shouldBe 1
        val target = targets.single()
        target.linkedRouteOverrides!!.keys shouldBe setOf(gate.id.toString())
        val worker = city.workers.single()
        val work = CivWorldWork(worker.id, worker.completedCycles, worker.assignment!!, CivPosition(0, 64, 2),
            listOf(CivPlanBlock(target.floor, "minecraft:dirt", target.after)),
            status = "repairing-road", focus = target.floor, upkeep = target)
        val after = CivsRoadMaintenance.complete(city, work, 3_000)
        after.building(gate.id) shouldBe gate
        val access = CivAutonomousAccess.from(after, plans)
        access.routes.getValue(source.id).all { it.y == 64 } shouldBe true
        access.routes.getValue(gate.id).all { it.y == 64 } shouldBe true
        val receipt = CivRoadUpkeepReceipt(worker, city.stock, work, 3_000)
        Gson().fromJson(Gson().toJson(receipt), CivRoadUpkeepReceipt::class.java).validated(after)
        receipt.before(after) shouldBe city
        Gson().toJson(plans) shouldBe immutable
        // Authored road transit still owns its grade independently of an approach journal.
        shouldThrow<IllegalArgumentException> { target.linkedRouteOverrides!!.getValue(gate.id.toString())
            .validated(city, gate.copy(type = BuildingType.ROAD)) }
    }

    test("a terrace that would undo a paid quarry cut cannot hide the next valid repair") {
        val (city, saved) = upkeepReportedCentre(roadAdmissionCity())
        // Auto4, translated: two hollows separated by a two-block crest, then a separate dip.
        val route = (0..31).map { x -> CivPosition(x, if (x in 3..7 || x in 10..17 || x in 28..29) 63 else 64, 0) }
        val plans = listOf(upkeepApproach(city, saved.building, route))
        val paid = CivsRoadMaintenance.prepare(city, plans).jobs.single { it.routeOverride != null }
        requireNotNull(paid.routeOverride).runs() shouldBe listOf(8..9)
        val after = CivsRules.validate(city.copy(roadRouteOverrides = paid.overrides()))

        // Filling 3..17 would raise 8..9 back to the original height, outside the new repair's runs.
        val network = CivsRoadMaintenance.prepare(after, plans)
        val next = network.jobs.single { it.routeOverride != null }
        next.validated(after)
        requireNotNull(next.routeOverride).runs() shouldBe listOf(8..9, 28..29)
        CivAutonomousAccess.from(after, plans).routes.getValue(saved.building.id) shouldBe paid.route
    }

    test("local road cuts compose against the immutable journal but reject long slopes and invented grades") {
        val town = upkeepCity()
        val source = town.buildings.last().copy(type = BuildingType.HOUSE, entrance = CivPosition(0, 64, 17), transit = null)
        val original = listOf(64, 64, 65, 66, 65, 64, 64, 64, 64, 65, 66, 65, 64, 64, 64, 64, 64, 64)
            .mapIndexed { z, y -> CivPosition(0, y, z) }
        val first = requireNotNull(CivsRoadMaintenance.humpOverride(town, source, original))
        val nextCity = town.copy(roadRouteOverrides = mapOf(source.id.toString() to first))
        val next = requireNotNull(CivsRoadMaintenance.humpOverride(nextCity, source, first.route))
        next.originalRoute shouldBe original
        next.runs() shouldBe listOf(2..4, 9..11)
        next.route.all { it.y == 64 } shouldBe true
        next.validated(town, source)
        val before = nextCity.copy(buildings = nextCity.buildings.dropLast(1) + source)
        val floor = next.route[9].let { it.copy(y = it.y - 1) }
        val profile = CivsAutonomousTerraform.roadProfile(next.route)
        val neighbours = listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1).mapNotNull { (x, z) ->
            profile[civsTerrainKey(floor.x + x, floor.z + z)]
        }
        val target = CivRoadUpkeep(before.id, before.worldId, before.owner, source.id, source, floor,
            "minecraft:dirt_path", next.route, neighbours, next, previousRouteOverrides = before.roadRouteOverrides)
        val worker = before.workers.single()
        val work = CivWorldWork(worker.id, worker.completedCycles, worker.assignment!!, floor.copy(x = 1, y = 64),
            listOf(CivPlanBlock(floor, "minecraft:dirt", target.after)), status = "repairing-road", focus = floor, upkeep = target)
        val after = CivsRoadMaintenance.complete(before, work, 3_000)
        val receipt = CivRoadUpkeepReceipt(worker, before.stock, work, 3_000)
        receipt.before(after) shouldBe before
        Gson().fromJson(Gson().toJson(receipt), CivRoadUpkeepReceipt::class.java).validated(after)
        val long = (listOf(64) + List(12) { 65 } + listOf(64, 64, 64, 64, 64)).mapIndexed { z, y -> CivPosition(0, y, z) }
        CivsRoadMaintenance.humpOverride(town, source, long) shouldBe null
        val slope = (0..17).map { CivPosition(0, 64 + it / 3, it) }
        CivsRoadMaintenance.humpOverride(town, source.copy(entrance = slope.last()), slope) shouldBe null
        shouldThrow<IllegalArgumentException> { next.copy(route = next.route.map { it.copy(y = 63) }).validated(town, source) }
    }

    test("legacy route paving ends at the outside entrance and excludes current and future building territory") {
        val city = upkeepCity()
        val source = city.buildings.last().copy(type = BuildingType.FORESTER, level = 1,
            schematicId = CivsBlueprints.schematicId(city.style, BuildingType.FORESTER, 1),
            anchor = CivPosition(10, 63, 10), bounds = CivBox(CivPosition(10, 63, 8), CivPosition(10, 65, 9)),
            entrance = CivPosition(10, 64, 10), transit = null)
        val other = source.copy(id = UUID(0, 40), type = BuildingType.HOUSE,
            schematicId = CivsBlueprints.schematicId(city.style, BuildingType.HOUSE, 1),
            anchor = CivPosition(10, 63, 0), bounds = CivBox(CivPosition(10, 63, -1), CivPosition(10, 65, -1)),
            entrance = CivPosition(10, 64, 0))
        val route = (-15..10).map { CivPosition(10, 64, it) }
        val town = city.copy(buildings = city.buildings.dropLast(1) + other + source)
        val plan = upkeepApproach(town, source, route)
        val before = Gson().toJson(plan)
        val network = CivsRoadMaintenance.prepare(town, listOf(plan))
        val reserved = CivsAutonomousGeometry.futureBounds(town, other)
        network.targets.none { CivsAutonomousGeometry.horizontalContains(reserved, it.floor) } shouldBe true
        // No blanket three-block gap outside an entrance: the first exterior cell remains eligible.
        network.targets.any { it.floor == source.entrance.copy(y = source.entrance.y - 1) } shouldBe true
        Gson().toJson(plan) shouldBe before
    }

    test("accepted ROAD columns retain their grade and adopt dirt path while foreign finishes are omitted") {
        val city = upkeepCity()
        val road = city.buildings.last().copy(bounds = CivBox(CivPosition(0, 63, -1), CivPosition(2, 65, 1)),
            transit = (0..2).flatMap { x -> (-1..1).map { z -> CivPosition(x, 64, z) } })
        val town = city.copy(buildings = city.buildings.dropLast(1) + road)
        val cells = road.transit!!.map { CivPlanBlock(it.copy(y = it.y - 1), "minecraft:grass_block[snowy=false]", "minecraft:cobblestone") }
        val plan = CivPlacementPlan(road.id, town.id, town.worldId, road, cells)
        val network = CivsRoadMaintenance.prepare(town, listOf(plan))
        network.targets.map { it.floor }.toSet() shouldBe cells.map { it.position }.toSet()
        network.targets.all { it.after == "minecraft:dirt_path" } shouldBe true
        val foreign = plan.copy(blocks = cells.map { it.copy(after = "minecraft:stone_bricks") })
        CivsRoadMaintenance.prepare(town, listOf(foreign)).targets shouldBe emptyList()
    }

    test("quarry shoulder upkeep preserves a fortification approach at a different grade") {
        val floor = CivPosition(12271, 69, 9697)
        val support = floor.copy(y = 70)
        val quarryRoute = listOf(CivPosition(12271, 70, 9694), CivPosition(12271, 70, 9695),
            CivPosition(12272, 70, 9695), CivPosition(12272, 70, 9696)) +
            (12273..12299).map { CivPosition(it, 70, 9696) }
        val approach = listOf(quarryRoute[3], CivPosition(12272, 70, 9697), floor.copy(y = 71),
            CivPosition(12270, 71, 9697), CivPosition(12269, 72, 9697))
        val base = upkeepCity()
        val quarry = base.buildings.last().copy(type = BuildingType.QUARRY, transit = null,
            schematicId = "fixture/quarry", anchor = CivPosition(12300, 69, 9696),
            bounds = CivBox(CivPosition(12300, 69, 9696), CivPosition(12303, 75, 9699)), entrance = quarryRoute.last())
        val city = base.copy(center = CivPosition(12258, 69, 9646), style = "nordic",
            buildings = listOf(quarry), workers = emptyList())
        val quarryPlan = upkeepApproach(city, quarry, quarryRoute)
        val baseline = CivsRoadMaintenance.prepare(city, listOf(quarryPlan))
        baseline.targets.singleOrNull { it.floor == floor }?.after shouldBe "minecraft:dirt_path"
        CivsRoadMaintenance.covers(floor, listOf("minecraft:coarse_dirt", "minecraft:air")) shouldBe
            listOf(CivPlanBlock(support, "minecraft:coarse_dirt", "minecraft:air"))

        for (type in listOf(BuildingType.WALL, BuildingType.GATE)) {
            val fortification = quarry.copy(id = UUID(0, 40), type = type, schematicId = "fixture/fortification",
                anchor = CivPosition(12269, 70, 9696),
                bounds = CivBox(CivPosition(12269, 70, 9696), CivPosition(12269, 74, 9696)), entrance = approach.last())
            val fortified = city.copy(buildings = city.buildings + fortification)
            val saved = upkeepApproach(fortified, fortification, approach).let { plan ->
                plan.copy(terrain = requireNotNull(plan.terrain).copy(
                    blocks = listOf(CivPlanBlock(support, "minecraft:air", "minecraft:coarse_dirt")), fillCount = 1))
            }
            val protected = CivsRoadMaintenance.prepare(fortified, listOf(quarryPlan, saved)).targets
            protected.none { it.floor == floor || it.floor == support } shouldBe true
            protected.none { floor in it.neighbours || support in it.neighbours } shouldBe true
            protected.any { it.floor == quarryRoute.first().copy(y = 69) } shouldBe true

            val sameGrade = approach.map { if (it.x == floor.x && it.z == floor.z) it.copy(y = 70) else it }
            val matched = upkeepApproach(fortified, fortification, sameGrade)
            CivsRoadMaintenance.prepare(fortified, listOf(quarryPlan, matched)).targets shouldBe baseline.targets
            CivsRoadMaintenance.prepare(fortified, listOf(saved)).targets shouldBe emptyList()
        }
    }

    test("a queued gate only defers upkeep whose exact downhill is in its footprint") {
        val route = (10365..10369).map { z -> CivPosition(12562, if (z <= 10366) 69 else 70, z) }
        val base = upkeepCity()
        val hall = base.buildings.first().copy(anchor = CivPosition(12552, 68, 10362),
            bounds = CivBox(CivPosition(12552, 68, 10360), CivPosition(12557, 73, 10364)), entrance = route.first())
        val forester = base.buildings.last().copy(type = BuildingType.FORESTER, transit = null,
            schematicId = "fixture/forester", anchor = CivPosition(12562, 69, 10370),
            bounds = CivBox(CivPosition(12560, 69, 10370), CivPosition(12564, 75, 10375)), entrance = route.last())
        val city = base.copy(center = route.first(), style = "original", buildings = listOf(hall, forester), workers = emptyList())
        val retained = upkeepApproach(city, forester, route)
        val stair = CivPosition(12562, 69, 10367)
        val lower = CivPosition(12562, 68, 10366)
        val adjacent = CivPosition(12562, 69, 10368)
        val baseline = CivsRoadMaintenance.prepare(city, listOf(retained))
        baseline.targets.single { it.floor == stair }.after shouldBe
            "minecraft:oak_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]"
        val gateId = UUID(0, 99)
        val gateBounds = CivBox(CivPosition(12560, 68, 10362), CivPosition(12564, 73, 10366))
        val gate = forester.copy(id = gateId, type = BuildingType.GATE, phase = BuildingPhase.SITE,
            schematicId = CivsInfrastructureRebuild.schematicId(BuildingType.GATE, 1, gateId), anchor = gateBounds.min,
            bounds = gateBounds, entrance = CivPosition(12563, 69, 10361),
            transit = CivsInfrastructureRebuild.openColumns(gateBounds, alongX = true).map { (x, z) -> CivPosition(x, 69, z) })
        val queued = CivsRules.enqueue(CivsRules.placeSite(city, city.owner, gate), city.owner, gateId)

        val prepared = CivsRoadMaintenance.prepare(queued, listOf(retained))

        prepared.deferredDescent shouldBe CivRoadDescentDeferral(stair, lower, 3)
        for (x in 12561..12563) {
            val shoulder = stair.copy(x = x)
            val downhill = lower.copy(x = x)
            baseline.targets.single { it.floor == shoulder }.after shouldBe
                "minecraft:oak_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]"
            gateBounds.contains(downhill.x, downhill.y, downhill.z) shouldBe true
            prepared.targets.none { it.floor == shoulder || it.floor == downhill } shouldBe true
        }
        prepared.targets.single { it.floor == adjacent }.let { surviving ->
            surviving.after shouldBe baseline.targets.single { it.floor == adjacent }.after
            surviving.route shouldBe route
            surviving.validated(queued)
        }
        CivAutonomousAccess.from(queued, listOf(retained)).routes.getValue(forester.id) shouldBe route
    }

    test("ROAD upkeep continues the path across its signed landing and accepts the old plank receipt") {
        val city = upkeepCity()
        val floor = CivPosition(0, 63, 0)
        val floors = listOf(CivPosition(-1, 62, 0), floor, CivPosition(0, 63, 1))
        val road = city.buildings.last().copy(anchor = floor,
            bounds = CivBox(CivPosition(-1, 62, 0), CivPosition(0, 65, 1)),
            transit = floors.map { it.copy(y = it.y + 1) })
        val town = city.copy(buildings = city.buildings.dropLast(1) + road)
        val cells = floors.map { CivPlanBlock(it, "minecraft:stone",
            if (it == floor) "minecraft:dark_oak_planks" else "minecraft:cobblestone") }
        val plan = CivPlacementPlan(road.id, town.id, town.worldId, road, cells)
        val network = CivsRoadMaintenance.prepare(town, listOf(plan))
        val landing = network.targets.single { it.floor == floor }
        landing.after shouldBe "minecraft:dirt_path"
        landing.route shouldBe null
        landing.validated(town)
        landing.copy(after = "minecraft:dark_oak_planks").validated(town)
        shouldThrow<IllegalArgumentException> { landing.copy(authoredAfter = null).validated(town) }
        shouldThrow<IllegalArgumentException> { landing.copy(after = "minecraft:spruce_planks").validated(town) }
        val ordinary = network.targets.single { it.floor == floors.first() }
        shouldThrow<IllegalArgumentException> { ordinary.copy(after = "minecraft:dark_oak_planks").validated(town) }
        val old = plan.copy(blocks = cells.map { it.copy(after = "minecraft:cobblestone") })
        CivsRoadMaintenance.prepare(town, listOf(old)).targets.single { it.floor == floor }.after shouldBe
            "minecraft:dark_oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]"
    }

    test("one pavement cell pays one stone preserves the next building reserve and grants no items or training") {
        val city = upkeepCity()
        val work = upkeepWork(city)
        val reserve = CivsAutonomy.nextGoal(city)!!.cost.stone
        val before = city.copy(stock = Stock(20, reserve + 1, 7))
        val after = CivsRoadMaintenance.complete(before, work, 3_000)
        after.stock shouldBe Stock(20, reserve, 7)
        after.workers.single().skills shouldBe before.workers.single().skills
        after.workers.single().items shouldBe before.workers.single().items
        after.workers.single().inventory shouldBe before.workers.single().inventory
        after.workers.single().completedCycles shouldBe 1
        val receipt = CivRoadUpkeepReceipt(before.workers.single(), before.stock, work, 3_000)
        receipt.before(after) shouldBe before
        receipt.validated(after)
        shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(before.copy(stock = Stock(stone = reserve)), work, 3_000) }
        shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(after, work, 4_000) }
        for (invalid in listOf(work.copy(outputs = mapOf("COBBLESTONE" to 1L)),
            work.copy(changes = listOf(work.changes.single().let { it.copy(before = it.after) })),
            work.copy(changes = work.changes + work.changes), work.copy(equipmentAfter = emptyList())))
            shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(before, invalid, 3_000) }
        CivsRoadMaintenance.eligible(before.copy(constructionQueue = listOf(before.buildings.first().id))) shouldBe true
        CivsRoadMaintenance.eligible(before.copy(construction = CivConstruction(UUID.randomUUID(), before.buildings.first().id,
            2, 1, 0, ConstructionPhase.CONSTRUCTING, Stock()))) shouldBe false
    }

    test("fixed city iteration fairly shares the eight native probes with later towns and cached builders") {
        var tick = 0
        val native = mockk<CivsWorld>()
        val probes = mutableListOf<Pair<Int, UUID>>()
        every { native.captureRoadUpkeep(any(), any(), any()) } answers {
            probes += tick to firstArg<Settlement>().id
            null // A healthy town still needs to move its bounded inspection cursor.
        }
        every { native.roadUpkeepPending(any(), any()) } answers {
            probes += tick to firstArg<Settlement>().id
            true
        }
        val maintenance = CivsRoadMaintenance(native) { tick }
        val towns = (0..1).map { index ->
            val original = upkeepCity()
            val road = original.buildings.last().copy(bounds = CivBox(CivPosition(0, 63, 0), CivPosition(15, 65, 0)),
                transit = (0..15).map { CivPosition(it, 64, 0) })
            val city = original.copy(id = UUID(1, index.toLong()), buildings = original.buildings.dropLast(1) + road,
                workers = listOf(original.workers.single().copy(id = UUID(2, index.toLong()))))
            val plan = CivPlacementPlan(road.id, city.id, city.worldId, road, road.transit!!.map {
                CivPlanBlock(it.copy(y = it.y - 1), "minecraft:stone", "minecraft:cobblestone")
            })
            maintenance.publish(city, CivsRoadMaintenance.prepare(city, listOf(plan)))
            city
        }
        repeat(5) {
            towns.forEach { maintenance.plan(it, it.workers.single()) }
            tick++
        }
        probes.any { it.second == towns[1].id } shouldBe true
        probes.groupBy { it.first }.values.all { it.size <= 8 } shouldBe true
        // A travelling builder's repeated native-before probe joins the same fair queue.
        every { native.captureRoadUpkeep(any(), any(), any()) } answers {
            val city = firstArg<Settlement>()
            probes += tick to city.id
            val target = thirdArg<CivRoadUpkeep>()
            val worker = secondArg<CivWorker>()
            CivWorldWork(worker.id, worker.completedCycles, worker.assignment!!, target.floor.copy(z = 1, y = 64),
                listOf(CivPlanBlock(target.floor, "minecraft:stone", target.after)), status = "repairing-road",
                focus = target.floor, upkeep = target)
        }
        repeat(4) {
            towns.forEach { maintenance.plan(it, it.workers.single()) }
            tick++
        }
        val selected = towns.map { maintenance.plan(it, it.workers.single()) }
        selected.all { it != null } shouldBe true
        val before = probes.size
        repeat(4) {
            towns.forEach { maintenance.plan(it, it.workers.single()) }
            tick++
        }
        probes.drop(before).map { it.second }.toSet() shouldBe towns.map { it.id }.toSet()
        probes.groupBy { it.first }.values.all { it.size <= 8 } shouldBe true
    }

    test("healthy pavement skips old finish projection while ordinary clearance keeps native validation") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("upkeep-capture-lazy").also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val city = upkeepCity().copy(worldId = world.uid)
            val target = requireNotNull(upkeepWork(city).upkeep)
            val p = target.floor
            val floor = world.getBlockAt(p.x, p.y, p.z)
            floor.blockData = Bukkit.createBlockData(target.after)
            val cover = world.getBlockAt(p.x, p.y + 1, p.z)
            val plugin = paper.createSimplePlugin("UpkeepCaptureLazy")
            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                CivsWorld(plugin, tasks, { 0L }) { listOf(city) }.use { native ->
                    mockkObject(CivsRoadMaintenance.Companion)
                    try {
                        native.captureRoadUpkeep(city, city.workers.single(), target) shouldBe null
                        verify(exactly = 0) { CivsRoadMaintenance.ownedPavement(city, target) }
                        cover.type = Material.SHORT_GRASS
                        val before = cover.blockData.asString
                        val work = requireNotNull(native.captureRoadUpkeep(city, city.workers.single(), target))
                        work.changes shouldBe listOf(CivPlanBlock(p.copy(y = p.y + 1), before, "minecraft:air"))
                        verify(exactly = 1) { CivsRoadMaintenance.validateChanges(city, target, work.changes) }
                        verify(exactly = 0) { CivsRoadMaintenance.ownedPavement(city, target) }
                        cover.blockData.asString shouldBe before
                    } finally { unmockkObject(CivsRoadMaintenance.Companion) }
                }
            }
        }
    }

    test("native missing pavement needs immediate solid support and forbidden blocks or body obstructions remain untouched") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("upkeep-native").also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val city = upkeepCity().copy(worldId = world.uid)
            val cities = mutableListOf(city)
            val plugin = paper.createSimplePlugin("UpkeepNative")
            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                CivsWorld(plugin, tasks, { 0L }) { cities }.use { native ->
                    val work = upkeepWork(city, "minecraft:air")
                    val p = work.changes.single().position
                    val floor = world.getBlockAt(p.x, p.y, p.z)
                    floor.type = Material.AIR
                    native.validateRoadUpkeep(city, work)
                    native.roadUpkeepPending(city, work) shouldBe true
                    val player = paper.addPlayer("OnRoad")
                    player.teleport(Location(world, p.x + .5, p.y.toDouble(), p.z + .5))
                    native.validateRoadUpkeep(city, work) // Occupants do not veto ordinary road resurfacing.
                    player.teleport(Location(world, 4.5, 64.0, .5))
                    world.getBlockAt(p.x, p.y - 1, p.z).type = Material.AIR
                    shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, work) }.reason shouldBe "autonomy-no-path"
                    world.getBlockAt(p.x, p.y - 1, p.z).type = Material.STONE
                    for (foreign in listOf(Material.CHEST, Material.BARRIER, Material.WATER)) {
                        floor.type = foreign
                        shouldThrow<CivsRejection> { native.validateRoadUpkeep(city,
                            work.copy(changes = listOf(work.changes.single().copy(before = floor.blockData.asString)))) }
                    }
                    floor.type = Material.AIR
                    world.getBlockAt(p.x, p.y + 1, p.z).type = Material.STONE
                    shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, work) }.reason shouldBe "world-changed"
                    world.getBlockAt(p.x, p.y + 1, p.z).type = Material.AIR
                    floor.type = Material.GRASS_BLOCK
                    val lower = world.getBlockAt(p.x, p.y + 1, p.z)
                    val upper = world.getBlockAt(p.x, p.y + 2, p.z)
                    lower.type = Material.SHORT_GRASS
                    val target = requireNotNull(work.upkeep)
                    val mowing = requireNotNull(native.captureRoadUpkeep(city, city.workers.single(), target))
                    mowing.changes.size shouldBe 2
                    mowing.changes.last().after shouldBe "minecraft:air"
                    native.validateRoadUpkeep(city, mowing)
                    lower.type = Material.DANDELION
                    native.captureRoadUpkeep(city, city.workers.single(), target) shouldBe null
                    shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, mowing) }.reason shouldBe "world-changed"
                    lower.blockData = Bukkit.createBlockData("minecraft:tall_grass[half=lower]")
                    upper.blockData = Bukkit.createBlockData("minecraft:tall_grass[half=upper]")
                    val tall = requireNotNull(native.captureRoadUpkeep(city, city.workers.single(), target))
                    tall.changes.size shouldBe 3
                    upper.type = Material.AIR
                    native.captureRoadUpkeep(city, city.workers.single(), target) shouldBe null // Never clear an orphan plant.
                    native.validateRoadUpkeep(city, tall) // A sealed receipt can resume its already cleared upper half.
                    lower.type = Material.AIR
                    val stairState = "minecraft:cobblestone_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]"
                    val step = work.copy(changes = listOf(CivPlanBlock(p, floor.blockData.asString, stairState)),
                        upkeep = target.copy(after = stairState))
                    val attachment = world.getBlockAt(p.x - 1, p.y, p.z)
                    attachment.blockData = Bukkit.createBlockData("minecraft:wall_torch[facing=west]")
                    shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, step) }.reason shouldBe "protected-terrain"
                    attachment.type = Material.STONE
                    native.validateRoadUpkeep(city, step)
                    val flowerBefore = "minecraft:wildflowers[flower_amount=4,facing=north]"
                    // Pinned MockBukkit lacks these 1.21.11 properties; keep the real material and state.
                    fun flowers(): BlockDataMock = object : BlockDataMock(Material.WILDFLOWERS) {
                        override fun getAsString(): String = flowerBefore
                        override fun getAsString(hideUnspecified: Boolean): String = flowerBefore
                        override fun clone(): BlockDataMock = flowers()
                    }
                    attachment.blockData = flowers()
                    val floorBefore = floor.blockData.asString
                    val captured = requireNotNull(native.captureRoadUpkeep(city, city.workers.single(), target))
                    captured.changes shouldBe listOf(CivPlanBlock(p, floorBefore, target.after))
                    native.validateRoadUpkeep(city, captured)
                    val after = CivsRoadMaintenance.complete(city, captured, 3_000)
                    CivRoadUpkeepReceipt(city.workers.single(), city.stock, captured, 3_000).validated(after)
                    captured.changes.forEach { change ->
                        world.getBlockAt(change.position.x, change.position.y, change.position.z).blockData = Bukkit.createBlockData(change.after)
                    }
                    attachment.blockData.asString shouldBe flowerBefore
                    floor.blockData.asString shouldBe target.after
                    floor.type = Material.DIRT_PATH
                    native.roadUpkeepPending(city, work) shouldBe false
                    native.validateRoadUpkeep(city, work) // Recovery accepts its already written endpoint.
                    val house = city.buildings.first().copy(id = UUID(0, 90), type = BuildingType.HOUSE,
                        anchor = p, bounds = CivBox(p, p.copy(x = 1, y = 66, z = 1)), entrance = p.copy(z = 2, y = 64))
                    val changed = city.copy(buildings = city.buildings + house)
                    shouldThrow<CivsRejection> { native.validateRoadUpkeep(changed, work) }.reason shouldBe "building-overlap"
                }
            }
        }
    }

    test("weed clearance stays in the exact paid floor receipt and flowers or incomplete tall plants are never admitted") {
        val city = upkeepCity()
        val work = upkeepWork(city)
        val p = work.changes.single().position
        for ((lower, upper, count) in listOf(Triple("minecraft:short_grass", "minecraft:air", 1),
            Triple("minecraft:fern", "minecraft:air", 1),
            Triple("minecraft:tall_grass[half=lower]", "minecraft:tall_grass[half=upper]", 2),
            Triple("minecraft:large_fern[half=lower]", "minecraft:large_fern[half=upper]", 2))) {
            val cover = requireNotNull(CivsRoadMaintenance.covers(p, lower, upper))
            cover.size shouldBe count
            val mowing = work.copy(changes = work.changes + cover)
            CivsRoadMaintenance.complete(city, mowing, 3_000).stock.stone shouldBe city.stock.stone - 1
            shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(city,
                mowing.copy(changes = work.changes + cover.map { it.copy(after = "minecraft:stone") }), 3_000) }
        }
        for ((lower, upper) in listOf("minecraft:dandelion" to "minecraft:air",
            "minecraft:tall_grass[half=lower]" to "minecraft:air",
            "minecraft:air" to "minecraft:tall_grass[half=upper]",
            "minecraft:fern" to "minecraft:torch")) CivsRoadMaintenance.covers(p, lower, upper) shouldBe null
    }

    test("paving stair collision keeps a half-height downhill entry in all four directions and native corners") {
        MockBukkitTestRuntime.open().use {
            roadUpkeepBoxes(Bukkit.createBlockData("minecraft:dirt_path")) shouldBe
                listOf(CitizenTerrainBox(0.0, 0.0, 0.0, 1.0, 15.0 / 16.0, 1.0))
            for (wood in listOf("oak", "spruce", "dark_oak"))
                roadUpkeepBoxes(Bukkit.createBlockData("minecraft:${wood}_planks")) shouldBe
                    listOf(CitizenTerrainBox(0.0, 0.0, 0.0, 1.0, 1.0, 1.0))
            for (wood in listOf("cobblestone", "oak", "spruce", "dark_oak"))
                for ((facing, low) in listOf("north" to (.5 to .75), "south" to (.5 to .25),
                "east" to (.25 to .5), "west" to (.75 to .5))) {
                val data = Bukkit.createBlockData("minecraft:${wood}_stairs[facing=$facing,half=bottom,shape=straight,waterlogged=false]")
                val boxes = roadUpkeepBoxes(data)
                fun top(x: Double, z: Double) = boxes.filter { x in it.minX..it.maxX && z in it.minZ..it.maxZ }.maxOf { it.maxY }
                top(low.first, low.second) shouldBe .5
                top(1 - low.first, 1 - low.second) shouldBe 1.0
                for (shape in listOf("inner_left", "inner_right", "outer_left", "outer_right")) {
                    val corner = roadUpkeepBoxes(Bukkit.createBlockData(data.asString.replace("straight", shape)))
                    corner.first() shouldBe CitizenTerrainBox(0.0, 0.0, 0.0, 1.0, .5, 1.0)
                    corner.all { it.minX >= 0 && it.minZ >= 0 && it.maxX <= 1 && it.maxZ <= 1 && it.maxY <= 1 } shouldBe true
                }
            }
        }
    }

    test("a descending town hall junction aligns the stair flight without changing the warehouse centreline") {
        val base = upkeepCity()
        val road = base.buildings.last()
        val route = listOf(CivPosition(0, 64, 4), CivPosition(0, 64, 3), CivPosition(0, 64, 2), CivPosition(0, 64, 1),
            CivPosition(0, 63, 0), CivPosition(1, 63, 0), CivPosition(2, 63, 0), CivPosition(3, 63, 0),
            CivPosition(4, 63, 0), CivPosition(5, 63, 0))
        val warehouseRoute = listOf(CivPosition(-1, 64, 4), CivPosition(-1, 64, 3), CivPosition(-1, 64, 2),
            CivPosition(-2, 64, 2), CivPosition(-2, 64, 1), CivPosition(-3, 64, 1), CivPosition(-4, 64, 1),
            CivPosition(-5, 64, 1), CivPosition(-6, 64, 1))
        val house = road.copy(id = UUID(0, 70), type = BuildingType.HOUSE, anchor = CivPosition(9, 62, 0),
            bounds = CivBox(CivPosition(8, 62, -2), CivPosition(11, 68, 2)), entrance = route.last(), transit = null,
            schematicId = CivsBlueprints.schematicId(base.style, BuildingType.HOUSE, 1))
        val warehouse = road.copy(id = UUID(0, 71), type = BuildingType.WAREHOUSE, anchor = CivPosition(-10, 63, 1),
            bounds = CivBox(CivPosition(-12, 63, -1), CivPosition(-9, 69, 3)), entrance = warehouseRoute.last(), transit = null,
            schematicId = CivsBlueprints.schematicId(base.style, BuildingType.WAREHOUSE, 1))
        val city = base.copy(buildings = base.buildings.dropLast(1) + house + warehouse)
        val plans = listOf(upkeepApproach(city, house, route), upkeepApproach(city, warehouse, warehouseRoute))
        val repair = requireNotNull(CivsRoadMaintenance.turnOverride(city, house, route))
        repair.changed() shouldBe listOf(3)
        repair.bendStep(3..3) shouldBe true
        val workTarget = CivsRoadMaintenance.prepare(city, plans).targets.single { it.routeOverride != null }
        workTarget.floor shouldBe CivPosition(0, 62, 1)
        val worker = city.workers.single()
        val work = CivWorldWork(worker.id, worker.completedCycles, worker.assignment!!, CivPosition(0, 64, 3),
            listOf(CivPlanBlock(workTarget.floor, "minecraft:dirt", workTarget.after)),
            status = "repairing-road", focus = workTarget.floor, upkeep = workTarget)
        val after = CivsRoadMaintenance.complete(city, work, 3_000)
        CivRoadUpkeepReceipt(worker, city.stock, work, 3_000).validated(after)
        CivAutonomousAccess.from(after, plans).routes.getValue(warehouse.id) shouldBe warehouseRoute
        CivAutonomousAccess.from(after, plans).routes.getValue(house.id) shouldBe repair.route
        val network = CivsRoadMaintenance.prepare(after, plans)
        network.targets.none { it.routeOverride != null } shouldBe true
        val targets = network.targets.associateBy { civsTerrainKey(it.floor.x, it.floor.z) }
        targets.getValue(civsTerrainKey(-1, 2)).after shouldBe "minecraft:dirt_path"
        for (x in 0..1) targets.getValue(civsTerrainKey(x, 2)).after shouldBe
            "minecraft:dark_oak_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]"
        targets.getValue(civsTerrainKey(-1, 1)).floor.y shouldBe 62

        val witness = requireNotNull(workTarget.junction)
        val mutableOriginal = repair.originalRoute.toMutableList()
        val mutableFinal = repair.route.toMutableList()
        val mutableRepair = repair.copy(originalRoute = mutableOriginal, route = mutableFinal)
        val mutableOwnerRoute = witness.owners.first().route.toMutableList()
        val mutableOwners = witness.owners.mapIndexed { index, value ->
            if (index == 0) value.copy(route = mutableOwnerRoute) else value
        }.toMutableList()
        val mutableNeighbours = workTarget.neighbours.toMutableList()
        val mutableLinked = mutableMapOf<String, CivRoadRouteOverride>()
        val mutablePrevious = mutableMapOf<String, CivRoadRouteOverride>()
        val mutableChanges = work.changes.toMutableList()
        val mutableReceipt = CivRoadUpkeepReceipt(worker, city.stock, work.copy(changes = mutableChanges,
            upkeep = workTarget.copy(route = mutableFinal, neighbours = mutableNeighbours, routeOverride = mutableRepair,
                linkedRouteOverrides = mutableLinked, previousRouteOverrides = mutablePrevious,
                junction = witness.copy(repair = mutableRepair, owners = mutableOwners))), 3_000)
        val detached = mutableReceipt.detached()
        detached.validated(after)
        val detachedJson = Gson().toJson(detached)
        mutableOriginal.clear(); mutableFinal.clear(); mutableOwnerRoute.clear(); mutableOwners.clear()
        mutableNeighbours.clear(); mutableChanges.clear()
        mutableLinked[warehouse.id.toString()] = mutableRepair
        mutablePrevious[house.id.toString()] = mutableRepair
        Gson().toJson(detached) shouldBe detachedJson
        detached.validated(after)

        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("upkeep-descending-junction", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString)) roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            for (x in -8..7) for (z in -3..6) for (y in 58..62) world.getBlockAt(x, y, z).type = Material.DIRT
            var current = city.copy(worldId = world.uid)
            val nativePlans = plans.map { it.copy(worldId = world.uid) }
            val immutablePlans = Gson().toJson(nativePlans)
            CivsRoadMaintenance.prepare(current, nativePlans, proposeCuts = false).targets.forEach { target ->
                world.getBlockAt(target.floor.x, target.floor.y, target.floor.z)
                .setBlockData(Bukkit.createBlockData(target.after), false) }
            val oldStair = CivPosition(0, 63, 1)
            val sharedShoulder = CivPosition(-1, 63, 1)
            // Captured native before: this shared shoulder retains the earlier warehouse's flat finish.
            // The newer merged maintenance recipe would already request a stair at the old height.
            world.getBlockAt(sharedShoulder.x, sharedShoulder.y, sharedShoulder.z).type = Material.DIRT_PATH
            world.getBlockAt(oldStair.x, oldStair.y, oldStair.z).blockData.asString shouldBe
                "minecraft:dark_oak_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]"
            world.getBlockAt(sharedShoulder.x, sharedShoulder.y, sharedShoulder.z).type shouldBe Material.DIRT_PATH
            fun cells() = (-8..7).flatMap { x -> (-3..6).flatMap { z -> (58..68).map { y ->
                CivPosition(x, y, z) to world.getBlockAt(x, y, z).blockData.asString
            } } }.toMap()
            val beforeNative = cells()
            var denied: CivPosition? = null
            val native = CivsRoadWorld(paper.createSimplePlugin("DescendingJunction"), { listOf(current) },
                { _, block, _ -> CivPosition(block.x, block.y, block.z) != denied }, { false })
            val first = CivsRoadMaintenance.prepare(current, nativePlans).targets.single { it.routeOverride != null }
            val captured = requireNotNull(native.captureRoadUpkeep(current, current.workers.single(), first))
            captured.changes.any { it.position == oldStair && it.before == beforeNative.getValue(oldStair) && it.after == "minecraft:air" } shouldBe true
            native.roadUpkeepPending(current, captured) shouldBe true
            for (unsafe in listOf("minecraft:chest[facing=north,type=single,waterlogged=false]", "minecraft:water[level=0]",
                "minecraft:dark_oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=true]")) {
                world.getBlockAt(sharedShoulder.x, sharedShoulder.y, sharedShoulder.z).blockData = Bukkit.createBlockData(unsafe)
                native.captureRoadUpkeep(current, current.workers.single(), first) shouldBe null
                shouldThrow<CivsRejection> { native.validateRoadUpkeep(current, captured) }
                world.getBlockAt(sharedShoulder.x, sharedShoulder.y, sharedShoulder.z).blockData = Bukkit.createBlockData(beforeNative.getValue(sharedShoulder))
            }
            denied = sharedShoulder
            native.captureRoadUpkeep(current, current.workers.single(), first) shouldBe null
            shouldThrow<CivsRejection> { native.validateRoadUpkeep(current, captured) }.reason shouldBe "lands-denied"
            denied = null
            val registered = current.copy(inventory = CivInventory(CivStorageMode.PHYSICAL, containers = listOf(sharedShoulder)))
            native.captureRoadUpkeep(registered, registered.workers.single(), first) shouldBe null
            val torch = sharedShoulder.copy(x = sharedShoulder.x - 1)
            val torchBefore = world.getBlockAt(torch.x, torch.y, torch.z).blockData.asString
            world.getBlockAt(torch.x, torch.y, torch.z).blockData = Bukkit.createBlockData("minecraft:wall_torch[facing=west]")
            native.captureRoadUpkeep(current, current.workers.single(), first) shouldBe null
            world.getBlockAt(torch.x, torch.y, torch.z).blockData = Bukkit.createBlockData(torchBefore)
            cells() shouldBe beforeNative // Admission and refusals never mutate native blocks.

            val receipts = mutableListOf<CivRoadUpkeepReceipt>()
            repeat(32) {
                val prepared = CivsRoadMaintenance.prepare(current, nativePlans)
                val candidate = prepared.targets.firstNotNullOfOrNull { target ->
                    native.captureRoadUpkeep(current, current.workers.single(), target)
                } ?: return@repeat
                val paidAt = 3_000L + receipts.size * 4_000L
                native.validateRoadUpkeep(current, candidate)
                val updated = CivsRoadMaintenance.complete(current, candidate, paidAt)
                val receipt = CivRoadUpkeepReceipt(current.workers.single(), current.stock, candidate, paidAt)
                val restored = Gson().fromJson(Gson().toJson(receipt), CivRoadUpkeepReceipt::class.java)
                restored.before(updated) shouldBe current
                restored.validated(updated)
                CivInventoryTransaction(UUID.randomUUID(), current.id, current.revision, updated, emptyList(),
                    worldChanges = candidate.changes, upkeep = restored).validated()
                candidate.changes.asReversed().forEach { change ->
                    val block = world.getBlockAt(change.position.x, change.position.y, change.position.z)
                    block.blockData.asString shouldBe change.before
                    block.setBlockData(Bukkit.createBlockData(change.after), false)
                    native.validateRoadUpkeep(restored.before(updated), restored.work) // Every partial after image recovers.
                }
                native.roadUpkeepPending(current, candidate) shouldBe false
                current = updated
                receipts += restored
            }
            receipts.count { it.work.upkeep?.routeOverride != null } shouldBe 1
            (receipts.size > 1) shouldBe true
            current.stock.stone shouldBe city.stock.stone - receipts.size
            CivAutonomousAccess.from(current, nativePlans).routes.getValue(warehouse.id) shouldBe warehouseRoute
            Gson().toJson(nativePlans) shouldBe immutablePlans
            val completed = cells()
            val paidPositions = receipts.flatMap { it.work.changes }.map { it.position }.toSet()
            completed.filter { (p, data) -> beforeNative[p] != data }.keys.all { it in paidPositions } shouldBe true
            repeat(3) {
                val prepared = CivsRoadMaintenance.prepare(current, nativePlans)
                prepared.targets.none { it.routeOverride != null } shouldBe true
                prepared.targets.all { target -> world.getBlockAt(target.floor.x, target.floor.y, target.floor.z).blockData.asString == target.after } shouldBe true
                prepared.targets.all { native.captureRoadUpkeep(current, current.workers.single(), it) == null } shouldBe true
                cells() shouldBe completed
            }
            (roadHalfStepWalk(world, repair.route) != null) shouldBe true
            (roadHalfStepWalk(world, repair.route.reversed()) != null) shouldBe true
            (roadHalfStepWalk(world, warehouseRoute) != null) shouldBe true
            (roadHalfStepWalk(world, warehouseRoute.reversed()) != null) shouldBe true
            System.getenv("CIVS_ROAD_PREVIEW_OUT")?.let { directory ->
                val out = Path.of(directory).also(Files::createDirectories)
                Files.writeString(out.resolve("descending-junction-replay.json"), GsonBuilder().setPrettyPrinting().create().toJson(mapOf(
                    "kind" to "production-native-fixture-receipt-replay-not-live-acceptance", "worldOffset" to CivPosition(-1867, 0, -2773),
                    "originalRoute" to route, "route" to repair.route, "warehouseRoute" to warehouseRoute,
                    "before" to beforeNative.map { (p, data) -> mapOf("position" to p, "data" to data) },
                    "after" to completed.map { (p, data) -> mapOf("position" to p, "data" to data) }, "receipts" to receipts)))
            }
        }

        // A retained centreline at a conflicting grade is never treated as a disposable shoulder.
        val crossing = warehouse.copy(id = UUID(0, 72), entrance = CivPosition(-4, 64, 1))
        val crossingRoute = listOf(CivPosition(2, 64, 1), CivPosition(1, 64, 1), CivPosition(0, 64, 1),
            CivPosition(-1, 64, 1), CivPosition(-2, 64, 1), CivPosition(-3, 64, 1), crossing.entrance)
        val crossed = city.copy(buildings = city.buildings.dropLast(1) + crossing)
        CivsRoadMaintenance.prepare(crossed, listOf(upkeepApproach(crossed, house, route), upkeepApproach(crossed, crossing, crossingRoute)))
            .targets.none { it.routeOverride != null } shouldBe true

        // A previous independent cut is retained while the new descending run is admitted and recovered.
        val extended = (9 downTo 5).map { CivPosition(0, if (it == 7) 65 else 64, it) } + route
        val previous = CivRoadRouteOverride(extended, extended.map { if (it.z == 7) it.copy(y = 64) else it })
        val withPrevious = city.copy(roadRouteOverrides = mapOf(house.id.toString() to previous))
        val extendedPlans = listOf(upkeepApproach(withPrevious, house, extended), upkeepApproach(withPrevious, warehouse, warehouseRoute))
        val next = CivsRoadMaintenance.prepare(withPrevious, extendedPlans).targets.single { it.routeOverride != null }
        next.routeOverride!!.runs().size shouldBe 2
        next.junction!!.run shouldBe 8
        val nextWork = work.copy(upkeep = next, changes = listOf(CivPlanBlock(next.floor, "minecraft:dirt", next.after)), focus = next.floor)
        val nextAfter = CivsRoadMaintenance.complete(withPrevious, nextWork, 3_000)
        val nextReceipt = CivRoadUpkeepReceipt(worker, withPrevious.stock, nextWork, 3_000)
        nextReceipt.before(nextAfter) shouldBe withPrevious
        Gson().fromJson(Gson().toJson(nextReceipt), CivRoadUpkeepReceipt::class.java).validated(nextAfter)
        nextAfter.roadRouteOverrides!!.getValue(house.id.toString()).route[2].y shouldBe 64
    }

    test("a paid turn correction preserves historical routes and builds a flat intermediate block between straight flights") {
        val (town, source, originalRoute) = upkeepBend()
        val plan = upkeepApproach(town, source, originalRoute)
        val saved = Gson().toJson(plan)
        val repair = requireNotNull(CivsRoadMaintenance.turnOverride(town, source, originalRoute))
        repair.changed() shouldBe listOf(4, 5)
        repair.route[4] shouldBe CivPosition(0, 69, 1)
        repair.route[5] shouldBe CivPosition(1, 70, 1)
        val first = CivsRoadMaintenance.prepare(town, listOf(plan)).targets.single { it.routeOverride != null }
        first.floor shouldBe CivPosition(0, 68, 1)
        first.after shouldBe "minecraft:dirt_path"
        first.copy(after = "minecraft:dark_oak_planks").validated(town)
        val worker = town.workers.single()
        val work = CivWorldWork(worker.id, worker.completedCycles, worker.assignment!!, CivPosition(0, 69, 0),
            listOf(CivPlanBlock(first.floor, "minecraft:dirt", first.after)),
            status = "repairing-road", focus = first.floor, upkeep = first)
        val after = CivsRoadMaintenance.complete(town, work, 3_000)
        after.stock.stone shouldBe town.stock.stone - 1
        after.roadRouteOverrides shouldBe mapOf(source.id.toString() to repair)
        val receipt = CivRoadUpkeepReceipt(worker, town.stock, work, 3_000)
        receipt.before(after) shouldBe town
        receipt.validated(after)
        shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(after, work, 3_000) }
        val gson = Gson()
        CivsRules.validate(gson.fromJson(gson.toJson(after), Settlement::class.java)) shouldBe after
        gson.fromJson(gson.toJson(town), Settlement::class.java).roadRouteOverrides shouldBe null
        gson.fromJson(gson.toJson(receipt), CivRoadUpkeepReceipt::class.java).validated(after)
        shouldThrow<IllegalArgumentException> { CivsRules.validate(town.copy(roadRouteOverrides = emptyMap())) }
        shouldThrow<IllegalArgumentException> { CivsRules.validate(after.copy(roadRouteOverrides =
            mapOf(source.id.toString() to repair.copy(route = repair.route.dropLast(1))))) }
        CivAutonomousAccess.from(after, listOf(plan)).routes.getValue(source.id) shouldBe repair.route
        Gson().toJson(plan) shouldBe saved

        val network = CivsRoadMaintenance.prepare(after, listOf(plan))
        network.targets.none { it.routeOverride != null } shouldBe true
        val profile = network.targets.associateBy { civsTerrainKey(it.floor.x, it.floor.z) }
        for (point in repair.route) profile.getValue(civsTerrainKey(point.x, point.z)).floor shouldBe point.copy(y = point.y - 1)
        for (x in -1..1) profile.getValue(civsTerrainKey(x, -1)).floor.y shouldBe 67
        val bend = profile.getValue(civsTerrainKey(0, 1))
        bend.after shouldBe "minecraft:dirt_path"
        val upper = profile.getValue(civsTerrainKey(1, 1))
        upper.floor.y shouldBe 69
        upper.after shouldBe "minecraft:dark_oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]"
        profile.getValue(civsTerrainKey(2, 1)).after shouldBe upper.after
        val reserved = CivsAutonomousGeometry.futureBounds(after, source)
        network.targets.none { CivsAutonomousGeometry.horizontalContains(reserved, it.floor) } shouldBe true
        val retained = upkeepCity().buildings.last().copy(id = UUID(0, 91), anchor = CivPosition(-1, 69, 0),
            bounds = CivBox(CivPosition(-1, 69, 0), CivPosition(-1, 71, 0)),
            entrance = CivPosition(-1, 70, 0), transit = listOf(CivPosition(-1, 70, 0)))
        val withRoad = after.copy(buildings = after.buildings + retained)
        val roadPlan = CivPlacementPlan(retained.id, withRoad.id, withRoad.worldId, retained,
            listOf(CivPlanBlock(retained.anchor, "minecraft:stone", "minecraft:cobblestone")))
        val retainedNetwork = CivsRoadMaintenance.prepare(withRoad, listOf(plan, roadPlan))
        retainedNetwork.targets.single { it.floor.x == -1 && it.floor.z == 0 }.floor.y shouldBe 69
        retainedNetwork.targets.none { it.floor == CivPosition(-1, 68, 0) } shouldBe true
        // Recovery of historical cobble/.89 wood receipts uses the original grade and original city snapshot.
        val old = bend.copy(floor = CivPosition(0, 69, 1), route = originalRoute,
            neighbours = listOf(CivPosition(0, 68, 0), CivPosition(-1, 69, 1), CivPosition(1, 70, 1)))
        old.copy(after = CivsSettlementLayout.pavement(old.floor,
            (old.neighbours + old.floor).associate { civsTerrainKey(it.x, it.z) to it.y })).validated(town)
        old.copy(after = "minecraft:dark_oak_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]").validated(town)
        shouldThrow<IllegalArgumentException> { upper.copy(after = upper.after.replace("east", "north")).validated(after) }
        shouldThrow<IllegalArgumentException> { bend.copy(after = "minecraft:spruce_planks").validated(after) }

        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("upkeep-bend", collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString)) roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val states = network.targets.associate { it.floor to Bukkit.createBlockData(it.after) }
            states.forEach { (p, data) -> world.getBlockAt(p.x, p.y, p.z).setBlockData(data, false) }
            val walk = requireNotNull(roadHalfStepWalk(world, repair.route))
            (roadHalfStepWalk(world, repair.route.reversed()) != null) shouldBe true
            walk.zipWithNext().all { (a, b) -> kotlin.math.abs(a.y - b.y) <= 9.0 / 16.0 } shouldBe true
            // Merely putting a full landing at the old raised floor leaves a one-block jump.
            val oldFloor = CivPosition(0, 69, 1)
            world.getBlockAt(oldFloor.x, oldFloor.y, oldFloor.z).type = Material.DARK_OAK_PLANKS
            roadHalfStepWalk(world, repair.route) shouldBe null
            world.getBlockAt(oldFloor.x, oldFloor.y, oldFloor.z).type = Material.AIR
            System.getenv("CIVS_ROAD_PREVIEW_OUT")?.let { directory ->
                val out = Path.of(directory)
                Files.createDirectories(out)
                Files.writeString(out.resolve("bend-profile.json"), GsonBuilder().setPrettyPrinting().create().toJson(mapOf(
                    "kind" to "production-algorithm-offline-fixture-not-live-acceptance",
                    "worldOffset" to CivPosition(-1846, 0, -2697), "originalRoute" to originalRoute, "route" to repair.route,
                    "walk" to walk, "targets" to network.targets.map { target -> mapOf("floor" to target.floor, "after" to target.after,
                        "boxes" to roadUpkeepBoxes(states.getValue(target.floor))) }, "reserved" to reserved)))
            }
        }
    }

    test("native road upkeep admits ordinary stable crafted ore and timber floor and support without changing payment") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("upkeep-ordinary-ground").also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val city = upkeepCity().copy(worldId = world.uid)
            val plugin = paper.createSimplePlugin("OrdinaryUpkeepGround")
            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                CivsWorld(plugin, tasks, { 0L }) { listOf(city) }.use { native ->
                    val target = requireNotNull(upkeepWork(city).upkeep)
                    val p = target.floor
                    for (material in listOf(Material.OBSIDIAN, Material.STONE_BRICKS, Material.ANCIENT_DEBRIS, Material.OAK_LOG)) {
                        val floor = world.getBlockAt(p.x, p.y, p.z).also { it.type = material }
                        val support = world.getBlockAt(p.x, p.y - 1, p.z).also { it.type = material }
                        val before = floor.blockData.asString
                        val work = requireNotNull(native.captureRoadUpkeep(city, city.workers.single(), target))
                        work.changes shouldBe listOf(CivPlanBlock(p, before, target.after))
                        native.validateRoadUpkeep(city, work)
                        val paid = CivsRoadMaintenance.complete(city, work, 3_000)
                        paid.stock shouldBe city.stock.copy(stone = city.stock.stone - 1)
                        floor.blockData.asString shouldBe before
                        support.type shouldBe material
                        world.entities.filterIsInstance<org.bukkit.entity.Item>() shouldBe emptyList()
                    }
                }
            }
        }
    }

    test("ordinary ground eligibility never authorizes removing side support from ladders vines or wall torches") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            val world = CivsWorksiteWorldFixture("upkeep-side-attachments").also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val city = upkeepCity().copy(worldId = world.uid)
            val plugin = paper.createSimplePlugin("UpkeepSideAttachments")
            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                CivsWorld(plugin, tasks, { 0L }) { listOf(city) }.use { native ->
                    val work = upkeepWork(city)
                    val target = requireNotNull(work.upkeep)
                    val p = target.floor
                    val floor = world.getBlockAt(p.x, p.y, p.z).also { it.type = Material.GRASS_BLOCK }
                    val stairs = "minecraft:cobblestone_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]"
                    val step = work.copy(changes = listOf(CivPlanBlock(p, floor.blockData.asString, stairs)),
                        upkeep = target.copy(after = stairs))
                    val attachment = world.getBlockAt(p.x - 1, p.y, p.z)
                    for (data in listOf("minecraft:ladder[facing=west,waterlogged=false]",
                        "minecraft:vine[east=true,north=false,south=false,up=false,west=false]",
                        "minecraft:wall_torch[facing=west]")) {
                        attachment.blockData = Bukkit.createBlockData(data)
                        val before = attachment.blockData.asString
                        shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, step) }.reason shouldBe "protected-terrain"
                        attachment.blockData.asString shouldBe before
                        floor.type shouldBe Material.GRASS_BLOCK
                    }
                    attachment.type = Material.STONE
                    native.validateRoadUpkeep(city, step)
                }
            }
        }
    }

    test("road upkeep admits supported sand gravel and concrete powder without changing the native support") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("upkeep-falling-support").also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val city = upkeepCity().copy(worldId = world.uid)
            val plugin = paper.createSimplePlugin("UpkeepFallingSupport")
            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                CivsWorld(plugin, tasks, { 0L }) { listOf(city) }.use { native ->
                    val work = upkeepWork(city)
                    val p = requireNotNull(work.upkeep).floor
                    world.getBlockAt(p.x, p.y, p.z).type = Material.GRASS_BLOCK
                    val support = world.getBlockAt(p.x, p.y - 1, p.z)
                    for (material in listOf(Material.SAND, Material.RED_SAND, Material.GRAVEL, Material.WHITE_CONCRETE_POWDER)) {
                        support.type = material
                        world.getBlockAt(p.x, p.y - 2, p.z).type shouldBe Material.STONE
                        val captured = requireNotNull(native.captureRoadUpkeep(city, city.workers.single(), requireNotNull(work.upkeep)))
                        captured.changes shouldBe work.changes
                        native.validateRoadUpkeep(city, captured)
                        support.type shouldBe material
                        world.getBlockAt(p.x, p.y, p.z).type shouldBe Material.GRASS_BLOCK
                    }
                }
            }
        }
    }

    test("bank clearance of healthy path journals only real cuts and rejects physics dependencies fluids containers and deep support") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("upkeep-bank", collisionForData = { data ->
                when {
                    data is Stairs && data.half == Bisected.Half.BOTTOM && !data.isWaterlogged -> {
                        // Geometry depends on facing/shape, not the stair's material family.
                        val paving = Bukkit.createBlockData(data.asString.replace(
                            data.material.key.toString(), "minecraft:cobblestone_stairs"))
                        roadUpkeepBoxes(paving).map { it.at(CivPosition(0, 0, 0)) }
                    }
                    data is Slab -> listOf(when (data.type) {
                        Slab.Type.BOTTOM -> BoundingBox(0.0, 0.0, 0.0, 1.0, .5, 1.0)
                        Slab.Type.TOP -> BoundingBox(0.0, .5, 0.0, 1.0, 1.0, 1.0)
                        Slab.Type.DOUBLE -> BoundingBox(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)
                    })
                    else -> null
                }
            }).also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val city = upkeepCity().copy(worldId = world.uid)
            val plugin = paper.createSimplePlugin("UpkeepBank")
            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                CivsWorld(plugin, tasks, { 0L }) { listOf(city) }.use { native ->
                    val target = requireNotNull(upkeepWork(city).upkeep)
                    val p = target.floor
                    fun block(dx: Int = 0, dy: Int = 0) = world.getBlockAt(p.x + dx, p.y + dy, p.z)
                    block().type = Material.DIRT_PATH
                    for (dy in 1..4) block(dy = dy).type = Material.DIRT
                    val work = requireNotNull(native.captureRoadUpkeep(city, city.workers.single(), target))
                    work.changes.map { it.position } shouldBe (1..4).map { p.copy(y = p.y + it) }
                    (work.focus in work.changes.map { it.position }) shouldBe true
                    val after = CivsRoadMaintenance.complete(city, work, 3_000)
                    after.stock.stone shouldBe city.stock.stone - 1
                    CivInventoryTransaction(UUID.randomUUID(), city.id, city.revision, after, emptyList(),
                        worldChanges = work.changes, upkeep = CivRoadUpkeepReceipt(city.workers.single(), city.stock, work, 3_000)).validated()
                    native.validateRoadUpkeep(city, work)
                    block(dy = 5).type = Material.GRAVEL
                    shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, work) }.reason shouldBe "protected-terrain"
                    block(dy = 5).type = Material.DIRT
                    native.captureRoadUpkeep(city, city.workers.single(), target) shouldBe null // Do not leave a roof over a capped open cut.
                    block(dy = 5).type = Material.AIR
                    block(1, 1).blockData = Bukkit.createBlockData("minecraft:wall_torch[facing=east]")
                    shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, work) }.reason shouldBe "protected-terrain"
                    block(1, 1).type = Material.WATER
                    shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, work) }.reason shouldBe "protected-terrain"
                    block(1, 1).type = Material.SHORT_GRASS
                    native.validateRoadUpkeep(city, work) // This unchanged plant attaches below, not to the cut bank.
                    block(1, 1).type shouldBe Material.SHORT_GRASS
                    block(1, 1).type = Material.AIR
                    block(dy = 1).type = Material.CHEST
                    native.captureRoadUpkeep(city, city.workers.single(), target) shouldBe null
                    block(dy = 1).type = Material.DIRT
                    block(dy = -1).type = Material.AIR
                    shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, work) }.reason shouldBe "autonomy-no-path"
                    block(dy = -1).type = Material.STONE
                    block(dy = 4).type = Material.AIR
                    native.validateRoadUpkeep(city, work) // Sealed partial cut resumes from its exact after image.
                    for (dy in 1..4) block(dy = dy).type = Material.AIR
                    native.validateRoadUpkeep(city, work)
                    native.roadUpkeepPending(city, work) shouldBe false
                    native.captureRoadUpkeep(city, city.workers.single(), target) shouldBe null
                    // An old paid cobble receipt remains recoverable with its original desired material.
                    val old = upkeepWork(city).let { current -> current.copy(
                        changes = current.changes.map { it.copy(after = "minecraft:cobblestone") },
                        upkeep = current.upkeep!!.copy(after = "minecraft:cobblestone")) }
                    block().type = Material.COBBLESTONE
                    native.validateRoadUpkeep(city, old)
                    // A retained dry road stair touches the new floor at Y=1 and is kept as the support.
                    block().type = Material.AIR
                    val supportData = "minecraft:cobblestone_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]"
                    block(dy = -1).blockData = Bukkit.createBlockData(supportData)
                    val neighbours = listOf(p.copy(x = p.x - 1, y = p.y - 1), p.copy(x = p.x + 1))
                    val stepAfter = CivsSettlementLayout.pathPavement(p,
                        (neighbours + p).associate { civsTerrainKey(it.x, it.z) to it.y }, city.style)
                    val supportedStep = upkeepWork(city, "minecraft:air").let { current -> current.copy(
                        changes = listOf(CivPlanBlock(p, "minecraft:air", stepAfter)),
                        upkeep = current.upkeep!!.copy(after = stepAfter, neighbours = neighbours)) }
                    native.validateRoadUpkeep(city, supportedStep)
                    block(dy = -1).blockData.asString shouldBe supportData
                    block(-1).type = Material.FERN
                    native.validateRoadUpkeep(city, supportedStep)
                    block(-1).type shouldBe Material.FERN
                    block(-1).type = Material.STONE
                    for (foreign in listOf("minecraft:stone_brick_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]",
                        "minecraft:cobblestone_slab[type=bottom,waterlogged=false]")) {
                        block(dy = -1).blockData = Bukkit.createBlockData(foreign)
                        withClue("nonfull native support $foreign") {
                            CivsTerrainPolicy.fullTerraformSupport(block(dy = -1)) shouldBe false
                            shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, supportedStep) }.reason shouldBe "autonomy-no-path"
                        }
                    }
                }
            }
        }
    }
})

private fun upkeepGradeCleanupFixture(): Pair<Settlement, List<CivPlacementPlan>> {
    val base = upkeepCity()
    // Actual Auto4 forester cross-section, translated only in X/Z for this small city fixture.
    val auto4Start = CivPosition(12562, 70, 10386)
    val route = (10386..10401).map { z -> CivPosition(0, when {
        z < 10390 -> 70
        z < 10398 -> 71
        else -> 72
    }, z - auto4Start.z) }
    val source = base.buildings.last().copy(type = BuildingType.HOUSE, rotation = 180, transit = null,
        anchor = CivPosition(0, 71, 16), entrance = route.last(),
        bounds = CivBox(CivPosition(-2, 71, 16), CivPosition(2, 77, 20)), schematicId = "fixture/house")
    val wallRoute = (0..10).map { CivPosition(20, 65, it) }
    val wall = source.copy(id = UUID(0, 93), type = BuildingType.WALL, anchor = CivPosition(20, 64, 11),
        entrance = wallRoute.last(), bounds = CivBox(CivPosition(19, 64, 11), CivPosition(21, 69, 13)),
        schematicId = "fixture/wall")
    val worker = CivsEquipment.replace(base.workers.single(),
        MutableList<CivResidentItem?>(CivsEquipment.SLOTS) { null }.also {
            it[CivsEquipment.BAG] = CivResidentItem("COBBLESTONE", 64)
        })
    val city = CivsRules.validate(base.copy(style = "original", stock = Stock(),
        buildings = base.buildings.dropLast(1) + listOf(source, wall), workers = listOf(worker),
        inventory = CivInventory(CivStorageMode.PHYSICAL)))
    val wallPlan = upkeepApproach(city, wall, wallRoute).let { plan -> plan.copy(terrain = plan.terrain!!.copy(
        blocks = wallRoute.map { CivPlanBlock(it.copy(y = 64), "minecraft:grass_block[snowy=false]", "minecraft:coarse_dirt") })) }
    val plans = listOf(upkeepApproach(city, source, route), wallPlan,
        upkeepApproach(city, city.buildings[1], listOf(city.buildings[1].entrance)))
    return city to plans
}

private fun upkeepCity(): Settlement {
    val hall = CivBuilding(UUID(0, 1), BuildingType.TOWN_HALL, 1, CivPosition(-60, 63, -60), 0, "fixture/hall",
        CivBox(CivPosition(-60, 63, -60), CivPosition(-58, 68, -58)), CivPosition(-59, 64, -57), BuildingPhase.ACTIVE)
    val builder = hall.copy(id = UUID(0, 2), type = BuildingType.BUILDER_HUT, anchor = CivPosition(-60, 63, 30),
        bounds = CivBox(CivPosition(-60, 63, 30), CivPosition(-58, 68, 32)), entrance = CivPosition(-59, 64, 33), schematicId = "fixture/hut")
    val road = hall.copy(id = UUID(0, 3), type = BuildingType.ROAD, anchor = CivPosition(0, 63, 0),
        bounds = CivBox(CivPosition(0, 63, 0), CivPosition(0, 65, 0)), entrance = CivPosition(0, 64, 0),
        schematicId = "fixture/road", transit = listOf(CivPosition(0, 64, 0)))
    return CivsRules.validate(Settlement(UUID(0, 10), UUID(0, 11), "Upkeep", UUID(0, 12), CivPosition(0, 64, 0), 96,
        "caledonia", Stock(1_000, 1_000, 1_000), listOf(hall, builder, road),
        listOf(CivWorker(UUID(0, 13), "Builder", builder.id, nextDeliveryAt = 1)), autonomy = CivAutonomy()))
}

private fun upkeepReportedRoad(base: Settlement): Pair<Settlement, CivPlacementPlan> {
    val road = base.buildings.last().copy(bounds = CivBox(CivPosition(0, 63, 0), CivPosition(31, 65, 0)),
        transit = (0..31).map { CivPosition(it, 64, 0) })
    val city = CivsRules.validate(base.copy(buildings = base.buildings.dropLast(1) + road))
    val saved = CivPlacementPlan(road.id, city.id, city.worldId, road, road.transit.orEmpty().map {
        CivPlanBlock(it.copy(y = it.y - 1), "minecraft:stone", "minecraft:cobblestone")
    })
    return city to saved
}

private fun upkeepReportedCentre(base: Settlement): Pair<Settlement, CivPlacementPlan> {
    val route = (0..31).map { CivPosition(it, 64, 0) }
    val futureDoor = base.buildings.last().copy(type = BuildingType.HOUSE, anchor = CivPosition(33, 63, 0),
        bounds = CivBox(CivPosition(32, 63, -2), CivPosition(35, 68, 2)), entrance = route.last(),
        schematicId = "fixture/house", transit = null)
    val city = CivsRules.validate(base.copy(buildings = base.buildings.dropLast(1) + futureDoor))
    val plan = upkeepApproach(city, futureDoor, route)
    val centre = CivPlanBlock(CivPosition(1, 63, 0), CivsEntrancePath.GRASS, "minecraft:coarse_dirt")
    return city to plan.copy(capturedSha256 = "a".repeat(64), terrain = requireNotNull(plan.terrain).copy(blocks = listOf(centre)))
}

/** Auto1's exact four-neighbour crossing, translated horizontally; full valid routes remain the proof. */
private fun upkeepShoulderCrossing(): Triple<Settlement, List<CivPlacementPlan>, CivPosition> {
    val base = upkeepCity()
    val hut = base.buildings[1].copy(anchor = CivPosition(0, 66, 6),
        bounds = CivBox(CivPosition(-5, 66, 6), CivPosition(5, 90, 10)), entrance = CivPosition(0, 67, 5))
    val other = CivBuilding(UUID(0, 96), BuildingType.HOUSE, 1, CivPosition(7, 66, 4), 0, "fixture/crossing",
        CivBox(CivPosition(8, 66, 4), CivPosition(12, 72, 8)), CivPosition(7, 67, 4), BuildingPhase.ACTIVE)
    val city = base.copy(style = "nordic", buildings = listOf(base.buildings.first(), hut, other))
    val south = listOf(CivPosition(0, 69, -1), CivPosition(0, 68, 0)) + (1..5).map { CivPosition(0, 67, it) }
    val east = listOf(CivPosition(0, 69, -1), CivPosition(1, 69, -1), CivPosition(2, 68, -1),
        CivPosition(3, 67, -1), CivPosition(3, 67, 0), CivPosition(3, 67, 1), CivPosition(3, 67, 2),
        CivPosition(4, 67, 2), CivPosition(5, 67, 2), CivPosition(6, 67, 2), CivPosition(7, 67, 2),
        CivPosition(7, 67, 3), other.entrance)
    return Triple(city, listOf(upkeepApproach(city, hut, south), upkeepApproach(city, other, east)), CivPosition(1, 67, 0))
}

private fun upkeepWork(city: Settlement, before: String = "minecraft:grass_block[snowy=false]"): CivWorldWork {
    val road = city.buildings.last()
    val p = road.transit!!.single().copy(y = 63)
    val plan = CivPlacementPlan(road.id, city.id, city.worldId, road, listOf(CivPlanBlock(p, before, "minecraft:cobblestone")))
    val target = CivsRoadMaintenance.prepare(city, listOf(plan)).targets.single()
    val worker = city.workers.single()
    return CivWorldWork(worker.id, worker.completedCycles, worker.assignment!!, p.copy(x = 1, y = 64),
        plan.blocks.map { it.copy(after = target.after) },
        status = "repairing-road", focus = p, upkeep = target)
}

private fun upkeepApproach(city: Settlement, building: CivBuilding, route: List<CivPosition>): CivPlacementPlan =
    CivPlacementPlan(building.id, city.id, city.worldId, building, emptyList(), terrain = CivTerraformPlan(
        CivBox(CivPosition(route.minOf { it.x }, route.minOf { it.y } - 1, route.minOf { it.z }),
            CivPosition(route.maxOf { it.x }, route.maxOf { it.y } + 1, route.maxOf { it.z })),
        emptyList(), route, building.anchor.y, 0, 0))

private fun upkeepBend(): Triple<Settlement, CivBuilding, List<CivPosition>> {
    val city = upkeepCity()
    val source = city.buildings.last().copy(type = BuildingType.QUARRY, rotation = 180,
        schematicId = CivsBlueprints.schematicId(city.style, BuildingType.QUARRY, 1),
        anchor = CivPosition(2, 70, 1), bounds = CivBox(CivPosition(-7, 65, 2), CivPosition(11, 87, 20)),
        entrance = CivPosition(2, 71, 1), transit = null)
    val route = listOf(CivPosition(0, 67, -3), CivPosition(0, 67, -2), CivPosition(0, 68, -1),
        CivPosition(0, 69, 0), CivPosition(0, 70, 1), CivPosition(1, 71, 1), source.entrance)
    return Triple(city.copy(buildings = city.buildings.dropLast(1) + source), source, route)
}
