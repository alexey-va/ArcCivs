package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Barrel
import org.bukkit.inventory.ItemStack
import org.bukkit.util.BoundingBox
import org.bukkit.util.VoxelShape
import org.mockbukkit.mockbukkit.block.BlockMock
import java.util.UUID
import java.util.concurrent.CompletableFuture

class CivsPhysicalFoodStanceContentionTest : FunSpec({
    test("a hungry resident walks on native carpet to food, preserves occupied sides and releases the completed pickup") {
        residentRuntime(worldFactory = ::FoodCarpetWorld, server = CivsWorksiteServerFixture()) { h ->
            h.navigationNow = 2_000
            h.holdNavigation = true
            val quarry = h.assignQuarry()
            val container = CivPosition(0, 64, 0)
            val hall = h.city.buildings.first().copy(control = container, entrance = CivPosition(0, 64, -2))
            val blockerId = UUID(0, 301)
            h.city = CivsRules.validate(h.city.copy(buildings = listOf(hall, quarry),
                workers = h.city.workers.map { it.copy(hunger = 0) } +
                    CivWorker(blockerId, "Resident beside food", null, hunger = 20)))
            h.work = CivWorldWork(h.workerId, 0, quarry.id, CivPosition(21, 64, 0), emptyList(),
                durationMillis = 60_000, status = "digging-mine")
            h.world.getBlockAt(0, 64, 0).type = Material.BARREL
            val food = (h.world.getBlockAt(0, 64, 0).state as Barrel).inventory
            food.setItem(0, ItemStack(Material.BREAD, 64))
            admitFoodStanceActors(h)
            val actor = foodStanceActor(h, h.workerId)
            val blocker = foodStanceActor(h, blockerId)
            val routes = foodStanceRoutes(h)
            val logistics = foodStanceLogistics(h)
            actor.npc.teleport(Location(h.world, 6.5, 64.0, 3.5))
            blocker.npc.teleport(Location(h.world, 1.5, 64.0625, .5))
            val canonical = requireNotNull(citizenCollectedHomeTarget(h.city, hall, h.world, container))
            canonical shouldBe CivPosition(1, 64, 0)
            citizenStandable(h.world, canonical) shouldBe true
            citizenPacketBodyClear(h.world, canonical.point(), false) shouldBe false
            citizenPacketBodyClear(h.world, canonical.location(h.world).add(0.0, .0625, 0.0).point(), false) shouldBe true
            h.physicalFoodSource = CivResidentFoodSource(hall.id, container, canonical)
            val receipt = CompletableFuture<Settlement>()
            var pickups = 0
            h.physicalFoodPickup = { selected ->
                selected.container shouldBe container
                selected.standing shouldBe CivPosition(-1, 64, 0)
                routes.arrivalBodyClear(actor) shouldBe true
                civsCanReachContainer(actor.npc.location, container) shouldBe true
                citizenPacketBodyClear(h.world, actor.npc.location.point(), false) shouldBe true
                citizenPacketSupported(h.world, actor.npc.location.point()) shouldBe true
                actor.npc.location.y shouldBe 64.0625
                food.getItem(0) shouldBe ItemStack(Material.BREAD, 64)
                pickups++
                receipt
            }
            fun pulseFood() {
                val now = requireNotNull(h.navigationNow)
                logistics.drainSupplies(now)
                logistics.supplyFood(actor, h.city, h.city.workers.single { it.id == h.workerId }, h.world, now)
            }
            h.nativeCollisions().use { collisions ->
                h.owner.residentStepAllowed = collisions::canResidentMove
                h.navigationNow = requireNotNull(h.navigationNow) + 1_000
                pulseFood()
                val route = withClue(h.owner.debug(h.city.id, h.workerId)) { requireNotNull(actor.route) }
                route.authored shouldBe CivPosition(-1, 64, 0)
                route.target.point() shouldBe CitizenPoint(-.5, 64.0625, .5)
                pickups shouldBe 0
                food.getItem(0) shouldBe ItemStack(Material.BREAD, 64)
                h.releaseNavigation()
                for (tick in 1..1_000) {
                    h.navigate()
                    if (tick % 5 == 0) pulseFood()
                    if (pickups > 0) break
                }
                withClue(h.owner.debug(h.city.id, h.workerId)) { pickups shouldBe 1 }
                actor.route shouldBe null
                (actor.supplyPickup != null) shouldBe true
                food.getItem(0) shouldBe ItemStack(Material.BREAD, 64)
                CivsEquipment.usableCount(h.city.workers.single { it.id == h.workerId }, "BREAD") shouldBe 0
                val supplied = CivsEquipment.collectSupplies(h.city.workers.single { it.id == h.workerId }, mapOf("BREAD" to 4L))
                food.setItem(0, ItemStack(Material.BREAD, 60))
                h.city = h.city.copy(revision = h.city.revision + 1,
                    workers = h.city.workers.map { if (it.id == h.workerId) supplied else it })
                receipt.complete(h.city)
                h.navigationNow = requireNotNull(h.navigationNow) + 1_000
                logistics.drainSupplies(requireNotNull(h.navigationNow))
                actor.supplyPickup shouldBe null
                actor.foodPickupSource shouldBe null
                actor.foodSource shouldBe null
                h.navigationNow = requireNotNull(h.navigationNow) + 1_000
                logistics.supplyFood(actor, h.city, supplied, h.world, requireNotNull(h.navigationNow)) shouldBe false
                pickups shouldBe 1
                food.getItem(0) shouldBe ItemStack(Material.BREAD, 60)
                CivsEquipment.usableCount(supplied, "BREAD") shouldBe 4
                supplied.hunger shouldBe 0 // Pickup transfers existing food; the eating session owns nutrition.
                h.city.stock shouldBe Stock()
                h.deliveries shouldBe 0
                h.supplyRequests shouldBe 0
                blocker.npc.location.point() shouldBe CitizenPoint(1.5, 64.0625, .5)
            }
        }
    }

    test("hungry residents with a shared hint reserve distinct food endpoints and each receives bread") {
        residentRuntime(server = CivsWorksiteServerFixture()) { h ->
            h.navigationNow = 2_000
            h.holdNavigation = true
            val quarry = h.assignQuarry()
            val container = CivPosition(0, 64, 0)
            val hall = h.city.buildings.first().copy(control = container, entrance = CivPosition(0, 64, -2))
            val blockerId = UUID(0, 101)
            val guestId = UUID(0, 102)
            h.city = CivsRules.validate(h.city.copy(buildings = listOf(hall, quarry),
                workers = h.city.workers.map { it.copy(hunger = 14) } +
                    CivWorker(blockerId, "Standing resident", null, hunger = 20) +
                    CivWorker(guestId, "Hungry guest", null, hunger = 14)))
            h.work = CivWorldWork(h.workerId, 0, quarry.id, CivPosition(21, 64, 0), emptyList(),
                outputs = mapOf("COBBLESTONE" to 1L), durationMillis = 60_000, status = "digging-mine")
            h.world.getBlockAt(0, 64, 0).type = Material.BARREL
            val food = (h.world.getBlockAt(0, 64, 0).state as Barrel).inventory
            food.setItem(0, ItemStack(Material.BREAD, 8))
            admitFoodStanceActors(h)
            val first = foodStanceActor(h, h.workerId)
            val second = foodStanceActor(h, guestId)
            val blocker = foodStanceActor(h, blockerId)
            first.npc.teleport(Location(h.world, 6.5, 64.0, .5))
            second.npc.teleport(Location(h.world, 6.5, 64.0, 3.5))
            blocker.npc.teleport(Location(h.world, 1.5, 64.0, .5))
            val source = CivResidentFoodSource(hall.id, container, CivPosition(1, 64, 0))
            civsCanReachContainer(first.npc.location, container) shouldBe false
            civsCanReachContainer(second.npc.location, container) shouldBe false
            h.physicalFoodSource = source
            val actors = listOf(first, second)
            val pickups = mutableSetOf<UUID>()
            val routes = foodStanceRoutes(h)
            h.physicalFoodPickup = { selected ->
                val actor = actors.single { it.supplyPickup?.buildingId == selected.buildingId && it.workerId !in pickups }
                selected shouldBe requireNotNull(actor.foodPickupSource)
                routes.arrivalBodyClear(actor) shouldBe true
                civsCanReachContainer(actor.npc.location, container, nearbyFoodPickup = true) shouldBe true
                val worker = h.city.workers.single { it.id == actor.workerId }
                CivsEquipment.usableCount(worker, "BREAD") shouldBe 0
                val before = requireNotNull(food.getItem(0)).amount
                (before >= 4) shouldBe true
                food.setItem(0, (before - 4).takeIf { it > 0 }?.let { ItemStack(Material.BREAD, it) })
                val supplied = CivsEquipment.collectSupplies(worker, mapOf("BREAD" to 4L))
                h.city = h.city.copy(revision = h.city.revision + 1,
                    workers = h.city.workers.map { if (it.id == supplied.id) supplied else it })
                pickups += actor.workerId
                CompletableFuture.completedFuture(h.city)
            }
            val logistics = foodStanceLogistics(h)
            fun pulseFood() {
                val now = requireNotNull(h.navigationNow)
                logistics.drainSupplies(now)
                for (actor in actors) logistics.supplyFood(actor, h.city,
                    h.city.workers.single { it.id == actor.workerId }, h.world, now)
            }
            h.navigationNow = requireNotNull(h.navigationNow) + 1_000
            pulseFood()
            val approaches = actors.map { requireNotNull(it.route) }
            approaches.map { it.authored }.distinct().size shouldBe 1
            approaches.forEach { it.motion.reservedDestination(it.target) shouldBe null }
            pickups shouldBe emptySet()
            food.getItem(0) shouldBe ItemStack(Material.BREAD, 8)
            h.releaseNavigation()
            for (tick in 1..400) {
                h.navigate()
                if (approaches.all { it.motion.pickupEndpoint != null }) break
            }
            val feet = approaches.map { approach ->
                withClue(h.owner.debug(h.city.id, null)) { requireNotNull(approach.motion.reservedDestination(approach.target)) }
            }
            val occupied = citizenStandingBounds(blocker.npc.location, blocker.npc.scale)
            val reserved = actors.zip(feet) { actor, at -> citizenStandingBounds(at, actor.npc.scale) }
            reserved.any(occupied::overlaps) shouldBe false
            reserved.first().overlaps(reserved.last()) shouldBe false
            for (tick in 1..1_000) {
                h.navigate()
                if (tick % 10 == 0) pulseFood()
                if (pickups.size == 2) break
            }
            withClue(h.owner.debug(h.city.id, null)) { pickups shouldBe setOf(h.workerId, guestId) }
            food.isEmpty shouldBe true
            h.city.workers.filter { it.id in pickups }.forEach { CivsEquipment.usableCount(it, "BREAD") shouldBe 4 }
            CivsEquipment.usableCount(h.city.workers.single { it.id == blockerId }, "BREAD") shouldBe 0
            h.city.stock shouldBe Stock()
            h.deliveries shouldBe 0
            h.supplyRequests shouldBe 0
        }
    }

    for (alreadyInReach in listOf(false, true))
    test("occupied canonical food sides preserve native actual-feet admission: alreadyInReach=$alreadyInReach") {
        residentRuntime(server = CivsWorksiteServerFixture()) { h ->
            h.navigationNow = 2_000
            h.holdNavigation = true
            val quarry = h.assignQuarry()
            val container = CivPosition(0, 64, 0)
            val hall = h.city.buildings.first().copy(control = container, entrance = CivPosition(0, 64, -2))
            val sides = listOf(CivPosition(1, 64, 0), CivPosition(-1, 64, 0), CivPosition(0, 64, 1), CivPosition(0, 64, -1))
            val blockers = sides.mapIndexed { index, _ -> CivWorker(UUID(0, 200L + index), "Standing resident $index", null, hunger = 20) }
            h.city = CivsRules.validate(h.city.copy(buildings = listOf(hall, quarry),
                workers = h.city.workers.map { it.copy(hunger = 14) } + blockers))
            h.work = CivWorldWork(h.workerId, 0, quarry.id, CivPosition(21, 64, 0), emptyList(),
                durationMillis = 60_000, status = "digging-mine")
            h.world.getBlockAt(0, 64, 0).type = Material.BARREL
            val food = (h.world.getBlockAt(0, 64, 0).state as Barrel).inventory
            food.setItem(0, ItemStack(Material.BREAD, 4))
            admitFoodStanceActors(h)
            val actor = foodStanceActor(h, h.workerId)
            actor.npc.teleport(if (alreadyInReach) Location(h.world, 2.5, 64.0, 1.5) else Location(h.world, 6.5, 64.0, 6.5))
            blockers.zip(sides).forEach { (worker, side) -> foodStanceActor(h, worker.id).npc.teleport(side.location(h.world)) }
            val source = CivResidentFoodSource(hall.id, container, sides.first())
            h.physicalFoodSource = source
            civsCanReachContainer(actor.npc.location, container, nearbyFoodPickup = true) shouldBe alreadyInReach
            val routes = foodStanceRoutes(h)
            var pickups = 0
            h.physicalFoodPickup = { selected ->
                selected.copy(standing = source.standing) shouldBe source
                routes.arrivalBodyClear(actor) shouldBe true
                civsCanReachContainer(actor.npc.location, container, nearbyFoodPickup = true) shouldBe true
                val feet = actor.npc.location
                (CivPosition(feet.blockX, feet.blockY, feet.blockZ) in sides) shouldBe false
                food.getItem(0) shouldBe ItemStack(Material.BREAD, 4)
                val worker = h.city.workers.single { it.id == h.workerId }
                CivsEquipment.usableCount(worker, "BREAD") shouldBe 0
                food.setItem(0, null)
                val supplied = CivsEquipment.collectSupplies(worker, mapOf("BREAD" to 4L))
                h.city = h.city.copy(revision = h.city.revision + 1,
                    workers = h.city.workers.map { if (it.id == supplied.id) supplied else it })
                pickups++
                CompletableFuture.completedFuture(h.city)
            }
            val before = h.city
            val origin = actor.npc.location.point()
            val logistics = foodStanceLogistics(h)
            fun pulseFood() {
                val now = requireNotNull(h.navigationNow)
                logistics.drainSupplies(now)
                logistics.supplyFood(actor, h.city, h.city.workers.single { it.id == h.workerId }, h.world, now)
            }
            h.navigationNow = requireNotNull(h.navigationNow) + 1_000
            val queuedBeforeFood = h.pendingNavigationWorkers
            pulseFood()
            if (alreadyInReach) {
                actor.npc.location.point() shouldBe origin
                h.pendingNavigationWorkers shouldBe queuedBeforeFood
            } else {
                requireNotNull(actor.route)
                pickups shouldBe 0
                food.getItem(0) shouldBe ItemStack(Material.BREAD, 4)
                h.city shouldBe before
                h.releaseNavigation()
                for (tick in 1..1_000) {
                    h.navigate()
                    if (tick % 10 == 0) pulseFood()
                    if (pickups > 0) break
                }
                (actor.npc.location.point() != origin) shouldBe true
            }
            withClue(h.owner.debug(h.city.id, h.workerId)) { pickups shouldBe 1 }
            actor.route shouldBe null
            food.isEmpty shouldBe true
            CivsEquipment.usableCount(h.city.workers.single { it.id == h.workerId }, "BREAD") shouldBe 4
            h.city.stock shouldBe before.stock
            h.deliveries shouldBe 0
            h.supplyRequests shouldBe 0
        }
    }
})

class CivsScarceFoodTest : FunSpec({
    for (service in listOf("available", "no-keeper", "no-seat"))
    test("two scarce barrels keep one real request per resident update, service=$service") {
        residentRuntime { h ->
            try {
                val keeper = h.standingTavernkeeper()
                val tavern = h.city.buildings.first { it.type == BuildingType.TAVERN }
                val guest = h.city.workers.first { it.id == h.workerId }.copy(hunger = 0, inventory = emptyMap())
                h.city = h.city.copy(workers = listOf(guest) + h.city.workers.filter { it.id == keeper && service != "no-keeper" })
                if (service == "no-seat") h.world.getBlockAt(6, 64, 0).type = Material.STONE
                val counter = CivResidentFoodSource(tavern.id, requireNotNull(tavern.control), CivPosition(8, 64, 0),
                    contestedPortions = 1)
                val self = counter.copy(container = CivPosition(4, 64, -1), standing = CivPosition(5, 64, 0))
                h.world.getBlockAt(4, 64, -1).type = Material.BARREL
                h.tavernServiceSource = counter
                h.physicalFoodSource = self
                val pickups = mutableListOf<CivResidentFoodSource>()
                h.physicalFoodPickup = { selected -> pickups += selected; CompletableFuture<Settlement>() }
                h.owner.residentLifeEnabled = true
                val actor = h.actor()
                actor.supplyRetryAt = 10_000
                repeat(5) { h.owner.pulse(5_000L + it * 1_000L) }
                actor.foodTurn shouldBe null
                h.owner.pulse(10_000)
                actor.foodTurn?.source shouldBe if (service == "available") counter else self
                pickups shouldBe emptyList()
                h.owner.pulse(11_000)
                if (service == "available") {
                    actor.mealVisit?.foodSource shouldBe counter
                    actor.foodPickupSource shouldBe null
                    pickups.none { it.container == self.container } shouldBe true
                } else {
                    actor.mealVisit shouldBe null
                    pickups shouldBe listOf(self)
                }
            } finally { CivsWorksiteLayouts.installCatalog(emptyMap()) }
        }
    }

    test("a guest with personal bread eats it instead of ordering the last shared portion") {
        residentRuntime { h ->
            try {
                h.standingTavernkeeper()
                val tavern = h.city.buildings.first { it.type == BuildingType.TAVERN }
                h.tavernServiceSource = CivResidentFoodSource(tavern.id, requireNotNull(tavern.control),
                    CivPosition(8, 64, 0), contestedPortions = 1)
                h.owner.residentLifeEnabled = true
                h.owner.pulse(5_000)
                val visit = requireNotNull(h.actor().mealVisit)
                visit.seat shouldBe null
                visit.foodSource shouldBe null
                visit.plan.source shouldBe CivResidentMealSource.CARRIED_BREAD
                h.usingMainHand shouldBe true
            } finally { CivsWorksiteLayouts.installCatalog(emptyMap()) }
        }
    }

    test("hunger diagnostics count the whole roster and retain the last observed meal for a scoped resident") {
        serviceScenario { h ->
            h.start()
            val workers = List(9) { index -> CivWorker(UUID.randomUUID(), "Resident $index", null,
                hunger = if (index == 0) 7 else 0, life = CivResidentLife(awakeMinutes = 90,
                    lastMealMinute = if (index == 8) 12 else 80, meals = 3)) }
            h.replaceCityInMemory(h.city.copy(workers = workers))
            fun row(id: UUID?) = (h.service.debugState("residents", h.city.id, id)["entries"] as List<*>).single() as Map<*, *>
            val all = row(null)
            all["truncated_workers"] shouldBe true
            all["hungry"] shouldBe 8
            all["max_hungry_unfed_awake_minutes"] shouldBe 78L
            val resident = (row(workers.last().id)["workers"] as List<*>).single() as Map<*, *>
            resident["awake_minutes"] shouldBe 90L
            resident["last_meal_minute"] shouldBe 12L
            resident["meals"] shouldBe 3L
        }
    }

    for (blocked in listOf(false, true)) test("the last loaf gives the longest unfed real resident a walking turn, blocked=$blocked") {
        residentRuntime(server = CivsWorksiteServerFixture()) { h ->
            h.navigationNow = 2_000
            h.holdNavigation = true
            val point = CivPosition(0, 64, 0)
            val hall = h.city.buildings.single().copy(control = point, entrance = CivPosition(0, 64, -2))
            val nearby = h.city.workers.single().copy(hunger = 0,
                life = CivResidentLife(awakeMinutes = 90, lastMealMinute = 80, meals = 4))
            val distant = CivWorker(UUID(0, 101), "Hungry guest", null, hunger = 0, life = CivResidentLife(awakeMinutes = 60))
            h.city = CivsRules.validate(h.city.copy(buildings = listOf(hall), workers = listOf(nearby, distant)))
            h.world.getBlockAt(0, 64, 0).type = Material.BARREL
            admitFoodStanceActors(h)
            val first = h.actor(nearby.id)
            val second = h.actor(distant.id)
            first.npc.teleport(Location(h.world, -.5, 64.0, .5))
            second.npc.teleport(Location(h.world, 6.5, 64.0, .5))
            // A resident outside the actor cap has accrued more hunger, but cannot take a physical turn.
            h.city = h.city.copy(workers = h.city.workers + distant.copy(id = UUID(0, 102),
                life = CivResidentLife(awakeMinutes = 120)))
            val source = CivResidentFoodSource(hall.id, point, CivPosition(1, 64, 0), contestedPortions = 1)
            h.physicalFoodSource = source
            val logistics = foodStanceLogistics(h)
            val pickups = mutableListOf<UUID>()
            h.physicalFoodPickup = { selected ->
                val recipient = listOf(first, second).single { it.supplyPickup != null }
                civsCanReachContainer(recipient.npc.location, selected.container, nearbyFoodPickup = true) shouldBe true
                pickups += recipient.workerId
                CompletableFuture<Settlement>()
            }
            val start = requireNotNull(h.navigationNow)
            fun request(actor: CitizenActor, worker: CivWorker, at: Long) =
                logistics.supplyFood(actor, h.city, worker, h.world, at)
            request(first, nearby, start) shouldBe false
            request(second, distant, start) shouldBe false
            request(first, nearby, start + 1_000) shouldBe false
            h.navigationNow = start + 1_000
            request(second, distant, start + 1_000) shouldBe true
            second.foodPickupSource?.container shouldBe point
            first.foodPickupSource shouldBe null
            pickups shouldBe emptyList()
            if (blocked) {
                repeat(20) { request(first, nearby, start + 2_000L + it * 1_000L) shouldBe false }
                request(first, nearby, start + 22_000) shouldBe true
                pickups shouldBe listOf(nearby.id)
            } else {
                h.releaseNavigation()
                for (tick in 1..360) {
                    h.navigate()
                    if (tick % 10 == 0) {
                        request(first, nearby, requireNotNull(h.navigationNow))
                        request(second, distant, requireNotNull(h.navigationNow))
                    }
                    if (pickups.isNotEmpty()) break
                }
                withClue(h.owner.debug(h.city.id, null)) { pickups shouldBe listOf(distant.id) }
            }
            h.city.workers.sumOf { CivsEquipment.usableCount(it, "BREAD") } shouldBe 0
            h.city.workers.all { it.hunger == 0 } shouldBe true
        }
    }
})

private fun foodStanceActor(h: ResidentRuntime, workerId: UUID): CitizenActor = h.owner.javaClass.getDeclaredField("actors").run {
    isAccessible = true
    requireNotNull((get(h.owner) as Map<*, *>)[workerId]) as CitizenActor
}

private fun foodStanceLogistics(h: ResidentRuntime): CivsCitizenLogistics = h.owner.javaClass.getDeclaredField("logistics").run {
    isAccessible = true
    get(h.owner) as CivsCitizenLogistics
}

private fun foodStanceRoutes(h: ResidentRuntime): CivsCitizenRoutes = h.owner.javaClass.getDeclaredField("routes").run {
    isAccessible = true
    get(h.owner) as CivsCitizenRoutes
}

private fun admitFoodStanceActors(h: ResidentRuntime) {
    h.world.time = 0
    // Food's western/northern alternatives cross block zero; their existing route margin includes chunk -2.
    for (x in -2..2) for (z in -2..2) h.world.loadChunk(x, z)
    // The production owner admits at most two new actors per pulse; blockers must exist before the tested food choice.
    repeat(4) {
        if (h.owner.collisionActors().size < h.city.workers.size) {
            h.navigationNow = requireNotNull(h.navigationNow) + 1_000
            h.owner.pulse(requireNotNull(h.navigationNow))
        }
    }
    withClue(h.owner.debug(h.city.id, null)) { h.owner.collisionActors().size shouldBe h.city.workers.size }
    val life = h.owner.javaClass.getDeclaredField("life").run {
        isAccessible = true
        get(h.owner) as CivsCitizenLife
    }
    h.city.workers.forEach {
        val actor = foodStanceActor(h, it.id)
        life.stopMeal(actor)
        foodStanceRoutes(h).cancelRoute(actor)
        actor.supplyRetryAt = 0
    }
}

/** The native Auto3 tavern capture has a full-width carpet collision surface at 1/16 block. */
private class FoodCarpetWorld : ResidentRuntimeWorld() {
    private val carpets = mutableMapOf<Pair<Int, Int>, BlockMock>()

    init {
        // Chunk snapshots must already contain the whole authored carpet; a later lazy
        // cell would otherwise appear as a native edit against the captured air palette.
        for (x in -4..4) for (z in -4..4) if (x != 0 || z != 0) getBlockAt(x, 64, z)
    }

    override fun getBlockAt(x: Int, y: Int, z: Int): BlockMock {
        if (y != 64 || x !in -4..4 || z !in -4..4 || x == 0 && z == 0) return super.getBlockAt(x, y, z)
        return carpets.getOrPut(x to z) {
            super.getBlockAt(x, y, z).type = Material.BLACK_CARPET
            val shape = BoundingBox(0.0, 0.0, 0.0, 1.0, .0625, 1.0)
            object : BlockMock(Material.BLACK_CARPET, Location(this, x.toDouble(), y.toDouble(), z.toDouble())) {
                override fun isPassable(): Boolean = false
                override fun getBoundingBox(): BoundingBox = shape.clone().shift(x.toDouble(), y.toDouble(), z.toDouble())
                override fun getCollisionShape(): VoxelShape = object : VoxelShape {
                    override fun getBoundingBoxes(): Collection<BoundingBox> = listOf(shape.clone())
                    override fun overlaps(other: BoundingBox): Boolean = shape.overlaps(other)
                }
            }
        }
    }
}
