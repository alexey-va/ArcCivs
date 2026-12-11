package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Barrel
import org.bukkit.inventory.ItemStack
import java.util.UUID
import java.util.concurrent.CompletableFuture

class CivsCitizenCapacityTest : FunSpec({
    test("distant towns in the same world spend no plans and a visible roster shares one plan budget") {
        residentRuntime { h ->
            val original = h.city.workers.single()
            val nearby = List(CivsCitizenAdmissions.PLAN_LIMIT + 10) { original.copy(id = UUID.randomUUID()) }
            h.city = h.city.copy(workers = listOf(original) + nearby)
            val distant = h.city.copy(id = UUID.randomUUID(), center = h.city.center.copy(x = 2_000),
                workers = List(12) { original.copy(id = UUID.randomUUID()) })
            h.otherCities.add(distant)
            val probed = mutableSetOf<UUID>()
            h.courierProvider = { _, worker -> probed += worker.id; null }
            h.owner.pulse(2_000)
            val planned = probed - original.id
            planned.size shouldBe CivsCitizenAdmissions.PLAN_LIMIT
            planned.all { id -> nearby.any { it.id == id } } shouldBe true
            repeat(nearby.size) { pulse -> h.owner.pulse(3_000L + pulse * 1_000) }
            probed.containsAll(nearby.map { it.id }) shouldBe true
            probed.intersect(distant.workers.mapTo(hashSetOf()) { it.id }) shouldBe emptySet()
        }
    }

    test("background residents from every town get a safe turn when there are fewer slots than towns") {
        residentRuntime { h ->
            h.maxActive = 1
            h.background = true
            h.world.time = 3_000
            val viewer = requireNotNull(h.paper.server.getPlayer("ResidentViewer"))
            viewer.teleport(Location(h.world, 240.5, 64.0, .5))
            val original = h.city.workers.single()
            h.city = h.city.copy(workers = listOf(original, original.copy(id = UUID.randomUUID())))
            repeat(2) { h.otherCities += h.city.copy(id = UUID.randomUUID(),
                workers = List(2) { original.copy(id = UUID.randomUUID()) }) }
            h.recreateResidents()
            h.owner.pulse(2_000)
            fun active() = h.owner.collisionActors().single().uniqueId
            val first = active()
            h.owner.pulse(3_000)
            active() shouldBe first
            val seen = mutableSetOf(first)
            repeat(12) { pulse ->
                h.owner.pulse(2_000L + (pulse + 1) * CivsRules.PRODUCTION_INTERVAL)
                seen += active()
            }
            seen shouldBe (listOf(h.city) + h.otherCities).flatMap { it.workers }.mapTo(hashSetOf()) { it.id }
        }
    }

    test("the five Lab towns at 96 of 126 residents keep their rounded shares even when every donor is old") {
        val towns = listOf(25 to 33, 25 to 33, 9 to 12, 7 to 9, 30 to 39)
        for ((active, population) in towns) for ((receiving, total) in towns) {
            citizenCanShareSlot(active, population, receiving, total, rotationDue = true) shouldBe false
        }
        citizenCanShareSlot(10, 12, 29, 39, rotationDue = false) shouldBe true
    }

    test("nearby fractions rotate residents inside each town once a minute and give a new viewer a slot immediately") {
        residentRuntime { h ->
            h.maxActive = 6
            h.background = true
            h.world.time = 3_000
            requireNotNull(h.paper.server.getPlayer("ResidentViewer")).teleport(Location(h.world, 240.5, 64.0, .5))
            val original = h.city.workers.single()
            fun residents(count: Int) = List(count) { original.copy(id = UUID.randomUUID()) }
            for (size in listOf(2, 3)) h.otherCities += h.city.copy(id = UUID.randomUUID(), workers = residents(size))
            h.recreateResidents()
            repeat(4) { h.owner.pulse(2_000L + it * 1_000) }
            fun active() = h.owner.collisionActors().mapTo(hashSetOf()) { it.uniqueId }
            var previous = active()
            previous.size shouldBe 6

            val towns = (listOf(h.city) + h.otherCities).zip(listOf(2, 3, 5)).map { (town, total) ->
                town.copy(workers = town.workers + residents(total - town.workers.size))
            }
            h.city = towns.first()
            h.otherCities.clear()
            h.otherCities.addAll(towns.drop(1))
            val rosters = towns.map { town -> town.workers.mapTo(hashSetOf()) { it.id } }
            val turns = IntArray(towns.size)
            repeat(70) { second ->
                h.owner.pulse(90_000L + second * 1_000)
                val current = active()
                rosters.map { roster -> current.count(roster::contains) } shouldBe listOf(1, 2, 3)
                val admitted = current - previous
                rosters.forEachIndexed { index, roster -> turns[index] += admitted.count(roster::contains) }
                previous = current
            }
            turns.toList() shouldBe listOf(2, 2, 2)

            val neighbour = h.visitNextTown()
            h.owner.pulse(160_000)
            // The viewer takes a slot from 2/3. The second spawn can rebalance 3/5 into the resulting 1/3.
            val afterVisit = active()
            afterVisit.contains(neighbour) shouldBe true
            rosters.map { roster -> afterVisit.count(roster::contains) } shouldBe listOf(1, 2, 2)
            h.owner.activeCount() shouldBe 6
            h.owner.pulse(161_000)
            active() shouldBe afterVisit
        }
    }

    test("a town reaching capacity first gives surplus idle slots to another town, keeping observed actors") {
        residentRuntime { h ->
            h.background = true
            h.maxActive = 3
            h.world.time = 3_000
            val original = h.city.workers.single()
            h.city = h.city.copy(workers = listOf(original) + List(2) { original.copy(id = UUID.randomUUID()) })
            h.recreateResidents()
            h.owner.pulse(2_000)
            h.owner.pulse(3_000)
            val townsfolk = h.city.workers.mapTo(hashSetOf()) { it.id }
            fun active() = h.owner.collisionActors().mapTo(hashSetOf()) { it.uniqueId }
            active() shouldBe townsfolk
            val other = h.city.copy(id = UUID.randomUUID(), workers = List(3) { original.copy(id = UUID.randomUUID()) })
            h.otherCities += other
            h.owner.pulse(4_000)
            active() shouldBe townsfolk
            requireNotNull(h.paper.server.getPlayer("ResidentViewer")).teleport(Location(h.world, 240.5, 64.0, .5))
            h.owner.pulse(5_000)
            active().intersect(townsfolk).size shouldBe 2
            active().size shouldBe 3
        }
    }

    test("a visible newcomer takes the only slot from a background tavernkeeper waiting at the counter") {
        residentRuntime { h ->
            try {
                val keeper = h.standingTavernkeeper()
                h.city = h.city.copy(workers = h.city.workers.filter { it.id == keeper })
                h.maxActive = 1
                h.background = true
                h.recreateResidents()
                h.owner.pulse(5_000)
                if (h.phase(keeper) != CitizenPhase.WORKING) {
                    h.actor(keeper).npc.teleport(requireNotNull(h.routeTarget(keeper)))
                    h.owner.pulse(6_000)
                }
                h.phase(keeper) shouldBe CitizenPhase.WORKING
                h.actor(keeper).plan.idleReason shouldBe null
                h.owner.canReassign(h.city.id, keeper) shouldBe true
                val neighbour = h.visitNextTown()
                h.owner.pulse(7_000)
                h.owner.collisionActors().single().uniqueId shouldBe neighbour
            } finally { CivsWorksiteLayouts.installCatalog(emptyMap()) }
        }
    }

    test("a visible newcomer waits while the background tavernkeeper is collecting the seated guest's food") {
        residentRuntime { h ->
            try {
                h.maxActive = 2
                h.background = true
                h.recreateResidents()
                val keeper = h.standingTavernkeeper()
                val tavern = h.city.buildings.first { it.type == BuildingType.TAVERN }
                h.city = h.city.copy(workers = h.city.workers.map {
                    if (it.id == keeper) it else it.copy(inventory = mapOf("IRON_AXE" to 1L))
                })
                h.tavernServiceSource = CivResidentFoodSource(tavern.id, requireNotNull(tavern.control), CivPosition(8, 64, 0))
                val pickup = CompletableFuture<Settlement>()
                h.physicalFoodPickup = { pickup }
                h.owner.residentLifeEnabled = true
                h.navigationNow = 5_000
                h.owner.pulse(5_000)
                for (tick in 1..800) {
                    if (h.actor(keeper).tavernService?.pickup === pickup) break
                    h.navigate()
                    if (tick % 20 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                }
                val session = requireNotNull(h.actor(keeper).tavernService)
                session.pickup shouldBe pickup
                h.visitNextTown()
                h.owner.pulse(requireNotNull(h.navigationNow) + 1_000)
                h.owner.collisionActors().map { it.uniqueId }.toSet() shouldBe setOf(keeper, h.workerId)
                h.actor(keeper).tavernService shouldBe session
                pickup.isDone shouldBe false
            } finally { CivsWorksiteLayouts.installCatalog(emptyMap()) }
        }
    }

    test("a funded background worker gets an idle slot without displacing viewers or pending work") {
        residentRuntime { h ->
            h.maxActive = 1
            h.background = true
            h.world.time = 3_000
            h.recreateResidents()
            h.owner.pulse(2_000)
            fun active() = h.owner.collisionActors().single().uniqueId
            active() shouldBe h.workerId

            val at = CivPosition(12, 64, 0)
            val forge = h.city.buildings.first().copy(id = UUID.randomUUID(), type = BuildingType.BLACKSMITH,
                schematicId = "blacksmith1", anchor = at, entrance = at, control = at,
                bounds = CivBox(CivPosition(10, 64, -2), CivPosition(14, 68, 2)))
            val smith = CivWorker(UUID.randomUUID(), "Smith", forge.id)
            val kit = mapOf("IRON_INGOT" to 3L, "STICK" to 2L)
            val job = CivCraftJob(UUID.randomUUID(), smith.id, forge.id, smith.completedCycles,
                "blacksmith/iron_axe", 1, "IRON_AXE", 1, kit, "IRON_AXE", h.city.buildings.first().id)
            h.city = h.city.copy(inventory = CivInventory(CivStorageMode.PHYSICAL),
                buildings = h.city.buildings + forge, workers = h.city.workers + smith)
            h.craftJob = job
            h.workReady = false
            val barrel = h.world.getBlockAt(at.x, at.y, at.z).also { it.type = Material.BARREL }.state as Barrel
            val stock = barrel.inventory
            stock.addItem(ItemStack(Material.IRON_INGOT, 3), ItemStack(Material.STICK))
            h.productionReady = { _, _ -> kit.all { (material, count) ->
                stock.containsAtLeast(ItemStack(Material.valueOf(material)), count.toInt())
            } }
            val viewer = h.paper.server.getPlayer("ResidentViewer")!!
            viewer.teleport(Location(h.world, 200.5, 64.0, .5))
            h.owner.pulse(3_000)
            active() shouldBe h.workerId

            h.owner.status(smith.id) shouldBe "workers.status.capacity"
            stock.addItem(ItemStack(Material.STICK))
            viewer.teleport(Location(h.world, -88.5, 64.0, .5))
            h.owner.pulse(4_000)
            active() shouldBe h.workerId

            viewer.teleport(Location(h.world, 200.5, 64.0, .5))
            h.owner.pulse(5_000)
            active() shouldBe smith.id
            h.actor(smith.id).plan.token.craftJobId shouldBe job.id
            h.actor(smith.id).npc.teleport(Location(h.world, at.x + 1.5, 64.0, .5))
            h.owner.pulse(6_000)
            h.supplyRequests shouldBe 1
            val pickup = requireNotNull(h.actor(smith.id).supplyPickup)
            val spawns = h.spawns
            h.city = h.city.copy(workers = h.city.workers + CivWorker(UUID.randomUUID(), "Second", forge.id))
            repeat(3) { h.owner.pulse(7_000L + it * 1_000) }
            active() shouldBe smith.id
            h.actor(smith.id).supplyPickup shouldBe pickup
            h.spawns shouldBe spawns
        }
    }
})

private fun ResidentRuntime.visitNextTown(): UUID {
    val position = CivPosition(216, 64, 8)
    world.loadChunk(position.x shr 4, position.z shr 4)
    val hall = city.buildings.first { it.type == BuildingType.TOWN_HALL }.copy(id = UUID.randomUUID(),
        anchor = position, entrance = position, control = null, bounds = CivBox(position, position))
    val neighbour = CivWorker(UUID.randomUUID(), "Neighbour", null)
    otherCities += Settlement(UUID.randomUUID(), UUID.randomUUID(), "Other town", world.uid, position, 96,
        city.style, Stock(), listOf(hall), listOf(neighbour))
    requireNotNull(paper.server.getPlayer("ResidentViewer")).teleport(position.location(world))
    return neighbour.id
}
