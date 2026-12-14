package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.HeightMap
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.util.UUID

class CivsFoundingCampAdmissionTest : FunSpec({
    test("a pioneer can leave the camp before the first hut adds a step to the isolated dirt ledge") {
        foundingCamp(69, 66) { world, city, admission ->
            val entry = city.buildings.single().entrance
            // Before the road was paid for, only the entrance had a raised floor.
            world.getBlockAt(entry.x, 68, entry.z).type = Material.DIRT
            world.getBlockAt(entry.x, 69, entry.z - 1).type = Material.BIRCH_LEAVES
            world.getBlockAt(entry.x + 2, 69, entry.z - 1).type = Material.BIRCH_LOG
            world.getBlockAt(entry.x + 1, 69, entry.z).type = Material.BIRCH_LEAVES
            world.getBlockAt(entry.x, 69, entry.z + 1).type = Material.BIRCH_LEAVES
            val spawn = requireNotNull(admission.pioneer(city, world).point)
            spawn.y shouldBe 67
            (spawn.z > entry.z) shouldBe true
            val next = spawn.copy(z = spawn.z + 1)
            citizenStandable(world, next) shouldBe true
            citizenPacketStepClear(world, spawn.point(), next.point(), false) shouldBe true
        }
    }

    test("pioneers stay off the canopy before, during and after the first hut construction") {
        foundingCamp(79, 72) { world, city, admission ->
            val hall = city.buildings.single()
            val entry = hall.entrance
            for (x in -1..2) world.getBlockAt(entry.x + x, 78, entry.z - 1).type = Material.OAK_LEAVES
            world.getBlockAt(entry.x + 2, 79, entry.z - 1).type = Material.DARK_OAK_LEAVES
            world.getBlockAt(entry.x, 78, entry.z).type = Material.DIRT
            for (x in -1..1) for (z in 1..3)
                world.getBlockAt(entry.x + x, 77, entry.z + z).type = Material.DARK_OAK_LEAVES
            world.getBlockAt(entry.x, 73, entry.z + 1).type = Material.LEAF_LITTER
            for (y in 73..79) world.getBlockAt(entry.x + 1, y, entry.z + 1).type = Material.DARK_OAK_LOG
            val spawn = requireNotNull(admission.pioneer(city, world).point)
            spawn.y shouldBe 73
            world.getBlockAt(spawn.x, spawn.y - 1, spawn.z).type shouldBe Material.GRASS_BLOCK
            world.heightReads shouldBe 2

            val hut = CivBuilding(UUID.randomUUID(), BuildingType.BUILDER_HUT, 1, CivPosition(27, 79, 20), 0, "test/hut",
                CivBox(CivPosition(21, 75, 21), CivPosition(35, 90, 38)), CivPosition(27, 80, 20), BuildingPhase.CONSTRUCTING)
            val order = CivConstruction(UUID.randomUUID(), hut.id, 1, 2, 0, ConstructionPhase.CONSTRUCTING,
                Stock(), plannedBuilding = hut)
            val building = city.copy(buildings = listOf(hall, hut), construction = order, workers = listOf(
                city.workers.single().copy(assignment = hut.id), CivWorker(UUID.randomUUID(), "Second", null, homeId = hall.id)))
            val busy = CivsCitizenAdmissions({ _, _, _, _ -> true }, { _, body ->
                body.contains(spawn.x + .5, spawn.y.toDouble(), spawn.z + .5)
            })
            val second = busy.pioneer(building, world, 1)
            second.point?.y shouldBe 73
            second.rejections["occupied"] shouldBe 1

            val reloaded = building.copy(buildings = listOf(hall, hut.copy(phase = BuildingPhase.ACTIVE)), construction = null)
            val back = requireNotNull(admission.pioneer(reloaded, world, 1).point)
            back.y shouldBe 73
            citizenRouteCellAllowed(reloaded, emptySet(), back.x, back.z) shouldBe true
        }
    }

    test("a blocked step is skipped and the approach shares the existing admission budget") {
        foundingCamp(69, 66) { world, city, admission ->
            val entry = city.buildings.single().entrance
            // A second isolated patch directly in front of the entrance.
            world.getBlockAt(entry.x, 68, entry.z + 1).type = Material.DIRT
            val spawn = requireNotNull(admission.pioneer(city, world).point)
            spawn.y shouldBe 67
            (spawn.z > entry.z) shouldBe true
            (spawn.x != entry.x) shouldBe true
            world.heightReads = 0
            val full = CivsCitizenAdmissions({ _, _, _, _ -> true }, { _, _ -> true }).pioneer(city, world)
            full.point shouldBe null
            (full.inspected in 1..CITIZEN_SPAWN_CANDIDATE_LIMIT) shouldBe true
            (world.heightReads <= 13) shouldBe true
        }
    }

    test("sleepers across the first row leave the second row of the snowy camp available") {
        foundingCamp(67, 66) { world, city, _ ->
            val door = city.buildings.single().entrance
            // The sleeping bodies at the Auto5 entrance cover all three approach lanes and one side of the door.
            val sleepers = CivsCitizenAdmissions({ _, _, _, _ -> true }, { _, body ->
                (-1..1).any { dx -> body.contains(door.x + dx + .5, 67.0, door.z + 1.5) } ||
                    body.contains(door.x + 1.5, 67.0, door.z + .5)
            })
            val residents = city.copy(workers = List(5) { city.workers.single().copy(id = UUID.randomUUID()) })
            val spawn = sleepers.pioneer(residents, world, 4)
            spawn.point shouldBe door.copy(z = door.z + 2)
            spawn.inspected shouldBe 4
            spawn.rejections["occupied"] shouldBe 3
            world.heightReads shouldBe 6
            val second = requireNotNull(spawn.point)
            citizenPacketStepClear(world, second.point(), second.copy(x = door.x - 1).point(), false) shouldBe true
        }
    }

    test("the last two pioneers can leave sideways on the raised Auto3 path with its centre occupied") {
        foundingCamp(79, 72) { world, city, _ ->
            val door = city.buildings.single().entrance
            // Auto3 at (12962,79,9342). The paid road turns next to the barrel, six blocks above the forest.
            for (dx in -1..1) for (dz in 0..1) {
                world.getBlockAt(door.x + dx, 78, door.z + dz).type = when {
                    dx == 0 && dz == 0 -> Material.DIRT
                    dx == 1 && dz == 1 -> Material.COARSE_DIRT
                    else -> Material.DIRT_PATH
                }
            }
            for (dz in 0..1) world.getBlockAt(door.x + 2, 78, door.z + dz).type = Material.OAK_STAIRS
            val residents = city.copy(workers = List(5) { city.workers.single().copy(id = UUID.randomUUID()) })
            val occupied = mutableSetOf(door.copy(x = door.x + 1))
            val admission = CivsCitizenAdmissions({ _, _, _, _ -> true }, { _, body ->
                occupied.any { p -> body.contains(p.x + .5, p.y.toDouble(), p.z + .5) }
            })
            for (ordinal in 3..4) {
                world.heightReads = 0
                val search = admission.pioneer(residents, world, ordinal)
                val point = requireNotNull(search.point) { search.rejections.toString() }
                occupied.add(point) shouldBe true
                point.y shouldBe 79
                val lane = door.copy(z = door.z + 1)
                val exit = if (point == lane) door else lane
                (kotlin.math.abs(point.x - exit.x) + kotlin.math.abs(point.z - exit.z)) shouldBe 1
                (exit in occupied) shouldBe false
                citizenRouteCellAllowed(residents, emptySet(), point.x, point.z) shouldBe true
                citizenStandable(world, exit) shouldBe true
                citizenPacketStepClear(world, point.point(), exit.point(), false) shouldBe true
                (world.heightReads <= 13) shouldBe true
                (search.inspected <= CITIZEN_SPAWN_CANDIDATE_LIMIT) shouldBe true
            }
        }
    }

    test("a path beside a blocked front row needs a real lateral step") {
        foundingCamp(79, 72) { world, city, admission ->
            val door = city.buildings.single().entrance
            for (dx in -1..2) for (dz in 0..2) {
                world.getBlockAt(door.x + dx, 78, door.z + dz).type = Material.DARK_OAK_LOG
            }
            val turn = door.copy(z = door.z + 1)
            world.getBlockAt(turn.x, 78, turn.z).type = Material.DIRT_PATH
            admission.pioneer(city, world).point shouldBe null
            val beside = turn.copy(x = turn.x - 1)
            world.getBlockAt(beside.x, 78, beside.z).type = Material.DIRT_PATH
            world.heightReads = 0
            val result = admission.pioneer(city, world)
            result.point shouldBe beside
            citizenPacketStepClear(world, beside.point(), turn.point(), false) shouldBe true
            (world.heightReads <= 13) shouldBe true
        }
    }

    test("two occupied rows do not crowd out a covered lower exit in the depot scan") {
        foundingCamp(67, 66) { world, city, _ ->
            val door = city.buildings.single().entrance
            val near = door.copy(x = door.x + 1, y = door.y - 4)
            val far = near.copy(z = near.z + 1)
            for (p in listOf(near, far)) {
                world.getBlockAt(p.x, p.y - 1, p.z).type = Material.STONE
                for (y in p.y..p.y + 2) world.getBlockAt(p.x, y, p.z).type = Material.AIR
            }
            val residents = city.copy(workers = List(4) { city.workers.single().copy(id = UUID.randomUUID()) })
            val camp = CivsCitizenAdmissions({ _, _, _, _ -> true }, { _, body ->
                listOf(near, far).none { body.minY == it.y.toDouble() && body.contains(it.x + .5, body.minY, it.z + .5) }
            })
            val spawn = camp.pioneer(residents, world, 3)
            spawn.point shouldBe far
            (spawn.inspected <= CITIZEN_SPAWN_CANDIDATE_LIMIT) shouldBe true
            (world.heightReads <= 13) shouldBe true
        }
    }

    test("an unassigned resident uses the public approach while its founding hall is under construction") {
        foundingCamp(69, 67) { world, city, admission ->
            val hall = city.buildings.single().copy(phase = BuildingPhase.CONSTRUCTING)
            val control = requireNotNull(hall.control)
            val behindBarrel = control.copy(z = control.z - 1)
            world.getBlockAt(behindBarrel.x, behindBarrel.y - 1, behindBarrel.z).type = Material.DIRT
            val order = CivConstruction(UUID.randomUUID(), hall.id, 1, 2, 0, ConstructionPhase.CONSTRUCTING,
                Stock(), plannedBuilding = hall)
            val building = city.copy(buildings = listOf(hall), construction = order,
                workers = List(5) { city.workers.single().copy(id = UUID.randomUUID(), homeId = null) })
            val entry = hall.entrance
            val spawn = requireNotNull(admission.pioneer(building, world, 4).point)
            spawn shouldBe CivPosition(entry.x, entry.y - 1, entry.z + 1)
            val next = spawn.copy(z = spawn.z + 1)
            citizenRouteCellAllowed(building, emptySet(), spawn.x, spawn.z) shouldBe true
            citizenRouteCellAllowed(building, emptySet(), next.x, next.z) shouldBe true
            citizenStandable(world, next) shouldBe true
            citizenPacketStepClear(world, spawn.point(), next.point(), false) shouldBe true
            world.heightReads shouldBe 2
            val deferred = building.copy(construction = null, deferredConstruction = listOf(order))
            admission.pioneer(deferred, world, 4).point shouldBe spawn
            world.heightReads shouldBe 4

            world.heightReads = 0
            val unrelatedOrder = building.copy(construction = order.copy(plannedBuilding = hall.copy(schematicId = "test/other")))
            admission.pioneer(unrelatedOrder, world, 4).point shouldBe behindBarrel
            val active = building.copy(buildings = listOf(hall.copy(phase = BuildingPhase.ACTIVE)), construction = null)
            val indoor = CivsCitizenAdmissions({ _, _, _, _ -> true }, { _, body ->
                !body.contains(behindBarrel.x + .5, behindBarrel.y.toDouble(), behindBarrel.z + .5)
            })
            indoor.pioneer(active, world, 4).point shouldBe behindBarrel
            world.heightReads shouldBe 0
        }
    }

    test("an unloaded approach stays unloaded and the depot fallback refuses leaves and an isolated door") {
        foundingCamp(69, 66, entryZ = 15) { world, city, admission ->
            val hall = city.buildings.single()
            val control = requireNotNull(hall.control)
            world.getBlockAt(hall.entrance.x, 68, hall.entrance.z).type = Material.DIRT
            // End the plot at the barrel. The leaf column must be public to exercise footing checks.
            val edgeHall = hall.copy(bounds = hall.bounds.copy(max = hall.bounds.max.copy(x = control.x)))
            world.getBlockAt(control.x + 1, 68, control.z).type = Material.OAK_LEAVES
            world.isChunkLoaded(0, 1) shouldBe false
            val atEdge = city.copy(buildings = listOf(edgeHall))
            val search = admission.pioneer(atEdge, world)
            search.point?.y shouldBe 67
            val spawn = requireNotNull(search.point)
            citizenRouteCellAllowed(atEdge, emptySet(), spawn.x, spawn.z) shouldBe true
            spawn.z shouldBe hall.entrance.z
            search.rejections["unsafe-footing"] shouldBe 1
            (world.heightReads <= 13) shouldBe true
            world.isChunkLoaded(0, 1) shouldBe false
        }
    }

    test("a background ticket cannot take a visible pioneer beyond the viewer's range") {
        foundingCamp(67, 66) { world, city, admission ->
            val control = requireNotNull(city.buildings.single().control)
            val viewers = listOf(CitizenViewer(world.uid, control.copy(z = control.z - 95).point()))
            val spawn = requireNotNull(admission.pioneer(city, world, viewers = viewers).point)
            citizenHasViewer(world.uid, spawn.point(), viewers, 96) shouldBe true
            citizenRouteCellAllowed(city, emptySet(), spawn.x, spawn.z) shouldBe true
            val step = spawn.copy(z = spawn.z + 1)
            citizenRouteCellAllowed(city, emptySet(), step.x, step.z) shouldBe true
            citizenPacketStepClear(world, spawn.point(), step.point(), false) shouldBe true
            (world.heightReads <= 13) shouldBe true
        }
    }

    test("the outward step follows a rotated hall") {
        foundingCamp(67, 66) { world, city, admission ->
            val hall = city.buildings.single().copy(rotation = 90,
                bounds = CivBox(CivPosition(9, 65, -20), CivPosition(30, 87, 24)))
            val spawn = requireNotNull(admission.pioneer(city.copy(buildings = listOf(hall)), world).point)
            spawn shouldBe hall.entrance.copy(x = hall.entrance.x - 1)
            world.heightReads shouldBe 2
        }
    }

    test("an explicit origin equal to the control and a worker already on duty retain depot priority") {
        foundingCamp(67, 66) { world, city, admission ->
            val hall = city.buildings.single()
            val worker = city.workers.single()
            val control = requireNotNull(hall.control)
            val beside = control.copy(x = control.x + 1)
            val assigned = city.copy(workers = listOf(worker.copy(assignment = hall.id)))
            admission.pioneer(assigned, world).point shouldBe beside
            admission.requestAt(city.id, worker.id, control)
            admission.pioneer(city, world).point shouldBe beside
            world.heightReads shouldBe 0
        }
    }
})

private fun CivsCitizenAdmissions.pioneer(city: Settlement, world: FoundingWorld, ordinal: Int = 0,
    viewers: List<CitizenViewer> = emptyList()): CitizenSpawnSearch {
    val worker = city.workers[ordinal]
    val plan = requireNotNull(citizenPlan(city, worker))
    return spawnPoint(city, world, origin(city, worker.id, plan), ordinal, viewers, 0, plan)
}

private class FoundingWorld : CivsWorksiteWorldFixture("founding-camp") {
    var heightReads = 0
    override fun getHighestBlockYAt(x: Int, z: Int, heightMap: HeightMap): Int {
        check(isChunkLoaded(x shr 4, z shr 4))
        heightReads++
        return super.getHighestBlockYAt(x, z, heightMap)
    }
}

private fun foundingCamp(y: Int, ground: Int, entryZ: Int = 8, test: (FoundingWorld, Settlement, CivsCitizenAdmissions) -> Unit) =
    failOnUnsupportedMockBukkitOperation {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            val world = FoundingWorld().also(paper.server::addWorld)
            world.loadChunk(0, 0)
            val entry = CivPosition(8, y, entryZ)
            val control = CivPosition(9, y, entryZ - 1)
            val hall = CivBuilding(UUID.randomUUID(), BuildingType.TOWN_HALL, 1, entry.copy(y = y - 1), 0, "test/camp",
                CivBox(CivPosition(4, y - 2, -20), CivPosition(24, y + 20, control.z)), entry, BuildingPhase.SITE, control = control)
            val worker = CivWorker(UUID.randomUUID(), "Pioneer", null, homeId = hall.id)
            val city = Settlement(UUID.randomUUID(), UUID.randomUUID(), "Camp", world.uid, entry, 64, "test", Stock(),
                listOf(hall), listOf(worker), inventory = CivInventory(CivStorageMode.PHYSICAL), autonomy = CivAutonomy())
            for (x in 3..13) for (z in 3..15) world.getBlockAt(x, ground, z).type = Material.GRASS_BLOCK
            world.getBlockAt(control.x, control.y, control.z).type = Material.BARREL
            test(world, city, CivsCitizenAdmissions({ _, _, _, _ -> true }, { _, _ -> false }))
        }
    }
