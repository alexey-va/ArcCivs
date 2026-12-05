package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Barrel
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack

class CivsPausedSupplyTest : FunSpec({
    test("a paused autonomous market reads stock on demand and resumes production with its cargo intact") {
        serviceScenario { h ->
            val hall = h.city.buildings.first().copy(control = CivPosition(0, 63, 0))
            val depot = h.city.buildings.last().copy(type = BuildingType.WAREHOUSE, control = CivPosition(10, 63, 0))
            val tavern = physicalAutoFixture().buildings.first { it.type == BuildingType.FORESTER }
                .copy(type = BuildingType.TAVERN, schematicId = "test/tavern")
            val scribe = h.city.workers.first().copy(assignment = hall.id, nextDeliveryAt = 1)
            val courier = h.city.workers[1].copy(assignment = depot.id, nextDeliveryAt = 1)
            val cargo = CivCargo(CivsLogistics.shipmentId(h.city.id, courier.id, courier.completedCycles, depot.id, hall.id, "BREAD"),
                depot.id, depot.id, hall.id, depot.entrance, "BREAD", 1L, inventoryBacked = true)
            val carrying = CivsEquipment.collectSupplies(courier, mapOf("BREAD" to 1L)).copy(cargo = cargo)
            val city = CivsRules.validate(h.city.copy(buildings = listOf(hall, depot, tavern), workers = listOf(scribe, carrying),
                stock = Stock(), inventory = CivInventory(CivStorageMode.PHYSICAL), autonomy = CivAutonomy(paused = true)))
            for (x in -1..1) for (z in -1..0) h.world.loadChunk(x, z)
            fun barrel(building: CivBuilding): Inventory {
                val p = requireNotNull(building.control)
                return (h.world.getBlockAt(p.x, p.y, p.z).also { it.type = Material.BARREL }.state as Barrel).inventory
            }
            barrel(hall)
            val marketStock = barrel(depot).also { it.setItem(0, ItemStack(Material.BREAD, 16)) }
            val pantry = barrel(tavern).also { it.setItem(0, ItemStack(Material.BREAD, 16)) }
            val visitor = h.paper.addPlayer("MarketVisitor").also {
                it.addAttachment(h.plugin, "arccivs.use", true)
                it.teleport(Location(h.world, 10.5, 65.0, .5))
                it.inventory.setItem(0, ItemStack(Material.EMERALD))
            }
            every { h.store.load() } returns CompletableFuture.completedFuture(listOf(city))
            every { h.store.save(any()) } answers { CompletableFuture.completedFuture(firstArg()) }
            every { h.store.saveInventoryTransaction(any()) } answers { CompletableFuture.completedFuture(firstArg()) }
            every { h.store.completeInventoryTransaction(any()) } answers { CompletableFuture.completedFuture(firstArg<CivInventoryTransaction>().after) }
            every { h.store.deleteInventoryTransaction(any()) } returns CompletableFuture.completedFuture(true)
            every { h.blueprints.interiorControls(any()) } answers {
                val building = firstArg<CivBuilding>()
                CompletableFuture.completedFuture(listOf(CivControlCandidate(requireNotNull(building.control), building.entrance, true)))
            }
            h.start()
            fun supplyState() = (h.service.debugState("supply", city.id, null)["entries"] as List<*>).singleOrNull() as? Map<*, *>
            fun capturedAt() = (supplyState()?.get("capture") as? Map<*, *>)?.get("ageMillis")?.let { h.time - (it as Long) }
            fun idlePulses() = repeat(10) {
                h.time += 5_000L
                h.service.requestSupplyEvidence(city.id)
                h.tick()
            }
            idlePulses()
            supplyState() shouldBe null
            h.service.courierPlan(city, carrying)?.cargo shouldBe cargo
            h.service.productionOrder(city, scribe) shouldBe null

            fun refreshMarket(): CivTradeView {
                h.service.tradeView(visitor, city.id)
                h.time += 250L
                h.paper.performTicks(30)
                return h.service.tradeView(visitor, city.id).also { it.refreshing shouldBe false }
            }
            val offer = CivTradeOffer("BREAD", CivTradeDirection.BUY, 8)
            h.service.tradeView(visitor, city.id).refreshing shouldBe true
            (offer in refreshMarket().offers) shouldBe true
            val marketCapture = requireNotNull(capturedAt())
            idlePulses()
            capturedAt() shouldBe marketCapture
            h.service.productionOrder(city, scribe) shouldBe null

            // Depleting the tavern changes the quoted city surplus while the buyer and market slots stay sealed.
            (offer in refreshMarket().offers) shouldBe true
            val stale = h.service.trade(visitor, city.id, offer)
            val admin = h.paper.addPlayer("PantryAdministrator").also { it.addAttachment(h.plugin, "arccivs.admin", true) }
            val eventPantry = mockk<Inventory> {
                every { holder } returns pantry.holder
                every { getHolder(false) } returns pantry.holder
                every { location } returns pantry.location
                every { size } returns pantry.size
            }
            val view = mockk<InventoryView>(relaxed = true) {
                every { topInventory } returns eventPantry
                every { player } returns admin
            }
            fun moveLoaves(from: Inventory, to: Inventory, action: InventoryAction) {
                val loaves = requireNotNull(from.getItem(0))
                h.paper.callEvent(InventoryClickEvent(view, InventoryType.SlotType.CONTAINER, 0, ClickType.LEFT, action)).isCancelled shouldBe false
                from.setItem(0, null)
                to.setItem(0, loaves)
            }
            moveLoaves(pantry, admin.inventory, InventoryAction.PICKUP_ALL)
            CivsDiagnostics.rejection(shouldThrow<CompletionException> { h.await(stale) })?.reason shouldBe "trade-offer-changed"
            (offer in refreshMarket().offers) shouldBe false
            visitor.inventory.getItem(0) shouldBe ItemStack(Material.EMERALD)
            marketStock.getItem(0) shouldBe ItemStack(Material.BREAD, 16)
            moveLoaves(admin.inventory, pantry, InventoryAction.PLACE_ALL)
            admin.disconnect()
            (offer in refreshMarket().offers) shouldBe true
            h.await(h.service.trade(visitor, city.id, offer))
            fun Inventory.count(type: Material) = storageContents.filterNotNull().filter { it.type == type }.sumOf { it.amount }
            visitor.inventory.count(Material.BREAD) shouldBe 8
            visitor.inventory.count(Material.EMERALD) shouldBe 0
            marketStock.count(Material.BREAD) shouldBe 8
            marketStock.count(Material.EMERALD) shouldBe 1

            h.await(h.service.setAutonomousPaused(h.player, city.id, false))
            fun scribeOrder() = h.service.productionOrder(h.service.settlements().single(), scribe)
            for (tick in 1..120) {
                if (scribeOrder() != null) break
                h.time += 50L
                h.paper.performTicks(1)
            }
            check(scribeOrder()?.material == "BOOK") { "Resumed scribe has no order: ${supplyState()}, ${h.service.settlements().single().workers}" }
            (requireNotNull(capturedAt()) > marketCapture) shouldBe true
            h.await(h.service.setAutonomousPaused(h.player, city.id, true))
            val lastCapture = capturedAt()
            idlePulses()
            capturedAt() shouldBe lastCapture
            h.service.settlements().single().workers.single { it.id == courier.id }.cargo shouldBe cargo
        }
    }
})
