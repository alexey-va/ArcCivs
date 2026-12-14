package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import java.util.UUID

class CivsBuilderCanopyTest : FunSpec({
    test("a builder skips the exposed mushroom cap and stem beside a partly cut quarry") {
        residentRuntime { h ->
            val site = h.mushroomQuarry()
            for (cap in listOf(Material.RED_MUSHROOM_BLOCK, Material.BROWN_MUSHROOM_BLOCK, Material.MUSHROOM_STEM)) {
                h.world.getBlockAt(31,68,0).type = cap
                citizenConstructionTarget(h.city,h.world,site) shouldBe CivPosition(29,64,0)
                citizenConstructionColumnTarget(h.city,h.world,site,CivPosition(31,69,0)) shouldBe null
            }
        }
    }

    test("a stranded builder descends the lip and resumes the same supply trip without construction credit") {
        residentRuntime { h ->
            h.mushroomQuarry()
            h.navigationNow = 2_000
            h.owner.pulse(2_000)
            val actor = h.actor()
            val routes = h.owner.javaClass.getDeclaredField("routes").run { isAccessible = true; get(h.owner) } as CivsCitizenRoutes
            routes.cancelRoute(actor)
            val before = h.city
            val rim = CivPosition(30,68,0)
            actor.npc.teleport(rim.location(h.world))
            routes.startRoute(actor,h.world,actor.plan.storage,2_000) shouldBe true
            val destination = actor.plan.storage
            var previous = actor.npc.location
            var rappelling = false
            var landed = false
            var ticks = 0
            while (actor.npc.location.x >= 28.5 && ticks++ < 360) {
                h.navigate()
                val feet = actor.npc.location
                if (actor.traversal == CitizenRouteAction.GRAPPLE) rappelling = true
                if (feet.point() == CivPosition(29,64,0).point()) landed = true
                check(feet.distance(previous) < .5) { "Unwalked movement from $previous to $feet" }
                citizenPacketBodyClear(h.world,feet.point(),false) shouldBe true
                previous = feet
            }
            withClue("phase=${actor.cycle.phase} workplace=${actor.plan.workplace} feet=${previous.point()} error=${actor.route?.motion?.failure}") {
                rappelling shouldBe true
                landed shouldBe true
                (previous.x < 28.5) shouldBe true
                actor.plan.storage shouldBe destination
                h.city shouldBe before
                h.deliveries shouldBe 0
            }
        }
    }

    test("only a failed outward trip can use the mushroom lip and both legs must still be clear") {
        residentRuntime { h ->
            h.mushroomQuarry()
            val rim = CivPosition(30,68,0)
            val ground = CivPosition(29,64,0)
            val from = rim.location(h.world)
            fun route(start: CivPosition = rim, denied: CivPosition? = null): CitizenPacketRoute {
                val policy = CitizenSnapshotPolicy({ _, _ -> true }, { _, _ -> true },
                    specialTraversal = true, traversalAllowed = { it != denied })
                return CitizenPacketRoute(h.world,start.location(h.world),ground.location(h.world),
                    { true },policy.stepAllowed,{ 1.0 },snapshotPolicy = policy)
            }
            fun exit(denied: CivPosition? = null) = route(denied=denied).also { it.planningFailed("no-path") }
                .builderCanopyDescent(from,ground)
            route().builderCanopyDescent(from,ground) shouldBe null
            route().also { it.planningFailed("capture-budget") }.builderCanopyDescent(from,ground) shouldBe null
            route(ground).also { it.planningFailed("no-path") }.builderCanopyDescent(ground.location(h.world),rim) shouldBe null
            exit(rim.copy(y=67)) shouldBe null
            val floor = h.world.getBlockAt(29,63,0)
            floor.type = Material.AIR
            exit() shouldBe null
            floor.type = Material.STONE
            val overhang = h.world.getBlockAt(29,66,0)
            val obstructed = requireNotNull(exit())
            overhang.type = Material.STONE
            obstructed.move(from,.8) { true } shouldBe null
            obstructed.failure shouldBe "path-changed"
            overhang.type = Material.AIR
            val blocked = requireNotNull(exit(ground.copy(y=66)))
            blocked.move(from,.8) { true } shouldBe null
            blocked.failure shouldBe "path-changed"
            h.world.getBlockAt(30,67,0).type = Material.STONE
            exit() shouldBe null
        }
    }
})

// Auto3 translated by (-12996,-13,-9326). The cap hangs one block above the lower ground.
private fun ResidentRuntime.mushroomQuarry(): CivConstructionSite {
    val hut = assignFarm().copy(type=BuildingType.BUILDER_HUT,schematicId="builder1",production=null)
    val mine = hut.copy(id=UUID.randomUUID(),type=BuildingType.QUARRY,phase=BuildingPhase.CONSTRUCTING,
        entrance=CivPosition(35,59,0),anchor=CivPosition(35,58,0),control=null,
        bounds=CivBox(CivPosition(36,52,-10),CivPosition(49,66,7)))
    constructionColumns = (32..35).mapTo(hashSetOf()) { civsTerrainKey(it,0) }
    city = city.copy(buildings=listOf(city.buildings.first(),hut,mine),
        construction=CivConstruction(UUID.randomUUID(),mine.id,1,865,402,ConstructionPhase.WAITING_MATERIALS,
            Stock(),plannedBuilding=mine,batches=CivConstructionBatches(865,16),
            preparationWorkplace=mine.entrance,blocksPlaced=1919,blocksRequired=3392))
    for (x in 0..3) for (z in -1..1) world.loadChunk(x,z)
    for (y in 65..67) world.getBlockAt(30,y,0).type = Material.RED_MUSHROOM_BLOCK
    world.getBlockAt(31,68,0).type = Material.RED_MUSHROOM_BLOCK
    return requireNotNull(constructionSite())
}
