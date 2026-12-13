package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID
import java.util.concurrent.CompletableFuture

class CivsMovedFoodControlTest : FunSpec({
    test("a rebuilt tavern abandons a missing control before readmitting the old food search") {
        movingFoodControl { h, food ->
            val actor = h.actor()
            val oldRoute = requireNotNull(actor.route)
            food.moveControl()
            h.navigate()
            actor.route shouldBe null
            actor.foodPickupSource?.container shouldBe food.old.container
            food.update()
            actor.foodPickupSource?.container shouldBe food.fresh.container
            val route = requireNotNull(actor.route)
            route.authored shouldBe food.fresh.standing
            repeat(4) { food.update() }
            (actor.route === route) shouldBe true
            actor.supplyPickup shouldBe null
            val receipt = CompletableFuture<Settlement>()
            val issued = mutableListOf<CivResidentFoodSource>()
            h.physicalFoodPickup = { issued += it; receipt }
            h.releaseNavigation()
            for (tick in 1..450) {
                h.navigate()
                if (tick % 5 == 0) food.update()
                if (issued.isNotEmpty()) break
            }
            issued.map { it.container } shouldBe listOf(food.fresh.container)
            civsCanReachContainer(actor.npc.location, food.fresh.container, true) shouldBe true
            oldRoute.motion.pickupEndpoint shouldBe null
        }
    }

    test("a chest or barrel that remains valid after the control moves is still a usable side store") {
        for (type in listOf(Material.BARREL, Material.CHEST, Material.TRAPPED_CHEST)) {
            movingFoodControl { h, food ->
                food.moveControl(type)
                h.navigate()
                food.update()
                h.actor().foodPickupSource?.container shouldBe food.old.container
                requireNotNull(h.actor().route).authored shouldBe food.old.standing
            }
        }
    }

    test("an unloaded former control waits without a block read and rechecks once it is ready") {
        var unavailable = false
        var checkReads = false
        var reads = 0
        movingFoodControl(worldFactory = {
            object : ResidentRuntimeWorld() {
                override fun isChunkLoaded(x: Int, z: Int) = !(unavailable && x == 0 && z == 0) && super.isChunkLoaded(x, z)
                override fun getBlockAt(x: Int, y: Int, z: Int) = super.getBlockAt(x, y, z).also {
                    if (checkReads && x == 8 && y == 64 && z == 0) reads++
                }
            }
        }) { h, food ->
            food.moveControl()
            h.navigate()
            unavailable = true
            checkReads = true
            repeat(3) { food.update() }
            reads shouldBe 0
            h.actor().foodPickupSource?.container shouldBe food.old.container
            h.actor().route shouldBe null
            h.actor().pendingChunkTarget shouldBe food.old.container
            unavailable = false
            food.update()
            h.actor().foodPickupSource?.container shouldBe food.fresh.container
            h.actor().pendingChunkTarget shouldBe null
            val once = reads
            repeat(6) { food.update() }
            reads shouldBe once
        }
    }

    test("losing the old control while the replacement is still unavailable releases the obsolete approach") {
        movingFoodControl { h, food ->
            food.moveControl()
            h.navigate()
            h.physicalFoodSource = null
            food.update()
            h.actor().foodPickupSource shouldBe null
            h.actor().foodSource shouldBe null
            h.actor().route shouldBe null
            h.actor().supplyPickup shouldBe null
            h.physicalFoodSource = food.fresh
            food.update()
            h.actor().foodPickupSource?.container shouldBe food.fresh.container
        }
    }

    test("a stale planning snapshot cannot immediately re-admit the missing barrel") {
        movingFoodControl { h, food ->
            food.moveControl()
            h.navigate()
            h.physicalFoodSource = food.old
            repeat(4) { food.update() }
            h.actor().foodPickupSource shouldBe null
            h.actor().route shouldBe null
            h.actor().supplyPickup shouldBe null
            h.physicalFoodSource = food.fresh
            h.navigationNow = h.actor().supplyRetryAt
            food.update()
            h.actor().foodPickupSource?.container shouldBe food.fresh.container
        }
    }

    test("a scarce replacement follows its normal food turn before starting a single approach") {
        movingFoodControl { h, food ->
            food.moveControl()
            h.navigate()
            h.physicalFoodSource = food.fresh.copy(contestedPortions = 1)
            food.update()
            val turn = requireNotNull(h.actor().foodTurn)
            turn.source.container shouldBe food.fresh.container
            h.actor().route shouldBe null
            h.actor().supplyPickup shouldBe null
            repeat(9) { food.update() }
            h.actor().route shouldBe null
            food.update()
            val route = requireNotNull(h.actor().route)
            route.authored shouldBe food.fresh.standing
            repeat(3) { food.update() }
            (h.actor().route === route) shouldBe true
        }
    }

    test("a pending pickup keeps its exact source through a rebuild and completes once") {
        movingFoodControl { h, food ->
            val actor = h.actor()
            val receipt = CompletableFuture<Settlement>()
            var calls = 0
            h.physicalFoodPickup = { it.container shouldBe food.old.container; calls++; receipt }
            actor.npc.teleport(food.old.standing.location(h.world))
            food.update()
            val pending = requireNotNull(actor.supplyPickup)
            food.moveControl()
            repeat(3) { food.update() }
            (actor.supplyPickup === pending) shouldBe true
            actor.foodPickupSource?.container shouldBe food.old.container
            calls shouldBe 1
            receipt.complete(h.city)
            food.logistics.drainSupplies(7_000)
            actor.supplyPickup shouldBe null
            actor.foodPickupSource shouldBe null
            calls shouldBe 1
        }
    }
})

private fun movingFoodControl(worldFactory: () -> ResidentRuntimeWorld = ::ResidentRuntimeWorld,
    body: (ResidentRuntime, MovingFoodControl) -> Unit) {
    residentRuntime(server = CivsWorksiteServerFixture(), worldFactory = worldFactory) { h ->
        for (x in -2..2) for (z in -2..2) h.world.loadChunk(x, z)
        h.navigationNow = 2_000
        h.holdNavigation = true
        h.world.time = 0
        val food = MovingFoodControl(h)
        h.city = CivsRules.validate(h.city.copy(buildings = h.city.buildings + food.tavern,
            workers = listOf(h.city.workers.single().copy(hunger = 0))))
        h.owner.pulse(2_000)
        h.actor().npc.teleport(Location(h.world, 4.5, 64.0, .5))
        h.world.getBlockAt(8, 64, 0).type = Material.BARREL
        h.physicalFoodSource = food.old
        food.update()
        h.actor().foodPickupSource shouldBe food.old
        requireNotNull(h.actor().route).authored shouldBe food.old.standing
        body(h, food)
    }
}

private class MovingFoodControl(private val h: ResidentRuntime) {
    private val id = UUID(0, 29)
    val old = CivResidentFoodSource(id, CivPosition(8, 64, 0), CivPosition(9, 64, 0))
    val fresh = CivResidentFoodSource(id, CivPosition(18, 64, -6), CivPosition(19, 64, -6))
    val tavern = CivBuilding(id, BuildingType.TAVERN, 1, old.container, 90, "tavern1",
        CivBox(CivPosition(7, 63, -11), CivPosition(22, 68, 10)), CivPosition(7, 64, -1), BuildingPhase.ACTIVE, old.container)
    val logistics = h.owner.javaClass.getDeclaredField("logistics").run {
        isAccessible = true
        get(h.owner) as CivsCitizenLogistics
    }
    fun update() {
        val now = requireNotNull(h.navigationNow) + 100
        h.navigationNow = now
        logistics.supplyFood(h.actor(), h.city, h.city.workers.single(), h.world, now)
    }
    fun moveControl(replacement: Material = Material.AIR) {
        h.world.getBlockAt(8, 64, 0).type = replacement
        h.world.getBlockAt(18, 64, -6).type = Material.BARREL
        h.city = h.city.copy(revision = h.city.revision + 1, buildings = h.city.buildings.map {
            if (it.id == id) it.copy(control = fresh.container, level = 2, schematicId = "tavern2") else it
        })
        h.physicalFoodSource = fresh
    }
}
