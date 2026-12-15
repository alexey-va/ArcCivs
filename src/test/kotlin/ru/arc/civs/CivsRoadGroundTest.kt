package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import java.util.concurrent.CompletableFuture
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.plugin.Plugin
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

internal fun assertRoadProofRejectedBeforeSave(paper: MockBukkitTestRuntime, plugin: Plugin,
    city: Settlement, saved: CivInventoryTransaction) {
    LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
        val store = mockk<CivsStore>()
        every { store.saveInventoryTransaction(any()) } returns CompletableFuture.completedFuture(saved)
        val busy = hashSetOf<UUID>()
        val unhealthy = hashSetOf<UUID>()
        val verification = CompletableFuture<Unit>()
        CivsStorage(plugin) { emptyArray() }.use { storage ->
            storage.replaceCities(listOf(city))
            storage.reserve(city, saved.id)
            storage.seal(saved)
            val journal = CivsInventoryJournal(plugin, tasks, store, storage, { mapOf(city.id to city) },
                busy, unhealthy, { false }, { error("Unverified publication") }, { _, _ -> error("Unverified edit") },
                {}, {}, { _, _, _ -> null }, {}, { _, _ -> city }, {}, { 0L }, verifyHallCaptures = { verification })
            val attempt = journal.submit(saved)
            storage.hasClaim(city) shouldBe true
            verification.completeExceptionally(CivsRejection("stale-worksite"))
            paper.performTicks(8)
            verify(exactly = 0) { store.saveInventoryTransaction(any()) }
            attempt.isCompletedExceptionally shouldBe true
            storage.hasClaim(city) shouldBe false
            journal.pendingCount shouldBe 0
            journal.blockedCount shouldBe 0
            busy.isEmpty() shouldBe true
            unhealthy.isEmpty() shouldBe true
        }
    }
}

class CivsRoadGroundTest : FunSpec({
    test("Auto4 closes an old centre trench and removes the reverse lip in one restartable job") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("old-crest", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            val (town, plan) = groundStreet(-1, world.uid)
            val terrain = requireNotNull(plan.terrain)
            val original = terrain.route.mapIndexed { i, p -> p.copy(y = p.y - (4 - i).coerceIn(0, 3)) }
            val saved = plan.copy(terrain = terrain.copy(route = original))
            val proof = CivsRoadGrounds.capture(saved).single()
            val paid = original.toMutableList().apply { proof.walk.forEach { this[it.z] = it } }
            val prior = CivRoadRouteOverride(original, paid, restored = listOf(proof))
            val city = CivsRules.validate(town.copy(roadRouteOverrides = mapOf(saved.building.id.toString() to prior)))
            for (x in -1..0) for (z in 0..1) world.loadChunk(x, z)
            for (x in -2..2) for (z in 0..18) {
                for (y in 59..63) world.getBlockAt(x, y, z).type = Material.DIRT
                val y = original[z].y - 1
                for (dy in y + 1..64) world.getBlockAt(x, dy, z).type = Material.AIR
                val block = world.getBlockAt(x, y, z)
                if (x in -1..1 && z in 2..5) block.setBlockData(Bukkit.createBlockData(
                    CivsSettlementLayout.pathStair(city.style, 0, if (z == 5) 1 else -1)), false)
                else block.type = if (x in -1..1) Material.COARSE_DIRT else Material.GRASS_BLOCK
            }
            for (z in 6..9) {
                world.getBlockAt(0, 64, z).type = Material.AIR
                world.getBlockAt(0, 63, z).type = Material.DIRT_PATH
            }
            fun walkable() = (-1..1).filter { x ->
                val lane = (1..15).map { z ->
                    val floor = (64 downTo 61).first { y -> !world.getBlockAt(x, y, z).type.isAir }
                    CivPosition(x, floor + 1, z)
                }
                roadHalfStepWalk(world, lane) != null && roadHalfStepWalk(world, lane.asReversed()) != null
            }
            walkable() shouldBe listOf(-1, 1)
            val worker = city.workers.single()
            val network = CivsRoadMaintenance.prepare(city, listOf(saved))
            val job = network.jobs.first()
            val shared = CivAutonomousAccess.from(city, listOf(saved))
            val neighbour = original.take(8) + (1..18).map { CivPosition(it, 65, 7) }
            val other = saved.building.copy(id = UUID(389, 9), entrance = neighbour.last(), rotation = 90,
                anchor = CivPosition(22, 64, 7), bounds = CivBox(CivPosition(19, 64, 3), CivPosition(26, 70, 11)))
            val next = CivsRules.validate(city.copy(buildings = city.buildings + other))
            val second = saved.copy(id = other.id, building = other, capturedSha256 = "b".repeat(64),
                terrain = terrain.copy(route = neighbour, blocks = emptyList(),
                    bounds = CivBox(CivPosition(-1, 60, 0), CivPosition(20, 70, 9))))
            val blocked = shared.copy(reservedFortificationPorts =
                listOf(CivBox(CivPosition(1, 60, 9), CivPosition(2, 70, 10))))
            for (held in listOf(CivsRoadMaintenance.prepare(next, listOf(saved, second)),
                    CivsRoadMaintenance.prepare(city, blocked))) {
                held.jobs.filter { it.floor.x in -1..1 && it.floor.z in 5..14 } shouldBe emptyList()
            }
            val native = CivsRoadWorld(paper.createSimplePlugin("OldCrest"), { listOf(city) },
                { _, _, _ -> true }, { false })
            fun capture() = native.captureRoadUpkeep(city, worker, job)
            val proposed = requireNotNull(capture())
            val work = proposed.copy(inputs = CivsRoadMaintenance.inputs(city, proposed))
            CivsRoadDeck.obsolete(city, work) shouldBe false
            val stale = work.copy(upkeep = job.copy(stairRow = null), changes = listOf(
                CivPlanBlock(CivPosition(1, 64, 9), CivsStreetStairs.BED, "minecraft:air")))
            CivsRoadDeck.obsolete(next, stale) shouldBe true
            CivsRoadDeck.obsolete(next, stale.copy(changes = listOf(
                CivPlanBlock(CivPosition(2, 64, 9), CivsStreetStairs.BED, "minecraft:air")))) shouldBe false
            work.changes.count { it.before == "minecraft:air" } shouldBe 4
            work.changes.count { "_stairs[" in it.before } shouldBe 3
            work.changes.all { it.position.y == 64 && it.after != "minecraft:air" } shouldBe true
            work.changes.map { it.after }.distinct() shouldBe listOf(CivsRoadFork.PATH)
            work.changes.groupingBy { it.position.z }.eachCount() shouldBe (5..9).associateWith { 3 }
            work.inputs shouldBe mapOf("COBBLESTONE" to 15L)
            val far = world.getBlockAt(1, 64, 13)
            for (invalid in listOf(Material.BARREL, Material.WATER, Material.AIR)) {
                far.type = invalid
                capture() shouldBe null
                shouldThrowAny { native.validateRoadUpkeep(city, work) }
            }
            far.type = Material.COARSE_DIRT
            shouldThrowAny { native.validateRoadUpkeep(city, work.copy(changes = work.changes.dropLast(1))) }
            val after = CivsRoadMaintenance.complete(city, work, 3_000L)
            after.roadRouteOverrides shouldBe null
            CivsEquipment.usableCount(after.workers.single(), "COBBLESTONE") shouldBe 49
            val gson = Gson()
            val receipt = CivRoadUpkeepReceipt(worker, city.stock, work, 3_000L)
            val restored = gson.fromJson(gson.toJson(receipt), CivRoadUpkeepReceipt::class.java)
            restored.before(after) shouldBe city
            restored.validated(after)
            for (change in work.changes) {
                val p = change.position
                world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(change.after), false)
                native.validateRoadUpkeep(city, restored.work)
            }
            walkable() shouldBe listOf(-1, 0, 1)
            val fresh = CivsRoadMaintenance.prepare(after, listOf(saved))
            fresh.jobs.none { it.routeOverride != null } shouldBe true
            fresh.jobs.filter { it.floor.z in 5..9 }.mapNotNull {
                native.captureRoadUpkeep(after, after.workers.single(), it)
            }.flatMap { it.changes } shouldBe emptyList()

            // An earlier owner can have filled some rows. Only the far lip
            // remains, beyond the worker's reach from the first transition.
            fun paint(x: Int, z: Int, material: Material) { world.getBlockAt(x, 64, z).type = material }
            for (x in -1..1) for (z in 5..14) {
                world.getBlockAt(x, 63, z).type = Material.DIRT
                paint(x, z, Material.COARSE_DIRT)
            }
            for (z in 6..13) {
                world.getBlockAt(0, 63, z).type = Material.DIRT_PATH
                paint(0, z, Material.AIR)
                val finish = requireNotNull(capture())
                finish.changes.map { it.position }.toSet() shouldBe (-1..1).map { CivPosition(it, 64, z) }.toSet()
                finish.changes.all { it.after == CivsRoadFork.PATH } shouldBe true
                paint(0, z, Material.COARSE_DIRT)
                world.getBlockAt(0, 63, z).type = Material.DIRT
            }
            val farStep = world.getBlockAt(1, 64, 14)
            farStep.setBlockData(Bukkit.createBlockData(CivsSettlementLayout.pathStair(city.style, 0, -1)), false)
            requireNotNull(capture()).changes.map { it.position.z } shouldBe listOf(14, 14, 14)
            farStep.type = Material.COARSE_DIRT
            // When all the holes are filled, finish one intact row, then
            // release the paid override. No repeat payment on finished paths.
            val intact = requireNotNull(capture())
            intact.changes.map { it.position.z } shouldBe listOf(5, 5, 5)
            for (x in -1..1) for (z in 5..14) paint(x, z, Material.DIRT_PATH)
            capture() shouldBe null
        }
    }

    test("Auto4 keeps a level landing instead of digging a reverse stair just after the crest") {
        val (city, plan) = groundStreet(-1)
        val terrain = requireNotNull(plan.terrain)
        for (reversed in listOf(false, true)) {
            // Three steps up, one flat block, then an eight-row signed hollow.
            val route = terrain.route.mapIndexed { i, p ->
                p.copy(y = p.y - (4 - i).coerceIn(0, 3))
            }.let { if (reversed) it.asReversed() else it }
            val source = plan.building.copy(entrance = route.last(), rotation = if (reversed) 0 else 180)
            val measured = CivsRoadGrounds.capture(plan.copy(building = source, terrain = terrain.copy(route = route)))
            measured.single().walk.size shouldBe 8
            val owner = city.copy(buildings = city.buildings.dropLast(1) + source)
            val capture = CivSharedRoadCapture(source, measured.single().capture, route, terrain.blocks, earthworks = measured)
            CivsRoadGrounds.proposals(owner, capture, route) shouldBe emptyList()
        }
    }

    test("each contour of the raised access needs its own long run in either direction") {
        val proof = CivsRoadGrounds.capture(groundStreet(3).second).single()
        fun heights(vararg steps: Int): List<Int> {
            val input = proof.copy(walk = steps.mapIndexed { i, y -> CivPosition(i, proof.oldFeet + y, 0) })
            val result = input.eased()
            result.eased() shouldBe result
            input.copy(walk = input.walk.asReversed()).eased().walk shouldBe result.walk.asReversed()
            return result.walk.map { it.y - result.oldFeet }
        }
        heights(1,1,1,1,1,2,3,3,3,2,1) shouldBe List(11) { 1 } // Auto1, forester
        heights(1,2,2,2,1) shouldBe List(5) { 1 }
        heights(1,2,3,3,3,3,2,1) shouldBe listOf(1,2,2,2,2,2,2,1)
        heights(1,2,3,3,3,3,3,3,2,1) shouldBe listOf(1,2,3,3,3,3,3,3,2,1)
        heights(-1,-2,-2,-1) shouldBe listOf(-1,-2,-2,-1)
    }

    test("the paid Auto1 crest is lowered once, with exact bedding and restartable three-lane receipts") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("crest", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            val (initial, template) = groundStreet(3, world.uid)
            val terrain = requireNotNull(template.terrain)
            val heights = listOf(1,1,1,1,1,1,2,3,3,3,2,1,1)
            val blocks = buildList {
                for ((i, h) in heights.withIndex()) for (x in -1..1) {
                    val floor = CivPosition(x, 64, i + 3)
                    add(CivPlanBlock(floor, "minecraft:dirt", "minecraft:coarse_dirt"))
                    for (dy in 1..h) add(CivPlanBlock(floor.copy(y = 64 + dy),
                        if (dy == h) CivsEntrancePath.GRASS else "minecraft:dirt", "minecraft:air"))
                }
            }
            val plan = template.copy(terrain = terrain.copy(blocks = blocks))
            val raw = CivsRoadGrounds.capture(plan).single()
            val prior = terrain.route.toMutableList().apply { raw.walk.forEach { this[it.z] = it } }
            val old = CivRoadRouteOverride(terrain.route, prior, restored = listOf(raw))
            val key = plan.building.id.toString()
            var city = CivsRules.validate(initial.copy(roadRouteOverrides = mapOf(key to old)))
            val native = CivsRoadWorld(paper.createSimplePlugin("Crest"), { listOf(city) }, { _, _, _ -> true }, { false })
            for (x in -1..0) for (z in 0..1) world.loadChunk(x, z)
            val levels = CivsAutonomousTerraform.roadProfile(prior).mapValues { it.value.y }
            for (x in -2..2) for (z in 1..18) {
                for (y in 60..63) world.getBlockAt(x, y, z).type = Material.DIRT
                world.getBlockAt(x, 64, z).type = if (x in -1..1) Material.COARSE_DIRT else Material.GRASS_BLOCK
                if (x !in -1..1) continue
                val top = CivPosition(x, prior[z].y - 1, z)
                for (y in 65 until top.y) world.getBlockAt(x, y, z).type = Material.COBBLESTONE
                world.getBlockAt(x, top.y, z).setBlockData(Bukkit.createBlockData(
                    CivsSettlementLayout.pathPavement(top, levels, city.style,
                        downhill = CivsSettlementLayout.routeDownhill(top, prior))), false)
            }
            fun access() = CivAutonomousAccess.from(city, listOf(plan))
            fun targets() = CivsRoadMaintenance.prepare(city, access()).targets.filter {
                it.source.id == plan.building.id && it.floor.z in 4..14 && it.floor.x in -1..1 }
            fun capture(target: CivRoadUpkeep) = native.captureRoadUpkeep(city, city.workers.single(), target)
            val proposal = targets().single { it.routeOverride != null }
            val proof = requireNotNull(proposal.routeOverride?.restored).single()
            proof.priorWalk shouldBe raw.walk
            val tampered = proof.copy(priorWalk = raw.walk.mapIndexed { i, p -> if (i == 6) p.copy(y = p.y - 1) else p })
            val forged = requireNotNull(proposal.routeOverride).copy(restored = listOf(tampered))
            shouldThrowAny { proposal.copy(routeOverride = forged).validated(city) }
            val first = requireNotNull(capture(proposal))
            for (y in 65..67) {
                val test = world.getBlockAt(-1, y, 10)
                val original = test.blockData
                for (block in listOf(Material.BRICKS, Material.WATER, Material.OAK_PLANKS, Material.AIR)) {
                    test.type = block
                    capture(proposal) shouldBe null
                    shouldThrowAny { native.validateRoadUpkeep(city, first) }
                }
                test.setBlockData(original, false)
            }
            val gson = Gson()
            val paid = linkedSetOf<CivPosition>()
            while (paid.size <= 15) {
                val captured = targets().firstNotNullOfOrNull(::capture) ?: break
                val work = captured.copy(inputs = CivsRoadMaintenance.inputs(city, captured))
                val target = requireNotNull(work.upkeep)
                CivsRoadGrounds.current(city, access(), target) shouldBe true
                paid.add(target.floor) shouldBe true
                val at = paid.size * 3_000L
                val after = CivsRoadMaintenance.complete(city, work, at)
                val tx = CivInventoryTransaction(UUID(394, at), city.id, city.revision, after, emptyList(),
                    worldChanges = work.changes, upkeep = CivRoadUpkeepReceipt(city.workers.single(), city.stock, work, at)).validated()
                val saved = gson.fromJson(gson.toJson(tx), CivInventoryTransaction::class.java).validated()
                val replay = requireNotNull(saved.upkeep)
                replay.before(saved.after) shouldBe city
                for (change in saved.worldChanges.orEmpty().asReversed()) {
                    val p = change.position
                    world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(change.after), false)
                    native.validateRoadUpkeep(city, replay.work)
                }
                city = saved.after
            }
            paid shouldBe (9..13).flatMap { z -> (-1..1).map { x -> CivPosition(x, 65, z) } }.toSet()
            CivsEquipment.usableCount(city.workers.single(), "COBBLESTONE") shouldBe 49
            val route = access().routes.getValue(plan.building.id)
            for (x in -1..1) {
                val lane = route.slice(3..15).map { it.copy(x = x) }
                lane.map { it.y } shouldBe listOf(65) + List(11) { 66 } + 65
                (roadHalfStepWalk(world, lane) != null) shouldBe true
                (roadHalfStepWalk(world, lane.asReversed()) != null) shouldBe true
            }
            targets().none { it.routeOverride != null } shouldBe true
            targets().firstNotNullOfOrNull(::capture) shouldBe null
        }
    }

    test("a flat old road needs six full rows of signed earthwork, not a hollow shoulder or a pond") {
        val (city, saved) = groundStreet(-1)
        val terrain = requireNotNull(saved.terrain)
        fun repairs(plan: CivPlacementPlan) = CivsRoadMaintenance.prepare(city, listOf(plan)).targets.mapNotNull { it.routeOverride }
        fun edited(blocks: List<CivPlanBlock>) = saved.copy(terrain = terrain.copy(blocks = blocks))
        repairs(saved).single().changed() shouldBe (6..13).toList()
        repairs(edited(terrain.blocks.filter { it.position.z <= 10 })).single().changed() shouldBe (6..9).toList()
        repairs(edited(terrain.blocks.filter { it.position.z < 10 })) shouldBe emptyList()
        repairs(edited(terrain.blocks.filter { it.position.x == 0 })) shouldBe emptyList()
        repairs(edited(terrain.blocks.map { if (it.position.x == -1) it.copy(before = "minecraft:water") else it })) shouldBe emptyList()
        repairs(edited(terrain.blocks + terrain.blocks.first())) shouldBe emptyList()
        repairs(saved.copy(adminPlacement = true)) shouldBe emptyList()
        repairs(saved.copy(capturedSha256 = null)) shouldBe emptyList()
        CivsRoadMaintenance.prepare(city.copy(inventory = null), listOf(saved)).targets.none { it.routeOverride != null } shouldBe true
        val access = CivAutonomousAccess.from(city, listOf(saved))
        val port = CivBox(CivPosition(1, 63, 8), CivPosition(2, 67, 9))
        val reserved = access.copy(reservedFortificationPorts = listOf(port))
        CivsRoadMaintenance.prepare(city, reserved).targets.none { it.routeOverride != null } shouldBe true
        val target = CivsRoadMaintenance.prepare(city, access).targets.single { it.routeOverride != null }
        val forged = saved.copy(capturedSha256 = "b".repeat(64))
        CivsRoadGrounds.current(city, access, target) shouldBe true
        CivsRoadGrounds.current(city, CivAutonomousAccess.from(city, listOf(forged)), target) shouldBe false
        CivsRoadGrounds.current(city, CivAutonomousAccess.from(city, listOf(edited(emptyList()))), target) shouldBe false
        val crossing = (3 downTo -30).map { CivPosition(it, 65, 10) } + (9 downTo 5).map { CivPosition(-30, 65, it) }
        val crossed = access.copy(routes = access.routes + (city.workers.single().assignment!! to crossing))
        CivsRoadGrounds.current(city, crossed, target) shouldBe false
        CivsRoadMaintenance.prepare(city, crossed).targets.none { it.routeOverride != null } shouldBe true
    }

    test("a shared street needs every exact owner before it can move") {
        val (base, saved) = groundStreet(-1)
        val route = (0..15).map { CivPosition(0, 65, it) } + (1..18).map { CivPosition(it, 65, 15) }
        val other = saved.building.copy(id = UUID(389, 9), entrance = route.last(), rotation = 90,
            anchor = CivPosition(22, 64, 15), bounds = CivBox(CivPosition(19, 64, 10), CivPosition(26, 70, 19)))
        val city = base.copy(buildings = base.buildings + other)
        val second = saved.copy(id = other.id, building = other, capturedSha256 = "b".repeat(64),
            terrain = requireNotNull(saved.terrain).copy(route = route, blocks = emptyList()))
        val access = CivAutonomousAccess.from(city, listOf(saved, second))
        val target = CivsRoadMaintenance.prepare(city, access).targets.single { it.routeOverride != null }
        val linked = requireNotNull(target.linkedRouteOverrides).getValue(other.id.toString())
        linked.route.take(16) shouldBe requireNotNull(target.route).take(16)
        CivsRoadGrounds.current(city, access, target) shouldBe true
        CivsRoadGrounds.current(city, access, target.copy(linkedRouteOverrides = null)) shouldBe false
        val missing = listOf(saved, second.copy(capturedSha256 = null))
        CivsRoadMaintenance.prepare(city, missing).targets.none { it.routeOverride != null } shouldBe true

        val paid = CivsRules.validate(city.copy(roadRouteOverrides = target.overrides()))
        val cut = requireNotNull(linked.restored).single()
        val upgraded = paid.copy(buildings = paid.buildings.map { if (it.id == saved.id) it.copy(level = 2) else it })
        val retained = CivsRoadMaintenance.prepare(upgraded, listOf(saved, second))
        retained.targets.any { cut.near(it.floor) } shouldBe true
        val changed = CivsRoadMaintenance.prepare(upgraded, listOf(saved.copy(capturedSha256 = "c".repeat(64)), second))
        changed.targets.none { cut.near(it.floor) } shouldBe true
        val orphan = CivsRules.finishBuildingDeletion(CivsRules.requestDeletion(paid, paid.owner, saved.id), paid.owner)
        val live = CivAutonomousAccess.from(orphan, listOf(second))
        live.routes[other.id] shouldBe linked.route
        val jobs = CivsRoadMaintenance.prepare(orphan, live).targets
        jobs.none { cut.near(it.floor) } shouldBe true
        jobs.any { it.source.id == other.id && it.floor.x == 10 && it.floor.z == 15 } shouldBe true
    }

    for (available in listOf(false, true))
    test("one live grade leaves the next probe to its worker even before background retry, available=$available") {
        val (city, saved) = groundStreet(-1)
        val network = CivsRoadMaintenance.prepare(city, listOf(saved))
        val cut = network.jobs.single { it.routeOverride != null }
        cut.stairRow?.wings?.size shouldBe 2
        val native = mockk<CivsWorld>()
        var tick = 0
        val probes = mutableListOf<Int>()
        var live = true
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            thirdArg<CivRoadUpkeep>() shouldBe cut
            probes += tick
            if (live) roadAdmissionWork(city, cut) else null
        }
        val roads = CivsRoadMaintenance(native, registerSurface = { _, _ -> }) { tick }
        roads.publish(city, network)
        repeat(5) {
            roads.backfillSurfaces(city) { available }
            tick += 10
        }
        probes shouldBe listOf(0)
        roads.requirements(city) shouldBe emptyMap()
        roads.admitDevelopment(city) shouldBe false
        val worker = city.workers.single()
        val first = requireNotNull(roads.plan(city, worker))
        first.upkeep shouldBe cut
        probes shouldBe listOf(0, 50)
        tick = 200
        roads.backfillSurfaces(city) { available }
        probes shouldBe listOf(0, 50)
        roads.plan(city, worker) shouldBe first
        probes shouldBe listOf(0, 50, 200)
        live = false
        tick++
        roads.plan(city, worker) shouldBe null
        probes shouldBe listOf(0, 50, 200, 201)
        roads.admitDevelopment(city) shouldBe true
    }

    test("an idle grade observer leaves the same tick available to another town") {
        val (city, saved) = groundStreet(-1)
        val other = roadAdmissionCity()
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers { roadAdmissionWork(firstArg(), thirdArg()) }
        val roads = CivsRoadMaintenance(native, registerSurface = { _, _ -> }) { 0 }
        roads.publish(city, CivsRoadMaintenance.prepare(city, listOf(saved)))
        roads.publish(other, roadAdmissionNetwork(other))
        roads.backfillSurfaces(city) { false }
        requireNotNull(roads.plan(other, other.workers.single())).workerId shouldBe other.workers.single().id
        verify(exactly = 2) { native.captureRoadUpkeep(any(), any(), any(), any()) }
    }

    for (height in listOf(-1, 3))
    test("fresh network and normal retry reopen observation, refused cut releases development, height=$height") {
        val (city, saved) = groundStreet(height)
        val prepared = CivsRoadMaintenance.prepare(city, listOf(saved))
        val cut = prepared.targets.single { it.routeOverride != null }
        val network = prepared.copy(targets = listOf(cut))
        val native = mockk<CivsWorld>()
        var tick = 0
        val probes = mutableListOf<Int>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            probes += tick
            if (tick < 101) roadAdmissionWork(city, thirdArg()) else null
        }
        val roads = CivsRoadMaintenance(native, registerSurface = { _, _ -> }) { tick }
        roads.publish(city, network)
        roads.backfillSurfaces(city)
        tick++
        roads.publish(city, network.copy())
        roads.backfillSurfaces(city)
        roads.admitDevelopment(city) shouldBe false
        repeat(12) {
            tick += 10
            roads.backfillSurfaces(city)
        }
        probes shouldBe listOf(0, 1, 101)
        roads.admitDevelopment(city) shouldBe true
        roads.requirements(city) shouldBe emptyMap()
    }

    for (height in listOf(-1, 3))
    test("a paid section keeps two walkable lanes until the next cut, including after reload, height=$height") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("two-cuts", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            val (initial, plan) = groundStreet(height, world.uid)
            val terrain = requireNotNull(plan.terrain)
            val blocks = terrain.blocks.filter { it.position.z in 5..10 }.flatMap { block ->
                listOf(-2, 5).map { dz -> block.copy(position = block.position.copy(z = block.position.z + dz)) }
            }
            val saved = plan.copy(terrain = terrain.copy(blocks = blocks))
            var city = initial
            val native = CivsRoadWorld(paper.createSimplePlugin("RoadRows"), { listOf(city) }, { _, _, _ -> true }, { false })
            for (x in -1..0) for (z in 0..1) world.loadChunk(x, z)
            for (x in -2..2) for (z in 1..18) {
                for (y in 60..63) world.getBlockAt(x, y, z).type = Material.DIRT
                world.getBlockAt(x, 64, z).type = if (x in -1..1) Material.COARSE_DIRT else Material.GRASS_BLOCK
            }
            var tick = 0
            var probes = 0
            val adapter = mockk<CivsWorld>()
            every { adapter.captureRoadUpkeep(any(), any(), any(), any()) } answers {
                check(++probes <= 8)
                native.captureRoadUpkeep(firstArg(), secondArg(), thirdArg())
            }
            fun load() = CivsRoadMaintenance(adapter) { tick }.also { roads ->
                val network = CivsRoadMaintenance.prepare(city, listOf(saved))
                network.targets.filter { it.routeOverride != null }.map { it.floor.z } shouldBe
                    if (city.roadRouteOverrides == null) listOf(4, 11) else listOf(11)
                roads.publish(city, network)
            }
            var roads = load()
            val paid = linkedSetOf<CivPosition>()
            val laneSize = if (height < 0) 6 else 4
            val sectionSize = 3 * laneSize
            fun walkable(): List<Int> = (-1..1).filter { x ->
                val lane = (2..9).map { z ->
                    val floor = (68 downTo 63).first { y -> !world.getBlockAt(x, y, z).type.isAir }
                    CivPosition(x, floor + 1, z)
                }
                roadHalfStepWalk(world, lane) != null && roadHalfStepWalk(world, lane.asReversed()) != null
            }
            while (paid.size <= sectionSize && tick < 30) {
                tick++
                probes = 0
                val work = roads.plan(city, city.workers.single())
                if (paid.size < sectionSize) requireNotNull(work)
                if (work == null) continue
                val target = requireNotNull(work.upkeep)
                val changedFloors = work.changes.filter { it.after == "minecraft:dirt_path" || "_stairs[" in it.after }
                    .map { it.position }
                val paidBefore = paid.size
                changedFloors.size shouldBe sectionSize
                if (height < 0) {
                    val missing = work.copy(changes = work.changes.dropLast(1))
                    shouldThrowAny { native.validateRoadUpkeep(city, missing) }
                    val bad = work.changes.map { if (it == work.changes.last()) it.copy(after = "minecraft:air") else it }
                    shouldThrowAny { native.validateRoadUpkeep(city, work.copy(changes = bad)) }
                    shouldThrowAny { CivsRoadMaintenance.complete(city, work.copy(inputs = mapOf("COBBLESTONE" to 1L)), 3_000L) }
                }
                if (paid.size < sectionSize) {
                    if (target.stairRow != null) {
                        for (row in changedFloors.groupBy { it.z }.values) {
                            row.map { it.x }.sorted() shouldBe listOf(-1, 0, 1)
                            row.map { it.y }.distinct().size shouldBe 1
                        }
                    } else {
                        val lane = listOf(0, -1, 1).first { x -> paid.count { it.x == x && it.z in 4..7 } < 4 }
                        target.floor.x shouldBe lane
                    }
                    for (floor in changedFloors) {
                        (floor.z in 4..7 || height < 0 && floor.z in listOf(3, 8)) shouldBe true
                    }
                } else target.floor.z shouldBe 11
                (target.routeOverride != null) shouldBe (paid.size == 0 || paid.size == sectionSize)
                changedFloors.forEach { paid.add(it) shouldBe true }
                work.inputs shouldBe mapOf("COBBLESTONE" to changedFloors.size.toLong())
                CivsRoadGrounds.current(city, CivAutonomousAccess.from(city, listOf(saved)), target) shouldBe true
                val at = tick * 3_000L
                val after = CivsRoadMaintenance.complete(city, work, at)
                CivRoadUpkeepReceipt(city.workers.single(), city.stock, work, at).validated(after)
                for ((i, change) in work.changes.asReversed().withIndex()) with(change.position) {
                    world.getBlockAt(x, y, z).setBlockData(Bukkit.createBlockData(change.after), false)
                    if (i == work.changes.size / 2) native.validateRoadUpkeep(city, work)
                    (walkable().size >= 2) shouldBe true
                }
                if (paid.size >= sectionSize || paid.size == laneSize && height > 0) walkable() shouldBe listOf(-1, 0, 1)
                native.validateRoadUpkeep(city, work)
                city = after
                roads.upkeepRetired(city, target)
                if (paidBefore == 0) roads = load()
            }
            paid.size shouldBe sectionSize * 2
            CivsEquipment.usableCount(city.workers.single(), "COBBLESTONE") shouldBe 64 - paid.size
        }
    }

    test("a deep trough pays all three lanes once or leaves the entire flat road usable") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("dipped", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            val (city, saved) = groundStreet(-1, world.uid)
            val terrain = requireNotNull(saved.terrain)
            val measured = terrain.blocks.flatMap { cap ->
                listOf(cap, cap.copy(position = cap.position.copy(y = 63), after = "minecraft:dirt"),
                    cap.copy(position = cap.position.copy(y = 62), after = "minecraft:dirt"))
            }
            val plan = saved.copy(terrain = terrain.copy(blocks = measured))
            val network = CivsRoadMaintenance.prepare(city, listOf(plan))
            val start = network.jobs.single { it.routeOverride != null }
            val worker = city.workers.single()
            var veto = true
            val native = CivsRoadWorld(paper.createSimplePlugin("DeepGrade"), { listOf(city) },
                { _, block, _ -> !veto || block.x != 1 || block.z != 14 }, { false })
            for (x in -1..0) for (z in 0..1) world.loadChunk(x, z)
            for (x in -2..2) for (z in 1..18) {
                for (y in 60..63) world.getBlockAt(x, y, z).type = Material.DIRT
                world.getBlockAt(x, 64, z).type = if (x in -1..1) Material.COARSE_DIRT else Material.GRASS_BLOCK
            }
            fun capture() = native.captureRoadUpkeep(city, worker, start)
            capture() shouldBe null
            veto = false
            val far = world.getBlockAt(1, 63, 10)
            for (block in listOf(Material.BRICKS, Material.AIR, Material.WATER)) {
                far.type = block
                capture() shouldBe null
                world.getBlockAt(0, 64, 6).type shouldBe Material.COARSE_DIRT
            }
            far.type = Material.DIRT
            val captured = requireNotNull(capture())
            val work = captured.copy(inputs = CivsRoadMaintenance.inputs(city, captured))
            work.changes.count { it.after == "minecraft:air" } shouldBe 54
            work.inputs shouldBe mapOf("COBBLESTONE" to 30L)
            val after = CivsRoadMaintenance.complete(city, work, 3_000L)
            val receipt = CivRoadUpkeepReceipt(worker, city.stock, work, 3_000L)
            val gson = Gson()
            gson.fromJson(gson.toJson(receipt), CivRoadUpkeepReceipt::class.java).validated(after)
            val changes = work.changes
            for (part in listOf(changes.filterIndexed { i, _ -> i % 2 == 0 }, changes.filterIndexed { i, _ -> i % 2 != 0 })) {
                for (change in part) with(change.position) {
                    world.getBlockAt(x, y, z).setBlockData(Bukkit.createBlockData(change.after), false)
                }
                native.validateRoadUpkeep(city, work)
            }
            val grade = requireNotNull(start.route).subList(4, 16)
            for (x in -1..1) {
                val lane = grade.map { it.copy(x = x) }
                (roadHalfStepWalk(world, lane) != null && roadHalfStepWalk(world, lane.asReversed()) != null) shouldBe true
            }
            CivsEquipment.usableCount(after.workers.single(), "COBBLESTONE") shouldBe 34
        }
    }

    test("restore three lanes in either direction by normal, exactly paid, restartable column receipts") {
        val roads = listOf(-1 to Material.DIRT_PATH, 3 to Material.COARSE_DIRT)
        for ((height, original) in roads) MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("earthwork", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            val (initial, plan) = groundStreet(height, world.uid)
            var city = initial
            var permitted = true
            val plugin = paper.createSimplePlugin("RoadGround")
            val native = CivsRoadWorld(plugin, { listOf(city) }, { _, _, _ -> permitted }, { false })
            for (x in -1..0) for (z in 0..1) world.loadChunk(x, z)
            for (x in -2..2) for (z in 1..18) {
                for (y in 60..63) world.getBlockAt(x, y, z).type = Material.DIRT
                world.getBlockAt(x, 64, z).type = if (x in -1..1) original else Material.GRASS_BLOCK
            }
            fun access() = CivAutonomousAccess.from(city, listOf(plan))
            fun targets() = CivsRoadMaintenance.prepare(city, access()).targets.filter {
                it.floor.x in -1..1 && it.floor.z in 5..14 && it.source.id == plan.building.id }
            fun capture(target: CivRoadUpkeep) = native.captureRoadUpkeep(city, city.workers.single(), target)
            val proposal = targets().single { it.routeOverride != null }
            permitted = false
            capture(proposal) shouldBe null
            permitted = true
            val first = requireNotNull(capture(proposal))
            val unfunded = city.copy(workers = listOf(CivsEquipment.replace(city.workers.single(),
                List<CivResidentItem?>(CivsEquipment.SLOTS) { null })))
            shouldThrowAny { CivsRoadMaintenance.complete(unfunded,
                first.copy(inputs = CivsRoadMaintenance.inputs(city, first)), 3_000L) }
            val shoulder = world.getBlockAt(1, 64, 10)
            for (block in listOf(Material.BRICKS, Material.WATER, Material.OAK_PLANKS, Material.AIR)) {
                shoulder.type = block
                capture(proposal) shouldBe null
                shouldThrowAny { native.validateRoadUpkeep(city, first) }
                shoulder.type shouldBe block
            }
            shoulder.type = original
            val gson = Gson()
            var cost = 0L
            var jobs = 0
            while (jobs < 36) {
                val captured = targets().firstNotNullOfOrNull(::capture) ?: break
                val work = captured.copy(inputs = CivsRoadMaintenance.inputs(city, captured))
                val target = requireNotNull(work.upkeep)
                CivsRoadGrounds.needsProof(city, target) shouldBe true
                CivsRoadGrounds.current(city, access(), target) shouldBe true
                val at = ++jobs * 3_000L
                val after = CivsRoadMaintenance.complete(city, work, at)
                val receipt = CivRoadUpkeepReceipt(city.workers.single(), city.stock, work, at)
                val tx = CivInventoryTransaction(UUID(389, at), city.id, city.revision, after, emptyList(),
                    worldChanges = work.changes, upkeep = receipt).validated()
                val saved = gson.fromJson(gson.toJson(tx), CivInventoryTransaction::class.java).validated()
                if (jobs == 1) assertRoadProofRejectedBeforeSave(paper, plugin, city, saved)
                val replay = requireNotNull(saved.upkeep)
                replay.before(saved.after) shouldBe city
                shouldThrowAny { receipt.copy(work = work.copy(inputs = emptyMap())).validated(after) }
                for (change in saved.worldChanges.orEmpty().asReversed()) {
                    val p = change.position
                    world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(change.after), false)
                    native.validateRoadUpkeep(city, replay.work)
                }
                cost += work.inputs.values.sum()
                city = saved.after
            }
            jobs shouldBe 30
            cost shouldBe if (height < 0) 30L else 48L
            CivsEquipment.usableCount(city.workers.single(), "COBBLESTONE").toLong() shouldBe 64L - cost
            val route = access().routes.getValue(plan.building.id)
            route.slice(5..14).map { it.y - 1 } shouldBe if (height < 0)
                listOf(64, 63, 63, 63, 63, 63, 63, 63, 63, 64)
            else listOf(64, 65, 66, 66, 66, 66, 66, 66, 65, 64)
            for (x in -1..1) {
                val lane = route.slice(4..15).map { it.copy(x = x) }
                (roadHalfStepWalk(world, lane) != null) shouldBe true
                (roadHalfStepWalk(world, lane.asReversed()) != null) shouldBe true
            }
            targets().firstNotNullOfOrNull(::capture) shouldBe null
        }
    }
})

internal fun groundStreet(height: Int, world: UUID = UUID(389, 2)): Pair<Settlement, CivPlacementPlan> {
    val hall = CivBuilding(UUID(389, 3), BuildingType.TOWN_HALL, 1, CivPosition(0, 64, -4), 0, "fixture/hall",
        CivBox(CivPosition(-4, 64, -8), CivPosition(4, 70, -1)), CivPosition(0, 65, 0), BuildingPhase.ACTIVE)
    val builder = hall.copy(id = UUID(389, 4), type = BuildingType.BUILDER_HUT, anchor = CivPosition(-30, 64, 0),
        bounds = CivBox(CivPosition(-34, 64, -4), CivPosition(-26, 70, 4)), entrance = CivPosition(-30, 65, 5), schematicId = "fixture/hut")
    val house = hall.copy(id = UUID(389, 5), type = BuildingType.HOUSE, anchor = CivPosition(0, 64, 22), rotation = 180,
        bounds = CivBox(CivPosition(-4, 64, 19), CivPosition(4, 70, 25)), entrance = CivPosition(0, 65, 18), schematicId = "fixture/house")
    val worker = CivsEquipment.replace(CivWorker(UUID(389, 6), "Builder", builder.id, nextDeliveryAt = 1),
        MutableList<CivResidentItem?>(CivsEquipment.SLOTS) { null }.also { it[CivsEquipment.BAG] = CivResidentItem("COBBLESTONE", 64) })
    val city = CivsRules.validate(Settlement(UUID(389, 7), UUID(389, 8), "Ground", world, hall.entrance, 96,
        "caledonia", Stock(), listOf(hall, builder, house), listOf(worker), autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL)))
    val blocks = buildList {
        for (z in 5..14) for (x in -1..1) {
            add(CivPlanBlock(CivPosition(x, 64, z), if (height < 0) "minecraft:air" else "minecraft:dirt", "minecraft:coarse_dirt"))
            for (dy in 1..height) add(CivPlanBlock(CivPosition(x, 64 + dy, z),
                if (dy == height) CivsEntrancePath.GRASS else "minecraft:dirt", "minecraft:air"))
        }
    }
    val route = (0..18).map { CivPosition(0, 65, it) }
    return city to CivPlacementPlan(house.id, city.id, world, house, emptyList(), capturedSha256 = "a".repeat(64),
        terrain = CivTerraformPlan(CivBox(CivPosition(-1, 60, 0), CivPosition(1, 70, 18)), blocks, route, 64, 0, 0))
}
