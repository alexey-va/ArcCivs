package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import kotlin.math.abs

class CivsMarketRowTest : FunSpec({
    val garden = CivsQuarterGarden
    val market = garden.template(15, 9, 3)
    val cells = garden.blocks(15, 9, 3)

    test("only the original market footprint restores the two stalls") {
        val prefix = "civs/builtin/quarter_garden/v1/"
        garden.fromId("${prefix}15x9/3") shouldBe market
        market.type shouldBe BuildingType.DECORATION
        market.control shouldBe null
        for (width in 5..48) for (depth in 5..48) {
            garden.isGarden("$prefix${width}x$depth/3") shouldBe (width == 15 && depth == 9)
        }
        garden.fromId("${prefix}15x9/03") shouldBe null
        garden.fromId("${prefix}15x9/4") shouldBe null
        val bytes = garden.schematic(market.schematicId, 4671)
        garden.schematic(market.schematicId, 4671).contentEquals(bytes) shouldBe true
    }

    test("the street opens onto a lit three-wide lane and both counters have walk-through service aisles") {
        cells.size shouldBe 15 * 9 * 7
        cells.keys.all { market.bounds.contains(it.x, it.y, it.z) } shouldBe true
        val lamps = cells.filterValues { it.startsWith("minecraft:lantern[") }.keys
        lamps.size shouldBe 4
        for (z in -9..-1) for (x in -7..7) {
            val front = if (x < 0) -4 else -5
            val lane = abs(x) <= 1 || abs(x) == 7 || z > front || z < front - 2 || z == front - 1
            if (!lane) continue
            (cells[CivPosition(x, 0, z)] != "minecraft:air") shouldBe true
            (1..3).all { cells[CivPosition(x, it, z)] == "minecraft:air" } shouldBe true
            lamps.any { abs(it.x - x) + abs(it.z - z) <= 10 } shouldBe true
        }
    }

    test("the physical Auto builder can source the entire bill and pay every row from its bag") {
        MockBukkitTestRuntime.open().use {
            val base = physicalAutoFixture()
            val hut = base.buildings.single { it.type == BuildingType.BUILDER_HUT }
            val builder = CivWorker(UUID.randomUUID(), "Builder", hut.id, nextDeliveryAt = 1)
            val building = CivsSettlementPlans.at(market, CivPosition(12, 64, -12), 0, UUID.randomUUID())
            val plan = CivPlacementPlan(UUID.randomUUID(), base.id, base.worldId, building, cells.map { (p, state) ->
                val a = building.anchor
                CivPlanBlock(CivPosition(a.x + p.x, a.y + p.y, a.z + p.z), "minecraft:air", state)
            })
            val bill = CivsMaterials.required(plan)
            val rows = civsMaterialBatches(plan, atomicPairs = true)
            val order = CivConstruction(plan.id, building.id, 1, rows.size, 0, ConstructionPhase.CONSTRUCTING, Stock(),
                batches = CivConstructionBatches(rows.size, 16, atomicPairs = true), materials = bill, payment = CivConstructionPayment())
            var city = CivsRules.reserveBuild(base.copy(workers = listOf(builder)), base.owner, building, order)
            val supplies = CivsAutoSupplies.demands(city, null, CivsResidentFoods.BREAD_ONLY, supplyObservation(city))
                .filter { it.buildingId == hut.id }.flatMap { it.required.entries }.associate { it.toPair() }
            supplies shouldBe bill
            city = city.copy(workers = listOf(CivsEquipment.collectSupplies(builder, supplies)))
            for ((i, row) in rows.withIndex()) {
                if (city.construction?.phase == ConstructionPhase.CONSTRUCTING) {
                    val worker = city.workers.single()
                    city = CivsRules.deliver(city, city.owner, worker.id, hut.id,
                        worker.completedCycles, worker.nextDeliveryAt, worker.nextDeliveryAt)
                }
                val cost = CivsMaterials.required(plan.copy(blocks = civsBatchBlocks(plan, row)))
                city = CivsRules.payBatch(city, city.owner, order.id, i, cost)
                city = CivsRules.completeBatch(city, city.owner, order.id)
            }
            city.building(building.id)?.phase shouldBe BuildingPhase.ACTIVE
            CivsEquipment.materials(city.workers.single()) shouldBe emptyMap()
        }
    }
})
