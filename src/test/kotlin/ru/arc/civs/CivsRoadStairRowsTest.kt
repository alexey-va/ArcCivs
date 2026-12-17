package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Bukkit
import org.bukkit.Material
import org.mockbukkit.mockbukkit.block.data.BlockDataMock
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation

class CivsRoadStairRowsTest : FunSpec({
    test("each compass direction yields one straight row, never a partial or staggered flight") {
        for ((face, step) in mapOf("south" to (0 to 1), "east" to (1 to 0), "north" to (0 to -1), "west" to (-1 to 0))) {
            val (dx, dz) = step
            val (city, plan) = stairApproach(dx, dz)
            val network = CivsRoadMaintenance.prepare(city, listOf(plan))
            val cells = (-1..1).map { CivPosition(4 * dx + it * dz, 64, 4 * dz - it * dx) }
            val targets = network.targets.filter { it.floor in cells }
            withClue(face) {
                targets.size shouldBe 3
                val job = network.jobs.single { it.floor in cells }
                job.floor shouldBe cells[1]
                job.after.contains("[facing=$face,half=bottom,shape=straight,waterlogged=false]") shouldBe true
                job.validated(city)
                val row = requireNotNull(job.stairRow)
                row.lanes(job).map { it.floor }.toSet() shouldBe cells.toSet()
                cells.all { network.reportedSurfaces[it] == job } shouldBe true
                for (lane in targets) {
                    val rest = targets - lane
                    network.copy(targets = rest).jobs shouldBe emptyList()
                    val shifted = lane.copy(floor = lane.floor.copy(y = lane.floor.y + 1))
                    network.copy(targets = rest + shifted).jobs shouldBe emptyList()
                    val turned = lane.copy(after = lane.after.replace("shape=straight", "shape=outer_left"))
                    network.copy(targets = rest + turned).jobs shouldBe emptyList()
                }
                shouldThrow<IllegalArgumentException> { job.copy(stairRow = row.copy(wings = row.wings.take(1))).validated(city) }
            }
        }
    }

    test("only new complete earthworks are promoted into a paid step before the house goes up") {
        for ((dx, dz) in listOf(0 to 1, 0 to -1, 1 to 0, -1 to 0)) {
            val (city, original) = stairApproach(dx, dz)
            val site = original.building.copy(phase = BuildingPhase.CONSTRUCTING)
            val plan = original.copy(building = site, blocks = listOf(CivPlanBlock(site.anchor, "minecraft:stone", "minecraft:air")))
            val terrain = requireNotNull(plan.terrain)
            val n = civsTerraformBatches(plan).size
            val row = requireNotNull(CivsStreetStairs.batches(plan, city.style, n).single().stair)
            row.high shouldBe 4
            row.batch shouldBe n
            row.matches(plan, city.style) shouldBe true
            row.cells.map { it.after }.distinct().size shouldBe 1
            row.cells.map { it.position }.toSet() shouldBe (-1..1).map { side ->
                CivPosition(4 * dx + side * dz, 64, 4 * dz - side * dx)
            }.toSet()
            for (p in row.cells.map { it.position }) {
                val partial = plan.copy(terrain = terrain.copy(blocks = terrain.blocks.filter { it.position != p }))
                CivsStreetStairs.batches(partial, city.style, n) shouldBe emptyList()
                row.matches(partial, city.style) shouldBe false
            }
            val legacy = CivConstruction(plan.id, site.id, 1, n + 1, n, ConstructionPhase.READY_TO_PLACE, Stock(),
                plannedBuilding = site, batches = CivConstructionBatches(n + 1, 16, true), payment = CivConstructionPayment())
            val before = civsConstructionBatches(plan, legacy)
            before.size shouldBe n + 1
            before.none { it.stair != null } shouldBe true
            val next = legacy.copy(workRequired = n + 2, batches = CivConstructionBatches(n + 2, 16, true, city.style))
            val restored = Gson().fromJson(Gson().toJson(next), CivConstruction::class.java)
            val batches = civsConstructionBatches(plan, restored)
            batches.take(n) shouldBe before.take(n)
            batches.last() shouldBe before.last()
            batches[n].stair shouldBe row
            civsBatchBlocks(plan, batches[n]) shouldBe row.cells
        }
    }

    test("only the three new authorized caps of a complete paid row can use temporary paths") {
        val (city, original) = stairApproach()
        val site = original.building.copy(phase = BuildingPhase.CONSTRUCTING)
        val land = requireNotNull(original.terrain)
        val base = original.copy(building = site, blocks = listOf(CivPlanBlock(site.anchor, "minecraft:stone", "minecraft:air")),
            terrain = land.copy(blocks = land.blocks.map { if (it.position.z == 3) it.copy(after = CivsStreetStairs.PATH) else it }))
        val batches = CivsStreetStairs.batches(base, city.style, civsTerraformBatches(base).size)
        val first = requireNotNull(batches.single().stair)
        CivsStreetStairs.preparePaths(base, emptyList()) shouldBe base
        for (prior in listOf(CivsStreetStairs.PATH, "minecraft:water", "minecraft:ice")) {
            val cells = land.blocks.toMutableList()
            val ix = first.indices.first()
            cells[ix] = cells[ix].copy(before = prior)
            val outside = base.copy(terrain = land.copy(blocks = cells))
            CivsStreetStairs.preparePaths(outside, batches) shouldBe outside
        }
        val fresh = CivsStreetStairs.preparePaths(base, batches)
        val terrain = requireNotNull(fresh.terrain)
        val marked = requireNotNull(terrain.stairPaths)
        marked shouldBe first.cells.map { it.position }.toSet()
        val cells = terrain.blocks.associateBy { it.position }
        for (x in -1..1) {
            cells.getValue(CivPosition(x, 63, 3)).after shouldBe CivsStreetStairs.PATH
            cells.getValue(CivPosition(x, 64, 4)).after shouldBe CivsStreetStairs.PATH
        }
        val root = java.nio.file.Files.createTempDirectory("civs-path-flight")
        val direct = java.util.concurrent.Executor { it.run() }
        CivsStore(root, direct).use { it.savePlan(fresh).join() }
        val cold = CivsStore(root, direct).use { requireNotNull(it.loadPlan(fresh.id).join()) }
        cold shouldBe fresh
        CivsStreetStairs.batches(cold, city.style, first.batch).single().stair!!.matches(cold, city.style) shouldBe true
        for (bad in listOf(null, marked.drop(1).toSet(), marked + CivPosition(0, 63, 3),
            marked.drop(1).toSet() + CivPosition(0, 63, 3))) {
            CivsStore(root, direct).use { store ->
                shouldThrow<java.util.concurrent.CompletionException> {
                    store.savePlan(fresh.copy(terrain = terrain.copy(stairPaths = bad))).join()
                }
            }
        }
        CivsStore(root, direct).use { it.loadPlan(fresh.id).join() } shouldBe fresh
    }

    for (temporaryPath in listOf(false, true))
        test("native stair delivery requires the paid row and recovers a partial write, temporary path=$temporaryPath") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val world = CivsWorksiteWorldFixture("early-steps").also(paper.server::addWorld)
                for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
                val (base, original) = stairApproach()
                val site = original.building.copy(phase = BuildingPhase.CONSTRUCTING)
                val prepared = original.copy(worldId = world.uid, building = site,
                    blocks = listOf(CivPlanBlock(site.anchor, "minecraft:stone", "minecraft:air")))
                val n = civsTerraformBatches(prepared).size
                val initial = CivsStreetStairs.batches(prepared, base.style, n)
                val bed = if (temporaryPath) Material.DIRT_PATH else Material.COARSE_DIRT
                val frozen = if (!temporaryPath) prepared else CivsStreetStairs.preparePaths(prepared, initial)
                val plan = Gson().fromJson(Gson().toJson(frozen), CivPlacementPlan::class.java)
                civsTerraformBatches(plan) shouldBe civsTerraformBatches(prepared)
                if (temporaryPath) {
                    val signed = requireNotNull(plan.terrain?.stairPaths)
                    CivsStreetStairs.validPaths(plan, signed) shouldBe true
                    CivsStreetStairs.validPaths(plan, signed.drop(1).toSet()) shouldBe false
                    initial.single().stair!!.matches(plan, base.style) shouldBe false
                }
                val row = requireNotNull(CivsStreetStairs.batches(plan, base.style, n).single().stair)
                val order = CivConstruction(plan.id, site.id, 1, n + 2, n, ConstructionPhase.READY_TO_PLACE, Stock(),
                    plannedBuilding = site, materials = mapOf("COBBLESTONE" to 3L, "STONE" to 1L),
                    batches = CivConstructionBatches(n + 2, 16, true, base.style), payment = CivConstructionPayment())
                var city = base.copy(worldId = world.uid, construction = order, buildings = base.buildings.dropLast(1) + site)
                val paused = order.copy(phase = ConstructionPhase.PAUSED, failure = "autonomy-foundation")
                CivsStreetStairs.retryDeck(city, paused) shouldBe true
                CivsStreetStairs.retryDeck(city.copy(autonomy = null), paused) shouldBe false
                CivsStreetStairs.retryDeck(city, paused.copy(batches = null)) shouldBe false
                CivsStreetStairs.retryDeck(city, paused.copy(failure = "lands-denied")) shouldBe false
                CivsStreetStairs.retryDeck(city, paused.copy(workDone = 0)) shouldBe false
                fun at(p: CivPosition) = world.getBlockAt(p.x, p.y, p.z)
                for (x in -1..1) for (z in 0..10) {
                    val y = if (z < 4) 63 else 64
                    world.getBlockAt(x, y - 1, z).type = Material.DIRT
                    world.getBlockAt(x, y, z).type = if (z == 4) bed else Material.DIRT_PATH
                }
                val scheduler = TestTaskScheduler()
                val tasks = LifecycleTaskScope(scheduler, true)
                val subject = CivsWorld(paper.createSimplePlugin("StreetWorks"), tasks, { 0L }) { listOf(city) }
                row.indices.size shouldBe 3
                row.cells.all { it.before == bed.createBlockData().asString } shouldBe true
                civsConstructionBatches(plan, order)[n].stair shouldBe row
                val placed = mutableListOf<CivPlanBlock>()
                fun run(placing: Boolean, job: CivsStreetStairs.Row = row): Boolean {
                    val result = if (placing) subject.streetStep(plan, city.owner, job, { true }, placed::add)
                        else subject.streetStep(plan, city.owner, job)
                    repeat(200) { if (!result.isDone) scheduler.tick() }
                    result.isDone shouldBe true
                    if (!result.isCompletedExceptionally) result.join()
                    return !result.isCompletedExceptionally
                }
                try {
                    // Repeat the paid terrain stage from its frozen indices, including a cold retry.
                    val before = city
                    val earth = civsTerraformBatches(plan)
                    val staged = mutableListOf<CivPlanBlock>()
                    for ((bi, batch) in earth.withIndex()) {
                        val start = requireNotNull(batch.terrainStart)
                        if (row.indices.none { it in start until start + batch.terrainCount }) continue
                        city = before.copy(construction = order.copy(workDone = bi, phase = ConstructionPhase.PLACING,
                            payment = CivConstructionPayment(reservedBatch = bi)))
                        val cells = civsBatchBlocks(plan, batch)
                        for (cell in cells) at(cell.position).setBlockData(Bukkit.createBlockData(cell.before), false)
                        repeat(2) {
                            staged.clear()
                            val applied = subject.applyTerraform(plan, city.owner, cells, start, { true }, staged::add)
                            repeat(200) { if (!applied.isDone) scheduler.tick() }
                            applied.isDone shouldBe true
                            applied.join()
                            staged shouldBe cells
                            cells.all { at(it.position).blockData.asString == it.after } shouldBe true
                        }
                    }
                    city = before
                    row.cells.all { at(it.position).type == bed } shouldBe true
                    run(true) shouldBe false
                    // This is the fourth column, beyond the three block changes.
                    // Thin ground cover on the bank must survive both checks.
                    val verge = world.getBlockAt(-2, 64, 4)
                    world.getBlockAt(-2, 63, 4).type = Material.DIRT
                    for (cover in listOf(Material.SNOW, Material.TALL_GRASS, Material.DANDELION, Material.MOSS_CARPET)) {
                        verge.type = cover
                        run(false) shouldBe true
                        verge.type shouldBe cover
                    }
                    city = city.copy(construction = order.copy(phase = ConstructionPhase.PAUSED, failure = "protected-terrain"))
                    val cover = row.cells.take(2).map { at(it.position.copy(y = it.position.y + 1)) }
                    // MockBukkit does not parse the layers property for snow.
                    fun layer(n: Int): BlockDataMock = object : BlockDataMock(Material.SNOW) {
                        override fun getAsString() = "minecraft:snow[layers=$n]"
                        override fun getAsString(hideUnspecified: Boolean) = asString
                        override fun clone(): BlockDataMock = layer(n)
                    }
                    val deep = layer(2)
                    val snow = layer(1)
                    val head = at(row.cells.first().position.copy(y = row.cells.first().position.y + 2))
                    cover[0].setBlockData(snow, false)
                    for (obstacle in listOf(deep, Bukkit.createBlockData(Material.MOSS_CARPET), Bukkit.createBlockData(Material.BARREL))) {
                        cover[1].setBlockData(obstacle, false)
                        run(false) shouldBe false
                        cover[1].blockData.asString shouldBe obstacle.asString
                    }
                    cover[1].setBlockData(snow, false)
                    head.type = Material.SNOW
                    run(false) shouldBe false
                    head.type = Material.AIR
                    run(false) shouldBe true
                    run(true) shouldBe false
                    cover.all { it.type == Material.SNOW } shouldBe true
                    for (hazard in listOf(Material.WATER, Material.BARREL, Material.CHEST, Material.PALE_MOSS_CARPET)) {
                        verge.type = hazard
                        run(false) shouldBe false
                    }
                    verge.type = Material.MOSS_CARPET
                    city = city.copy(construction = paused.copy(failure = "lands-denied"))
                    run(false) shouldBe false
                    city = city.copy(construction = order)
                    placed.isEmpty() shouldBe true
                    val last = at(row.cells.last().position)
                    last.type = Material.BARREL
                    run(false) shouldBe false
                    last.type = bed
                    // Recorded bend at the ravine. Two original stone columns
                    // have air below them, but the row meets a solid far bank.
                    val supports = row.cells.map { at(it.position.copy(y = it.position.y - 1)) }
                    val bank = world.getBlockAt(2, 64, 4)
                    for (dy in 1..5) world.getBlockAt(1, 64 - dy, 4).type = Material.AIR
                    for (dy in 1..3) world.getBlockAt(0, 64 - dy, 4).type = Material.AIR
                    bank.type = Material.AIR
                    run(false) shouldBe false
                    bank.type = Material.GRASS_BLOCK
                    supports.first().type = Material.AIR
                    run(false) shouldBe false
                    supports.first().type = Material.DIRT
                    supports[1].type = Material.WATER
                    run(false) shouldBe false
                    supports[1].type = Material.BARREL
                    run(false) shouldBe false
                    supports[1].type = Material.AIR
                    run(false) shouldBe true
                    row.cells.all { at(it.position).type == bed } shouldBe true
                    city = CivsRules.payBatch(city, city.owner, order.id, n, CivsStreetStairs.bill)
                    CivsEquipment.usableCount(city.workers.single(), "COBBLESTONE") shouldBe 61
                    run(true, row.copy(batch = n - 1)) shouldBe false
                    last.type = Material.WATER
                    run(true) shouldBe false
                    cover.all { it.type == Material.SNOW } shouldBe true
                    placed.isEmpty() shouldBe true
                    row.cells.dropLast(1).all { at(it.position).type == bed } shouldBe true
                    last.setBlockData(Bukkit.createBlockData(row.cells.last().after), false)
                    city = Gson().fromJson(Gson().toJson(city), Settlement::class.java)
                    run(true) shouldBe true
                    row.cells.all { at(it.position).blockData.asString == it.after } shouldBe true
                    placed shouldBe row.cells.dropLast(1)
                    cover.all { it.type.isAir } shouldBe true
                    verge.type shouldBe Material.MOSS_CARPET
                    placed.clear()
                    run(true) shouldBe true
                    placed.isEmpty() shouldBe true
                    supports.drop(1).all { it.type.isAir } shouldBe true
                    bank.type shouldBe Material.GRASS_BLOCK
                    for (b in supports) b.type = Material.DIRT
                    CivsEquipment.usableCount(city.workers.single(), "COBBLESTONE") shouldBe 61
                    val built = city.copy(buildings = base.buildings, construction = null)
                    val target = CivsRoadMaintenance.prepare(built, listOf(plan)).jobs.single { it.stairRow != null }
                    subject.captureRoadUpkeep(built, built.workers.single(), target) shouldBe null
                } finally { subject.close(); tasks.close() }
            }
        }
    }

    test("a builder pays and lays a whole three-block stair row, including a resumed receipt") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("stair-row").also(paper.server::addWorld)
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val h = stairApproach().let { (city, plan) ->
                city.copy(worldId = world.uid) to plan.copy(worldId = world.uid)
            }
            val (city, plan) = h
            val worker = city.workers.single()
            val cells = (-1..1).map { CivPosition(it, 64, 4) }
            val approach = CivsRoadMaintenance.prepare(city, listOf(plan))
            val targets = approach.targets.filter { it.floor in cells }
            targets.size shouldBe 3
            val finish = targets.map { it.after }.distinct().single()
            finish.contains("_stairs[facing=south,half=bottom,shape=straight,waterlogged=false]") shouldBe true
            val plugin = paper.createSimplePlugin("RoadRows")
            var denied: Int? = null
            val native = CivsRoadWorld(plugin, { listOf(city) }, { _, block, _ -> block.x != denied }, { false })
            fun at(p: CivPosition) = world.getBlockAt(p.x, p.y, p.z)
            for (x in -1..1) for (z in 0..10) {
                val y = if (z < 4) 63 else 64
                for (dy in 62 until y) world.getBlockAt(x, dy, z).type = Material.DIRT
                world.getBlockAt(x, y, z).type = if (z == 4) Material.COARSE_DIRT else Material.DIRT_PATH
            }
            val access = mockk<CivsWorld>()
            every { access.captureRoadUpkeep(any(), any(), any(), any()) } answers {
                native.captureRoadUpkeep(city, worker, thirdArg<CivRoadUpkeep>())
            }
            fun next(): CivWorldWork? {
                var tick = 0
                val planner = CivsRoadMaintenance(access) { tick }
                planner.publish(city, approach.copy(targets = targets))
                repeat(5) {
                    tick++
                    planner.plan(city, worker)?.let { return it }
                }
                return null
            }
            val work = requireNotNull(next())
            work.changes.map { it.position }.toSet() shouldBe cells.toSet()
            work.changes.map { it.after }.distinct() shouldBe listOf(finish)
            work.inputs shouldBe mapOf("COBBLESTONE" to 3L)
            val centreOnly = setOf(CivPosition(0, 65, 5), CivPosition(0, 64, 3))
            val alternate = requireNotNull(native.captureRoadUpkeep(city, worker, requireNotNull(work.upkeep),
                rejectedStandings = centreOnly))
            kotlin.math.abs(alternate.standing.x) shouldBe 1
            kotlin.math.abs(alternate.standing.z - 4) shouldBe 1
            alternate.changes shouldBe work.changes
            native.validateRoadUpkeep(city, alternate)
            val paid = CivsRoadMaintenance.complete(city, work, 3_000)
            CivsEquipment.usableCount(paid.workers.single(), "COBBLESTONE") shouldBe 61
            val gson = Gson()
            val receipt = CivRoadUpkeepReceipt(worker, city.stock, work, 3_000)
            val reopened = gson.fromJson(gson.toJson(receipt.detached()), CivRoadUpkeepReceipt::class.java)
            reopened.validated(paid)
            native.roadUpkeepPending(city, work) shouldBe true
            for (p in cells) {
                val above = at(p.copy(y = p.y + 1))
                for (cover in listOf(Material.FERN, Material.SHORT_GRASS)) {
                    above.type = cover
                    val cleared = requireNotNull(next())
                    cleared.inputs shouldBe work.inputs
                    cleared.changes.count { it.after == "minecraft:air" } shouldBe 1
                    native.validateRoadUpkeep(city, cleared)
                }
                above.type = Material.AIR
                val support = at(p.copy(y = p.y - 1))
                at(p).type = Material.AIR
                support.type = Material.AIR
                val filled = requireNotNull(next())
                filled.inputs shouldBe mapOf("COBBLESTONE" to 4L)
                native.validateRoadUpkeep(city, filled)
                support.type = Material.DIRT
                at(p).type = Material.COARSE_DIRT
            }
            for (before in listOf(Material.DIRT_PATH, Material.GRASS_BLOCK)) {
                for (p in cells) at(p).type = before
                val converted = requireNotNull(next())
                converted.changes.map { it.position }.toSet() shouldBe cells.toSet()
                native.validateRoadUpkeep(city, converted)
            }
            for (p in cells) at(p).type = Material.COARSE_DIRT
            for (x in -1..1) {
                denied = x
                withClue("refuse the whole row with protected x=$x") {
                    next() shouldBe null
                    shouldThrow<CivsRejection> { native.validateRoadUpkeep(city, work) }
                }
                denied = null
            }
            val right = at(cells.last())
            val middle = at(cells[1])
            val gap = at(cells[1].copy(y = 63))
            gap.type = Material.AIR
            // This old captured column is bridged across an air pocket. No authority below it.
            val suspended = requireNotNull(next())
            suspended.changes shouldBe work.changes
            suspended.inputs shouldBe mapOf("COBBLESTONE" to 3L)
            middle.setBlockData(Bukkit.createBlockData(finish), false)
            native.validateRoadUpkeep(city, suspended)
            requireNotNull(next()).inputs shouldBe mapOf("COBBLESTONE" to 2L)
            gap.type shouldBe Material.AIR
            middle.type = Material.COARSE_DIRT
            val leftSupport = at(cells.first().copy(y = 63))
            leftSupport.type = Material.AIR
            next() shouldBe null
            leftSupport.type = Material.DIRT
            gap.type = Material.DIRT
            for (material in listOf(Material.BARREL, Material.WATER)) {
                right.type = material
                next() shouldBe null
                native.roadUpkeepPending(city, work) shouldBe false
            }
            right.type = Material.COARSE_DIRT
            for ((i, p) in cells.withIndex()) {
                at(p).setBlockData(Bukkit.createBlockData(finish), false)
                native.roadUpkeepPending(city, work) shouldBe false
                native.validateRoadUpkeep(city, reopened.work)
                val remaining = next()
                if (i == 2) remaining shouldBe null else {
                    requireNotNull(remaining).inputs shouldBe mapOf("COBBLESTONE" to 2L - i)
                    remaining.changes.map { it.position }.toSet() shouldBe cells.drop(i + 1).toSet()
                }
            }
        }
    }
})

private fun stairApproach(dx: Int = 0, dz: Int = 1): Pair<Settlement, CivPlacementPlan> {
    val base = roadAdmissionCity()
    val route = (0..10).map { d -> CivPosition(dx * d, if (d < 4) 64 else 65, dz * d) }
    val rotation = when { dz > 0 -> 180; dx > 0 -> 90; dz < 0 -> 0; else -> 270 }
    val site = base.buildings.last().copy(type = BuildingType.HOUSE, transit = null, entrance = route.last(),
        rotation = rotation, anchor = CivPosition(11 * dx, 64, 11 * dz),
        bounds = CivBox(CivPosition(13 * dx - 2, 64, 13 * dz - 2), CivPosition(13 * dx + 2, 69, 13 * dz + 2)))
    val city = base.copy(buildings = base.buildings.dropLast(1) + site)
    val caps = CivsAutonomousTerraform.roadProfile(route).values.map {
        CivPlanBlock(it, "minecraft:dirt", "minecraft:coarse_dirt")
    }
    val plan = CivPlacementPlan(site.id, city.id, city.worldId, site, emptyList(), capturedSha256 = "a".repeat(64),
        terrain = CivTerraformPlan(CivBox(CivPosition(-15, 62, -15), CivPosition(15, 69, 15)), caps, route, 64, 0, caps.size))
    return city to plan
}
