package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Material
import java.util.Locale
import java.util.concurrent.CompletableFuture

class CivsCitizenObservationStatusTest : FunSpec({
    test("the city menu prefers observed activity and only falls back to the assignment when the resident is absent") {
        serviceScenario { h ->
            val worker = h.city.workers.first()
            h.start()
            for (status in listOf("sleeping", "eating", "injury-pending", "route-searching")) {
                every { h.citizens.observedStatus(any(), worker) } returns "workers.status.$status"
                h.service.workerActivity(h.city.id, worker.id) shouldBe CivsWorkerActivity("workers.status.$status")
            }
            every { h.citizens.observedStatus(any(), worker) } returns null
            h.service.workerActivity(h.city.id, worker.id) shouldBe CivsWorkerActivity("workers.status.unassigned")
            h.service.workerActivity(java.util.UUID.randomUUID(), worker.id) shouldBe CivsWorkerActivity("workers.status.unavailable")
            val building = h.city.buildings.first()
            h.service.buildingStatus(h.city.id, building.id) shouldBe h.service.buildingStatus(building.id)
            h.service.buildingStatus(java.util.UUID.randomUUID(), building.id) shouldBe "building-status.paused"
            verify(exactly = 0) { h.citizens.status(worker.id) }
        }
    }

    test("unavailable terrain and workstations retain the actual reason on residents and buildings") {
        serviceScenario { h ->
            h.start()
            val hall = h.city.buildings.first()
            val farm = h.city.buildings.last().let { it.copy(type = BuildingType.FARM, production = "WHEAT", control = it.entrance) }
            val worker = h.city.workers.first().copy(assignment = farm.id)
            val city = h.city.copy(buildings = listOf(hall, farm), workers = listOf(worker),
                inventory = CivInventory(CivStorageMode.PHYSICAL))
            h.replaceCityInMemory(city)
            for (reason in listOf("world-unloaded", "chunk-unloaded", "building-unavailable", "sleeping")) {
                every { h.citizens.observedStatus(any(), worker) } returns "workers.status.$reason"
                h.service.buildingStatus(city.id, farm.id) shouldBe "building-status.$reason"
            }
            every { h.citizens.observedStatus(any(), worker) } returns null
            val hut = farm.copy(type = BuildingType.BUILDER_HUT, production = null)
            val order = CivConstruction(java.util.UUID(0, 6), hall.id, 2, 100, 40, ConstructionPhase.PAUSED, Stock())
            for ((failure, reason) in mapOf("world-unavailable" to "world-unloaded", "chunks-unloaded" to "chunk-unloaded",
                "chunk-unloaded" to "chunk-unloaded", "world-changed" to "world-changed")) {
                h.replaceCityInMemory(city.copy(buildings = listOf(hall, hut), construction = order.copy(failure = failure)))
                h.service.workerActivity(city.id, worker.id).status shouldBe "workers.status.$reason"
                h.service.buildingStatus(city.id, hall.id) shouldBe "building-status.$reason"
            }
        }
    }

    test("absent residents plan only when their world has a viewer or the town admits background work") {
        residentRuntime { h ->
            val viewer = requireNotNull(h.paper.server.getPlayer(h.city.owner))
            val near = viewer.location
            viewer.teleport(Location(h.paper.addSimpleWorld("elsewhere"), near.x, near.y, near.z))
            h.owner.pulse(2_000)
            h.owner.activeCount() shouldBe 0
            var plans = 0
            h.courierProvider = { _, _ -> plans++; null }
            h.owner.pulse(3_000)
            plans shouldBe 0

            h.background = true
            h.owner.pulse(4_000)
            (plans > 0) shouldBe true
            h.owner.activeCount() shouldBe 1
            h.background = false
            h.owner.pulse(5_000)
            h.owner.activeCount() shouldBe 0
            viewer.teleport(near)
            h.owner.pulse(6_000)
            h.owner.activeCount() shouldBe 1
        }
    }

    test("a miner reports the order gap only for a matching production plan and a real walk") {
        val mine = java.util.UUID(4, 0)
        val worker = CivWorker(java.util.UUID(4, 1), "Miner", mine)
        val plan = CitizenPlan(CitizenToken(mine, worker.completedCycles, 0, null), CivPosition(2, 60, 3), null,
            BuildingType.QUARRY, 0, "waiting-orders")
        citizenOutingStatus(plan, worker, "walk-park") shouldBe "mine-between-orders"
        citizenOutingStatus(plan, worker, "checking-street") shouldBe "checking-street"
        citizenOutingStatus(plan, worker.copy(completedCycles = 1), "walk-street") shouldBe "walk-street"
        citizenOutingStatus(plan, worker.copy(assignment = null), "wandering") shouldBe "wandering"
        citizenOutingStatus(plan.copy(idleReason = "waiting-tool"), worker, "walk-park") shouldBe "walk-park"
        citizenOutingStatus(plan.copy(type = BuildingType.FARM), worker, "walk-park") shouldBe "walk-park"
    }

    test("travel captions distinguish preparation contact ready movement and stopped segments") {
        val motion = mockk<CitizenPacketRoute>(relaxed = true) {
            every { failure } returns null
            every { navigating } returns true
        }
        val route = mockk<CitizenRoute>(relaxed = true) {
            every { completion } returns null
            every { preparationRetryAt } returns null
            every { bodyBlockedSince } returns null
        }
        every { route.motion } returns motion
        val travel = "moving-to-storage"
        citizenObservedTravelStatus(travel, null) shouldBe "route-preparing"
        for (phase in listOf("queued", "capturing", "searching")) {
            every { motion.preparationPhase } returns phase
            every { motion.searching } returns true
            citizenObservedTravelStatus(travel, route) shouldBe "route-searching"
        }
        every { motion.remainingNodes } returns 2
        citizenObservedTravelStatus(travel, route) shouldBe travel
        every { motion.remainingNodes } returns 0
        citizenObservedTravelStatus(travel, route) shouldBe "route-searching"
        every { motion.searching } returns false
        for (intent in listOf(travel, "moving-to-work", "moving-to-town-hall", "moving-to-tavern",
            "moving-to-pickup", "carrying-cargo", "returning-output", "mine-descending", "mine-returning",
            "collecting-items", "wandering", "mine-between-orders", "to-shelter")) {
            citizenObservedTravelStatus(intent, route) shouldBe intent
        }
        every { motion.waitingForCollision } returns true
        citizenObservedTravelStatus("mine-between-orders", route) shouldBe "route-blocked"
        citizenObservedTravelStatus(travel, route) shouldBe "route-blocked"
        every { motion.waitingForCollision } returns false
        every { route.nativeCollisionTicks } returns 1
        citizenObservedTravelStatus(travel, route) shouldBe "route-blocked"
        every { route.nativeCollisionTicks } returns 0
        citizenObservedTravelStatus(travel, route, yielding = true) shouldBe "route-blocked"
        every { motion.turning } returns true
        citizenObservedTravelStatus(travel, route) shouldBe "route-preparing"
        every { motion.turning } returns false
        every { motion.finished } returns true
        citizenObservedTravelStatus(travel, route) shouldBe "route-stopped"
        every { motion.continuation } returns true
        citizenObservedTravelStatus(travel, route) shouldBe "route-preparing"
        every { motion.continuation } returns false
        every { route.intermediate } returns true
        citizenObservedTravelStatus(travel, route) shouldBe "route-preparing"
        every { route.intermediate } returns false
        every { motion.failure } returns "no-path"
        citizenObservedTravelStatus(travel, route) shouldBe "route-unreachable"
        every { route.preparationRetryAt } returns 5_000L
        citizenObservedTravelStatus(travel, route) shouldBe "route-unreachable"
        every { motion.failure } returns "capture-budget"
        citizenObservedTravelStatus(travel, route) shouldBe "route-preparing"
        every { route.preparationRetryAt } returns null
        citizenObservedTravelStatus(travel, route) shouldBe "route-unreachable"
    }

    test("work pauses and pending native receipts retain priority over travel observation") {
        val route = mockk<CitizenRoute>()
        for (activity in listOf("working", "building", "eating", "serving-guests", "collecting-supplies",
            "loading-cargo", "delivering", "mine-waiting", "storage-full", "waiting-inputs", "paused", "injury-pending",
            "sheltering", "sleeping")) {
            citizenObservedTravelStatus(activity, route, yielding = true) shouldBe activity
        }
        verify { route wasNot Called }
    }

    test("held search remains visible on public nameplates without replanning") {
        residentRuntime { h ->
            h.assignFarm()
            val hall = h.city.buildings.first().copy(control = h.city.buildings.first().entrance)
            h.city = h.city.copy(buildings = h.city.buildings.map { if (it.id == hall.id) hall else it })
            val control = requireNotNull(hall.control)
            h.world.getBlockAt(control.x, control.y, control.z).type = Material.BARREL
            h.owner.pulse(2_000)
            h.owner.collisionActors().single().teleport(Location(h.world, 21.5, 64.0, .5))
            h.foodSource = hall.id
            h.holdNavigation = true
            h.owner.pulse(3_000)
            val route = requireNotNull(h.routeIdentity())
            val workPlans = h.workPlans
            val city = h.city
            val carrier = h.actor().npc
            clearMocks(carrier, answers = false)
            val far = CitizenViewer(city.worldId, CitizenPoint(200.0, 64.0, .5))
            h.owner.visibleHologramSnapshots(listOf(far)) shouldBe emptyList()
            verify(exactly = 0) { carrier.bodyYaw } // An assembled snapshot always reads its carrier pose.
            repeat(3) {
                h.owner.status(h.workerId) shouldBe "workers.status.route-searching"
                h.owner.observedStatus(city, city.workers.single { it.id == h.workerId }) shouldBe "workers.status.route-searching"
                h.owner.hologramSnapshots().single().status shouldBe "workers.status.route-searching"
            }
            h.routeIdentity() shouldBe route
            h.city shouldBe city
            h.workPlans shouldBe workPlans
            h.supplyRequests shouldBe 0
            h.observedWork() shouldBe 0L
            val text = CivsText.fromYaml(civsLocaleSource())
            for ((key, label) in mapOf("route-preparing" to "Готовится идти", "route-searching" to "Ищет путь",
                "route-blocked" to "Ждёт свободный проход", "route-stopped" to "Остановился")) {
                plainText(text.status(null, key, hasWork = true)) shouldBe label
                plainText(text.status(null, key)) shouldBe label
                plainText(text.render("workers.status.$key")) shouldBe label
                for (locale in listOf("ru", "en")) {
                    text.keys(locale).contains("workers.status.$key") shouldBe true
                    text.keys(locale).contains("building-status.$key") shouldBe true
                }
            }
            plainText(civsNpcHologramText(text, h.owner.hologramSnapshots().single())).lines()[1] shouldBe "Ищет путь"
            h.owner.status(h.workerId) shouldBe "workers.status.route-searching"
            @Suppress("UNCHECKED_CAST")
            val observed = (h.owner.debug(h.city.id, h.workerId)["entries"] as List<Map<String, Any?>>).single()
            observed["observed_status"] shouldBe "route-searching"
            h.routeIdentity() shouldBe route
            h.city shouldBe city
            h.workPlans shouldBe workPlans
            h.observedWork() shouldBe 0L
        }
    }

    test("night captions distinguish finding a sleeping place from a held or blocked route") {
        residentRuntime { h ->
            val source = CompletableFuture<CivSleepingFloorMask>()
            h.sleepingFloorSource = { source }
            h.actor().npc.teleport(Location(h.world, 8.5, 64.0, .5))
            h.holdNavigation = true
            h.world.time = 13_000
            h.owner.pulse(2_000)
            h.actor().shelter shouldBe null
            h.owner.status(h.workerId) shouldBe "workers.status.sheltering"
            source.complete(CivSleepingFloorMask(buildList {
                for (x in -3..3) for (z in -3..3) add(CivPosition(x, 64, z))
            }))
            h.owner.pulse(3_000)
            val route = requireNotNull(h.actor().route)
            val workPlans = h.workPlans
            val city = h.city
            h.owner.status(h.workerId) shouldBe "workers.status.route-searching"
            h.owner.hologramSnapshots().single().status shouldBe "workers.status.route-searching"
            route.nativeCollisionTicks = 1
            h.owner.status(h.workerId) shouldBe "workers.status.route-blocked"
            route.nativeCollisionTicks = 0
            route.motion.planningFailed("no-path")
            h.owner.status(h.workerId) shouldBe "workers.status.route-unreachable"
            h.owner.hologramSnapshots().single().status shouldBe "workers.status.route-unreachable"
            h.actor().route shouldBe route
            h.workPlans shouldBe workPlans
            h.city shouldBe city
            val text = CivsText.fromYaml(civsLocaleSource())
            for ((locale, seeking, walking) in listOf(
                listOf("ru", "Ищет ночлег", "Идёт на ночлег"),
                listOf("en", "Looking for a place to sleep", "Walking to a sleeping place"),
            )) {
                plainText(text.status(null, "sheltering", locale = locale)) shouldBe seeking
                plainText(text.status(null, "to-shelter", locale = locale)) shouldBe walking
                text.keys(locale).contains("building-status.to-shelter") shouldBe true
            }
        }
    }

    test("public captions retain route causes and travel purposes in both languages") {
        val text = CivsText.fromYaml(civsLocaleSource())
        for ((locale, waiting, wandering, guarding, working) in listOf(
            listOf("ru", "Ждёт", "Прогуливается", "На посту", "Работает"),
            listOf("en", "Waiting", "Taking a stroll", "On watch", "Working"),
        )) {
            for (state in listOf("route-preparing", "route-searching", "route-blocked", "route-stopped",
                "searching-work", "workstation-unavailable", "mine-waiting", "paused", "no-research", "research-unfunded",
                "moving-to-work", "moving-to-storage", "carrying-cargo", "returning-output", "moving-to-pickup",
                "mine-descending", "mine-returning", "patrolling", "collecting-items", "meeting", "to-campfire")) {
                text.status(null, state, locale = locale, hasWork = true) shouldBe text.render("workers.status.$state", locale)
            }
            for (state in listOf("waiting", "idle"))
                plainText(text.status(null, state, locale = locale, hasWork = true)) shouldBe waiting
            for (state in listOf("walking", "wandering"))
                plainText(text.status(null, state, locale = locale)) shouldBe wandering
            plainText(text.status(null, "guarding", locale = locale, hasWork = true)) shouldBe guarding
            plainText(text.status(null, "working", locale = locale, hasWork = true)) shouldBe working
            for (state in listOf("working-field", "waiting-orders", "repairing-road", "no-construction", "building", "placing"))
                text.status(null, "workers.status.$state", locale = locale, hasWork = true) shouldBe
                    text.render("workers.status." + if (state == "placing") "building" else state, locale)
        }
    }

    test("an assigned worker awaiting work leaves the building waiting") {
        serviceScenario { h ->
            val home = h.city.buildings.last()
            val forester = home.copy(type = BuildingType.FORESTER, control = CivPosition(10, 63, 0),
                schematicId = CivsBlueprints.schematicId(h.city.style, BuildingType.FORESTER, 1))
            val worker = h.city.workers.first().copy(assignment = forester.id)
            val city = h.city.copy(buildings = listOf(h.city.buildings.first(), forester),
                workers = listOf(worker) + h.city.workers.drop(1))
            every { h.store.load() } returns CompletableFuture.completedFuture(listOf(city))
            every { h.citizens.status(worker.id) } returns "workers.status.waiting"
            every { h.player.locale() } returns Locale.forLanguageTag("ru-RU")
            h.start()
            h.service.workerStatus(worker.id) shouldBe "workers.status.waiting"
            val status = h.service.buildingStatus(forester.id)
            status shouldBe "building-status.waiting"
            val text = CivsText.fromYaml(civsLocaleSource())
            plainText(text.buildingStatus(h.player, city, forester, status)) shouldBe "Ждёт"
        }
    }
})
