package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class CivsProcessorDirectInputTest : FunSpec({
    test("a full depot sends only unreserved mined iron to a requesting smeltery") {
        MockBukkitTestRuntime.open().use {
            val hall = processorBuilding(0, BuildingType.TOWN_HALL)
            val mine = processorBuilding(8, BuildingType.QUARRY)
            val kiln = processorBuilding(16, BuildingType.SMELTERY).copy(production = "IRON_INGOT")
            val depot = processorBuilding(24, BuildingType.WAREHOUSE)
            val workers = listOf(mine, kiln, depot).map { CivWorker(UUID(0, 100 + it.id.leastSignificantBits), it.type.name, it.id) }
            val city = Settlement(UUID(0, 200), UUID(0, 201), "Village", UUID(0, 202), hall.anchor, 80, "nordic",
                Stock(), listOf(hall, mine, kiln, depot), workers, autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL),
                research = CivResearchState(setOf(CivResearchId.METALLURGY)))
            val ore = "RAW_IRON"
            val captured = processorSupply(city, mine, depot, ore, depotRoom = 0)
            val source = captured.stores.getValue(mine.id).copy(stock = mapOf(ore to 8L))
            val snapshot = captured.copy(stores = captured.stores + (mine.id to source))
            val trips = allocateCivSupplies(snapshot).plans
            val cargo = trips.values.single().cargo
            cargo.sourceBuildingId shouldBe mine.id
            cargo.targetBuildingId shouldBe kiln.id
            cargo.amount shouldBe 8L
            cargo.directInput shouldBe true
            CivsLogistics.directInputAllowed(city, cargo) shouldBe true
            allocateCivSupplies(snapshot.copy(retained = trips)).plans shouldBe trips
            val limited = snapshot.copy(stores = snapshot.stores + (mine.id to source.copy(desiredStock = mapOf(ore to 3L))))
            allocateCivSupplies(limited).plans.values.single().cargo.amount shouldBe 5L
            val receiver = snapshot.stores.getValue(kiln.id).copy(capacity = CivSupplyCapacity(0, mapOf(ore to 2L)))
            allocateCivSupplies(limited.copy(stores = limited.stores + (kiln.id to receiver))).plans.values.single().cargo.amount shouldBe 2L
            allocateCivSupplies(snapshot.copy(requests = snapshot.requests.filterNot { it.material == ore },
                retained = trips)).plans shouldBe emptyMap()
            CivsLogistics.directInputAllowed(city, cargo.copy(targetBuildingId = hall.id)) shouldBe false
            CivsLogistics.directInputAllowed(city, cargo.copy(material = "RAW_GOLD")) shouldBe false
            val empty = snapshot.copy(stores = snapshot.stores + (mine.id to source.copy(stock = emptyMap())))
            allocateCivSupplies(empty).plans shouldBe emptyMap()
            fun imported(stock: Map<UUID, Map<String, Long>>) =
                CivsAutoSupplies.demands(city, null, CivsResidentFoods.BREAD_ONLY, supplyObservation(city, stock))
                    .filter { it.buildingId == kiln.id }.sumOf { it.required[ore] ?: 0L }
            imported(mapOf(mine.id to mapOf(ore to 8L))) shouldBe 0L
            imported(emptyMap()) shouldBe 8L
        }
    }

    val routes = listOf(
        Triple("GLASS", BuildingType.SMELTERY, BuildingType.GUARD_TOWER),
        Triple("IRON_INGOT", BuildingType.SMELTERY, BuildingType.BLACKSMITH),
        Triple("SAND", BuildingType.CRUSHER, BuildingType.SMELTERY),
    )
    for ((material, producer, consumer) in routes) {
        test("a full depot can send physically stocked $material from an automatic recipe") {
            MockBukkitTestRuntime.open().use {
                val hall = processorBuilding(0, BuildingType.TOWN_HALL)
                val source = processorBuilding(8, producer)
                val target = processorBuilding(16, consumer).copy(production = "GLASS".takeIf { consumer == BuildingType.SMELTERY })
                val depot = processorBuilding(24, BuildingType.WAREHOUSE)
                val workers = listOf(source, target, depot).map { CivWorker(UUID(0, 100 + it.id.leastSignificantBits),
                    it.type.name, it.id) }
                val city = Settlement(UUID(0, 200), UUID(0, 201), "Village", UUID(0, 202), hall.anchor, 80,
                    "nordic", Stock(), listOf(hall, source, target, depot), workers,
                    autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL),
                    settings = CivSettlementSettings(garrisonSupplies = true),
                    research = CivResearchState(setOf(CivResearchId.MATERIALS, CivResearchId.METALLURGY, CivResearchId.GLASSWORK)))
                val snapshot = processorSupply(city, source, depot, material, depotRoom = 0)
                snapshot.stores.getValue(source.id).outputMaterial shouldBe CivsProduction.material(source)
                (material in snapshot.stores.getValue(source.id).alternateOutputs) shouldBe true
                val request = snapshot.requests.single { it.buildingId == target.id && it.material == material }
                val trips = allocateCivSupplies(snapshot).plans
                val cargo = trips.values.single().cargo
                cargo.directInput shouldBe true
                cargo.sourceBuildingId shouldBe source.id
                cargo.targetBuildingId shouldBe target.id
                cargo.amount shouldBe request.needed
                CivsLogistics.directInputAllowed(city, cargo) shouldBe true
                allocateCivSupplies(snapshot.copy(retained = trips)).plans shouldBe trips
                CivsLogistics.directInputAllowed(city.copy(autonomy = null), cargo) shouldBe false
                CivsLogistics.directInputAllowed(city.copy(research = null), cargo) shouldBe false
                val fixed = source.copy(production = CivsProduction.material(source))
                CivsLogistics.directInputAllowed(city.copy(buildings = city.buildings.map { if (it.id == source.id) fixed else it }),
                    cargo) shouldBe false

                val roomy = processorSupply(city, source, depot, material, depotRoom = 3)
                val relay = allocateCivSupplies(roomy).plans.values.single().cargo
                relay.directInput shouldBe false
                relay.sourceBuildingId shouldBe source.id
                relay.targetBuildingId shouldBe depot.id
            }
        }
    }
})

private fun processorBuilding(x: Int, type: BuildingType) = CivBuilding(UUID(0, x.toLong()), type, 3,
    CivPosition(x, 64, 0), 0, "test/$type", CivBox(CivPosition(x - 2, 63, -2), CivPosition(x + 2, 69, 2)),
    CivPosition(x, 64, -3), BuildingPhase.ACTIVE, CivPosition(x, 64, 0))

private fun processorSupply(city: Settlement, source: CivBuilding, depot: CivBuilding, material: String,
    depotRoom: Int): CivSupplySnapshot {
    val capture = mockk<CivsSupplyCapture>()
    every { capture.step() } returns true
    every { capture.result } returns CivSupplyCaptureResult(city.id, city.buildings.associate { building ->
        val control = requireNotNull(building.control)
        building.id to CivSupplyCapturedStore(if (building == source) mapOf(material to 16L) else emptyMap(),
            CivSupplyCapacity(if (building == depot) depotRoom else 27, emptyMap()),
            CivSupplyStorageKey(city.id, city.worldId, city.owner, CivStorageMode.PHYSICAL,
                building.id, building.type, building.phase, building.level, building.bounds, control,
                mapOf(control to "BARREL"), emptyMap(), 0))
    })
    val planner = CivsSupplyPlanning(city, capture, emptyMap(), { null }, { false })
    repeat(city.workers.size + 2) { planner.step()?.let { return it.detached() } }
    error("Supply capture did not complete")
}
