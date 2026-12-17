package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID

class CivsRoadAdmissionTest : FunSpec({
    for (otherPlansFirst in listOf(true, false)) for (otherObservesFirst in listOf(true, false))
    for (due in listOf(true, false)) for (second in listOf(true, false))
    test("rare builder rechecks an obstructed grade under full load, other first $otherPlansFirst/$otherObservesFirst, plot due=$due, second=$second") {
        val (base, plans) = reservedRoadHill()
        val city = if (second) roadPlanningCity(base) else base
        val builder = base.workers.single()
        val plot = requireNotNull(city.autonomy?.plan).plots.first().building.id
        val (busy, saved) = groundStreet(-1)
        val flat = saved.copy(terrain = requireNotNull(saved.terrain).copy(blocks = emptyList()))
        val wide = CivsRoadMaintenance.prepare(busy, listOf(flat))
        check(wide.targets.size >= 8 && wide.targets.none { it.routeOverride != null })
        val native = mockk<CivsWorld>()
        var tick = 0
        val probes = mutableListOf<Int>()
        var rechecked = false
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            probes += tick
            if (firstArg<Settlement>().id == busy.id || secondArg<CivWorker>().id != builder.id) null
            else if (tick == 0) roadAdmissionWork(base, thirdArg())
            else { rechecked = true; null }
        }
        val roads = CivsRoadMaintenance(native, registerSurface = { _, _ -> },
            clock = { if (due && tick >= 100) 30_000L else 0L }) { tick }
        roads.publish(city, CivsRoadMaintenance.prepare(city, plans))
        roads.publish(busy, wide)
        check(roads.plan(city, builder)?.upkeep?.routeOverride != null)
        roads.admitPlanning(city, true, plot) { true } shouldBe false
        // The builder's next turn comes after the 40-tick queue expiry. The other
        // town has enough ordinary surfaces to use all eight inspections every turn.
        for (now in 0..180 step 10) {
            tick = now
            if (otherPlansFirst) roads.plan(busy, busy.workers.single())
            if (tick == 100) roads.plan(city, builder)
            if (!otherPlansFirst) roads.plan(busy, busy.workers.single())
            if (otherObservesFirst) roads.backfillSurfaces(busy)
            roads.backfillSurfaces(city)
            if (!otherObservesFirst) roads.backfillSurfaces(busy)
        }
        probes.groupingBy { it }.eachCount().values.all { it <= 8 } shouldBe true
        rechecked shouldBe true
        roads.requirements(city) shouldBe emptyMap()
        roads.admitPlanning(city, true, plot) { true } shouldBe true
    }

    test("a stale road pass can refresh the reservation but cannot authorize a build") {
        val (city, plans) = reservedRoadHill()
        val plot = requireNotNull(city.autonomy?.plan).plots.first().building.id
        val native = mockk<CivsWorld>()
        var now = 0L
        val roads = CivsRoadMaintenance(native, clock = { now }) { 0 }
        val old = CivsRoadMaintenance.prepare(city, plans)
        roads.publish(city, old)
        val changed = city.copy(buildings = city.buildings.mapIndexed { i, b ->
            if (i == 0) b.copy(level = b.level + 1) else b
        })
        fun survey() = roads.admitPlanning(changed, true, plot) { true }
        fun commit() = roads.admitDevelopment(changed, null, plot)
        // A structural change strands the old grade cursor. Only the survey can publish its successor.
        survey() shouldBe true
        now += 60_000
        commit() shouldBe false
        roads.awaitGradeNetwork(changed)
        survey() shouldBe false
        commit() shouldBe false
        val fresh = CivsRoadMaintenance.prepare(changed, plans)
        roads.publish(changed, fresh)
        survey() shouldBe false
        now += 30_000
        survey() shouldBe true
        commit() shouldBe true
        // A signed repair still carries its source production. A selection change must refresh that
        // witness before a builder consumes the old grade, even with identical entrances.
        val switched = changed.copy(buildings = changed.buildings.mapIndexed { i, b ->
            if (i == 0) b.copy(production = "BOOK") else b
        })
        roads.admitDevelopment(switched, null, plot) shouldBe false
        roads.admitPlanning(switched, true, plot) { true } shouldBe true
        roads.admitDevelopment(switched, null, plot) shouldBe false
        roads.publish(switched, CivsRoadMaintenance.prepare(switched, plans))
        roads.admitPlanning(switched, true, plot) { true } shouldBe false
        verify(exactly = 0) { native.captureRoadUpkeep(any(), any(), any(), any()) }
    }

    test("only the same unbuilt reservation can survey and commit after thirty seconds of pending grades") {
        val (city, plans) = reservedRoadHill()
        val adopted = requireNotNull(city.autonomy?.plan)
        val (first, second) = adopted.plots.map { it.building.id }
        val native = mockk<CivsWorld>()
        var now = 5_000L
        val maintenance = CivsRoadMaintenance(native, clock = { now }) { 0 }
        val network = CivsRoadMaintenance.prepare(city, plans)
        maintenance.publish(city, network)
        fun plan(id: UUID, current: Settlement = city) = maintenance.admitPlanning(current, true, id) { true }
        fun commit(id: UUID) = maintenance.admitDevelopment(city, null, id)

        plan(first) shouldBe false
        now += 29_999
        plan(first) shouldBe false
        now++
        maintenance.awaitGradeNetwork(city)
        plan(first) shouldBe false
        commit(first) shouldBe false
        maintenance.publish(city, network)
        plan(first) shouldBe true
        commit(first) shouldBe true
        // Even a ready reservation gives no credit to a different adopted parcel.
        commit(second) shouldBe false
        now += 30_000
        plan(second) shouldBe true
        commit(second) shouldBe true
        maintenance.developmentFinished(city.id)
        plan(second) shouldBe false
        now += 30_000
        plan(second, city.copy(pendingControls = listOf(CivControlPlacement(city.buildings.first().id,
            city.center, "minecraft:air")))) shouldBe false
        plan(second) shouldBe false
        now += 30_000
        plan(second, city.copy(constructionQueue = listOf(city.buildings.first().id))) shouldBe false
        plan(second) shouldBe false
        now += 30_000
        plan(second, city.copy(autonomy = city.autonomy.copy(plan = adopted.copy(revision = 2)))) shouldBe false
        commit(UUID(0, 567)) shouldBe false
        now += 30_000
        commit(UUID(0, 567)) shouldBe false
        maintenance.admitDevelopment(city) shouldBe false
        val built = city.copy(buildings = city.buildings + adopted.plots.first().building.copy(phase = BuildingPhase.ACTIVE))
        maintenance.publish(built, CivsRoadMaintenance.prepare(built, plans))
        plan(first, built) shouldBe false
        now += 30_000
        plan(first, built) shouldBe false
        maintenance.requirements(city) shouldBe emptyMap()
        verify(exactly = 0) { native.captureRoadUpkeep(any(), any(), any(), any()) }
    }

    for (reserved in listOf(false, true)) for (elsewhere in listOf(false, true))
    test("a repair waiting on the hut cannot starve development, reserved=$reserved, stone elsewhere=$elsewhere") {
        val (base, plans) = reservedRoadHill()
        val builder = base.workers.single().copy(items = emptyList())
        val city = base.copy(workers = listOf(builder))
        val plot = if (reserved) requireNotNull(city.autonomy?.plan).plots.first().building.id else null
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            roadAdmissionWork(firstArg(), thirdArg()).copy(standing = CivPosition(0, 64, 1))
        }
        var now = 5_000L
        val maintenance = CivsRoadMaintenance(native, clock = { now },
            paymentPossible = { _, _ -> if (elsewhere) true else null }) { (now / 50).toInt() }
        maintenance.publish(city, CivsRoadMaintenance.prepare(city, plans))
        val work = requireNotNull(maintenance.plan(city, builder))
        fun survey() = maintenance.admitPlanning(city, reserved, plot) { true }
        fun commit() = maintenance.admitDevelopment(city, null, plot)
        survey() shouldBe false
        now += 29_999
        maintenance.plan(city, builder) shouldBe work
        survey() shouldBe false
        now++
        survey() shouldBe true
        commit() shouldBe true
        maintenance.requirements(city) shouldBe mapOf(builder.id to work.inputs)
        maintenance.plan(city, builder) shouldBe work
        maintenance.admitDevelopment(city, null, UUID(0, 567)) shouldBe false
        maintenance.admitDevelopment(city.copy(constructionQueue = listOf(city.buildings.first().id))) shouldBe false
        // Even a long wait does not preempt a builder who can now pay for this exact repair.
        val supplied = city.copy(workers = base.workers)
        maintenance.admitDevelopment(supplied, null, plot) shouldBe false
        maintenance.plan(supplied, base.workers.single()) shouldBe work
        val repaired = CivsRoadMaintenance.complete(supplied, work, now)
        maintenance.upkeepRetired(repaired, requireNotNull(work.upkeep))
        CivsEquipment.usableCount(repaired.workers.single(), "COBBLESTONE") shouldBe 63
        maintenance.requirements(repaired) shouldBe emptyMap()
    }

    test("local stock covers only the builder's missing share and restores priority before commit") {
        val (base, plans) = roadAdmissionHill()
        val worker = CivsEquipment.replace(base.workers.single(), List(CivsEquipment.SLOTS) {
            if (it == CivsEquipment.BAG) CivResidentItem("COBBLESTONE", 1) else null
        })
        val city = base.copy(workers = listOf(worker))
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            val target = thirdArg<CivRoadUpkeep>()
            val work = roadAdmissionWork(firstArg(), target)
            val support = CivPlanBlock(target.floor.copy(y = target.floor.y - 1), "minecraft:air", "minecraft:cobblestone")
            work.copy(changes = listOf(support) + work.changes)
        }
        var now = 0L
        var hutStock = 0L
        var reads = 0
        val roads = CivsRoadMaintenance(native, clock = { now }, planningBuildingStock = { _, hut ->
            hut shouldBe worker.assignment
            reads++
            mapOf("COBBLESTONE" to hutStock)
        }) { (now / 50).toInt() }
        roads.publish(city, CivsRoadMaintenance.prepare(city, plans))
        val work = requireNotNull(roads.plan(city, worker))
        work.inputs shouldBe mapOf("COBBLESTONE" to 2L)
        repeat(20) {
            now += 1_000
            roads.plan(city, worker) shouldBe work
            roads.backfillSurfaces(city)
        }
        reads shouldBe 0
        fun survey() = roads.admitPlanning(city) { true }
        survey() shouldBe false
        now += 30_000
        survey() shouldBe true
        hutStock = 1
        roads.admitDevelopment(city) shouldBe false
        now += 60_000
        survey() shouldBe false
        hutStock = 0
        survey() shouldBe false
        now += 30_000
        survey() shouldBe true
        roads.stallDebug(city, now)["material_wait_ms"] shouldBe 30_000L
        roads.developmentFinished(city.id)
        roads.stallDebug(city, now)["material_wait_ms"] shouldBe null
        survey() shouldBe false
        roads.stallDebug(city, now)["material_wait_ms"] shouldBe 0L
        roads.selectedSupplyWork(worker.id) shouldBe work
        CivsEquipment.usableCount(worker, "COBBLESTONE") shouldBe 1
    }

    test("a waiting reservation lets the admitted cut finish but cannot lose the next turn to another grade") {
        val (city, plans) = reservedRoadHill()
        val id = requireNotNull(city.autonomy?.plan).plots.first().building.id
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            roadAdmissionWork(firstArg(), thirdArg()).copy(standing = CivPosition(0, 64, 1))
        }
        var now = 1_000L
        var tick = 0
        val maintenance = CivsRoadMaintenance(native, clock = { now }) { tick }
        maintenance.publish(city, CivsRoadMaintenance.prepare(city, plans))
        val builder = city.workers.single()
        val repair = requireNotNull(maintenance.plan(city, builder))
        maintenance.admitPlanning(city, true, id) { true } shouldBe false
        now += 30_000
        tick++
        maintenance.admitPlanning(city, true, id) { true } shouldBe false
        maintenance.admitDevelopment(city, null, id) shouldBe false
        maintenance.plan(city, builder) shouldBe repair
        maintenance.requirements(city) shouldBe mapOf(builder.id to mapOf("COBBLESTONE" to 1L))
        CivsEquipment.usableCount(builder, "COBBLESTONE") shouldBe 64

        val after = CivsRoadMaintenance.complete(city, repair, now)
        maintenance.upkeepRetired(after, requireNotNull(repair.upkeep))
        maintenance.awaitGradeNetwork(after)
        maintenance.admitDevelopment(after, null, id) shouldBe false
        maintenance.publish(after, CivsRoadMaintenance.prepare(after, plans))
        tick++
        maintenance.backfillSurfaces(after)
        maintenance.plan(after, after.workers.single()) shouldBe null
        maintenance.admitPlanning(after, true, id) { true } shouldBe true
        maintenance.admitDevelopment(after, null, id) shouldBe true
        CivsEquipment.usableCount(after.workers.single(), "COBBLESTONE") shouldBe 63
        maintenance.developmentFinished(after.id)
        tick++
        requireNotNull(maintenance.plan(after, after.workers.single())).cycle shouldBe builder.completedCycles + 1
    }

    for (selected in listOf(false, true))
    test("a retained forester retries native admission while a road grade waits, selected=$selected") {
        serviceScenario { h ->
            h.start()
            val (base, plans) = roadAdmissionHill()
            val site = h.city.buildings.last().copy(type = BuildingType.FORESTER, phase = BuildingPhase.SITE,
                entrance = CivPosition(10, 64, 3), control = CivPosition(10, 63, 0))
            val city = CivsRules.validate(base.copy(id = h.city.id, worldId = h.world.uid,
                buildings = base.buildings + site, constructionQueue = listOf(site.id)))
            h.replaceCityInMemory(city)
            h.paper.addPlayer("ForesterViewer").teleport(city.center.location(h.world))
            val roads = serviceRoadMaintenance(h.service)
            val network = CivsRoadMaintenance.prepare(city, plans.map { it.copy(cityId = city.id, worldId = city.worldId) })
            roads.publish(city, network)
            every { h.worldAdapter.captureRoadUpkeep(any(), any(), any(), any()) } answers {
                roadAdmissionWork(firstArg(), thirdArg())
            }
            val worker = city.workers.single()
            val repair = if (selected) requireNotNull(roads.plan(city, worker)) else null
            roads.backfillSurfaces(city)
            val runtime = CivsService::class.java.getDeclaredField("construction").also { it.isAccessible = true }
                .get(h.service) as CivsConstructionRuntime
            runtime.pulseQueue()
            h.tickUntil("grade initially holds the queue") { runtime.queueFailure(city.id, site.id) == "city-busy" }
            h.service.buildingStatus(city.id, site.id) shouldBe "building-status.queued"
            roads.admitDevelopment(city, worker.assignment) shouldBe false
            roads.awaitGradeNetwork(city)
            roads.admitDevelopment(city, site.id) shouldBe false
            roads.publish(city, network)
            h.time += 30_000
            runtime.pulseQueue()
            // A real, deliberately absent barrel must still fail the fresh native preflight.
            h.tickUntil("accepted site reaches its control check") {
                runtime.queueFailure(city.id, site.id) == "control-position-missing"
            }
            roads.admitDevelopment(city) shouldBe false
            roads.selectedSupplyWork(worker.id) shouldBe repair
            h.service.settlements().single() shouldBe city
            h.saves shouldBe emptyList()
            verify(exactly = 0) { h.store.saveInventoryTransaction(any()) }
        }
    }

    test("a spare builder can finish one personally funded repair while a project is only being designed") {
        val city = roadPlanningCity()
        val (other, builder) = city.workers
        val network = roadAdmissionNetwork(city)
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            roadAdmissionWork(city.copy(workers = listOf(secondArg())), thirdArg())
        }
        var tick = 0
        val maintenance = CivsRoadMaintenance(native, registerSurface = { _, _ -> }) { tick }
        maintenance.publish(city, network)
        maintenance.admitPlanning(city, requireGradePass = true) { true } shouldBe true
        maintenance.backfillSurfaces(city)
        tick++
        val work = requireNotNull(maintenance.plan(city, builder))
        work.inputs shouldBe mapOf("COBBLESTONE" to 1L)
        maintenance.requirements(city) shouldBe emptyMap()
        maintenance.plan(city, other) shouldBe null
        val after = CivsRoadMaintenance.complete(city, work, 3_000)
        CivRoadUpkeepReceipt(builder, city.stock, work, 3_000).validated(after)
        maintenance.upkeepRetired(after, requireNotNull(work.upkeep))
        tick++
        maintenance.backfillSurfaces(after)
        maintenance.plan(after, after.workers.last()) shouldBe null
        maintenance.admitDevelopment(after) shouldBe true
        CivsEquipment.usableCount(after.workers.last(), "COBBLESTONE") shouldBe 63
        after.workers.first() shouldBe other
    }

    test("a real order preempts only the unsealed draft selection and cannot take materials") {
        val city = roadPlanningCity()
        val (other, builder) = city.workers
        val network = roadAdmissionNetwork(city)
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            roadAdmissionWork(city.copy(workers = listOf(secondArg())), thirdArg())
        }
        var tick = 0
        val maintenance = CivsRoadMaintenance(native, registerSurface = { _, _ -> }) { tick }
        maintenance.publish(city, network)
        maintenance.admitPlanning(city) { true } shouldBe true
        maintenance.backfillSurfaces(city)
        tick++
        requireNotNull(maintenance.plan(city, builder))
        val queued = city.copy(constructionQueue = listOf(city.buildings.first().id))
        maintenance.admitDevelopment(queued) shouldBe true
        tick++
        maintenance.plan(queued, builder) shouldBe null
        maintenance.requirements(queued) shouldBe emptyMap()
        CivsEquipment.usableCount(builder, "COBBLESTONE") shouldBe 64

        val unfunded = city.copy(workers = city.workers.map { it.copy(items = null) })
        for ((state, idle) in listOf(city to setOf(builder.id), unfunded to setOf(builder.id, other.id),
                queued to setOf(builder.id, other.id))) {
            maintenance.developmentFinished(city.id)
            tick++
            maintenance.admitPlanning(state) { it in idle } shouldBe true
            maintenance.backfillSurfaces(state) { it in idle }
            state.workers.forEach { maintenance.plan(state, it) shouldBe null }
            maintenance.requirements(state) shouldBe emptyMap()
        }
    }

    test("a draft repair releases a changed bill that the builder cannot pay from the bag") {
        val base = roadPlanningCity()
        val builder = CivsEquipment.consume(base.workers.last(), "COBBLESTONE", 63)
        val city = base.copy(workers = listOf(base.workers.first(), builder))
        val network = roadAdmissionNetwork(city)
        val native = mockk<CivsWorld>()
        var foundation = false
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            val target = thirdArg<CivRoadUpkeep>()
            val work = roadAdmissionWork(city.copy(workers = listOf(secondArg())), target)
            if (foundation) work.copy(changes = listOf(CivPlanBlock(target.floor.copy(y = target.floor.y - 1),
                "minecraft:air", "minecraft:dirt")) + work.changes) else work
        }
        var tick = 0
        val maintenance = CivsRoadMaintenance(native, registerSurface = { _, _ -> }) { tick }
        maintenance.publish(city, network)
        maintenance.admitPlanning(city) { true } shouldBe true
        maintenance.backfillSurfaces(city)
        tick++
        requireNotNull(maintenance.plan(city, builder)).inputs shouldBe mapOf("COBBLESTONE" to 1L)
        foundation = true
        tick++
        maintenance.plan(city, builder) shouldBe null
        maintenance.requirements(city) shouldBe emptyMap()
        CivsEquipment.usableCount(builder, "COBBLESTONE") shouldBe 1
        maintenance.admitDevelopment(city) shouldBe true
    }

    test("growth preserves one admitted ordinary standing then yields the unrelated backlog until its attempt ends") {
        val city = roadAdmissionCity()
        val network = roadAdmissionNetwork(city)
        val native = mockk<CivsWorld>()
        var alternative = false
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            val work = roadAdmissionWork(firstArg(), thirdArg())
            if (alternative) work.copy(standing = work.standing.copy(z = work.standing.z + 1)) else work
        }
        var tick = 0
        val maintenance = CivsRoadMaintenance(native) { tick }
        maintenance.publish(city, network)
        val first = requireNotNull(maintenance.plan(city, city.workers.single()))
        maintenance.admitDevelopment(city) shouldBe false
        alternative = true
        tick++
        maintenance.plan(city, city.workers.single()) shouldBe first // Same native changes retain the admitted standing.
        val after = CivsRoadMaintenance.complete(city, first, 3_000)
        tick++
        maintenance.plan(after, after.workers.single()) shouldBe null
        maintenance.admitDevelopment(after) shouldBe true
        maintenance.developmentFinished(city.id)
        maintenance.plan(after, after.workers.single())!!.cycle shouldBe after.workers.single().completedCycles
    }

    test("a detached building survey can start during a grade pass while real repairs keep their builder") {
        val (city, plans) = roadAdmissionHill()
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers { roadAdmissionWork(city, thirdArg()) }
        val maintenance = CivsRoadMaintenance(native) { 0 }
        val network = CivsRoadMaintenance.prepare(city, plans)
        maintenance.publish(city, network)

        maintenance.admitPlanning(city, requireGradePass = true) { true } shouldBe false
        maintenance.admitPlanning(city) { true } shouldBe true
        maintenance.admitDevelopment(city) shouldBe false
        maintenance.requirements(city) shouldBe emptyMap()
        val repair = requireNotNull(maintenance.plan(city, city.workers.single()))
        repair.upkeep shouldBe network.jobs.single { it.routeOverride != null }
        maintenance.admitPlanning(city) { true } shouldBe false
        maintenance.admitDevelopment(city) shouldBe false
    }

    test("a paid single-column override waits for a new network and the entire remaining crest") {
        val (city, plans) = roadAdmissionHill()
        val beforeNetwork = CivsRoadMaintenance.prepare(city, plans)
        val firstTarget = beforeNetwork.targets.single { it.routeOverride != null }
        val projected = city.copy(roadRouteOverrides = firstTarget.overrides())
        val projectedNetwork = CivsRoadMaintenance.prepare(projected, plans)
        val original = CivsAutonomousTerraform.roadProfile(firstTarget.routeOverride!!.originalRoute)
        val lowered = CivsAutonomousTerraform.roadProfile(firstTarget.routeOverride!!.route)
            .filter { (key, at) -> original[key]?.let { at.y < it.y } == true }.values.toSet()
        val dirty = projectedNetwork.targets.map(CivRoadUpkeep::floor).filter { it in lowered }.toMutableSet()
        (dirty.size > 1) shouldBe true
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            val target = thirdArg<CivRoadUpkeep>()
            if (target.stairRow?.levelCut == true && dirty.isNotEmpty()) {
                val current = firstArg<Settlement>()
                val edits = requireNotNull(CivsRoadLevelCut.checked(current, target).changes(current, target) {
                    when {
                        it in dirty -> "minecraft:dirt"
                        it in lowered -> CivsRoadFork.PATH
                        else -> "minecraft:air"
                    }
                })
                roadAdmissionWork(current, target).copy(changes = edits, standing = CivPosition(0, 64, 1))
            } else null
        }
        var tick = 0
        val maintenance = CivsRoadMaintenance(native) { tick }
        // Replay the old receipt verbatim. It must not be offered as a fresh job.
        beforeNetwork.jobs.single { it.routeOverride != null }.stairRow?.levelCut shouldBe true
        val first = roadAdmissionWork(city, firstTarget)
        var current = CivsRoadMaintenance.complete(city, first, 3_000)
        dirty.remove(firstTarget.floor)
        maintenance.awaitGradeNetwork(current)
        maintenance.admitDevelopment(current) shouldBe false
        maintenance.publish(current, CivsRoadMaintenance.prepare(current, plans))
        tick++
        var next = requireNotNull(maintenance.plan(current, current.workers.single()))
        next.upkeep!!.routeOverride shouldBe null
        next.upkeep!!.stairRow?.levelCut shouldBe true
        next.changes.map { it.position }.toSet() shouldBe dirty
        next.inputs shouldBe mapOf("COBBLESTONE" to dirty.size.toLong())
        maintenance.admitDevelopment(current) shouldBe false // Metadata is flat; the next native column is still uncut.
        val remaining = dirty.toSet()
        val worked = mutableSetOf<CivPosition>()
        repeat(128) {
            for (edit in next.changes) { worked += edit.position; dirty.remove(edit.position) }
            current = CivsRoadMaintenance.complete(current, next, 4_000L + it * 4_000L)
            tick++
            val following = maintenance.plan(current, current.workers.single())
            if (following == null) {
                dirty shouldBe emptySet()
                worked shouldBe remaining
                // A null plan may have spent this tick's eight probes on already completed columns.
                repeat(16) {
                    if (maintenance.admitDevelopment(current)) {
                        maintenance.publish(current, CivsRoadMaintenance.prepare(current, plans))
                        maintenance.admitDevelopment(current) shouldBe true // The same network cannot restart a completed pass.
                        return@test
                    }
                    tick++
                    maintenance.backfillSurfaces(current)
                }
                error("The healthy observation tail did not release development")
            }
            maintenance.admitDevelopment(current) shouldBe false
            next = following
        }
        error("The finite lowered grade did not finish")
    }

    test("healthy or unavailable grade captures exhaust one finite pass within the shared budget") {
        val (city, plans) = roadAdmissionHill()
        val native = mockk<CivsWorld>()
        var reads = 0
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers { reads++; null }
        var tick = 0
        val maintenance = CivsRoadMaintenance(native) { tick }
        maintenance.publish(city, CivsRoadMaintenance.prepare(city, plans))
        maintenance.admitDevelopment(city) shouldBe false
        repeat(16) {
            val before = reads
            maintenance.backfillSurfaces(city)
            (reads - before <= 8) shouldBe true
            if (maintenance.admitDevelopment(city)) {
                maintenance.requirements(city) shouldBe emptyMap()
                return@test
            }
            tick++
        }
        error("Uncapturable columns held growth indefinitely")
    }

    test("native unavailability and a failed first-cut network reload release development") {
        val city = roadAdmissionCity()
        val native = mockk<CivsWorld>()
        var available = true
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
            if (available) roadAdmissionWork(firstArg(), thirdArg()) else null
        }
        var tick = 0
        val maintenance = CivsRoadMaintenance(native) { tick }
        maintenance.publish(city, roadAdmissionNetwork(city))
        requireNotNull(maintenance.plan(city, city.workers.single()))
        maintenance.admitDevelopment(city) shouldBe false
        available = false
        tick++
        maintenance.plan(city, city.workers.single()) shouldBe null
        maintenance.admitDevelopment(city) shouldBe true
        val load = maintenance.awaitGradeNetwork(city)
        maintenance.admitDevelopment(city) shouldBe false
        maintenance.gradeNetworkCompleted(city.id, load)
        maintenance.admitDevelopment(city) shouldBe true
        maintenance.requirements(city) shouldBe emptyMap()
    }

    test("a stale or unpublished network load cannot retain its wait or erase newer observed grade work") {
        val (city, plans) = roadAdmissionHill()
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers { roadAdmissionWork(firstArg(), thirdArg()) }
        val maintenance = CivsRoadMaintenance(native) { 0 }
        val network = CivsRoadMaintenance.prepare(city, plans)
        maintenance.publish(city, network)
        val abandoned = maintenance.awaitGradeNetwork(city)
        maintenance.gradeNetworkCompleted(city.id, abandoned) // Successful stale load: no publish occurred.
        maintenance.admitDevelopment(city) shouldBe true
        val first = maintenance.awaitGradeNetwork(city)
        val second = maintenance.awaitGradeNetwork(city)
        maintenance.gradeNetworkCompleted(city.id, first)
        maintenance.admitDevelopment(city) shouldBe false
        maintenance.publish(city, network.copy(targets = network.targets.reversed()))
        val work = requireNotNull(maintenance.plan(city, city.workers.single()))
        maintenance.gradeNetworkCompleted(city.id, second)
        maintenance.admitDevelopment(city) shouldBe false
        maintenance.requirements(city) shouldBe mapOf(work.workerId to mapOf("COBBLESTONE" to 1L))
    }

    test("an unreachable admitted grade retires from this finite pass without crediting its uncut column") {
        val (city, plans) = roadAdmissionHill()
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers { roadAdmissionWork(firstArg(), thirdArg()) }
        val maintenance = CivsRoadMaintenance(native) { 0 }
        maintenance.publish(city, CivsRoadMaintenance.prepare(city, plans))
        val work = requireNotNull(maintenance.plan(city, city.workers.single()))
        maintenance.admitDevelopment(city) shouldBe false
        maintenance.invalidate(work.workerId)
        maintenance.admitDevelopment(city) shouldBe true
        maintenance.requirements(city) shouldBe emptyMap()
        city.workers.single().completedCycles shouldBe work.cycle
        city.roadRouteOverrides shouldBe null
        city.workers.single().cargo shouldBe null
    }

    test("a complete zero payment observation releases the finite grade pass without changing resident items") {
        val (funded, plans) = roadAdmissionHill()
        val city = funded.copy(workers = funded.workers.map { it.copy(items = emptyList()) })
        val native = mockk<CivsWorld>()
        every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers { roadAdmissionWork(firstArg(), thirdArg()) }
        var observation: CivSupplySnapshot? = null
        val maintenance = CivsRoadMaintenance(native,
            paymentPossible = { current, cost -> CivsRoadMaintenance.paymentPossible(current, observation, cost) }) { 0 }
        maintenance.publish(city, CivsRoadMaintenance.prepare(city, plans))
        val work = requireNotNull(maintenance.plan(city, city.workers.single()))
        maintenance.admitDevelopment(city) shouldBe false // An unfinished observation is not proof of missing payment.
        observation = supplyObservation(city)
        maintenance.admitDevelopment(city) shouldBe true
        maintenance.requirements(city) shouldBe emptyMap()
        city.workers.single().items shouldBe emptyList()
        city.workers.single().completedCycles shouldBe work.cycle
        city.roadRouteOverrides shouldBe null
    }

    test("one loose stone cannot reserve a two stone grade against a new quarry indefinitely") {
        val (funded, plans) = roadAdmissionHill()
        for (amount in 1..2) {
            val worker = CivsEquipment.replace(funded.workers.single(), List(CivsEquipment.SLOTS) {
                if (it == CivsEquipment.BAG) CivResidentItem("COBBLESTONE", amount) else null
            })
            val city = funded.copy(workers = listOf(worker))
            val native = mockk<CivsWorld>()
            every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
                val target = thirdArg<CivRoadUpkeep>()
                val work = roadAdmissionWork(firstArg(), target)
                val base = CivPlanBlock(target.floor.copy(y = target.floor.y - 1), "minecraft:air", "minecraft:cobblestone")
                work.copy(changes = listOf(base) + work.changes)
            }
            var observation: CivSupplySnapshot? = null
            val roads = CivsRoadMaintenance(native, paymentPossible = { current, cost ->
                CivsRoadMaintenance.paymentPossible(current, observation, cost)
            }) { 0 }
            roads.publish(city, CivsRoadMaintenance.prepare(city, plans))
            requireNotNull(roads.plan(city, worker)).inputs shouldBe mapOf("COBBLESTONE" to 2L)
            roads.admitDevelopment(city) shouldBe false
            observation = supplyObservation(city)
            roads.admitPlanning(city) { true } shouldBe (amount == 1)
            roads.admitDevelopment(city) shouldBe (amount == 1)
            roads.requirements(city).isEmpty() shouldBe (amount == 1)
            CivsEquipment.usableCount(worker, "COBBLESTONE") shouldBe amount
            city.roadRouteOverrides shouldBe null
        }
    }

    test("carried local or durable incoming cobblestone retains the admitted payment priority") {
        val (funded, plans) = roadAdmissionHill()
        val empty = funded.copy(buildings = funded.buildings.mapIndexed { index, building ->
            if (index == 0) building.copy(control = building.anchor.copy(y = 64)) else building
        }, workers = funded.workers.map { it.copy(items = emptyList()) })
        val cargo = CivCargo(UUID(0, 20), empty.buildings.first().id, empty.buildings.first().id,
            empty.buildings[1].id, empty.buildings.first().entrance, "COBBLESTONE", 1, inventoryBacked = true)
        val courier = empty.workers.single().copy(id = UUID(0, 21), assignment = empty.buildings.first().id,
            items = List(CivsEquipment.SLOTS) { if (it == CivsEquipment.BAG) CivResidentItem("COBBLESTONE", 1) else null },
            cargo = cargo)
        val incoming = empty.copy(workers = empty.workers + courier)
        val cases = listOf(
            funded to supplyObservation(funded),
            empty to supplyObservation(empty, mapOf(empty.buildings.first().id to mapOf("COBBLESTONE" to 1L))),
            incoming to supplyObservation(incoming))
        cases.forEach { (city, observation) ->
            CivsRoadMaintenance.paymentPossible(city, observation) shouldBe true
            val native = mockk<CivsWorld>()
            val network = CivsRoadMaintenance.prepare(city, plans)
            every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
                roadAdmissionWork(city.copy(workers = listOf(city.workers.first())), thirdArg())
            }
            val maintenance = CivsRoadMaintenance(native,
                paymentPossible = { current, cost -> CivsRoadMaintenance.paymentPossible(current, observation, cost) }) { 0 }
            maintenance.publish(city, network)
            val work = requireNotNull(maintenance.plan(city, city.workers.first()))
            maintenance.admitDevelopment(city) shouldBe false
            maintenance.requirements(city) shouldBe mapOf(work.workerId to mapOf("COBBLESTONE" to 1L))
            city.workers.mapNotNull(CivWorker::cargo) shouldBe if (city == incoming) listOf(cargo) else emptyList()
        }
        val pendingPickup = incoming.copy(workers = incoming.workers.map { worker ->
            if (worker.id == courier.id) worker.copy(items = emptyList(), cargo = cargo.copy(inventoryBacked = false)) else worker
        })
        CivsRoadMaintenance.paymentPossible(pendingPickup, supplyObservation(pendingPickup)) shouldBe false
        CivsRoadMaintenance.paymentPossible(empty, null) shouldBe null
        CivsRoadMaintenance.paymentPossible(empty, supplyObservation(empty).copy(inputKey = Unit)) shouldBe null
    }

    test("unavailable builders and legacy next-goal funds cannot create a grade admission deadlock") {
        val (city, plans) = roadAdmissionHill()
        val native = mockk<CivsWorld>()
        val maintenance = CivsRoadMaintenance(native) { 0 }
        maintenance.publish(city, CivsRoadMaintenance.prepare(city, plans))
        maintenance.admitDevelopment(city.copy(workers = emptyList())) shouldBe true
        maintenance.admitDevelopment(city.copy(inventory = null, stock = Stock())) shouldBe true
    }
})

private fun roadPlanningCity(base: Settlement = roadAdmissionCity()): Settlement {
    val builder = base.workers.single()
    val other = builder.copy(id = UUID(0, 40), name = "Other", items = null)
    return CivsRules.validate(base.copy(buildings = base.buildings.map {
        if (it.type == BuildingType.BUILDER_HUT || it.type == BuildingType.TOWN_HALL) it.copy(level = 2) else it
    }, workers = listOf(other, builder)))
}

private fun reservedRoadHill(): Pair<Settlement, List<CivPlacementPlan>> {
    val (city, plans) = roadAdmissionHill()
    val plots = listOf(16, 26).map { x ->
        val anchor = CivPosition(x, 63, 24)
        val bounds = CivBox(anchor, CivPosition(x + 5, 70, 29))
        val building = city.buildings.last().copy(id = UUID(0, x.toLong()), anchor = anchor, bounds = bounds,
            entrance = CivPosition(x + 2, 64, 23), phase = BuildingPhase.SITE)
        CivSettlementPlot(building, bounds)
    }
    val gate = CivBox(CivPosition(0, 63, -48), CivPosition(4, 70, -47))
    val plan = CivSettlementPlan(CivsSettlementPlans.VERSION, 1, 48, plots, emptyMap(), emptyList(), listOf(gate), listOf(0))
    CivsSettlementPlans.validate(city, plan)
    return CivsRules.validate(city.copy(autonomy = requireNotNull(city.autonomy).copy(plan = plan))) to plans
}

private fun roadAdmissionHill(): Pair<Settlement, List<CivPlacementPlan>> {
    val base = roadAdmissionCity()
    val route = listOf(64, 64, 64, 65, 66, 67, 67, 67, 66, 65, 64, 64, 64)
        .mapIndexed { z, y -> CivPosition(0, y, z) }
    val source = base.buildings.last().copy(type = BuildingType.HOUSE, anchor = CivPosition(0, 63, 40),
        bounds = CivBox(CivPosition(0, 63, 40), CivPosition(5, 72, 45)), entrance = route.last(), transit = null)
    val city = base.copy(buildings = base.buildings.dropLast(1) + source)
    val plan = CivPlacementPlan(source.id, city.id, city.worldId, source, emptyList(), terrain = CivTerraformPlan(
        CivBox(CivPosition(0, 63, 0), CivPosition(0, 68, 12)), emptyList(), route, 63, 0, 0))
    return city to listOf(plan)
}
