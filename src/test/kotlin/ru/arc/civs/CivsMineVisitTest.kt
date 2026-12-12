package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import ru.arc.paper.npc.PacketPlayerNpc
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.util.UUID

class CivsMineVisitTest : FunSpec({
    test("an upgraded miner arrives from its paid prior-level stance before rebuilding the current prefix") {
        mineVisitFixture { h ->
            val previous = h.mine
            val oldPlan = requireNotNull(CivsMinePlan.forBuilding(previous))
            val paid = oldPlan.normalizedProgress(0,
                mapOf("spine" to oldPlan.sections.getValue("spine").size.toLong()))
            val oldState = CivMinePlanState(CivsMinePlan.VERSION, paid.first, sectionSteps = paid.second)
            val mine = previous.copy(level = 2, schematicId = previous.schematicId.dropLast(1) + "2")
            val state = requireNotNull(CivsMineProgress.upgraded(previous, mine, oldState, null))
            h.city = CivsRules.validate(h.city.copy(buildings = h.city.buildings.map { if (it.id == mine.id) mine else it },
                minePlans = mapOf(mine.id.toString() to state)))
            val before = h.city
            val standing = h.standing.copy(y = 60)
            val focus = standing.copy(x = standing.x + 3)
            for (x in standing.x + 1..focus.x) for (y in standing.y..standing.y + 2)
                h.world.getBlockAt(x, y, standing.z).type = Material.AIR
            h.world.getBlockAt(focus.x, focus.y, focus.z).type = Material.STONE
            h.at = standing.location(h.world)
            h.world.time = 0
            val action = CivWorldWork(h.worker.id, h.worker.completedCycles, mine.id, standing,
                listOf(CivPlanBlock(focus, "minecraft:stone", "minecraft:air")), durationMillis = 2_000,
                status = "digging-mine", focus = focus, miningPlanVersion = CivsMinePlan.VERSION,
                miningStep = 0, miningAccessStep = 0, miningAccessSections = emptyMap())
            h.actor.plan = h.actor.plan.copy(workplace = standing, workMillis = action.durationMillis, worldWork = action)
            h.actor.cycle = h.actor.plan.cycle().also { it.start() }
            h.runtime.actors[h.worker.id] = h.actor
            val (owner, routes) = h.nativeWorkOwner()
            val current = requireNotNull(CivsMinePlan.forBuilding(mine))
            state.nextStep shouldBe 0L
            state.sectionSteps shouldBe emptyMap()
            CivsMineProgress.validLevels(mine, state) shouldBe true
            current.builtStanding(CivsMinePlan.localPoint(mine, standing), 0) shouldBe false
            CivsMineProgress.priorStanding(mine, state, standing) shouldBe true
            citizenMineWorkRouteAllowed(mine, h.at.point(), 0, state, emptyMap()) shouldBe true
            citizenPacketSupported(h.world, h.at.point()) shouldBe true
            citizenCanReachBlock(h.npc, focus, CITIZEN_MINE_REACH) shouldBe true

            h.city = before.copy(minePlans = mapOf(mine.id.toString() to state.copy(levels = null)))
            routes.canWorkFrom(h.actor, action) shouldBe false
            val unpaid = state.copy(levels = listOf(state.levels!!.single().copy(nextStep = 0, sectionSteps = emptyMap())))
            CivsMineProgress.validLevels(mine, unpaid) shouldBe true
            h.city = before.copy(minePlans = mapOf(mine.id.toString() to unpaid))
            routes.canWorkFrom(h.actor, action) shouldBe false
            h.city = before
            val support = (standing.y - 1..standing.y + 1).map { h.world.getBlockAt(standing.x, it, standing.z) }
            val supported = support.map { it.blockData }
            support.forEach { it.type = Material.AIR }
            routes.canWorkFrom(h.actor, action) shouldBe false
            support.zip(supported).forEach { (block, data) -> block.blockData = data }
            val wall = (standing.y..standing.y + 2).map { h.world.getBlockAt(standing.x + 1, it, standing.z) }
            wall.forEach { it.type = Material.STONE }
            routes.canWorkFrom(h.actor, action) shouldBe false
            wall.forEach { it.type = Material.AIR }

            routes.canWorkFrom(h.actor, action) shouldBe true
            routes.arrivedAt(h.actor, h.city, h.world, standing) shouldBe true
            owner.update(h.actor, h.city, h.world, h.now)
            h.actor.cycle.phase shouldBe CitizenPhase.WORKING
            h.actor.cycle.observedWorkMillis shouldBe 0L
            h.city shouldBe before
            h.world.getBlockAt(focus.x, focus.y, focus.z).type shouldBe Material.STONE
        }
    }

    test("a paid native ladder visit walks down and back without work mining progress items or delivery") {
        mineVisitFixture { h ->
            val before = h.city
            var lowest = h.at.y
            var lowestPoint = h.at.point()
            var selectedTarget: CivPosition? = null
            var lastReason: String? = null
            val statuses = mutableSetOf<String>()
            var admitted = false
            for (tick in 1..1_000) {
                h.update()
                h.actor.mineVisit?.let { visit ->
                    admitted = true
                    if (visit.target != null) selectedTarget = visit.target
                    if (visit.failure != null) lastReason = visit.failure
                }
                h.walk()
                h.runtime.statuses[h.worker.id]?.let(statuses::add)
                if (h.at.y < lowest) { lowest = h.at.y; lowestPoint = h.at.point() }
                h.actor.cycle.phase shouldBe CitizenPhase.IDLE
                h.actor.cycle.observedWorkMillis shouldBe 0L
                h.actor.cycle.beginDelivery(h.now) shouldBe null
                h.city shouldBe before
                if (admitted && h.actor.mineVisit == null) break
            }
            withClue("actual=${h.at} lowest=$lowest target=$selectedTarget reason=$lastReason visit=${h.actor.mineVisit?.goal}") {
                admitted shouldBe true
                ("mine-descending" in statuses) shouldBe true
                ("mine-returning" in statuses) shouldBe true
                ("route-unreachable" in statuses) shouldBe false
                val target = requireNotNull(selectedTarget)
                target shouldBe h.standing.copy(y = 60)
                // Measured native arrival is y60.345: the existing endpoint contract permits half a block.
                kotlin.math.floor(lowest).toInt() shouldBe target.y
                (h.standing.y - lowest >= 3.5) shouldBe true
                citizenAtSupportedEndpoint(h.world, lowestPoint, target) shouldBe true
                citizenPacketBodyClear(h.world, lowestPoint, false) shouldBe true
                h.world.getBlockAt(target.x, target.y, target.z).type shouldBe Material.LADDER
                h.actor.mineVisit shouldBe null
                citizenAtStorage(h.world, h.at.point(), requireNotNull(h.mine.control)) shouldBe true
            }
            h.actor.plan.worldWork shouldBe h.work
            CivsMineFallback.matches(h.work) shouldBe true
            h.work.standing shouldBe h.standing
            h.work.outputs shouldBe mapOf("COAL" to 1L)
            h.world.getBlockAt(h.denied.x, h.denied.y, h.denied.z).type shouldBe Material.WATER
            h.actor.cycle.start()
            h.actor.cycle.arrive(h.now)
            for (elapsed in 1_000L..5_000L step 1_000) h.actor.cycle.work(h.now + elapsed)
            h.actor.cycle.phase shouldBe CitizenPhase.WORKING
            h.actor.cycle.work(h.now + 6_000)
            h.actor.cycle.phase shouldBe CitizenPhase.READY
        }
    }

    test("actor recreation plan reevaluation and fallback output rolls cannot repeat an unchanged visit") {
        mineVisitFixture { h ->
            h.selectTarget()
            requireNotNull(h.actor.mineVisit).key.workerId shouldBe h.worker.id
            val recreated = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            h.manager.update(recreated, h.city, h.worker, h.world, h.now) shouldBe false
            recreated.mineVisit shouldBe null
            val later = h.work.copy(cycle = 1, outputs = mapOf("RAW_IRON" to 1L))
            CivsMineFallback.withCause(later, h.need.copy(cycle = 1))
            val nextWorker = h.worker.copy(completedCycles = 1)
            val next = recreated.plan.copy(token = recreated.plan.token.copy(completedCycles = 1), worldWork = later)
            recreated.plan = next
            recreated.cycle = next.cycle()
            h.manager.update(recreated, h.city.copy(workers = listOf(nextWorker)), nextWorker, h.world, h.now) shouldBe false
            h.manager.retainedAttempts shouldBe 1
            h.manager.retain(emptyList())
            h.manager.retainedAttempts shouldBe 0
            h.manager.retain(listOf(h.city))
            h.manager.update(recreated, h.city.copy(workers = listOf(nextWorker)), nextWorker, h.world, h.now) shouldBe true
        }
    }

    test("a changed native safety denial admits one new attempt without changing the paid proof") {
        mineVisitFixture { h ->
            h.selectTarget()
            val recreated = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            CivsMineFallback.withCause(h.work, h.need.copy(reason = "mine-foreign-block", blockMaterial = "SMOOTH_BASALT"))
            h.manager.update(recreated, h.city, h.worker, h.world, h.now) shouldBe true
            h.manager.retainedAttempts shouldBe 1
            recreated.mineVisit?.key?.cause?.reason shouldBe "mine-foreign-block"
        }
    }

    test("alternating safety denials cannot repeat an already attempted visit or delay its fallback work") {
        mineVisitFixture { h ->
            val before = h.city
            h.selectTarget()
            val changed = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            CivsMineFallback.withCause(h.work, h.need.copy(reason = "mine-foreign-block", blockMaterial = "COBBLESTONE"))
            h.manager.update(changed, h.city, h.worker, h.world, h.now) shouldBe true

            val repeated = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            CivsMineFallback.withCause(h.work, h.need)
            h.manager.update(repeated, h.city, h.worker, h.world, h.now) shouldBe false
            repeated.mineVisit shouldBe null
            repeated.cycle.start()
            repeated.cycle.arrive(h.now)
            for (elapsed in 1_000L..CivsMineFallback.DURATION_MILLIS step 1_000)
                repeated.cycle.work(h.now + elapsed)
            repeated.cycle.phase shouldBe CitizenPhase.READY
            repeated.cycle.observedWorkMillis shouldBe CivsMineFallback.DURATION_MILLIS
            h.city shouldBe before
            h.worker.completedCycles shouldBe 0L
            CivsMineFallback.matches(requireNotNull(repeated.plan.worldWork)) shouldBe true
        }
    }

    test("changed paid proof resets all attempted safety causes for that worker") {
        mineVisitFixture { h ->
            h.selectTarget()
            val changed = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            CivsMineFallback.withCause(h.work, h.need.copy(reason = "mine-foreign-block", blockMaterial = "COBBLESTONE"))
            h.manager.update(changed, h.city, h.worker, h.world, h.now) shouldBe true

            val previous = h.city.minePlans!!.getValue(h.mine.id.toString())
            h.city = h.city.copy(minePlans = mapOf(h.mine.id.toString() to previous.copy(nextStep = previous.nextStep + 1)))
            val next = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            CivsMineFallback.withCause(h.work, h.need)
            h.manager.update(next, h.city, h.worker, h.world, h.now) shouldBe true
            val repeated = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            h.manager.update(repeated, h.city, h.worker, h.world, h.now) shouldBe false
            h.manager.retainedAttempts shouldBe 1
        }
    }

    test("changed building resets attempted safety causes without resetting its worker identity") {
        mineVisitFixture { h ->
            h.selectTarget()
            val upgraded = h.mine.copy(level = 2, schematicId = h.mine.schematicId.dropLast(1) + "2")
            h.city = h.city.copy(buildings = listOf(upgraded))
            val next = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            h.manager.update(next, h.city, h.worker, h.world, h.now) shouldBe true
            val repeated = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            h.manager.update(repeated, h.city, h.worker, h.world, h.now) shouldBe false
            h.manager.retainedAttempts shouldBe 1
        }
    }

    test("per-proof safety cause memory saturates without evicting old attempts and reopens on paid progress") {
        mineVisitFixture { h ->
            h.selectTarget()
            // One initial cause plus31 distinct native denials fills the fixed32-cause bound.
            for (index in 1..31) {
                val next = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
                CivsMineFallback.withCause(h.work, h.need.copy(point = h.denied.copy(x = h.denied.x + index)))
                h.manager.update(next, h.city, h.worker, h.world, h.now) shouldBe true
            }
            val saturated = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            CivsMineFallback.withCause(h.work, h.need.copy(point = h.denied.copy(x = h.denied.x + 32)))
            h.manager.update(saturated, h.city, h.worker, h.world, h.now) shouldBe false
            val repeated = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            CivsMineFallback.withCause(h.work, h.need)
            h.manager.update(repeated, h.city, h.worker, h.world, h.now) shouldBe false
            h.manager.retainedAttempts shouldBe 1

            val previous = h.city.minePlans!!.getValue(h.mine.id.toString())
            h.city = h.city.copy(minePlans = mapOf(h.mine.id.toString() to previous.copy(nextStep = previous.nextStep + 1)))
            val afterProgress = CitizenActor(h.city.id, h.worker.id, h.world.uid, h.npc, h.actor.plan)
            h.manager.update(afterProgress, h.city, h.worker, h.world, h.now) shouldBe true
            h.manager.retainedAttempts shouldBe 1
        }
    }

    test("changed proof cancels stale native search and blocks an unpaid return without teleport or work") {
        mineVisitFixture { h ->
            val visit = h.selectTarget()
            val old = requireNotNull(h.actor.route).motion
            h.at = requireNotNull(visit.target).location(h.world)
            h.city = h.city.copy(minePlans = mapOf(h.mine.id.toString() to CivMinePlanState(CivsMinePlan.VERSION, 0)))
            h.manager.reconcile(h.actor, h.city)
            visit.returning shouldBe true
            h.runtime.statuses[h.worker.id] shouldBe "mine-returning"
            h.actor.route shouldBe null
            old.searching shouldBe false
            old.preparationPhase shouldBe "cancelled"
            visit.passage.completed(h.at.point()) shouldBe false
            val actual = h.at.point()
            repeat(20) { h.update(); h.walk() }
            h.at.point() shouldBe actual
            (h.starts <= 2) shouldBe true // One outbound attempt, then one failed return; five-second cooldown remains.
            h.actor.mineVisit?.returning shouldBe true
            h.actor.cycle.observedWorkMillis shouldBe 0L
            h.worker.completedCycles shouldBe 0L
            h.runtime.statuses[h.worker.id] shouldBe "route-unreachable"
            h.now += 5_000
            h.update()
            h.runtime.statuses[h.worker.id] shouldBe "mine-returning"
            h.starts shouldBe 3
        }
    }

    test("visit standing rechecks real solids fluids support loaded chunks and completed authority") {
        mineVisitFixture { h ->
            val visit = h.selectTarget()
            val point = requireNotNull(visit.target)
            CivsMineVisits.safe(h.city, h.world, visit, point) shouldBe true
            for (hazard in listOf(Material.STONE, Material.WATER, Material.LAVA)) {
                val block = h.world.getBlockAt(point.x, point.y + 1, point.z)
                val before = block.blockData
                block.type = hazard
                CivsMineVisits.safe(h.city, h.world, visit, point) shouldBe false
                block.blockData = before
            }
            val support = (-1..1).map { dy -> h.world.getBlockAt(point.x, point.y + dy, point.z) }
            val beforeSupport = support.map { it.blockData }
            support.forEach { it.type = Material.AIR }
            CivsMineVisits.safe(h.city, h.world, visit, point) shouldBe false
            support.zip(beforeSupport).forEach { (block, data) -> block.blockData = data }
            h.world.unloadChunk(point.x shr 4, point.z shr 4)
            CivsMineVisits.safe(h.city, h.world, visit, point) shouldBe false
            h.world.loadChunk(point.x shr 4, point.z shr 4)
            visit.passage = CitizenMinePassage({ false }, { false })
            CivsMineVisits.safe(h.city, h.world, visit, point) shouldBe false
        }
    }

    test("losing native target safety retires descent and preserves the barrel action") {
        mineVisitFixture { h ->
            val visit = h.selectTarget()
            val old = requireNotNull(h.actor.route).motion
            val target = requireNotNull(visit.target)
            h.world.getBlockAt(target.x, target.y + 1, target.z).type = Material.WATER
            h.update()
            old.searching shouldBe false
            old.preparationPhase shouldBe "cancelled"
            h.at.point() shouldBe h.standing.point()
            h.actor.mineVisit shouldBe null
            h.actor.plan.worldWork shouldBe h.work
            h.actor.cycle.observedWorkMillis shouldBe 0L
        }
    }

    test("one quarry retains its visitor through route cancellation blocked return and retired proof") {
        mineVisitFixture { h ->
            val waiting = h.addMiner()
            val before = h.city
            val cycle = waiting.actor.cycle
            val owner = h.selectTarget()
            h.routes.cancelRoute(h.actor)
            h.manager.update(waiting.actor, h.city, waiting.worker, h.world, h.now) shouldBe true
            waiting.actor.mineVisit shouldBe null
            h.manager.retainedAttempts shouldBe 1
            h.runtime.statuses[waiting.worker.id] shouldBe "mine-waiting"

            h.at = requireNotNull(owner.target).location(h.world)
            h.city = h.city.copy(minePlans = mapOf(h.mine.id.toString() to CivMinePlanState(CivsMinePlan.VERSION, 0)))
            h.manager.reconcile(h.actor, h.city)
            h.actor.plan = h.actor.plan.copy(idleReason = "searching-work", worldWork = null)
            h.manager.reconcile(h.actor, h.city)
            owner.returning shouldBe true
            owner.planRetired shouldBe true
            every { h.routes.startRoute(h.actor, any(), any(), any(), any()) } returns false
            h.update()
            (owner.retryAt > h.now) shouldBe true
            repeat(20) {
                h.manager.update(waiting.actor, h.city, waiting.worker, h.world, h.now + it * 500) shouldBe true
                waiting.actor.mineVisit shouldBe null
                (waiting.actor.cycle === cycle) shouldBe true
                cycle.phase shouldBe CitizenPhase.IDLE
                cycle.observedWorkMillis shouldBe 0L
                cycle.beginDelivery(h.now) shouldBe null
                h.manager.retainedAttempts shouldBe 1
            }
            h.city.workers shouldBe before.workers
            h.city.stock shouldBe before.stock
            h.city.inventory shouldBe before.inventory
            h.actor.mineVisit shouldBe owner

            h.at = h.standing.location(h.world)
            h.update()
            h.actor.mineVisit shouldBe null
            // Restore the paid proof; waiting did not consume this miner's first attempt.
            h.city = h.city.copy(minePlans = before.minePlans)
            h.manager.update(waiting.actor, h.city, waiting.worker, h.world, h.now) shouldBe true
            waiting.actor.mineVisit?.key?.workerId shouldBe waiting.worker.id
            h.manager.retainedAttempts shouldBe 2
            cycle.phase shouldBe CitizenPhase.IDLE
            cycle.observedWorkMillis shouldBe 0L
            h.city shouldBe before
        }
    }

    test("waiting happens before ordinary storage travel and preserves the same safe idle route") {
        mineVisitFixture { h ->
            // The storage stance is inside the real quarry footprint; its idle entrance is outside.
            val mine = h.mine.copy(entrance = h.standing.copy(x = h.mine.bounds.min.x - 1))
            for (x in mine.entrance.x - 10..mine.entrance.x + 10)
                for (z in mine.entrance.z - 10..mine.entrance.z + 10)
                    if (x != h.standing.x || z != h.standing.z)
                        h.world.getBlockAt(x, h.standing.y - 1, z).type = Material.STONE
            // Start outside the idle radius so returning to its entrance is deterministic, without a random wander target.
            val waiting = h.addMiner(mine, mine.entrance.copy(x = mine.entrance.x - 9).location(h.world))
            val before = h.city
            val cycle = waiting.actor.cycle
            h.selectTarget()
            val work = h.workOwner()
            repeat(40) {
                h.now += 50
                h.runtime.wanderBudget = 8
                work.update(waiting.actor, h.city, h.world, h.now)
                h.runtime.statuses[waiting.worker.id] shouldBe "mine-waiting"
                waiting.actor.mineVisit shouldBe null
                (waiting.actor.cycle === cycle) shouldBe true
                cycle.phase shouldBe CitizenPhase.IDLE
                cycle.observedWorkMillis shouldBe 0L
            }
            val idle = requireNotNull(waiting.actor.route)
            idle.idleAnchor shouldBe mine.entrance
            citizenIdleTerrain(h.world, idle.authored, h.city.buildings) shouldBe true
            citizenWithinIdleArea(mine.entrance, idle.authored.point()) shouldBe true
            repeat(20) {
                h.now += 50
                work.update(waiting.actor, h.city, h.world, h.now)
                (waiting.actor.route === idle) shouldBe true
                waiting.actor.mineVisit shouldBe null
                cycle.phase shouldBe CitizenPhase.IDLE
                cycle.observedWorkMillis shouldBe 0L
            }
            h.city shouldBe before
            val visits = mineVisitField(work, "mineVisits") as CivsMineVisits
            visits.retainedAttempts shouldBe 0

            h.runtime.actors.remove(h.worker.id)
            work.update(waiting.actor, h.city, h.world, ++h.now)
            waiting.actor.mineVisit shouldBe null
            val storage = requireNotNull(waiting.actor.route)
            (storage === idle) shouldBe false
            storage.idleAnchor shouldBe null
            storage.authored shouldBe h.standing
            cycle.phase shouldBe CitizenPhase.IDLE
            cycle.observedWorkMillis shouldBe 0L
            visits.retainedAttempts shouldBe 0
            waiting.at = h.standing.location(h.world)
            work.update(waiting.actor, h.city, h.world, ++h.now)
            waiting.actor.mineVisit?.key?.workerId shouldBe waiting.worker.id
            visits.retainedAttempts shouldBe 1
            h.city shouldBe before
            cycle.phase shouldBe CitizenPhase.IDLE
            cycle.observedWorkMillis shouldBe 0L
        }
    }

    test("another quarry admits independently while a retired native actor no longer holds access") {
        mineVisitFixture { h ->
            h.selectTarget()
            val secondMine = spatialBuilding("caledonia", "miner", 1, CivPosition(32, 69, 0))
            val independent = h.addMiner(secondMine)
            h.manager.update(independent.actor, h.city, independent.worker, h.world, h.now) shouldBe true
            independent.actor.mineVisit?.key?.building?.id shouldBe secondMine.id
            h.actor.mineVisit?.key?.building?.id shouldBe h.mine.id
            val waiting = h.addMiner()
            h.manager.update(waiting.actor, h.city, waiting.worker, h.world, h.now) shouldBe true
            waiting.actor.mineVisit shouldBe null
            every { h.npc.isValid } returns false
            h.manager.update(waiting.actor, h.city, waiting.worker, h.world, h.now) shouldBe true
            waiting.actor.mineVisit?.key?.building?.id shouldBe h.mine.id
            h.manager.retainedAttempts shouldBe 3
            waiting.actor.cycle.observedWorkMillis shouldBe 0L
            waiting.worker.completedCycles shouldBe 0L
        }
    }

    test("mine waiting status respects life cargo and its own visit and clears with the owner") {
        mineVisitFixture { h ->
            val waiting = h.addMiner()
            val owner = h.selectTarget()
            val observations = h.observations(h.workOwner())
            h.runtime.statuses[waiting.worker.id] = "mine-waiting"
            observations.status(waiting.worker.id) shouldBe "workers.status.mine-waiting"
            waiting.actor.combatStatus = "fighting"
            observations.status(waiting.worker.id) shouldBe "workers.status.fighting"
            waiting.actor.combatStatus = null
            waiting.actor.sheltering = true
            observations.status(waiting.worker.id) shouldBe "workers.status.sheltering"
            waiting.actor.sheltering = false
            waiting.actor.tavernService = mockk(relaxed = true)
            observations.status(waiting.worker.id) shouldBe "workers.status.serving-guests"
            waiting.actor.tavernService = null
            waiting.actor.mealVisit = mockk {
                every { seatedFrom } returns null
                every { arrivedAt } returns null
            }
            observations.status(waiting.worker.id) shouldBe "workers.status.route-preparing"
            waiting.actor.mealVisit = null
            waiting.actor.supplyPickup = CitizenSupplyPickup(UUID.randomUUID(), h.mine.id, false)
            observations.status(waiting.worker.id) shouldBe "workers.status.loading-cargo"
            waiting.actor.supplyPickup = null
            waiting.actor.mineVisit = CitizenMineVisit(owner.key.copy(workerId = waiting.worker.id), h.standing,
                owner.candidates, owner.passage, h.now).also { it.returning = true }
            observations.status(waiting.worker.id) shouldBe "workers.status.route-preparing"
            waiting.actor.mineVisit = null
            h.runtime.actors.remove(h.worker.id)
            observations.status(waiting.worker.id) shouldBe "workers.status.waiting"
            waiting.actor.cycle.phase shouldBe CitizenPhase.IDLE
            waiting.actor.cycle.observedWorkMillis shouldBe 0L
        }
    }

    test("a mine waiter returning to its idle area stays outside the supported upper staircase") {
        mineVisitFixture { h ->
            val owner = h.selectTarget()
            h.at = requireNotNull(owner.target).location(h.world)
            val mine = h.staircaseMine(entranceOutside = false)
            val waiting = h.addMiner(mine, h.standing.copy(x = h.standing.x + 12).location(h.world))
            // Exercise a spread start later than two seconds.
            waiting.actor.wander = CitizenWander(UUID(0, 1))
            h.viewers = listOf(CitizenViewer(h.world.uid, h.standing.point()))
            val before = h.city
            val (work, routes) = h.nativeWorkOwner()
            for (tick in 1..60) {
                h.now += 50
                h.runtime.wanderBudget = 8
                work.update(waiting.actor, h.city, h.world, h.now)
                h.runtime.statuses[waiting.worker.id] shouldBe "mine-waiting"
                if (waiting.actor.route != null) break
            }
            val idle = requireNotNull(waiting.actor.route) { "No idle route within 3 seconds of mine waiting" }
            withClue("target=${idle.authored} bounds=${mine.bounds}") {
                mine.bounds.contains(idle.authored.x, idle.authored.y, idle.authored.z) shouldBe false
            }
            citizenStandable(h.world, idle.authored) shouldBe true
            repeat(20) {
                work.update(waiting.actor, h.city, h.world, ++h.now)
                (waiting.actor.route === idle) shouldBe true
            }
            routes.cancelRoute(waiting.actor)
            val destination = h.standing.copy(x = h.standing.x - 5)
            routes.startRoute(waiting.actor, h.world, destination, ++h.now, idleAnchor = mine.entrance) shouldBe true
            val crossing = requireNotNull(waiting.actor.route)
            (mine.id in crossing.allowedBuildings) shouldBe false
            @Suppress("UNCHECKED_CAST")
            val allowed = mineVisitField(crossing.motion, "allowed") as (CivPosition) -> Boolean
            allowed(h.standing) shouldBe false
            for (tick in 1..400) {
                h.walk(waiting)
                val at = waiting.at
                (at.blockX in mine.bounds.min.x..mine.bounds.max.x &&
                    at.blockZ in mine.bounds.min.z..mine.bounds.max.z) shouldBe false
                if (crossing.motion.finished) break
            }
            citizenAtSupportedEndpoint(h.world, waiting.at.point(), destination) shouldBe true
            waiting.actor.mineVisit shouldBe null
            waiting.actor.cycle.phase shouldBe CitizenPhase.IDLE
            waiting.actor.cycle.observedWorkMillis shouldBe 0L
            (mineVisitField(work, "mineVisits") as CivsMineVisits).retainedAttempts shouldBe 0
            h.city shouldBe before
        }
    }

    test("a mine waiter inside the upper staircase escapes to the outside entrance before wandering") {
        mineVisitFixture { h ->
            val owner = h.selectTarget()
            h.at = requireNotNull(owner.target).location(h.world)
            val mine = h.staircaseMine(entranceOutside = true)
            val waiting = h.addMiner(mine)
            val before = h.city
            val (work, routes) = h.nativeWorkOwner()
            repeat(40) {
                h.now += 50
                h.runtime.wanderBudget = 8
                work.update(waiting.actor, h.city, h.world, h.now)
            }
            val escape = requireNotNull(waiting.actor.route)
            escape.authored shouldBe mine.entrance
            mine.bounds.contains(escape.authored.x, escape.authored.y, escape.authored.z) shouldBe false
            var outside = false
            for (tick in 1..200) {
                h.walk(waiting)
                val at = waiting.at
                val inside = at.blockX in mine.bounds.min.x..mine.bounds.max.x && at.blockZ in mine.bounds.min.z..mine.bounds.max.z
                if (outside) inside shouldBe false
                if (!inside) outside = true
                if (escape.motion.finished) break
            }
            outside shouldBe true
            citizenAtSupportedEndpoint(h.world, waiting.at.point(), mine.entrance) shouldBe true
            routes.cancelRoute(waiting.actor)
            val destination = h.standing.copy(x = h.standing.x - 5)
            routes.startRoute(waiting.actor, h.world, destination, ++h.now, idleAnchor = mine.entrance) shouldBe true
            val holding = requireNotNull(waiting.actor.route)
            (mine.id in holding.allowedBuildings) shouldBe false
            @Suppress("UNCHECKED_CAST")
            val allowed = mineVisitField(holding.motion, "allowed") as (CivPosition) -> Boolean
            allowed(h.standing) shouldBe false
            waiting.actor.cycle.phase shouldBe CitizenPhase.IDLE
            waiting.actor.cycle.observedWorkMillis shouldBe 0L
            h.city shouldBe before
        }
    }

    for (started in listOf(false, true)) test("an optional visitor holds a real physical miner before admission started=$started") {
        mineVisitFixture { h ->
            h.selectTarget()
            val real = h.addMiner()
            val action = h.physical(real, started)
            if (started) h.city = h.city.copy(autonomy = null) // Ordinary physical mines share the same narrow access.
            val before = h.city
            val cycle = real.actor.cycle
            val phase = cycle.phase
            val (work, routes) = h.nativeWorkOwner()
            work.update(real.actor, h.city, h.world, ++h.now)
            h.runtime.statuses[real.worker.id] shouldBe "mine-waiting"
            real.actor.route?.let { (it.idleAnchor != null) shouldBe true }
            (real.actor.cycle === cycle) shouldBe true
            cycle.phase shouldBe phase
            cycle.observedWorkMillis shouldBe 0L
            real.actor.plan.worldWork shouldBe action
            routes.startRoute(real.actor, h.world, action.standing, ++h.now) shouldBe false
            (mineVisitField(work, "mineVisits") as CivsMineVisits).retainedAttempts shouldBe 0
            h.city shouldBe before
        }
    }

    test("a physical route holds access through deep cancellation closed search assignment and proof changes") {
        mineVisitFixture { h ->
            val real = h.addMiner()
            val action = h.physical(real)
            val before = h.city
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(real.actor, h.world, action.standing, h.now) shouldBe true
            work.waitingForMineAccess(h.actor, h.city, h.worker) shouldBe true
            h.manager.update(h.actor, h.city, h.worker, h.world, h.now) shouldBe true
            h.actor.mineVisit shouldBe null
            h.manager.retainedAttempts shouldBe 0
            real.at = action.standing.location(h.world)
            routes.cancelRoute(real.actor)
            real.actor.cycle.arrive(h.now)
            real.actor.cycle.work(h.now + 1_000)
            val credited = real.actor.cycle.observedWorkMillis
            credited shouldBe 1_000L
            real.actor.cycle.close()
            val hall = h.city.buildings.first { it.type == BuildingType.TOWN_HALL }
            real.actor.plan = real.actor.plan.copy(token = real.actor.plan.token.copy(assignmentId = hall.id),
                type = hall.type, storage = requireNotNull(hall.control), workplace = null,
                idleReason = "searching-work", worldWork = null)
            h.city = h.city.copy(workers = h.city.workers.map { if (it.id == real.worker.id) it.copy(assignment = hall.id) else it },
                minePlans = mapOf(h.mine.id.toString() to CivMinePlanState(CivsMinePlan.VERSION, 0)))
            work.retainConstruction(listOf(h.city))
            work.waitingForMineAccess(h.actor, h.city, h.worker) shouldBe true
            h.manager.update(h.actor, h.city, h.worker, h.world, ++h.now) shouldBe true
            h.actor.mineVisit shouldBe null
            real.actor.cycle.phase shouldBe CitizenPhase.CLOSED
            real.actor.cycle.observedWorkMillis shouldBe credited
            h.city.stock shouldBe before.stock
            h.city.workers.map { it.items } shouldBe before.workers.map { it.items }

            real.at = h.standing.location(h.world)
            work.retainConstruction(listOf(h.city))
            h.city = h.city.copy(minePlans = before.minePlans)
            work.waitingForMineAccess(h.actor, h.city, h.worker) shouldBe false
            h.manager.update(h.actor, h.city, h.worker, h.world, ++h.now) shouldBe true
            h.actor.mineVisit?.key?.workerId shouldBe h.worker.id
            h.manager.retainedAttempts shouldBe 1
        }
    }

    test("two physical waiters do not own access until the first real route is admitted") {
        mineVisitFixture { h ->
            val first = h.addMiner()
            val second = h.addMiner()
            val firstWork = h.physical(first)
            val secondWork = h.physical(second)
            val before = h.city
            val (work, routes) = h.nativeWorkOwner()
            work.waitingForMineAccess(first.actor, h.city, first.worker) shouldBe false
            work.waitingForMineAccess(second.actor, h.city, second.worker) shouldBe false
            routes.startRoute(first.actor, h.world, firstWork.standing, h.now) shouldBe true
            work.waitingForMineAccess(first.actor, h.city, first.worker) shouldBe false
            work.waitingForMineAccess(second.actor, h.city, second.worker) shouldBe true
            routes.startRoute(second.actor, h.world, secondWork.standing, ++h.now) shouldBe false
            second.actor.route shouldBe null
            routes.cancelRoute(first.actor)
            work.retainConstruction(listOf(h.city))
            work.waitingForMineAccess(second.actor, h.city, second.worker) shouldBe false
            routes.startRoute(second.actor, h.world, secondWork.standing, ++h.now) shouldBe true
            work.waitingForMineAccess(first.actor, h.city, first.worker) shouldBe true
            first.actor.cycle.phase shouldBe CitizenPhase.TO_WORK
            second.actor.cycle.phase shouldBe CitizenPhase.TO_WORK
            first.actor.cycle.observedWorkMillis shouldBe 0L
            second.actor.cycle.observedWorkMillis shouldBe 0L
            h.city shouldBe before
        }
    }

    test("three same-mine workers admit the oldest waiter after release despite actor order idle cancellation and proof churn") {
        mineVisitFixture { h ->
            val owner = h.addMiner()
            val oldest = h.addMiner()
            val newcomer = h.addMiner()
            h.runtime.actors.remove(h.worker.id)
            h.city = h.city.copy(workers = h.city.workers.filterNot { it.id == h.worker.id })
            val ownerWork = h.physical(owner, started = false)
            val oldestWork = h.physical(oldest, started = false)
            val newcomerWork = h.physical(newcomer, started = false)
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(owner.actor, h.world, ownerWork.standing, h.now) shouldBe true
            owner.at = ownerWork.standing.location(h.world)
            routes.cancelRoute(owner.actor)
            h.runtime.residentObservedAt = h.now
            work.waitingForMineAccess(oldest.actor, h.city, oldest.worker) shouldBe true
            h.runtime.residentObservedAt = ++h.now
            work.waitingForMineAccess(newcomer.actor, h.city, newcomer.worker) shouldBe true
            routes.cancelRoute(oldest.actor)
            val previous = h.city.minePlans!!.getValue(h.mine.id.toString())
            h.city = h.city.copy(minePlans = mapOf(h.mine.id.toString() to previous.copy(nextStep = previous.nextStep + 1)))
            work.retainConstruction(listOf(h.city))
            work.waitingForMineAccess(owner.actor, h.city, owner.worker) shouldBe false

            owner.at = h.standing.location(h.world)
            work.retainConstruction(listOf(h.city))
            // Process the newer actor first: iteration order must not choose the next owner.
            routes.startRoute(newcomer.actor, h.world, newcomerWork.standing, ++h.now) shouldBe false
            routes.startRoute(oldest.actor, h.world, oldestWork.standing, ++h.now) shouldBe true
            routes.startRoute(owner.actor, h.world, ownerWork.standing, ++h.now) shouldBe false
            oldest.actor.mineAccess?.id shouldBe h.mine.id
            newcomer.actor.mineAccess shouldBe null
            h.city.workers.forEach { it.completedCycles shouldBe 0L }
        }
    }

    test("a contended underground owner takes ordinary safe egress after thirty seconds before starting another receipt") {
        mineVisitFixture { h ->
            val owner = h.addMiner()
            val waiting = h.addMiner()
            h.runtime.actors.remove(h.worker.id)
            h.city = h.city.copy(workers = h.city.workers.filterNot { it.id == h.worker.id })
            val action = h.physical(owner, started = false)
            val next = h.physical(waiting, started = false)
            val before = h.city
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(owner.actor, h.world, action.standing, h.now) shouldBe true
            owner.at = action.standing.location(h.world)
            routes.cancelRoute(owner.actor)
            h.runtime.residentObservedAt = h.now
            work.waitingForMineAccess(waiting.actor, h.city, waiting.worker) shouldBe true
            work.update(owner.actor, h.city, h.world, h.now + 30_001)
            requireNotNull(owner.actor.route).authored shouldBe owner.actor.plan.storage
            owner.actor.mineAccess?.id shouldBe h.mine.id
            owner.actor.cycle.phase shouldBe CitizenPhase.IDLE
            owner.actor.cycle.observedWorkMillis shouldBe 0L
            work.waitingForMineAccess(waiting.actor, h.city, waiting.worker) shouldBe true
            h.city shouldBe before

            owner.at = h.standing.location(h.world)
            routes.cancelRoute(owner.actor)
            work.retainConstruction(listOf(h.city))
            // The former owner joins behind the existing waiter rather than reclaiming its turn.
            routes.startRoute(owner.actor, h.world, action.standing, h.now + 30_002) shouldBe false
            routes.startRoute(waiting.actor, h.world, next.standing, h.now + 30_003) shouldBe true
            h.city shouldBe before
        }
    }

    test("a fairness egress retains its same-cycle plan and real return route across a changed cached target") {
        mineVisitFixture { h ->
            val owner = h.addMiner()
            val waiting = h.addMiner()
            h.runtime.actors.remove(h.worker.id)
            h.city = h.city.copy(workers = h.city.workers.filterNot { it.id == h.worker.id })
            val action = h.physical(owner, started = false)
            h.physical(waiting, started = false)
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(owner.actor, h.world, action.standing, h.now) shouldBe true
            owner.at = action.standing.location(h.world)
            routes.cancelRoute(owner.actor)
            h.runtime.residentObservedAt = h.now
            work.waitingForMineAccess(waiting.actor, h.city, waiting.worker) shouldBe true
            work.update(owner.actor, h.city, h.world, h.now + 30_001)
            val returning = requireNotNull(owner.actor.route)
            val before = owner.actor.plan
            var replans = 0
            val planning = CivsCitizenPlanning(h.runtime, { routes }, { mockk(relaxed = true) },
                { mockk(relaxed = true) }, { work }, { mockk(relaxed = true) }, { mockk(relaxed = true) },
                { mockk(relaxed = true) }, courierPlan = { _, _ -> null },
                workPlan = { _, _ -> replans++; action.copy(standing = action.standing.copy(x = action.standing.x + 1)) },
                workIdleReason = { _, _ -> "searching-work" }, productionReady = { _, _ -> true },
                workInputsReady = { _, _ -> true }, craftPlan = { _, _ -> null }, workstation = null,
                remove = { _, reason -> error("Unexpected actor removal: $reason") })
            val retained = requireNotNull(planning.currentPlan(owner.actor, h.city, owner.worker))
            (retained === before) shouldBe true
            replans shouldBe 0
            planning.reconcilePlan(owner.actor, retained, h.city) shouldBe true
            (owner.actor.route === returning) shouldBe true
            owner.actor.workDetour shouldBe before.token
            owner.actor.cycle.observedWorkMillis shouldBe 0L
        }
    }

    for (cancel in listOf("assignment", "actor", "world", "searching", "missing-work", "pending-harm"))
    test("a cancelled $cancel mine request cannot strand the next waiter") {
        mineVisitFixture { h ->
            val owner = h.addMiner()
            val cancelled = h.addMiner()
            val waiting = h.addMiner()
            h.runtime.actors.remove(h.worker.id)
            h.city = h.city.copy(workers = h.city.workers.filterNot { it.id == h.worker.id })
            val action = h.physical(owner, started = false)
            h.physical(cancelled, started = false)
            val next = h.physical(waiting, started = false)
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(owner.actor, h.world, action.standing, h.now) shouldBe true
            owner.at = action.standing.location(h.world)
            routes.cancelRoute(owner.actor)
            h.runtime.residentObservedAt = h.now
            work.waitingForMineAccess(cancelled.actor, h.city, cancelled.worker) shouldBe true
            work.waitingForMineAccess(waiting.actor, h.city, waiting.worker) shouldBe true
            when (cancel) {
                "assignment" -> h.city = h.city.copy(workers = h.city.workers.map {
                    if (it.id == cancelled.worker.id) it.copy(assignment = null) else it
                })
                "actor" -> every { cancelled.actor.npc.isValid } returns false
                "world" -> every { cancelled.actor.npc.world } returns CivsWorksiteWorldFixture("retired-mine-request-world")
                "searching" -> cancelled.actor.plan = cancelled.actor.plan.copy(idleReason = "searching-work")
                "missing-work" -> cancelled.actor.plan = cancelled.actor.plan.copy(worldWork = null)
                else -> h.runtime.pendingHarm += cancelled.worker.id
            }
            owner.at = h.standing.location(h.world)
            work.retainConstruction(listOf(h.city))
            routes.startRoute(waiting.actor, h.world, next.standing, ++h.now) shouldBe true
            waiting.actor.mineAccess?.id shouldBe h.mine.id
        }
    }

    test("a cancelled underground holder clears its turn deadline without releasing physical access") {
        mineVisitFixture { h ->
            val owner = h.addMiner()
            val waiting = h.addMiner()
            h.runtime.actors.remove(h.worker.id)
            h.city = h.city.copy(workers = h.city.workers.filterNot { it.id == h.worker.id })
            val action = h.physical(owner, started = false)
            h.physical(waiting, started = false)
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(owner.actor, h.world, action.standing, h.now) shouldBe true
            owner.at = action.standing.location(h.world)
            routes.cancelRoute(owner.actor)
            h.runtime.residentObservedAt = h.now
            work.waitingForMineAccess(waiting.actor, h.city, waiting.worker) shouldBe true
            owner.actor.mineContendedAt shouldBe h.now
            owner.actor.mineYieldPin shouldBe null
            val cycle = owner.actor.cycle
            h.city = h.city.copy(workers = h.city.workers.map {
                if (it.id == owner.worker.id) it.copy(assignment = null) else it
            })
            work.retainConstruction(listOf(h.city))
            owner.actor.mineContendedAt shouldBe null
            owner.actor.mineAccess?.id shouldBe h.mine.id
            (owner.actor.cycle === cycle) shouldBe true
            owner.actor.cycle.phase shouldBe CitizenPhase.IDLE
            owner.actor.cycle.observedWorkMillis shouldBe 0L
            owner.actor.route shouldBe null
            work.waitingForMineAccess(waiting.actor, h.city, waiting.worker) shouldBe true
            owner.actor.mineContendedAt shouldBe null
        }
    }

    for (phase in listOf(CitizenPhase.WORKING, CitizenPhase.READY, CitizenPhase.DELIVERING))
    test("a mine contention deadline preserves an accepted $phase receipt until its publication") {
        mineVisitFixture { h ->
            val owner = h.addMiner()
            val waiting = h.addMiner()
            h.runtime.actors.remove(h.worker.id)
            h.city = h.city.copy(workers = h.city.workers.filterNot { it.id == h.worker.id })
            val action = h.physical(owner)
            h.physical(waiting, started = false)
            val before = h.city
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(owner.actor, h.world, action.standing, h.now) shouldBe true
            owner.at = action.standing.location(h.world)
            routes.cancelRoute(owner.actor)
            owner.actor.cycle.arrive(h.now)
            if (phase != CitizenPhase.WORKING)
                for (elapsed in 1_000L..6_000L step 1_000) owner.actor.cycle.work(h.now + elapsed)
            val ticket = if (phase == CitizenPhase.DELIVERING) requireNotNull(owner.actor.cycle.beginDelivery(h.now + 6_000)) else null
            val cycle = owner.actor.cycle
            val observed = cycle.observedWorkMillis
            h.runtime.residentObservedAt = h.now
            work.waitingForMineAccess(waiting.actor, h.city, waiting.worker) shouldBe true
            work.update(owner.actor, h.city, h.world, h.now + 30_001)
            (owner.actor.cycle === cycle) shouldBe true
            cycle.phase shouldBe phase
            cycle.observedWorkMillis shouldBe observed
            if (ticket != null) cycle.acceptsCompletion(ticket) shouldBe true
            owner.actor.route shouldBe null
            owner.at shouldBe action.standing.location(h.world)
            h.city shouldBe before

            // Model the normal completed receipt publication; inventory remains owned by that receipt.
            val completed = owner.worker.copy(completedCycles = owner.worker.completedCycles + 1)
            h.city = h.city.copy(workers = h.city.workers.map { if (it.id == completed.id) completed else it })
            owner.actor.plan = owner.actor.plan.copy(token = owner.actor.plan.token.copy(completedCycles = completed.completedCycles),
                worldWork = action.copy(cycle = completed.completedCycles))
            owner.actor.cycle = owner.actor.plan.cycle()
            work.update(owner.actor, h.city, h.world, h.now + 30_002)
            requireNotNull(owner.actor.route).authored shouldBe owner.actor.plan.storage
            owner.actor.cycle.phase shouldBe CitizenPhase.IDLE
            CivsEquipment.slots(completed) shouldBe CivsEquipment.slots(owner.worker)
        }
    }

    test("a mine turn deadline cannot move an owner while its accepted native item pickup is pending") {
        mineVisitFixture { h ->
            val owner = h.addMiner()
            val waiting = h.addMiner()
            h.runtime.actors.remove(h.worker.id)
            h.city = h.city.copy(workers = h.city.workers.filterNot { it.id == h.worker.id })
            val action = h.physical(owner, started = false)
            h.physical(waiting, started = false)
            val before = h.city
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(owner.actor, h.world, action.standing, h.now) shouldBe true
            owner.at = action.standing.location(h.world)
            routes.cancelRoute(owner.actor)
            h.runtime.residentObservedAt = h.now
            work.waitingForMineAccess(waiting.actor, h.city, waiting.worker) shouldBe true
            val pickup = CitizenSupplyPickup(UUID.randomUUID(), h.mine.id, false)
            owner.actor.supplyPickup = pickup
            work.update(owner.actor, h.city, h.world, h.now + 30_001)
            owner.actor.supplyPickup shouldBe pickup
            owner.actor.route shouldBe null
            owner.actor.mineAccess?.id shouldBe h.mine.id
            h.city shouldBe before
            owner.actor.supplyPickup = null
            work.update(owner.actor, h.city, h.world, h.now + 30_002)
            requireNotNull(owner.actor.route).authored shouldBe owner.actor.plan.storage
            h.city shouldBe before
        }
    }

    test("observational mine status cannot enqueue a waiter or start a holder turn deadline") {
        mineVisitFixture { h ->
            val owner = h.addMiner()
            val waiting = h.addMiner()
            h.runtime.actors.remove(h.worker.id)
            h.city = h.city.copy(workers = h.city.workers.filterNot { it.id == h.worker.id })
            val action = h.physical(owner, started = false)
            h.physical(waiting, started = false)
            val before = h.city
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(owner.actor, h.world, action.standing, h.now) shouldBe true
            owner.at = action.standing.location(h.world)
            routes.cancelRoute(owner.actor)
            val observations = h.observations(work)
            repeat(3) { index ->
                h.runtime.residentObservedAt = h.now + index * 30_000
                observations.status(waiting.worker.id) shouldBe "workers.status.mine-waiting"
                waiting.actor.mineAccessRequest shouldBe null
                owner.actor.mineContendedAt shouldBe null
            }
            work.update(owner.actor, h.city, h.world, h.now + 90_001)
            owner.actor.cycle.phase shouldBe CitizenPhase.WORKING
            owner.actor.route shouldBe null
            h.city shouldBe before
        }
    }

    test("an uncontended mine owner has no time quota and another quarry remains independent") {
        mineVisitFixture { h ->
            val owner = h.addMiner()
            val independent = h.addMiner(spatialBuilding("caledonia", "miner", 1, CivPosition(32, 69, 0)))
            h.runtime.actors.remove(h.worker.id)
            h.city = h.city.copy(workers = h.city.workers.filterNot { it.id == h.worker.id })
            val action = h.physical(owner, started = false)
            val other = h.physical(independent, started = false)
            val before = h.city
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(owner.actor, h.world, action.standing, h.now) shouldBe true
            owner.at = action.standing.location(h.world)
            routes.cancelRoute(owner.actor)
            routes.startRoute(independent.actor, h.world, other.standing, ++h.now) shouldBe true
            work.update(owner.actor, h.city, h.world, h.now + 300_000)
            owner.actor.cycle.phase shouldBe CitizenPhase.WORKING
            owner.actor.route shouldBe null
            owner.actor.mineAccess?.id shouldBe h.mine.id
            h.city shouldBe before
        }
    }

    for (ready in listOf(false, true)) test("a retained physical detour waits without losing observed credit ready=$ready") {
        mineVisitFixture { h ->
            h.selectTarget()
            val real = h.addMiner()
            val action = h.physical(real)
            real.actor.cycle.arrive(h.now)
            for (elapsed in 1_000L..(if (ready) 6_000L else 1_000L) step 1_000) real.actor.cycle.work(h.now + elapsed)
            real.actor.workDetour = real.actor.plan.token
            val cycle = real.actor.cycle
            val phase = cycle.phase
            val credited = cycle.observedWorkMillis
            phase shouldBe if (ready) CitizenPhase.READY else CitizenPhase.WORKING
            credited shouldBe if (ready) 6_000L else 1_000L
            val queued = h.addMiner()
            val before = h.city
            val (work, routes) = h.nativeWorkOwner()
            h.runtime.wanderBudget = 8
            work.update(real.actor, h.city, h.world, h.now + 10_000)
            h.runtime.statuses[real.worker.id] shouldBe "mine-waiting"
            real.actor.route?.let { (it.idleAnchor != null) shouldBe true }
            (real.actor.cycle === cycle) shouldBe true
            cycle.phase shouldBe phase
            cycle.observedWorkMillis shouldBe credited
            real.actor.workDetour shouldBe real.actor.plan.token
            routes.startRoute(real.actor, h.world, action.standing, h.now + 10_001) shouldBe false
            h.runtime.actors.remove(h.worker.id)
            work.retainConstruction(listOf(h.city))
            h.runtime.wanderBudget = 8
            work.update(real.actor, h.city, h.world, h.now + 10_002)
            requireNotNull(real.actor.route).authored shouldBe action.standing
            cycle.phase shouldBe phase
            cycle.observedWorkMillis shouldBe credited
            work.waitingForMineAccess(queued.actor, h.city, queued.worker) shouldBe true
            h.city shouldBe before
        }
    }

    for (ready in listOf(false, true)) test("a pending idle route returns to physical work without losing observed credit ready=$ready") {
        mineVisitFixture { h ->
            h.selectTarget()
            val real = h.addMiner()
            val action = h.physical(real)
            real.actor.cycle.arrive(h.now)
            for (elapsed in 1_000L..(if (ready) 6_000L else 1_000L) step 1_000) real.actor.cycle.work(h.now + elapsed)
            val plan = real.actor.plan
            real.actor.workDetour = plan.token
            val cycle = real.actor.cycle
            val phase = cycle.phase
            val credited = cycle.observedWorkMillis
            phase shouldBe if (ready) CitizenPhase.READY else CitizenPhase.WORKING
            credited shouldBe if (ready) 6_000L else 1_000L
            val queued = h.addMiner()
            val before = h.city
            val from = real.at.point()
            val (work, routes) = h.nativeWorkOwner()
            // A spent shared budget admits waiting without making a UUID-seeded wander choice.
            h.runtime.wanderBudget = 0
            work.update(real.actor, h.city, h.world, h.now + 10_000)
            h.runtime.statuses[real.worker.id] shouldBe "mine-waiting"
            real.actor.route shouldBe null

            // Admit a normal, supported local walk outside the occupied quarry through the real route owner.
            val idleAnchor = citizenIdleAnchor(h.city, h.mine)
            val idleTarget = idleAnchor.copy(x = h.mine.bounds.min.x - 1)
            citizenWithinIdleArea(idleAnchor, idleTarget.point()) shouldBe true
            citizenRouteCellAllowed(h.city, emptySet(), idleTarget.x, idleTarget.z) shouldBe true
            citizenStandable(h.world, idleTarget) shouldBe true
            citizenIdleTerrain(h.world, idleTarget, h.city.buildings) shouldBe true
            routes.startRoute(real.actor, h.world, idleTarget, h.now + 10_001, idleAnchor = idleAnchor) shouldBe true
            val idleRoute = requireNotNull(real.actor.route)
            idleRoute.authored shouldBe idleTarget
            idleRoute.idleAnchor shouldBe idleAnchor
            // Keep the real request pending; this fixture does not claim completed-path feasibility.
            idleRoute.motion.searching shouldBe true
            idleRoute.completion shouldBe null
            idleRoute.timedOut(h.now + 10_002) shouldBe false
            citizenArrived(real.actor.npc.location, idleRoute.target) shouldBe false
            h.runtime.wanderBudget = 8
            work.update(real.actor, h.city, h.world, h.now + 10_002)
            h.runtime.statuses[real.worker.id] shouldBe "mine-waiting"
            (real.actor.route === idleRoute) shouldBe true
            routes.startRoute(real.actor, h.world, action.standing, h.now + 10_003) shouldBe false
            (real.actor.route === idleRoute) shouldBe true

            h.runtime.actors.remove(h.worker.id)
            work.retainConstruction(listOf(h.city))
            work.waitingForMineAccess(real.actor, h.city, real.worker, register = false) shouldBe false
            h.runtime.wanderBudget = 8
            work.update(real.actor, h.city, h.world, h.now + 10_004)
            (real.actor.cycle === cycle) shouldBe true
            cycle.phase shouldBe phase
            cycle.observedWorkMillis shouldBe credited
            (real.actor.plan === plan) shouldBe true
            real.actor.workDetour shouldBe plan.token
            real.at.point() shouldBe from
            h.city shouldBe before
            withClue("released mine must preempt pending idle route authored=${real.actor.route?.authored}, idleAnchor=${real.actor.route?.idleAnchor}") {
                requireNotNull(real.actor.route).authored shouldBe action.standing
            }
            requireNotNull(real.actor.route).idleAnchor shouldBe null
            work.waitingForMineAccess(queued.actor, h.city, queued.worker) shouldBe true
        }
    }

    test("a current real barrel below the saved entrance releases physical access without height assumptions") {
        mineVisitFixture { h ->
            val real = h.addMiner()
            val action = h.physical(real)
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(real.actor, h.world, action.standing, h.now) shouldBe true
            real.at = action.standing.location(h.world)
            routes.cancelRoute(real.actor)
            work.retainConstruction(listOf(h.city))
            work.waitingForMineAccess(h.actor, h.city, h.worker) shouldBe true
            val control = requireNotNull(h.mine.control).copy(y = action.standing.y)
            h.world.getBlockAt(control.x, control.y, control.z).type = Material.BARREL
            for (dy in 1..2) h.world.getBlockAt(control.x, control.y + dy, control.z).type = Material.AIR
            h.city = h.city.copy(buildings = h.city.buildings.map { if (it.id == h.mine.id) it.copy(control = control) else it })
            citizenAtStorage(h.world, real.at.point(), control) shouldBe true
            citizenCanReachBlock(real.actor.npc, control) shouldBe true
            citizenPacketSupported(h.world, real.at.point()) shouldBe true
            repeat(2) {
                work.retainConstruction(listOf(h.city))
                work.waitingForMineAccess(h.actor, h.city, h.worker) shouldBe false
            }
            h.manager.update(h.actor, h.city, h.worker, h.world, ++h.now) shouldBe true
            h.actor.mineVisit?.key?.workerId shouldBe h.worker.id
            real.actor.cycle.observedWorkMillis shouldBe 0L
        }
    }

    test("unbound physical presence is reserved after close while another quarry and retired actors stay independent") {
        mineVisitFixture { h ->
            val real = h.addMiner()
            val action = h.physical(real)
            real.at = action.standing.location(h.world)
            real.actor.cycle.close()
            real.actor.plan = real.actor.plan.copy(idleReason = "searching-work", worldWork = null)
            val independent = h.addMiner(spatialBuilding("caledonia", "miner", 1, CivPosition(32, 69, 0)))
            val (work, _) = h.nativeWorkOwner()
            work.retainConstruction(listOf(h.city))
            work.waitingForMineAccess(h.actor, h.city, h.worker) shouldBe true
            work.waitingForMineAccess(independent.actor, h.city, independent.worker) shouldBe false
            h.manager.update(independent.actor, h.city, independent.worker, h.world, h.now) shouldBe true
            independent.actor.mineVisit?.key?.building?.id shouldBe independent.worker.assignment
            work.waitingForMineAccess(real.actor, h.city, real.worker) shouldBe false
            every { real.actor.npc.isValid } returns false
            work.waitingForMineAccess(h.actor, h.city, h.worker) shouldBe false
            h.manager.update(h.actor, h.city, h.worker, h.world, ++h.now) shouldBe true
            h.actor.mineVisit?.key?.workerId shouldBe h.worker.id
        }
    }

    test("a real miner at a lower current barrel waits rather than claiming to be underground") {
        mineVisitFixture { h ->
            h.selectTarget()
            val real = h.addMiner()
            val action = h.physical(real)
            val control = requireNotNull(h.mine.control).copy(y = h.standing.y - 3)
            h.world.getBlockAt(control.x, control.y, control.z).type = Material.BARREL
            for (dy in 1..2) h.world.getBlockAt(control.x, control.y + dy, control.z).type = Material.AIR
            h.city = h.city.copy(buildings = h.city.buildings.map { if (it.id == h.mine.id) it.copy(control = control) else it })
            real.at = h.standing.copy(y = control.y).location(h.world)
            (action.standing.y < real.at.y) shouldBe true
            citizenAtStorage(h.world, real.at.point(), control) shouldBe true
            citizenCanReachBlock(real.actor.npc, control) shouldBe true
            citizenPacketSupported(h.world, real.at.point()) shouldBe true
            citizenPacketBodyClear(h.world, real.at.point(), false) shouldBe true
            val before = h.city
            val cycle = real.actor.cycle
            val (work, routes) = h.nativeWorkOwner()
            work.retainConstruction(listOf(h.city))
            work.waitingForMineAccess(real.actor, h.city, real.worker) shouldBe true
            work.update(real.actor, h.city, h.world, ++h.now)
            h.runtime.statuses[real.worker.id] shouldBe "mine-waiting"
            routes.startRoute(real.actor, h.world, action.standing, ++h.now) shouldBe false
            (real.actor.cycle === cycle) shouldBe true
            cycle.phase shouldBe CitizenPhase.TO_WORK
            cycle.observedWorkMillis shouldBe 0L
            h.city shouldBe before
        }
    }

    test("an admitted route to a new quarry protects both shafts until surface handoff adopts the new owner") {
        mineVisitFixture { h ->
            val moving = h.addMiner()
            val first = h.physical(moving)
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(moving.actor, h.world, first.standing, h.now) shouldBe true
            moving.at = first.standing.location(h.world)
            routes.cancelRoute(moving.actor)

            val building = spatialBuilding("caledonia", "miner", 1, CivPosition(32, 69, 0))
            val standing = CivsWorksiteLayouts.point(building, requireNotNull(CivsMinePlan.forBuilding(building)).bottom)
            val second = h.addMiner(building.copy(entrance = standing.copy(x = building.bounds.min.x - 1)))
            val secondWork = h.physical(second)
            h.city = h.city.copy(workers = h.city.workers.map {
                if (it.id == moving.worker.id) it.copy(assignment = building.id) else it
            })
            val movedWork = secondWork.copy(workerId = moving.worker.id)
            moving.actor.plan = second.actor.plan.copy(worldWork = movedWork)
            moving.actor.cycle = moving.actor.plan.cycle().also { it.start() }
            routes.startRoute(moving.actor, h.world, movedWork.standing, ++h.now) shouldBe true
            work.waitingForMineAccess(second.actor, h.city, second.worker) shouldBe true
            work.waitingForMineAccess(h.actor, h.city, h.worker) shouldBe true

            moving.at = h.standing.location(h.world)
            work.retainConstruction(listOf(h.city))
            routes.cancelRoute(moving.actor)
            work.waitingForMineAccess(second.actor, h.city, second.worker) shouldBe true
            moving.at = movedWork.standing.location(h.world)
            moving.actor.cycle.close()
            moving.actor.plan = moving.actor.plan.copy(idleReason = "searching-work", worldWork = null)
            work.retainConstruction(listOf(h.city))
            work.waitingForMineAccess(second.actor, h.city, second.worker) shouldBe true
            work.waitingForMineAccess(h.actor, h.city, h.worker) shouldBe false
            moving.actor.cycle.phase shouldBe CitizenPhase.CLOSED
            moving.actor.cycle.observedWorkMillis shouldBe 0L
            h.city.workers.forEach { it.completedCycles shouldBe 0L }
        }
    }

    test("an underground physical owner keeps its egress and accepted receipt while another visit exists") {
        mineVisitFixture { h ->
            val visit = h.selectTarget()
            h.actor.mineVisit = null
            val real = h.addMiner()
            val action = h.physical(real)
            val before = h.city
            val (work, routes) = h.nativeWorkOwner()
            routes.startRoute(real.actor, h.world, action.standing, h.now) shouldBe true
            real.at = action.standing.location(h.world)
            routes.cancelRoute(real.actor)
            h.actor.mineVisit = visit
            work.waitingForMineAccess(real.actor, h.city, real.worker) shouldBe false
            routes.startRoute(real.actor, h.world, h.standing, ++h.now) shouldBe true
            requireNotNull(real.actor.route).authored shouldBe h.standing
            routes.cancelRoute(real.actor)
            real.actor.cycle.arrive(h.now)
            for (elapsed in 1_000L..6_000L step 1_000) real.actor.cycle.work(h.now + elapsed)
            real.actor.cycle.phase shouldBe CitizenPhase.READY
            val ticket = requireNotNull(real.actor.cycle.beginDelivery(h.now + 6_000))
            work.update(real.actor, h.city, h.world, h.now + 6_001)
            real.actor.cycle.phase shouldBe CitizenPhase.DELIVERING
            real.actor.cycle.acceptsCompletion(ticket) shouldBe true
            real.actor.cycle.observedWorkMillis shouldBe 6_000L
            h.city shouldBe before
        }
    }

    test("visit attempt memory saturates closed and is pruned by current residents rather than active actors") {
        mineVisitFixture(maximumAttempts = 1) { h ->
            h.selectTarget()
            val worker = h.worker.copy(id = UUID.randomUUID())
            val work = CivsMineFallback.withCause(h.work.copy(workerId = worker.id), h.need)
            val actor = CitizenActor(h.city.id, worker.id, h.world.uid, h.npc, h.actor.plan.copy(worldWork = work))
            val city = h.city.copy(workers = listOf(worker))
            h.manager.update(actor, city, worker, h.world, h.now) shouldBe false
            actor.mineVisit shouldBe null
            h.manager.retainedAttempts shouldBe 1
            h.manager.retain(listOf(city))
            h.manager.retainedAttempts shouldBe 0
            h.manager.update(actor, city, worker, h.world, h.now) shouldBe true
        }
    }

    test("visit separation stays in paid passages and both recovery paths refuse teleporting") {
        residentRuntime { h ->
            val actor = requireNotNull((mineVisitField(h.owner, "actors") as Map<*, *>)[h.workerId]) as CitizenActor
            val mine = spatialBuilding("caledonia", "miner", 1, CivPosition(0, 69, 0))
            val key = CivMineVisitKey(h.city.id, h.workerId, mine, CivMinePlanState(CivsMinePlan.VERSION, 0),
                CivMineVisitCause("worksite-liquid", "mine-thin-cover", mine.anchor, "WATER"))
            actor.mineVisit = CitizenMineVisit(key, actor.plan.storage, emptyList(), CitizenMinePassage({ false }, { false }), 0)
            val motion = CitizenPacketRoute(h.world, actor.npc.location, Location(h.world, 10.5, 64.0, .5),
                { true }, { _, _ -> true }, { 1.0 })
            motion.acceptSearch(CitizenSearchResult(emptyList(), 0, failure = "no-path"))
            actor.route = CitizenRoute(actor.npc.location.point(), Location(h.world, 10.5, 64.0, .5),
                CitizenChunks(-1, 1, -1, 1), 0, 1, emptySet(), motion, null, CivPosition(10, 64, 0))
            val runtime = mineVisitField(h.owner, "runtime") as CitizenRuntime
            runtime.recoveryBudget = 2
            h.recoveryMillis = 100_000
            val before = actor.npc.location.point()
            val teleports = h.teleports
            val routes = mineVisitField(h.owner, "routes") as CivsCitizenRoutes
            routes.recoverNavigation(actor, actor.route!!.target, 100_000) shouldBe false
            val collisions = mineVisitField(h.owner, "collisions") as CivsCitizenCollisions
            val from = actor.npc.location
            val to = from.clone().add(.1, 0.0, 0.0)
            citizenPacketStepClear(h.world, from.point(), to.point(), false) shouldBe true
            val step = collisions.javaClass.getDeclaredMethod("residentRouteStepAllowed", CitizenActor::class.java,
                Settlement::class.java, Location::class.java, Location::class.java).also { it.isAccessible = true }
            step.invoke(collisions, actor, h.city, from, to) shouldBe false
            val recover = collisions.javaClass.getDeclaredMethod("recoverTerrainOverlap", CitizenActor::class.java,
                Settlement::class.java, java.lang.Long.TYPE).also { it.isAccessible = true }
            recover.invoke(collisions, actor, h.city, 100_000L) shouldBe false
            actor.npc.location.point() shouldBe before
            h.teleports shouldBe teleports
            runtime.recoveryBudget shouldBe 2
            h.deliveries shouldBe 0
        }
    }
})

private fun mineVisitField(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name).run {
    isAccessible = true
    get(owner)
}

private fun mineVisitFixture(maximumAttempts: Int = 4_096, block: (MineVisitFixture) -> Unit) = failOnUnsupportedMockBukkitOperation {
    MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper -> block(MineVisitFixture(paper, maximumAttempts)) }
}

private class MineVisitFixture(paper: MockBukkitTestRuntime, maximumAttempts: Int) {
    val world = CivsWorksiteWorldFixture("movement-only-mine-visit").also(paper.server::addWorld)
    private val original = spatialBuilding("caledonia", "miner", 1, CivPosition(0, 69, 0))
    private val geometry = requireNotNull(CivsMinePlan.forBuilding(original))
    val standing = CivsWorksiteLayouts.point(original, geometry.bottom)
    val mine = original.copy(control = standing.copy(x = standing.x + 1), entrance = standing)
    val worker = spatialWorker(mine, "IRON_PICKAXE")
    var city = spatialCity(world.uid, listOf(mine), worker).copy(autonomy = CivAutonomy(),
        inventory = CivInventory(CivStorageMode.PHYSICAL), minePlans = mapOf(mine.id.toString() to CivMinePlanState(
            CivsMinePlan.VERSION, 0, sectionSteps = mapOf("spine" to geometry.sections.getValue("spine").size.toLong()))))
    val denied = standing.copy(y = 59, z = standing.z + 1)
    val need = CivWorkNeedState(mine, 0, "worksite-liquid", point = denied, reason = "mine-thin-cover", blockMaterial = "WATER")
    val work = CivsMineFallback.withCause(CivWorldWork(worker.id, 0, mine.id, standing, emptyList(),
        outputs = mapOf("COAL" to 1L), durationMillis = CivsMineFallback.DURATION_MILLIS, status = "digging-mine"), need)
    var at = standing.location(world)
    val npc = mockk<PacketPlayerNpc>(relaxed = true) {
        every { location } answers { at.clone() }
        every { world } returns this@MineVisitFixture.world
        every { isValid } returns true
        every { eyeHeight } returns 1.62
    }
    val actor = CitizenActor(city.id, worker.id, world.uid, npc, CitizenPlan(
        CitizenToken(mine.id, 0, 1, null), requireNotNull(mine.control), standing, BuildingType.QUARRY,
        CivsMineFallback.DURATION_MILLIS, null, completeAtWorkplace = true, worldWork = work))
    val runtime = CitizenRuntime(paper.createSimplePlugin("MineVisitTest")) { listOf(city) }
    val routes = mockk<CivsCitizenRoutes>(relaxed = true)
    val manager = CivsMineVisits(runtime, maximumAttempts) { routes }
    var now = 1_000L
    var starts = 0

    init {
        for (x in -2..1) for (z in -2..1) world.loadChunk(x, z)
        for (y in 60..65) world.getBlockAt(standing.x, y, standing.z).blockData =
            Bukkit.createBlockData("minecraft:ladder[facing=${geometry.facing},waterlogged=false]")
        world.getBlockAt(mine.control!!.x, mine.control.y, mine.control.z).type = Material.BARREL
        world.getBlockAt(denied.x, denied.y, denied.z).type = Material.WATER
        every { routes.cancelRoute(any(), any()) } answers {
            val actor = firstArg<CitizenActor>()
            actor.route?.motion?.cancel()
            actor.route = null
        }
        every { routes.arrivedAt(any(), any(), any(), any()) } answers {
            val actor = firstArg<CitizenActor>()
            citizenAtSupportedEndpoint(world, actor.npc.location.point(), arg<CivPosition>(3))
        }
        every { routes.startRoute(any(), any(), any(), any(), any()) } answers {
            val actor = firstArg<CitizenActor>()
            val target = arg<CivPosition>(2)
            val idleAnchor = arg<CivPosition?>(4)
            val motion = CitizenPacketRoute(world, actor.npc.location, target.location(world),
                { citizenRoutePointAllowed(city, setOf(mine.id), it, mine) },
                { _, to -> actor.mineVisit?.passage?.allows?.invoke(to) != false }, { 1.0 })
            actor.route = CitizenRoute(actor.npc.location.point(), target.location(world),
                CitizenChunks.between(at.blockX, at.blockZ, target.x, target.z), now, 90_000,
                setOf(mine.id), motion, null, target, idleAnchor = idleAnchor)
            starts++
            true
        }
    }

    fun addMiner(building: CivBuilding = mine, at: Location? = null): MineVisitMiner {
        runtime.actors.putIfAbsent(worker.id, actor)
        val geometry = requireNotNull(CivsMinePlan.forBuilding(building))
        val standing = CivsWorksiteLayouts.point(building, geometry.bottom)
        val mine = building.copy(control = standing.copy(x = standing.x + 1))
        for (x in (standing.x shr 4) - 1..(standing.x shr 4) + 1)
            for (z in (standing.z shr 4) - 1..(standing.z shr 4) + 1) world.loadChunk(x, z)
        if (building.id != this.mine.id) {
            for (y in standing.y - 5..standing.y) world.getBlockAt(standing.x, y, standing.z).blockData =
                Bukkit.createBlockData("minecraft:ladder[facing=${geometry.facing},waterlogged=false]")
            world.getBlockAt(mine.control!!.x, mine.control.y, mine.control.z).type = Material.BARREL
        }
        val worker = spatialWorker(mine, "IRON_PICKAXE")
        city = city.copy(buildings = city.buildings.filterNot { it.id == mine.id } + mine,
            workers = city.workers + worker, minePlans = city.minePlans.orEmpty() + (mine.id.toString() to
                CivMinePlanState(CivsMinePlan.VERSION, 0,
                    sectionSteps = mapOf("spine" to geometry.sections.getValue("spine").size.toLong()))))
        val work = CivsMineFallback.withCause(this.work.copy(workerId = worker.id, buildingId = mine.id, standing = standing),
            need.copy(building = mine))
        return MineVisitMiner(worker, at ?: standing.location(world)).also { miner ->
            val npc = mockk<PacketPlayerNpc>(relaxed = true) {
                every { location } answers { miner.at.clone() }
                every { world } returns this@MineVisitFixture.world
                every { viewRange } returns 96.0
                every { isValid } returns true
                every { eyeHeight } returns 1.62
            }
            miner.actor = CitizenActor(city.id, worker.id, world.uid, npc, actor.plan.copy(
                token = actor.plan.token.copy(assignmentId = mine.id), storage = requireNotNull(mine.control),
                workplace = standing, worldWork = work))
            runtime.actors[worker.id] = miner.actor
        }
    }

    var viewers: List<CitizenViewer> = emptyList()

    fun workOwner(routes: CivsCitizenRoutes = this.routes): CivsCitizenWork {
        val logistics = mockk<CivsCitizenLogistics>(relaxed = true)
        val life = mockk<CivsCitizenLife>(relaxed = true)
        val couriers = mockk<CivsCitizenCouriers>(relaxed = true) {
            every { trackCourierSource(any(), any(), any()) } returns true
        }
        val leisure = CivsCitizenLeisure(runtime, { mockk(relaxed = true) }, { routes }, { logistics }, { life },
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        leisure.viewers = viewers
        return CivsCitizenWork(runtime, { routes }, { mockk(relaxed = true) }, { couriers }, { leisure },
            { logistics }, { mockk(relaxed = true) }, { mockk(relaxed = true) }, { life }, mockk(relaxed = true),
            CivsPaths(), { _, _ -> null }, { _, _ -> true }, { _, _ -> true }, { _, _ -> null }, { _, _ -> }, { _, _ -> })
    }

    fun physical(miner: MineVisitMiner, started: Boolean = true): CivWorldWork {
        val mine = requireNotNull(city.building(requireNotNull(miner.worker.assignment)))
        val standing = CivsWorksiteLayouts.point(mine, requireNotNull(CivsMinePlan.forBuilding(mine)).bottom).copy(y = 60)
        val focus = standing.copy(x = standing.x + 1)
        world.getBlockAt(focus.x, focus.y, focus.z).type = Material.STONE
        val action = CivWorldWork(miner.worker.id, miner.worker.completedCycles, mine.id, standing,
            listOf(CivPlanBlock(focus, "minecraft:stone", "minecraft:air")), durationMillis = 6_000,
            status = "digging-mine", miningStep = 4, focus = focus, miningPlanVersion = CivsMinePlan.VERSION,
            miningAccessStep = 0, miningAccessSections = city.minePlans?.get(mine.id.toString())?.sectionSteps)
        miner.actor.plan = miner.actor.plan.copy(workplace = standing, workMillis = 6_000, worldWork = action)
        miner.actor.cycle = miner.actor.plan.cycle()
        if (started) miner.actor.cycle.start()
        return action
    }

    fun staircaseMine(entranceOutside: Boolean): CivBuilding {
        for (x in standing.x - 20..standing.x + 20) for (z in standing.z - 20..standing.z + 20)
            world.getBlockAt(x, standing.y - 1, z).type = Material.STONE
        world.getBlockAt(standing.x, standing.y - 1, standing.z).blockData =
            Bukkit.createBlockData("minecraft:oak_stairs[facing=east,half=top,shape=straight,waterlogged=false]")
        world.getBlockAt(standing.x, standing.y, standing.z).type = Material.AIR
        return mine.copy(bounds = CivBox(standing.copy(x = standing.x - 2, y = standing.y - 1, z = standing.z - 2),
            standing.copy(x = standing.x + 2, y = standing.y + 5, z = standing.z + 2)),
            entrance = if (entranceOutside) standing.copy(x = standing.x + 3) else standing)
    }

    fun nativeWorkOwner(): Pair<CivsCitizenWork, CivsCitizenRoutes> {
        lateinit var work: CivsCitizenWork
        val navigation = mockk<CivsResidentNavigation> {
            every { debugSelected(any(), any()) } returns false
            every { request(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                CitizenPacketRoute(arg(0), arg(1), arg(2), arg(3), arg(4), arg(5),
                    corridor = arg(6), snapshotPolicy = arg(7))
            }
        }
        val shelter = mockk<CivsCitizenShelters>(relaxed = true) {
            every { wake(any(), any()) } returns true
        }
        val collisions = mockk<CivsCitizenCollisions>(relaxed = true) {
            every { idleDestinationFree(any(), any()) } returns true
            every { residentMoveAllowed(any(), any(), any()) } returns true
        }
        val routes = CivsCitizenRoutes(runtime, { collisions }, { shelter }, { mockk(relaxed = true) },
            { mockk(relaxed = true) }, { work }, { mockk(relaxed = true) }, { mockk(relaxed = true) },
            navigation, CivsPaths(), { 1.0 }, { _, _, _, _ -> false }, { now }, { _, _, _ -> },
            { _, reason -> error("Unexpected actor removal: $reason") })
        work = workOwner(routes)
        return work to routes
    }

    fun observations(work: CivsCitizenWork) = CivsCitizenObservations(runtime, { work }, { mockk(relaxed = true) },
        { mockk(relaxed = true) }, { mockk(relaxed = true) }, mockk(relaxed = true), mockk(relaxed = true),
        113, 64, { now }, { _, _ -> emptyList() })

    fun update() {
        now += 50
        runtime.residentObservedAt = now
        manager.retain(listOf(city))
        manager.update(actor, city, worker, world, now)
    }
    fun selectTarget(): CitizenMineVisit {
        repeat(200) {
            update()
            actor.mineVisit?.takeIf { it.target != null }?.let { return it }
        }
        error("No paid/native visit target; actual=$at attempts=${manager.retainedAttempts}")
    }
    fun walk() {
        val route = actor.route ?: return
        repeat(2_000) { if (route.motion.searching) route.motion.expand() }
        route.motion.move(at, 1.0) { true }?.let { next ->
            (at.distance(next) <= .215001) shouldBe true
            citizenPacketBodyClear(world, next.point(), false) shouldBe true
            at = next
        }
        if (!route.motion.continuation && route.motion.finished && route.motion.failure == null)
            route.completion = CitizenNavigationCompletion(null)
    }

    fun walk(miner: MineVisitMiner) {
        val route = requireNotNull(miner.actor.route)
        repeat(2_000) { if (route.motion.searching) route.motion.expand() }
        route.motion.move(miner.at, 1.0) { true }?.let { next ->
            (miner.at.distance(next) <= .215001) shouldBe true
            citizenPacketBodyClear(world, next.point(), false) shouldBe true
            miner.at = next
        }
        if (!route.motion.continuation && route.motion.finished && route.motion.failure == null)
            route.completion = CitizenNavigationCompletion(null)
    }
}

private class MineVisitMiner(val worker: CivWorker, var at: Location) {
    lateinit var actor: CitizenActor
}
