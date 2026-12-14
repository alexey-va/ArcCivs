package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.block.Barrel
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.block.Chest
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.inventory.InventoryPickupItemEvent
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.util.UUID

class CivsSupplyCaptureTest : FunSpec({
    test("captured and omitted workplaces use the same material minima and incoming counts") {
        supplyCaptureScenario { h ->
            val producer = h.producer
            val other = producer.copy(id = UUID(0, 248), type = BuildingType.FARM)
            val city = h.city.copy(buildings = h.city.buildings + other,
                workers = h.city.workers + CivWorker(UUID(0, 249), "Farmer", other.id))
            val reserves = mapOf(producer.id to mapOf("IRON_PICKAXE" to 3L, "DIRT" to 12L),
                other.id to mapOf("BONE_MEAL" to 23L))
            val key = h.capture().stores.getValue(producer.id).key
            val holder = CivSupplyCapturedContainer("BARREL", listOf(CivSupplyCapturedSlot("DIRT", 7, true, 64)))
            var reads = 0
            val capture = CivsSupplyCapture(city, mapOf(producer.id to key),
                { _, _, _ -> reads++; holder }, { k, _ -> k })
            val plan = CivsSupplyPlanning(city, capture, emptyMap(), { null }, { false }, workReserves = reserves)
            var ready: CivSupplySnapshot? = null
            repeat(10) { if (ready == null) ready = plan.step() }
            val snapshot = requireNotNull(ready)
            val planned = snapshot.stores.getValue(producer.id)
            val observed = requireNotNull(capture.result).stores.getValue(producer.id)
            reads shouldBe key.positions.size
            planned.stock shouldBe mapOf("DIRT" to 7L)
            planned.desiredStock["IRON_PICKAXE"] shouldBe 3L
            snapshot.requests shouldBe CivsLogistics.requests(city, reserves) { snapshot.stores[it]?.stock.orEmpty() }
            snapshot.requests.single { it.buildingId == other.id && it.material == "BONE_MEAL" }.needed shouldBe 23L
            capture.step() shouldBe true
            planned.stock shouldBe observed.stock
            reads shouldBe key.positions.size
        }
    }

    test("quarry review follows its real crew and complete supply generation without revisiting containers") {
        supplyCaptureScenario { h ->
            val outside = CivPosition(3, 64, 0)
            val miner = CivsEquipment.replace(h.city.workers.single(), MutableList<CivResidentItem?>(CivsEquipment.SLOTS) { null }
                .also { it[4] = CivResidentItem("IRON_PICKAXE", 1) })
            val city = h.city.copy(workers = listOf(miner), autonomy = CivAutonomy(),
                inventory = CivInventory(CivStorageMode.PHYSICAL, containers = listOf(outside)),
                buildings = h.city.buildings.map {
                    if (it.type != BuildingType.TOWN_HALL) it else it.copy(phase = BuildingPhase.ACTIVE,
                        anchor = CivPosition(0, 64, 0), bounds = CivBox(CivPosition(0, 64, 0), CivPosition(0, 66, 2)))
                })
            h.city = city
            h.storage.foodCanModify = { _, _ -> true }
            h.storage.replaceCities(listOf(city))
            val stock = h.nodes.getValue(outside).contents
            repeat(3) { stock[it] = ItemStack(Material.COBBLESTONE, 62) }
            val plugin = h.paper.createSimplePlugin("QuarryReview")
            ru.arc.core.LifecycleTaskScope(ru.arc.core.BukkitTaskScheduler(plugin)).use { tasks ->
                lateinit var supply: CivsSupplyDispatcher
                var accepted = 0
                supply = CivsSupplyDispatcher(tasks, null, { id, retained ->
                    val planner = CivsSupplyPlanning(city, h.storage.startSupplyCapture(city), retained, { null }, { false })
                    val step: () -> CivSupplySnapshot? = {
                        planner.step()?.let {
                            if (!supply.productionReviewDue(id, h.now)) it
                            else it.copy(productionSurvey = CivsProductionOrders.survey(city, it, h.now))
                        }
                    }
                    step
                }, { snapshot, _ ->
                    val observation = snapshot.inputKey as CivSupplyObservation
                    observation.inputs == civSupplyInputs(city) && h.storage.supplyCaptureCurrent(city, observation.capture)
                }, java.util.concurrent.Executor(Runnable::run), { h.now }, onSupplyAccepted = { accepted++ })
                supply.use {
                    fun review() {
                        val before = accepted
                        supply.request(city.id)
                        repeat(30) {
                            h.paper.performTicks(1)
                            supply.pulse()
                            h.now += 50
                            if (accepted > before) return
                        }
                        error("Timed out waiting for the accepted supply pass")
                    }
                    fun explanation(current: Settlement = city, crew: List<CivWorker> = city.workers): CivsQuarryStock? {
                        val reads = h.reads
                        val result = supply.quarryStock(current, crew, h.storage::supplyReviewUnchanged)
                        h.reads shouldBe reads
                        return result
                    }
                    review()
                    val original = CivsQuarryStock(186L, 64L)
                    explanation() shouldBe original
                    explanation(crew = listOf(miner.copy(id = UUID.randomUUID()))) shouldBe null
                    explanation(crew = listOf(miner.copy(assignment = h.warehouse.id))) shouldBe null
                    explanation(crew = listOf(miner.copy(completedCycles = 1))) shouldBe null
                    val inventory = requireNotNull(city.inventory)
                    val added = mapOf("STONE" to 3L)
                    explanation(city.copy(inventory = inventory.copy(materials = added))) shouldBe null
                    explanation(city.copy(inventory = inventory.copy(buildingMaterials = mapOf(h.warehouse.id.toString() to added)))) shouldBe null
                    h.now += 10_000
                    review() // A logistics-only pass must not erase the still relevant production decision.
                    explanation() shouldBe original
                    supply.release(city.id, miner.id)
                    explanation() shouldBe null
                    h.now += CivsProductionOrders.REVIEW_MILLIS
                    review()
                    explanation() shouldBe original
                    stock.fill(null)
                    h.storage.supplyPickup(h.pickup(outside))
                    explanation() shouldBe null
                    h.now += CivsProductionOrders.REVIEW_MILLIS
                    review()
                    explanation() shouldBe null
                    (supply.productionOrder(city.id, miner) != null) shouldBe true
                }
            }
        }
    }

    test("quiet cities reconcile silent edits at thirty seconds and repeated native events wake only their city") {
        supplyCaptureScenario { h ->
            val neighbor = h.city.copy(id = UUID.randomUUID())
            val towns = listOf(h.city, neighbor).associateBy(Settlement::id)
            val unhealthy = hashSetOf<UUID>()
            val receipts = hashSetOf<UUID>()
            val records = CivsCityRecords({ towns }, emptySet(), unhealthy, { false }, { false }, { null }, { 0L }, { 0 })
            val admissions = mutableListOf<UUID>()
            val requests = mutableListOf<UUID>()
            val authority = mockk<CivsService> {
                every { now() } answers { h.now }
                every { settlementActive(any()) } answers { admissions += firstArg<Settlement>().id; true }
            }
            val dispatcher = mockk<CivsSupplyDispatcher>(relaxUnitFun = true) {
                every { cityIds() } returns towns.keys
                every { provisionStaffing(any<Settlement>()) } returns mapOf(h.warehouse.id to 2)
                every { logisticsPending(any()) } returns false
                every { productionReviewDue(any(), any()) } returns false
                every { request(any()) } answers {
                    val id = firstArg<UUID>()
                    requests += id
                    if (id == h.city.id) h.capture()
                    true
                }
            }
            val journal = mockk<CivsInventoryJournal> { every { pending(any()) } answers { firstArg<UUID>() in receipts } }
            val cargo = CivsCargoRequests(authority, records, { error("no resident supply operation") }, mockk(), mockk(),
                CivsResidentFoods.BREAD_ONLY, mockk(), h.storage, mockk(), dispatcher, mockk(), journal)
            h.storage.onSupplyChanged = cargo::inputsChanged
            h.storage.onSupplyNeeded = cargo::evidenceNeeded
            cargo.pulseSupply()
            val holders = h.reads
            holders shouldBe 4
            requests shouldBe towns.keys.toList()
            repeat(119) { h.now += 250; cargo.pulseSupply() }
            h.reads shouldBe holders
            admissions.size shouldBe 12  // Two cities at 0, 5, 10, 15, 20 and 25 seconds.

            val point = requireNotNull(h.warehouse.control)
            val slots = h.nodes.getValue(point).contents
            slots[0] = ItemStack(Material.BREAD, 7)
            h.now += 250
            cargo.pulseSupply()
            h.reads shouldBe holders * 2
            h.storage.planningBuildingStock(h.city, h.warehouse.id)?.get("BREAD") shouldBe 7L

            requests.clear()
            cargo.provisionStaffing(h.city) shouldBe mapOf(h.warehouse.id to 2)
            slots[0] = ItemStack(Material.BREAD, 3)
            repeat(8) { h.storage.supplyPickup(h.pickup(point)) }
            cargo.provisionStaffing(h.city) shouldBe emptyMap()
            cargo.provisionStaffing(neighbor) shouldBe mapOf(h.warehouse.id to 2)
            requests shouldBe emptyList()
            cargo.pulseSupply()
            requests shouldBe listOf(h.city.id)
            h.reads shouldBe holders * 2 + 1
            h.storage.planningBuildingStock(h.city, h.warehouse.id)?.get("BREAD") shouldBe 3L

            requests.clear()
            h.now += 5_000
            repeat(4) { h.storage.planningBuildingStock(h.city, h.warehouse.id) shouldBe null }
            cargo.pulseSupply()
            requests shouldBe listOf(h.city.id)
            h.storage.planningBuildingStock(h.city, h.warehouse.id)?.get("BREAD") shouldBe 3L

            unhealthy += h.city.id
            receipts += h.city.id
            cargo.inputsChanged(h.city.id)
            cargo.pulseSupply()
            verify(exactly = 0) { dispatcher.remove(h.city.id) }
            receipts.clear()
            cargo.inputsChanged(h.city.id)
            cargo.pulseSupply()
            verify(exactly = 1) { dispatcher.remove(h.city.id) }
        }
    }

    test("stable city revisions and contents events reuse layout while a holder change projects only its store") {
        supplyCaptureScenario { h ->
            val index = CivsContainerIndex(h.server) { h.nodes.values.map { it.state }.toTypedArray() }
            val projected = mutableListOf<Set<UUID>>()
            val captures = CivsSupplyCaptures(index, { _, buildings, indexed ->
                projected += buildings.mapTo(hashSetOf(), CivBuilding::id)
                buildings.associate { building ->
                    building.id to indexed.filterKeys { point ->
                        point == building.control || building.phase == BuildingPhase.ACTIVE &&
                            building.bounds.contains(point.x, point.y, point.z)
                    }
                }
            }, { _, _, type -> CivSupplyCapturedContainer(requireNotNull(type), emptyList()) }, { _, _, _ -> true }, { h.now })
            fun capture(): CivSupplyCaptureResult {
                val cursor = captures.start(h.city)
                while (!cursor.step()) Unit
                return requireNotNull(cursor.result)
            }

            val buildings = h.city.buildings.mapTo(hashSetOf(), CivBuilding::id)
            captures.planningPositions(h.city, h.city.buildings) shouldBe null
            val initial = capture()
            val producerStock = requireNotNull(captures.planningBuildingStock(h.city, h.producer.id))
            h.city = h.city.copy(buildings = h.city.buildings.map {
                if (it.id == h.producer.id) it.copy(production = "STONE") else it
            })
            captures.planningBuildingStock(h.city, h.producer.id) shouldBe producerStock
            repeat(4) { n ->
                h.city = h.city.copy(revision = h.city.revision + 1, stock = Stock(food = n.toLong()),
                    workers = h.city.workers.map { it.copy(hunger = n) })
                captures.update(h.city)
                captures.current(h.city, initial, null) shouldBe true
                val positions = requireNotNull(captures.planningPositions(h.city, h.city.buildings, index.positions(h.city)))
                initial.stores.forEach { (id, store) -> (positions[id] === store.key.positions) shouldBe true }
            }
            val barrel = requireNotNull(h.warehouse.control)
            captures.changed(h.city.worldId, barrel)
            captures.current(h.city, initial, setOf(h.warehouse.id)) shouldBe false
            capture()
            index.load(h.chunk)
            captures.chunkChanged(h.city.worldId, h.chunk.x, h.chunk.z)
            val beforeRemoval = capture()
            projected shouldBe listOf(buildings)

            val chest = CivPosition(2, 64, 0)
            val block = h.nodes.getValue(chest).block
            index.removed(block)
            captures.changed(h.city.worldId, chest)
            val withoutChest = capture()
            withoutChest.stores.getValue(h.warehouse.id).key.positions shouldBe mapOf(barrel to "BARREL")
            (withoutChest.stores.getValue(h.producer.id).key === beforeRemoval.stores.getValue(h.producer.id).key) shouldBe true
            index.changed(block)
            captures.changed(h.city.worldId, chest)
            capture().stores.getValue(h.warehouse.id).key.positions shouldBe mapOf(barrel to "BARREL", chest to "CHEST")
            projected shouldBe listOf(buildings, setOf(h.warehouse.id), setOf(h.warehouse.id))
        }
    }

    test("reused holder observations aggregate without revisiting detached slots") {
        supplyCaptureScenario { h ->
            val key = h.capture().stores.getValue(h.warehouse.id).key
            val values = listOf(CivSupplyCapturedSlot("BREAD", 3, true, 64),
                CivSupplyCapturedSlot("BREAD", 4, false, 64), CivSupplyCapturedSlot(null, 0, false, 0),
                CivSupplyCapturedSlot("BREAD", 64, true, 64))
            var slotReads = 0
            val slots = object : AbstractList<CivSupplyCapturedSlot>() {
                override val size = values.size
                override fun get(index: Int): CivSupplyCapturedSlot {
                    slotReads++
                    return values[index]
                }
            }
            val open = CivSupplyCapturedContainer("BARREL", slots)
            val closed = open.copy(acceptsInsert = false)
            val before = slotReads
            for (holder in listOf(open, closed, open)) {
                val capture = CivsSupplyCapture(h.city, mapOf(key.buildingId to key),
                    { _, position, _ -> holder.takeIf { position == h.warehouse.control } }, { original, _ -> original })
                while (!capture.step()) Unit
                val result = requireNotNull(capture.result)
                result.plainStock shouldBe mapOf("BREAD" to 67L)
                val store = result.stores.getValue(key.buildingId)
                store.stock shouldBe result.plainStock
                store.capacity shouldBe if (holder.acceptsInsert) CivSupplyCapacity(1, mapOf("BREAD" to 61L))
                    else CivSupplyCapacity(0, emptyMap())
                store.unavailable shouldBe 1
            }
            slotReads shouldBe before
        }
    }

    test("a clean capture reuses each holder and an inventory event rereads only its dirty holder") {
        supplyCaptureScenario { h ->
            val barrel = requireNotNull(h.warehouse.control)
            val chest = CivPosition(2, 64, 0)
            h.nodes.getValue(barrel).contents[0] = ItemStack(Material.BREAD, 4)
            h.nodes.getValue(chest).contents[0] = ItemStack(Material.OAK_LOG, 8)
            val first = h.capture()
            val frame = h.storage.settlementSupplyRead(h.city)
            val producer = requireNotNull(frame.store(h.producer.id, h.now))
            java.util.concurrent.CompletableFuture.supplyAsync {
                frame.store(h.warehouse.id, h.now)?.contents?.get(chest)?.stock
            }.join() shouldBe mapOf("OAK_LOG" to 8L)
            h.reads shouldBe 4
            h.capture().stores.getValue(h.warehouse.id).stock shouldBe mapOf("BREAD" to 4L, "OAK_LOG" to 8L)
            h.reads shouldBe 4

            // Native inventory events run before the actual transfer has completed.
            h.storage.supplyPickup(h.pickup(barrel))
            h.reads shouldBe 4
            h.storage.planningBuildingStock(h.city, h.warehouse.id) shouldBe null
            frame.store(h.warehouse.id, h.now) shouldBe null
            frame.store(h.producer.id, h.now)?.store shouldBe producer.store
            h.storage.planningContainer(h.city, h.warehouse.id, barrel) shouldBe null
            h.storage.planningContainer(h.city, h.warehouse.id, chest)?.slots?.first()?.amount shouldBe 8
            h.storage.planningBuildingStock(h.city, h.producer.id) shouldBe emptyMap()
            h.nodes.getValue(barrel).contents[0] = ItemStack(Material.BREAD, 3)
            h.storage.supplyCaptureCurrent(h.city, first, setOf(h.warehouse.id)) shouldBe false
            h.storage.supplyCaptureCurrent(h.city, first, setOf(h.producer.id)) shouldBe true
            h.capture().stores.getValue(h.warehouse.id).stock shouldBe mapOf("BREAD" to 3L, "OAK_LOG" to 8L)
            h.reads shouldBe 5
            h.nodes.getValue(chest).reads shouldBe 1
            h.storage.planningBuildingStock(h.city, h.warehouse.id) shouldBe mapOf("BREAD" to 3L, "OAK_LOG" to 8L)
            (h.storage.settlementSupplyRead(h.city) === frame) shouldBe true
            frame.store(h.warehouse.id, h.now)?.store?.stock shouldBe mapOf("BREAD" to 3L, "OAK_LOG" to 8L)
            frame.store(h.warehouse.id, h.now + 5_000) shouldBe null
            h.reads shouldBe 5
        }
    }

    test("captured producer output room reserves two slots in each native holder") {
        supplyCaptureScenario { h ->
            h.city = h.city.copy(buildings = h.city.buildings.map {
                if (it.id == h.warehouse.id) it.copy(type = BuildingType.QUARRY) else it
            })
            val first = h.nodes.getValue(requireNotNull(h.warehouse.control))
            val second = h.nodes.getValue(CivPosition(2, 64, 0))
            repeat(26) { first.contents[it] = ItemStack(Material.STONE, 64) }
            repeat(24) { second.contents[it] = ItemStack(Material.STONE, 64) }
            val capacity = h.capture().stores.getValue(h.warehouse.id).capacity
            capacity.emptySlots shouldBe 4
            capacity.outputEmptySlots shouldBe 1
        }
    }

    test("Auto captures actual slots separately for the producer and warehouse without counting an outside chest half") {
        supplyCaptureScenario { h ->
            h.city = h.city.copy(inventory = null, autonomy = CivAutonomy())
            h.storage.foodCanModify = { _, _ -> true }
            val first = h.capture()
            val producer = first.stores.getValue(h.producer.id)
            producer.containers shouldBe 1
            producer.slots shouldBe 27
            producer.capacity.emptySlots shouldBe 27
            first.stores.getValue(h.warehouse.id).slots shouldBe 54
            h.city = h.city.copy(autonomy = h.city.autonomy!!.copy(storage = CivsAutonomousStorage.stores(first)))
            h.storage.rememberAutonomousCapacity(h.city, first)
            h.storage.autonomousCapacityCurrent(h.city, h.producer.id) shouldBe true
            h.nodes.getValue(CivPosition(3, 64, 0)).reads shouldBe 0
            val local = h.nodes.getValue(h.producer.control!!)
            local.contents.indices.forEach { local.contents[it] = ItemStack(Material.COBBLESTONE, 64) }
            h.storage.supplyPickup(h.pickup(h.producer.control!!))
            h.storage.autonomousCapacityCurrent(h.city, h.producer.id) shouldBe false
            // A save finishing after this inventory event must not republish its old positive capacity as current.
            h.storage.rememberAutonomousCapacity(h.city, first)
            h.storage.autonomousCapacityCurrent(h.city, h.producer.id) shouldBe false
            val full = h.capture()
            full.stores.getValue(h.producer.id).capacity.emptySlots shouldBe 0
            full.stores.getValue(h.warehouse.id).capacity.emptySlots shouldBe 54
            h.city = h.city.copy(autonomy = h.city.autonomy!!.copy(storage = CivsAutonomousStorage.stores(full)))
            h.storage.rememberAutonomousCapacity(h.city, full)
            h.storage.autonomousCapacityCurrent(h.city, h.producer.id) shouldBe true
            h.storage.supplyCaptureCurrent(h.city, first, setOf(h.producer.id)) shouldBe false
            h.storage.supplyCaptureCurrent(h.city, full) shouldBe true
            h.storage.foodCanModify = { _, position -> position != h.producer.control }
            val denied = h.capture().stores.getValue(h.producer.id)
            denied.slots shouldBe 0
            denied.unavailable shouldBe 1
            denied.capacity.emptySlots shouldBe 0
        }
    }

    test("one step reads one chest half and capacity shares empty slots while excluding custom items") {
        supplyCaptureScenario { h ->
            val barrel = h.nodes.getValue(h.warehouse.control!!)
            barrel.contents[0] = ItemStack(Material.OAK_LOG, 60)
            barrel.contents[1] = ItemStack(Material.EGG, 14)
            barrel.contents[2] = ItemStack(Material.COAL, 63).also { item ->
                item.itemMeta = item.itemMeta.also { it.displayName(Component.text("Named coal")) }
            }
            val chest = h.nodes.getValue(CivPosition(2, 64, 0))
            chest.contents[0] = ItemStack(Material.OAK_LOG, 64)
            h.nodes.getValue(CivPosition(3, 64, 0)).contents[0] = ItemStack(Material.COAL, 64)
            val cursor = h.storage.startSupplyCapture(h.city)
            h.reads shouldBe 0
            cursor.result shouldBe null
            var completed = false
            for (step in 1..8) {
                val before = h.reads
                completed = cursor.step()
                h.reads shouldBe before + 1
                if (completed) break
                cursor.result shouldBe null
            }
            completed shouldBe true
            h.reads shouldBe 4 // Hall control, warehouse barrel + one chest half, producer control.
            h.nodes.getValue(CivPosition(3, 64, 0)).reads shouldBe 0
            verify(exactly = 0) { (chest.state as Chest).inventory }
            val result = requireNotNull(cursor.result)
            val captured = result.stores.getValue(h.warehouse.id)
            captured.stock shouldBe mapOf("OAK_LOG" to 124L, "EGG" to 14L)
            captured.capacity shouldBe CivSupplyCapacity(50, mapOf("OAK_LOG" to 4L, "EGG" to 2L))
            h.storage.supplyCaptureCurrent(h.city, result) shouldBe true
            barrel.contents[0]!!.amount = 1
            captured.stock["OAK_LOG"] shouldBe 124L
        }
    }

    test("surplus alone requires coverage beyond known holders without rejecting ordinary local courier evidence") {
        supplyCaptureScenario { h ->
            val complete = h.capture()
            complete.complete shouldBe true
            h.storage.supplyCaptureCurrent(h.city, complete, requireComplete = true) shouldBe true
            h.city = h.city.copy(buildings = h.city.buildings.map {
                if (it.id == h.warehouse.id) it.copy(bounds = CivBox(it.bounds.min, it.bounds.max.copy(x = 32))) else it
            })
            val partial = h.capture()
            partial.stores.values.all { it.unavailable == 0 } shouldBe true
            partial.complete shouldBe false // The known loaded holders alone cannot prove the rest of the building empty.
            h.storage.supplyCaptureCurrent(h.city, partial) shouldBe true
            h.storage.supplyCaptureCurrent(h.city, partial, requireComplete = true) shouldBe false
        }
    }

    test("a registered outside chest is included once and its events invalidate only the city-wide stock proof") {
        supplyCaptureScenario { h ->
            val registered = CivPosition(3, 64, 0)
            h.city = h.city.copy(inventory = requireNotNull(h.city.inventory).copy(containers = listOf(registered)))
            h.nodes.getValue(registered).contents[0] = ItemStack(Material.OAK_LOG, 64)
            val first = h.capture()
            first.complete shouldBe true
            first.plainStock shouldBe mapOf("OAK_LOG" to 64L)
            h.nodes.getValue(registered).reads shouldBe 1
            h.storage.supplyCaptureCurrent(h.city, first, requireComplete = true) shouldBe true
            h.storage.supplyPickup(h.pickup(registered))
            h.storage.supplyCaptureCurrent(h.city, first) shouldBe true
            h.storage.supplyCaptureCurrent(h.city, first, requireComplete = true) shouldBe false
            val next = h.capture()
            h.storage.supplyCaptureCurrent(h.city, next, requireComplete = true) shouldBe true
        }
    }

    test("an event between native reads rejects only the changed building in the completed capture") {
        supplyCaptureScenario { h ->
            val cursor = h.storage.startSupplyCapture(h.city)
            cursor.step() shouldBe false
            h.storage.supplyPickup(h.pickup(h.warehouse.control!!))
            while (!cursor.step()) Unit
            val result = requireNotNull(cursor.result)
            h.storage.supplyCaptureCurrent(h.city, result) shouldBe false
            h.storage.supplyCaptureCurrent(h.city, result, setOf(h.warehouse.id)) shouldBe false
            h.storage.supplyCaptureCurrent(h.city, result, setOf(h.producer.id)) shouldBe true
            h.storage.supplyCaptureCurrent(h.city, h.capture()) shouldBe true
        }
    }

    test("periodic bounded recapture detects another plugin's native write without an event") {
        supplyCaptureScenario { h ->
            val first = h.capture()
            val revision = h.storage.supplyRevision(h.city.id)
            h.nodes.getValue(h.warehouse.control!!).contents[0] = ItemStack(Material.BREAD, 9)
            h.now += 4_000
            val retained = h.capture()
            retained.startedAtMillis shouldBe first.startedAtMillis
            retained.stores.getValue(h.warehouse.id).stock shouldBe emptyMap()
            h.storage.supplyCaptureCurrent(h.city, first) shouldBe true
            h.reads shouldBe 4
            h.now += 1_000
            h.storage.planningBuildingStock(h.city, h.warehouse.id) shouldBe null
            h.storage.supplyCaptureCurrent(h.city, retained) shouldBe false
            val next = h.capture()
            h.reads shouldBe 8
            (h.storage.supplyRevision(h.city.id) > revision) shouldBe true
            next.stores.getValue(h.warehouse.id).stock shouldBe mapOf("BREAD" to 9L)
            h.storage.supplyCaptureCurrent(h.city, first, setOf(h.warehouse.id)) shouldBe false
            next.stores.getValue(h.producer.id).key shouldBe first.stores.getValue(h.producer.id).key
            h.storage.supplyCaptureCurrent(h.city, first, setOf(h.producer.id)) shouldBe true
            h.storage.supplyCaptureCurrent(h.city, next) shouldBe true
        }
    }

    test("ordinary acceptance does not inherit the age of an unrelated holder") {
        supplyCaptureScenario { h ->
            val first = h.capture()
            h.now += 4_000
            h.storage.invalidateSupplyPositions(h.city.worldId, listOf(requireNotNull(h.producer.control)))
            val mixed = h.capture()
            mixed.startedAtMillis shouldBe first.startedAtMillis
            h.reads shouldBe 5
            h.now += 1_000
            h.storage.supplyCaptureCurrent(h.city, mixed, setOf(h.producer.id)) shouldBe true
            h.storage.supplyCaptureCurrent(h.city, mixed, setOf(h.warehouse.id)) shouldBe false
            h.storage.supplyCaptureCurrent(h.city, mixed, setOf(h.producer.id), requireComplete = true) shouldBe false
        }
    }

    test("an unloaded chunk removes holder and stock observations until budgeted capture after reload") {
        supplyCaptureScenario { h ->
            val barrel = requireNotNull(h.warehouse.control)
            h.nodes.getValue(barrel).contents[0] = ItemStack(Material.BREAD, 2)
            val first = h.capture()
            h.storage.indexChunkUnload(mockk<ChunkUnloadEvent> { every { chunk } returns h.chunk })
            h.loaded = false
            h.storage.planningContainer(h.city, h.warehouse.id, barrel) shouldBe null
            h.storage.planningBuildingStock(h.city, h.warehouse.id) shouldBe null
            h.storage.supplyCaptureCurrent(h.city, first) shouldBe false
            h.capture()
            h.reads shouldBe 4
            h.loaded = true
            h.storage.indexChunkLoad(mockk<ChunkLoadEvent> { every { chunk } returns h.chunk })
            h.storage.planningContainer(h.city, h.warehouse.id, barrel) shouldBe null
            h.capture()
            h.storage.planningBuildingStock(h.city, h.warehouse.id) shouldBe mapOf("BREAD" to 2L)
            h.reads shouldBe 8
        }
    }

    test("an unfinished Auto control is observed only as a permitted physical holder") {
        supplyCaptureScenario { h ->
            h.city = h.city.copy(inventory = null, autonomy = CivAutonomy())
            h.storage.foodCanModify = { _, _ -> true }
            val hall = h.city.buildings.first()
            val barrel = requireNotNull(hall.control)
            h.nodes.getValue(barrel).contents[0] = ItemStack(Material.BREAD, 6)
            val first = h.capture()
            first.stores.keys.contains(hall.id) shouldBe false
            first.plainStock shouldBe emptyMap()
            h.storage.planningContainer(h.city, hall.id, barrel)?.slots?.first()?.amount shouldBe 6
            val revision = h.storage.supplyRevision(h.city.id)
            h.storage.invalidateSupplyPositions(h.city.worldId, listOf(barrel))
            (h.storage.supplyRevision(h.city.id) > revision) shouldBe true
            h.storage.planningContainer(h.city, hall.id, barrel) shouldBe null
            h.storage.foodCanModify = { _, position -> position != barrel }
            h.capture().plainStock shouldBe emptyMap()
            h.storage.planningContainer(h.city, hall.id, barrel) shouldBe null
            h.reads shouldBe 4
        }
    }

    test("one shared holder is captured once and dirties both owning store aggregates") {
        supplyCaptureScenario { h ->
            val chest = CivPosition(2, 64, 0)
            h.city = h.city.copy(buildings = h.city.buildings.map {
                if (it.id == h.producer.id) it.copy(bounds = CivBox(it.bounds.min.copy(x = chest.x), it.bounds.max)) else it
            })
            h.nodes.getValue(chest).contents[0] = ItemStack(Material.BREAD, 5)
            val first = h.capture()
            first.plainStock shouldBe mapOf("BREAD" to 5L)
            first.stores.getValue(h.warehouse.id).stock shouldBe first.stores.getValue(h.producer.id).stock
            h.reads shouldBe 5
            h.nodes.getValue(chest).reads shouldBe 1
            h.storage.invalidateSupplyPositions(h.city.worldId, listOf(chest))
            h.storage.planningBuildingStock(h.city, h.warehouse.id) shouldBe null
            h.storage.planningBuildingStock(h.city, h.producer.id) shouldBe null
            h.nodes.getValue(chest).contents[0] = ItemStack(Material.BREAD, 4)
            val current = h.capture()
            current.plainStock shouldBe mapOf("BREAD" to 4L)
            current.stores.getValue(h.producer.id).stock shouldBe mapOf("BREAD" to 4L)
            h.reads shouldBe 6
            h.nodes.getValue(chest).reads shouldBe 2
        }
    }

    test("virtual room is shared by all materials and unrelated city or worker metadata preserves keys") {
        supplyCaptureScenario { h ->
            h.city = h.city.copy(inventory = requireNotNull(h.city.inventory).copy(mode = CivStorageMode.VIRTUAL,
                buildingMaterials = mapOf(h.warehouse.id.toString() to mapOf("OAK_LOG" to 100L, "BREAD" to 200L))))
            val result = h.capture()
            h.reads shouldBe 0
            result.stores.getValue(h.warehouse.id).capacity shouldBe CivSupplyCapacity(0, emptyMap(), 1_428L)
            val revision = h.storage.supplyRevision(h.city.id)
            h.city = h.city.copy(name = "Renamed", revision = h.city.revision + 1,
                workers = h.city.workers.map { it.copy(hunger = 17) })
            h.storage.updateCity(h.city)
            h.storage.supplyRevision(h.city.id) shouldBe revision
            h.storage.supplyCaptureCurrent(h.city, result) shouldBe true
            h.city = h.city.copy(inventory = requireNotNull(h.city.inventory).copy(
                buildingMaterials = mapOf(h.warehouse.id.toString() to mapOf("BREAD" to 250L))))
            h.storage.supplyCaptureCurrent(h.city, result, setOf(h.warehouse.id)) shouldBe false
            h.storage.supplyCaptureCurrent(h.city, result, setOf(h.producer.id)) shouldBe true
            val updated = h.capture()
            updated.stores.getValue(h.warehouse.id).stock shouldBe mapOf("BREAD" to 250L)
            updated.stores.getValue(h.warehouse.id).capacity shouldBe CivSupplyCapacity(0, emptyMap(), 1_478L)
            h.city = h.city.copy(buildings = h.city.buildings.map {
                if (it.id == h.warehouse.id) it.copy(level = 2) else it
            })
            h.storage.supplyCaptureCurrent(h.city, updated, setOf(h.warehouse.id)) shouldBe false
            h.storage.supplyCaptureCurrent(h.city, updated, setOf(h.producer.id)) shouldBe true
            h.reads shouldBe 0
        }
    }

    test("inventory monitor hooks dirty relevant buildings without invalidating another building or unrelated holder") {
        supplyCaptureScenario { h ->
            val inventory = h.nodes.getValue(h.warehouse.control!!).inventory
            val view = mockk<InventoryView> { every { topInventory } returns inventory }
            fun click(action: InventoryAction, slot: Int) = h.storage.supplyClick(mockk<InventoryClickEvent> {
                every { this@mockk.view } returns view
                every { this@mockk.action } returns action
                every { rawSlot } returns slot
            })
            fun drag(vararg slots: Int) = h.storage.supplyDrag(mockk<InventoryDragEvent> {
                every { this@mockk.view } returns view
                every { rawSlots } returns slots.toSet()
            })
            val events = listOf<() -> Unit>(
                { click(InventoryAction.PICKUP_ALL, 0) },
                { click(InventoryAction.MOVE_TO_OTHER_INVENTORY, 28) },
                { click(InventoryAction.COLLECT_TO_CURSOR, 28) },
                { drag(1, 28) },
                { h.storage.supplyMove(InventoryMoveItemEvent(inventory, ItemStack(Material.STONE),
                    h.nodes.getValue(CivPosition(2, 64, 0)).inventory, true)) },
                { h.storage.supplyPickup(h.pickup(h.warehouse.control!!)) },
            )
            events.forEach { event ->
                val before = h.capture()
                val revision = h.storage.supplyRevision(h.city.id)
                event()
                (h.storage.supplyRevision(h.city.id) > revision) shouldBe true
                h.storage.supplyCaptureCurrent(h.city, before, setOf(h.warehouse.id)) shouldBe false
                h.storage.supplyCaptureCurrent(h.city, before, setOf(h.producer.id)) shouldBe true
            }
            val before = h.capture()
            val revision = h.storage.supplyRevision(h.city.id)
            click(InventoryAction.PLACE_ALL, 28)
            click(InventoryAction.NOTHING, 0)
            drag(28, 29)
            h.storage.supplyPickup(h.pickup(CivPosition(3, 64, 0)))
            h.storage.supplyRevision(h.city.id) shouldBe revision
            h.storage.supplyCaptureCurrent(h.city, before) shouldBe true
        }
    }
})

class CivsUpgradeStorageCapacityTest : FunSpec({
    test("an actual upgrade invalidates prior capacity and excludes old chest room while retaining its stock") {
        supplyCaptureScenario { h ->
            val control = h.nodes.getValue(requireNotNull(h.warehouse.control))
            repeat(STORAGE_SLOTS) { control.contents[it] = ItemStack(Material.STONE, 64) }
            val chest = h.nodes.getValue(CivPosition(2, 64, 0))
            chest.contents[0] = ItemStack(Material.OAK_LOG, 60)
            val previous = h.capture()
            previous.stores.getValue(h.warehouse.id).capacity shouldBe CivSupplyCapacity(26, mapOf("OAK_LOG" to 4L))
            val target = h.warehouse.copy(level = 2, phase = BuildingPhase.CONSTRUCTING)
            h.city = h.city.copy(construction = CivConstruction(UUID.randomUUID(), h.warehouse.id, 2, 1, 0,
                ConstructionPhase.CONSTRUCTING, Stock(), plannedBuilding = target))
            h.storage.supplyCaptureCurrent(h.city, previous, setOf(h.warehouse.id)) shouldBe false
            h.storage.supplyCaptureCurrent(h.city, previous, setOf(h.producer.id)) shouldBe true
            val current = h.capture().stores.getValue(h.warehouse.id)
            current.stock shouldBe mapOf("STONE" to (STORAGE_SLOTS * 64L), "OAK_LOG" to 60L)
            current.capacity shouldBe CivSupplyCapacity(0, emptyMap())
            current.slots shouldBe 54
            val during = h.capture()
            h.city = h.city.copy(construction = null)
            h.storage.supplyCaptureCurrent(h.city, during, setOf(h.warehouse.id)) shouldBe false
            h.capture().stores.getValue(h.warehouse.id).capacity shouldBe CivSupplyCapacity(26, mapOf("OAK_LOG" to 4L))
        }
    }
})

private fun supplyCaptureScenario(action: (SupplyCaptureFixture) -> Unit) = failOnUnsupportedMockBukkitOperation {
    MockBukkitTestRuntime.open().use { paper -> SupplyCaptureFixture(paper).use(action) }
}

/** Count the supported native boundary directly; Core supplies actual Bukkit threading and ItemStacks. */
private class SupplyCaptureFixture(val paper: MockBukkitTestRuntime) : AutoCloseable {
    private val worldId = paper.addSimpleWorld("supply-capture").uid
    private val nativeWorld = mockk<World>()
    val nodes = linkedMapOf<CivPosition, SupplyCaptureNode>()
    private val hall = CivBuilding(UUID.randomUUID(), BuildingType.TOWN_HALL, 1, CivPosition(-2, 64, 0), 0,
        "hall", CivBox(CivPosition(-4, 64, 0), CivPosition(0, 66, 2)), CivPosition(0, 64, 2),
        BuildingPhase.SITE, CivPosition(0, 64, 0))
    val warehouse = hall.copy(id = UUID.randomUUID(), type = BuildingType.WAREHOUSE, phase = BuildingPhase.ACTIVE,
        anchor = CivPosition(1, 64, 0), entrance = CivPosition(1, 64, 2), control = CivPosition(1, 64, 0),
        bounds = CivBox(CivPosition(1, 64, 0), CivPosition(2, 66, 2)))
    val producer = warehouse.copy(id = UUID.randomUUID(), type = BuildingType.QUARRY,
        anchor = CivPosition(10, 64, 0), entrance = CivPosition(10, 64, 2), control = CivPosition(10, 64, 0),
        bounds = CivBox(CivPosition(10, 64, 0), CivPosition(12, 66, 2)))
    var city = CivsRules.found(UUID.randomUUID(), UUID.randomUUID(), "Supply", worldId,
        CivPosition(0, 64, 0), 32, "nordic", hall, 1_000).copy(buildings = listOf(hall, warehouse, producer),
        inventory = CivInventory(CivStorageMode.PHYSICAL), workers = listOf(CivWorker(UUID.randomUUID(), "Worker", producer.id)))
    val storage: CivsStorage
    val server: Server
    var now = 1_000L
    var loaded = true
    val chunk: Chunk
    val reads: Int get() = nodes.values.sumOf { it.reads }

    init {
        listOf(0 to Material.BARREL, 1 to Material.BARREL, 2 to Material.CHEST, 3 to Material.CHEST, 10 to Material.BARREL)
            .forEach { (x, type) ->
                val position = CivPosition(x, 64, 0)
                nodes[position] = SupplyCaptureNode(nativeWorld, position, type)
            }
        chunk = mockk<Chunk> {
            every { world } returns nativeWorld
            every { x } returns 0
            every { z } returns 0
        }
        every { nativeWorld.uid } returns worldId
        every { nativeWorld.name } returns "supply-native"
        every { nativeWorld.minHeight } returns -64
        every { nativeWorld.maxHeight } returns 320
        every { nativeWorld.loadedChunks } returns arrayOf(chunk)
        every { nativeWorld.isChunkLoaded(any<Int>(), any<Int>()) } answers { loaded }
        every { nativeWorld.getBlockAt(any<Int>(), any<Int>(), any<Int>()) } answers {
            nodes.getValue(CivPosition(firstArg(), secondArg(), thirdArg())).block
        }
        server = mockk<Server> {
            every { pluginManager } returns mockk(relaxed = true)
            every { getWorld(worldId) } returns nativeWorld
        }
        val plugin = mockk<Plugin> { every { this@mockk.server } returns this@SupplyCaptureFixture.server }
        storage = CivsStorage(plugin, supplyClock = { now }) { nodes.values.map { it.state }.toTypedArray() }
    }

    fun capture(): CivSupplyCaptureResult {
        val cursor = storage.startSupplyCapture(city)
        for (step in 1..16) if (cursor.step()) return requireNotNull(cursor.result)
        error("Supply capture did not finish within its fixture's container bound")
    }
    fun pickup(position: CivPosition): InventoryPickupItemEvent = mockk {
        every { inventory } returns nodes.getValue(position).inventory
    }
    override fun close() = storage.close()
}

private class SupplyCaptureNode(private val world: World, position: CivPosition, type: Material) {
    val contents = arrayOfNulls<ItemStack>(27)
    var reads = 0
    val inventory = mockk<Inventory>()
    val state: BlockState = if (type == Material.CHEST) mockk<Chest> {
        every { blockInventory } returns this@SupplyCaptureNode.inventory
    } else mockk<Barrel> { every { this@mockk.inventory } returns this@SupplyCaptureNode.inventory }
    val block = mockk<Block> {
        every { this@mockk.type } returns type
        every { this@mockk.state } returns this@SupplyCaptureNode.state
        every { getState(false) } returns this@SupplyCaptureNode.state
        every { this@mockk.world } returns this@SupplyCaptureNode.world
        every { x } returns position.x
        every { y } returns position.y
        every { z } returns position.z
    }
    init {
        every { state.type } returns type
        every { state.world } returns world
        every { state.x } returns position.x
        every { state.y } returns position.y
        every { state.z } returns position.z
        every { inventory.size } returns 27
        every { inventory.storageContents } answers { reads++; contents.copyOf() }
        every { inventory.holder } returns state as org.bukkit.inventory.InventoryHolder
    }
}
