package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID

class CivsCitizenHomeAdmissionTest : FunSpec({
    test("free adults start near their own active homes, with or without a viewer") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val homes = listOf(home(8), home(24, BuildingType.TAVERN))
            val residents = homes.mapIndexed { i, building -> CivWorker(UUID(0, i + 1L), "Resident$i", null, homeId = building.id) }
            h.city = h.city.copy(buildings = listOf(hall) + homes, workers = residents)
            val viewer = h.paper.server.onlinePlayers.single()
            for (background in listOf(true, false)) {
                h.background = background
                viewer.teleport(Location(h.world, if (background) 240.5 else .5, 64.0, .5))
                h.recreateResidents()
                h.owner.pulse(2_000)
                h.owner.activeCount() shouldBe residents.size
                for ((resident, home) in residents.zip(homes)) {
                    val actor = h.actor(resident.id)
                    actor.plan.storage shouldBe hall.entrance
                    val at = actor.npc.location
                    (at.distanceSquared(home.entrance.location(h.world)) in 1.0..4.0) shouldBe true
                    citizenRouteCellAllowed(h.city, emptySet(), at.blockX, at.blockZ) shouldBe true
                    actor.cycle.phase shouldBe CitizenPhase.IDLE
                }
            }
        }
    }

    test("a viewer near only the home can admit its resident without a background ticket") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val house = home(24)
            val resident = h.city.workers.single().copy(homeId = house.id)
            h.city = h.city.copy(buildings = listOf(hall, house), workers = listOf(resident))
            val viewer = h.paper.server.onlinePlayers.single()
            h.background = false
            viewer.teleport(Location(h.world, 150.5, 64.0, .5))
            h.recreateResidents()
            h.owner.pulse(2_000)
            h.owner.activeCount() shouldBe 0

            viewer.teleport(Location(h.world, 104.5, 64.0, .5))
            h.world.unloadChunk(0, 0)
            h.owner.pulse(3_000)
            h.owner.activeCount() shouldBe 0
            h.world.isChunkLoaded(0, 0) shouldBe false
            h.world.loadChunk(0, 0)
            h.owner.pulse(4_000)
            h.owner.activeCount() shouldBe 1
            val actor = h.actor(resident.id)
            actor.plan.storage shouldBe hall.entrance
            (actor.npc.location.distanceSquared(house.entrance.location(h.world)) in 1.0..4.0) shouldBe true
            (actor.npc.location.distanceSquared(viewer.location) <= 96.0 * 96.0) shouldBe true

            h.recreateResidents()
            h.owner.requestAdmissionAt(h.city.id, resident.id, hall.entrance.location(h.world))
            h.owner.pulse(6_000)
            h.owner.activeCount() shouldBe 0
            viewer.teleport(Location(h.world, .5, 64.0, .5))
            h.owner.pulse(8_000)
            h.actor(resident.id).npc.location.point() shouldBe hall.entrance.point()
        }
    }

    test("a blocked watched home still permits an unseen depot in a free background slot") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val house = home(24)
            val resident = h.city.workers.single().copy(homeId = house.id)
            h.city = h.city.copy(buildings = listOf(hall, house), workers = listOf(resident))
            val viewer = h.paper.server.onlinePlayers.single()
            viewer.teleport(Location(h.world, 104.5, 64.0, .5))
            h.fillApproach(house, Material.STONE)
            h.background = true
            h.recreateResidents()
            h.owner.pulse(2_000)
            h.owner.activeCount() shouldBe 1
            h.actor(resident.id).npc.location.point() shouldBe hall.entrance.point()

            h.background = false
            h.recreateResidents()
            h.owner.pulse(3_000)
            h.owner.activeCount() shouldBe 0
            viewer.teleport(Location(h.world, .5, 64.0, .5))
            h.owner.pulse(4_000)
            h.actor(resident.id).npc.location.point() shouldBe hall.entrance.point()
        }
    }

    test("a watched home and a blocked background depot exhaust one search budget and one retry") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val house = home(24)
            val resident = h.city.workers.single().copy(homeId = house.id)
            h.city = h.city.copy(buildings = listOf(hall, house), workers = listOf(resident))
            h.background = true
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 104.5, 64.0, .5))
            h.fillApproach(house, Material.STONE)
            h.fillApproach(hall, Material.STONE, height = 5)
            h.recreateResidents()
            h.owner.pulse(2_000)
            h.owner.activeCount() shouldBe 0
            val admission = h.owner.debug(h.city.id, resident.id)["admission"] as Map<*, *>
            val row = (admission["entries"] as List<*>).single() as Map<*, *>
            row["reason"] shouldBe "no-safe-spawn"
            row["retry_attempts"] shouldBe 1
            row["next_retry_at_ms"] shouldBe 7_000L
            (row["spawn"] as Map<*, *>)["inspected"] shouldBe CITIZEN_SPAWN_CANDIDATE_LIMIT
        }
    }

    test("a blocked watched home never evicts an actor for a hidden depot or delays a newly safe admission") {
        residentRuntime { h ->
            val first = h.city.workers.single()
            val house = home(24)
            val resident = first.copy(id = UUID.randomUUID(), homeId = house.id)
            h.background = true
            h.maxActive = 1
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 104.5, 64.0, .5))
            h.recreateResidents()
            h.owner.pulse(2_000)
            h.owner.collisionActors().single().uniqueId shouldBe first.id
            h.city = h.city.copy(buildings = h.city.buildings + house, workers = listOf(first, resident))
            h.fillApproach(house, Material.STONE)
            h.owner.pulse(3_000)
            h.owner.collisionActors().single().uniqueId shouldBe first.id
            val admission = h.owner.debug(h.city.id, resident.id)["admission"] as Map<*, *>
            val row = (admission["entries"] as List<*>).single() as Map<*, *>
            row["reason"] shouldBe "no-visible-home-spawn"
            row["retry_attempts"] shouldBe 0
            h.fillApproach(house, Material.AIR)
            h.owner.pulse(4_000)
            h.owner.collisionActors().single().uniqueId shouldBe resident.id
            (h.actor(resident.id).npc.location.blockX in 22..26) shouldBe true
        }
    }

    test("two blocked newcomers cannot monopolize the spawn budget when a resident returns to a safe home") {
        residentRuntime { h ->
            val free = home(16)
            val blocked = home(24)
            val resident = h.city.workers.single().copy(homeId = free.id)
            h.city = h.city.copy(buildings = h.city.buildings + free + blocked, workers = listOf(resident))
            h.background = false
            val viewer = h.paper.server.onlinePlayers.single()
            val street = Location(h.world, 104.5, 64.0, .5)
            viewer.teleport(street)
            h.recreateResidents()
            h.owner.pulse(2_000)
            h.owner.collisionActors().single().uniqueId shouldBe resident.id
            viewer.teleport(Location(h.world, 240.5, 64.0, .5))
            h.owner.pulse(3_000)
            h.owner.activeCount() shouldBe 0

            val newcomers = List(2) { resident.copy(id = UUID.randomUUID(), homeId = blocked.id) }
            h.city = h.city.copy(workers = listOf(resident) + newcomers)
            h.fillApproach(blocked, Material.STONE)
            viewer.teleport(street)
            h.owner.pulse(4_000)
            h.owner.activeCount() shouldBe 0
            h.owner.pulse(5_000)
            h.owner.collisionActors().map { it.uniqueId } shouldBe listOf(resident.id)
            h.fillApproach(blocked, Material.AIR)
            h.owner.pulse(6_000)
            h.owner.activeCount() shouldBe 3
        }
    }

    test("a town with blocked homes yields to another town and regains its share when the depot becomes visible") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val free = home(16)
            val blocked = home(24)
            val first = h.city.workers.single().copy(homeId = free.id)
            val second = first.copy(id = UUID.randomUUID())
            val neighbours = List(2) { first.copy(id = UUID.randomUUID(), homeId = blocked.id) }
            h.city = h.city.copy(buildings = listOf(hall, free), workers = listOf(first))
            h.background = false
            val viewer = h.paper.server.onlinePlayers.single()
            viewer.teleport(Location(h.world, 104.5, 64.0, .5))
            h.recreateResidents()
            fun active() = h.owner.collisionActors().map { it.uniqueId }.toSet()
            h.owner.pulse(2_000)
            active() shouldBe setOf(first.id)

            h.city = h.city.copy(workers = listOf(first, second))
            h.otherCities += h.city.copy(id = UUID.randomUUID(), buildings = listOf(hall.copy(id = UUID.randomUUID()), blocked),
                workers = neighbours)
            h.fillApproach(blocked, Material.STONE)
            h.owner.pulse(3_000)
            active() shouldBe setOf(first.id)
            h.owner.pulse(4_000)
            active() shouldBe setOf(first.id, second.id)

            h.city = h.city.copy(workers = h.city.workers + List(2) { first.copy(id = UUID.randomUUID()) })
            viewer.teleport(Location(h.world, .5, 64.0, .5))
            h.owner.pulse(5_000)
            active() shouldBe setOf(first.id, second.id) + neighbours.map { it.id }
        }
    }

    test("only a loaded and visible home gets the last slot ahead of a background resident") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val first = h.city.workers.single()
            val housed = first.copy(id = UUID.randomUUID())
            h.maxActive = 1
            h.background = true
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 104.5, 64.0, .5))
            fun admit(house: CivBuilding): UUID {
                h.city = h.city.copy(buildings = listOf(hall, house), workers = listOf(first, housed.copy(homeId = house.id)))
                h.recreateResidents()
                h.owner.pulse(2_000)
                return h.owner.collisionActors().single().uniqueId
            }
            admit(home(72)) shouldBe first.id
            h.world.isChunkLoaded(4, 0) shouldBe false
            admit(home(24)) shouldBe housed.id
            (h.actor(housed.id).npc.location.blockX in 22..26) shouldBe true
        }
    }

    test("an unseen or unloaded house cannot steal a visible hall admission, and an explicit origin wins") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val resident = h.city.workers.single()
            val viewer = h.paper.server.onlinePlayers.single()
            fun admit(home: CivBuilding, requested: CivPosition? = null): CitizenPoint {
                h.city = h.city.copy(buildings = listOf(hall, home), workers = listOf(resident.copy(homeId = home.id)))
                h.recreateResidents()
                if (requested != null) h.owner.requestAdmissionAt(h.city.id, resident.id, requested.location(h.world))
                h.owner.pulse(2_000)
                return h.actor().npc.location.point()
            }
            h.background = true
            admit(home(72)) shouldBe hall.entrance.point()
            h.world.isChunkLoaded(4, 0) shouldBe false
            viewer.teleport(Location(h.world, -79.5, 64.0, .5))
            for (background in listOf(true, false)) {
                h.background = background
                admit(home(24)) shouldBe hall.entrance.point()
            }
            viewer.teleport(Location(h.world, .5, 64.0, .5))
            val override = CivPosition(-7, 64, 0)
            admit(home(8), override) shouldBe override.point()
            admit(home(8), hall.entrance) shouldBe hall.entrance.point()
        }
    }

    test("only a free adult with an explicit residential home can leave the ordinary admission origin") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val house = home(8)
            val resident = h.city.workers.single().copy(homeId = house.id)
            val admission = CivsCitizenAdmissions({ _, _, _, _ -> true }, { _, _ -> false })
            val warehouse = home(-8, BuildingType.WAREHOUSE)
            fun check(worker: CivWorker = resident, building: CivBuilding = house) {
                val city = h.city.copy(buildings = listOf(hall, building, warehouse), workers = listOf(worker))
                val plan = requireNotNull(citizenPlan(city, worker))
                admission.spawnPoint(city, h.world, plan.spawnOrigin, 0, emptyList(), 0, plan, 96).point shouldBe plan.spawnOrigin
            }
            check(resident.copy(homeId = null))
            check(resident.copy(homeId = hall.id))
            check(resident.copy(assignment = hall.id))
            check(resident.copy(assignment = warehouse.id))
            check(resident.copy(childMinutes = 0))
            check(resident.copy(hasCollectedItems = true))
            check(resident.copy(pendingStock = Stock(wood = 1)))
            check(building = house.copy(phase = BuildingPhase.CONSTRUCTING))
            check(building = house.copy(type = BuildingType.WAREHOUSE))

            val cargo = CivCargo(UUID.randomUUID(), warehouse.id, warehouse.id, hall.id, warehouse.entrance, "WHEAT", 1)
            val courier = resident.copy(assignment = warehouse.id, cargo = cargo)
            val city = h.city.copy(buildings = listOf(hall.copy(control = CivPosition(0, 64, 1)), house,
                warehouse.copy(control = CivPosition(-8, 64, 9))), workers = listOf(courier))
            val plan = requireNotNull(citizenPlan(city, courier, CivCourierPlan(cargo, hall.id, hall.entrance, carrying = true)))
            admission.spawnPoint(city, h.world, plan.spawnOrigin, 0, emptyList(), 0, plan, 96).point shouldBe cargo.sourceEntrance
        }
    }

    test("home positions avoid unsafe footing and occupied cells within the original admission budget") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val house = home(8)
            val resident = h.city.workers.single().copy(homeId = house.id)
            val city = h.city.copy(buildings = listOf(hall, house), workers = listOf(resident))
            val plan = requireNotNull(citizenPlan(city, resident))
            h.world.getBlockAt(9, 63, 8).type = Material.MAGMA_BLOCK
            var allOccupied = false
            val admission = CivsCitizenAdmissions({ _, _, _, _ -> true }, { _, body ->
                allOccupied || body.centerX > 5.0
            })
            fun search() = admission.spawnPoint(city, h.world, hall.entrance, 0, emptyList(), 0, plan, 96)
            val fallback = search()
            fallback.point shouldBe hall.entrance
            fallback.rejections["unsafe-footing"] shouldBe 1
            (fallback.rejections.getValue("occupied") > 0) shouldBe true
            allOccupied = true
            val rejected = search()
            rejected.point shouldBe null
            rejected.inspected shouldBe CITIZEN_SPAWN_CANDIDATE_LIMIT
        }
    }
})

private fun ResidentRuntime.fillApproach(building: CivBuilding, material: Material, height: Int = 1) {
    val door = building.entrance
    for (x in door.x - 2..door.x + 2) for (z in door.z - 2..door.z + 2)
        repeat(height) { world.getBlockAt(x, door.y + it, z).type = material }
}

private fun home(x: Int, type: BuildingType = BuildingType.HOUSE): CivBuilding {
    val entrance = CivPosition(x, 64, 8)
    return CivBuilding(UUID.randomUUID(), type, 1, entrance, 0, "test/house",
        CivBox(entrance.copy(x = x - 2, z = 9), entrance.copy(x = x + 2, y = 69, z = 13)),
        entrance, BuildingPhase.ACTIVE)
}
