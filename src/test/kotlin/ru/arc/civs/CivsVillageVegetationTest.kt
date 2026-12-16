package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.block.Barrel
import org.bukkit.block.data.type.Leaves
import org.bukkit.inventory.ItemStack
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

private const val SIX_HOURS = 21_600_000L

class CivsVillageVegetationTest : FunSpec({
    for (red in listOf(true, false)) test("a paid cut clears just its giant mushroom, including the stem, red=$red") {
        VillageVegetationFixture().use { h ->
            val mushroom = h.mushroom(-5, red)
            val neighbour = h.mushroom(if (red) 0 else 2, red)
            val cut = if (red) mushroom.keys.filter { it.x in -5..-4 && it.z == -7 }
                else mushroom.keys.filter { it.x == -5 && it.y >= 66 }
            val original = mushroom - cut.toSet()
            h.recordCuts(cut)
            h.startCapture()
            h.finishCapture()
            h.drain()
            h.notifications shouldBe original.keys
            mushroom.keys.forEach { h.type(it) shouldBe Material.AIR }
            neighbour.forEach { (p, type) -> h.type(p) shouldBe type }
            h.type(CivPosition(-5, 63, -5)) shouldBe Material.DIRT
        }
    }

    test("a blocked cap, missing chunk or unproved hole preserves the whole remainder and its proof") {
        VillageVegetationFixture().use { h ->
            val mushroom = h.mushroom(-1, true)
            val cut = CivPosition(-1, 68, -7)
            val protected = CivPosition(1, 69, -5)
            val remaining = mushroom - cut
            h.recordCuts(listOf(cut))
            fun attempt(interrupt: () -> Unit = {}) {
                h.restartOwner()
                h.startCapture()
                h.finishCapture()
                interrupt()
                h.drain()
                h.notifications shouldBe emptySet()
            }
            h.blocked += protected
            attempt()
            h.blocked.clear()
            h.denied += protected
            attempt()
            h.denied.clear()
            attempt { h.unloadChunk(0, -1) }
            h.isChunkLoaded(0, -1) shouldBe false
            h.loadChunk(0, -1)
            remaining.forEach { (p, type) -> h.type(p) shouldBe type }
            h.put(protected, Material.AIR)
            attempt()
            h.put(protected, Material.RED_MUSHROOM_BLOCK)
            val attachment = protected.copy(y = 70)
            attempt { h.put(attachment, Material.OAK_PLANKS) }
            h.put(attachment, Material.AIR)
            val hall = h.city.buildings.single()
            val signed = h.retained.getValue(hall.id)
            h.retained[hall.id] = signed.copy(blocks = listOf(CivPlanBlock(protected, "minecraft:air",
                "minecraft:red_mushroom_block")))
            attempt()
            h.retained[hall.id] = signed
            attempt { h.put(protected, Material.BARREL) }
            h.type(protected) shouldBe Material.BARREL
            h.put(protected, Material.RED_MUSHROOM_BLOCK)
            h.restartOwner()
            h.startCapture()
            h.finishCapture()
            h.drain()
            h.notifications shouldBe remaining.keys
        }
    }

    test("many paid cuts schedule one idle sweep and a new owner recognises just its interrupted slices") {
        VillageVegetationFixture().use { h ->
            h.startCapture()
            h.finishCapture()
            h.drain()
            val mushroom = h.mushroom(-5, true)
            val cut = mushroom.keys.filter { it.x in -5..-4 && it.z == -7 }
            cut.size shouldBe 6
            h.recordCuts(cut)
            h.city = h.city.copy(constructionQueue = listOf(h.city.buildings.single().id))
            repeat(cut.size) {
                h.owner.mushroomCut(h.city.id)
                h.owner.pulse(listOf(h.city))
            }
            h.planLoads shouldBe 1
            h.city = h.city.copy(constructionQueue = emptyList())
            h.startCapture()
            h.finishCapture()
            h.planLoads shouldBe 2
            repeat(2) { h.owner.pulse(listOf(h.city)) }
            h.notifications.size shouldBe 8
            h.restartOwner()
            h.startCapture()
            h.finishCapture()
            h.drain()
            h.notifications shouldBe mushroom.keys - cut.toSet()
            h.startCapture()
            h.planLoads shouldBe 3
            h.pending.size shouldBe 0
        }
    }

    test("a signed cut cannot extend cleanup into a building, outside the settlement or through a stale witness") {
        VillageVegetationFixture().use { h ->
            val mushroom = h.mushroom(-5, false)
            val cut = CivPosition(-4, 70, -5)
            h.recordCuts(listOf(cut))
            val city = h.city
            val hall = city.buildings.single()
            val journal = h.retained.getValue(hall.id)
            val edge = CivPosition(-8, 70, -5)
            fun guarded() {
                h.restartOwner()
                h.startCapture()
                h.finishCapture()
                h.drain()
                h.notifications shouldBe emptySet()
            }
            h.city = city.copy(radius = 7)
            guarded()
            h.city = city.copy(buildings = city.buildings + hall.copy(id = UUID(1, 23), bounds = CivBox(edge, edge),
                anchor = edge, phase = BuildingPhase.SITE))
            guarded()
            h.city = city
            h.retained[hall.id] = journal.copy(cityId = UUID(1, 24))
            guarded()
            h.retained[hall.id] = journal
            h.put(cut, Material.STONE)
            guarded()
            // A later authored cell in the same journal can legitimately cover the original terrain cut.
            h.retained[hall.id] = journal.copy(blocks = listOf(CivPlanBlock(cut, "minecraft:air", "minecraft:stone")))
            h.restartOwner()
            h.startCapture()
            h.finishCapture()
            h.drain()
            h.notifications shouldBe mushroom.keys - cut
            h.type(cut) shouldBe Material.STONE
            h.type(edge) shouldBe Material.AIR
        }
    }

    fun log(x: Int, y: Int, z: Int) = CivVegetationCell(CivPosition(x, y, z), "minecraft:oak_log[axis=y]", true, false)
    fun leaf(x: Int, y: Int, z: Int) = CivVegetationCell(CivPosition(x, y, z),
        "minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]", false, true)

    test("natural crown identifies its connected trunk and unproven timber stays intact") {
        val cells = listOf(log(0, 64, 0), log(0, 65, 0), leaf(1, 65, 0), leaf(2, 65, 0), log(9, 64, 9))
        val selected = civsVillageVegetationCandidates(cells.associateBy { it.position })
        selected.toSet() shouldBe cells.take(4).toSet()
        selected.take(2).all { it.log } shouldBe true
    }

    test("a retained natural before image identifies a stump without making arbitrary logs removable") {
        val stump = log(0, 64, 0)
        val other = log(3, 64, 0)
        val found = listOf(stump, other).associateBy { it.position }
        civsVillageVegetationCandidates(found) shouldBe emptyList()
        civsVillageVegetationCandidates(found, mapOf(stump.position to stump.before)) shouldBe listOf(stump)
        civsVillageVegetationCandidates(found, mapOf(stump.position to "minecraft:birch_log[axis=y]")) shouldBe emptyList()
    }

    for (dense in listOf(false, true))
    test("material filtering retains exact detached selection and protections dense=$dense") {
        VillageVegetationFixture().use { h ->
            val authoredRoot = CivPosition(0, 64, 0)
            val pendingRoot = CivPosition(-4, 64, -4)
            val siteRoot = CivPosition(6, 64, 6)
            val roots = if (dense) (-6..6 step 2).flatMap { x ->
                (-6..6 step 2).map { z -> CivPosition(x, 64, z) }
            } else listOf(authoredRoot, pendingRoot, siteRoot, CivPosition(6, 64, -6))
            val trees = roots.associateWith(h::tree)
            val hall = h.city.buildings.single()
            h.retained[hall.id] = CivPlacementPlan(hall.id, h.city.id, h.city.worldId, hall,
                trees.getValue(authoredRoot).mapIndexed { i, p ->
                    CivPlanBlock(p, "minecraft:air", if (i == 4) "minecraft:oak_leaves" else "minecraft:oak_log[axis=y]")
                })
            val job = CivForestryJob(UUID(0, 93), pendingRoot, "OAK_SAPLING", listOf(pendingRoot),
                listOf("minecraft:oak_log[axis=y]", "minecraft:oak_leaves"),
                (0..4).map { y -> 15 or (15 shl 5) or (y shl 10) or (if (y == 4) 1 shl 16 else 0) })
            h.city = h.city.copy(buildings = h.city.buildings + hall.copy(id = UUID(0, 94),
                anchor = siteRoot, entrance = siteRoot.copy(z = 7),
                phase = BuildingPhase.SITE, bounds = CivBox(siteRoot, siteRoot.copy(y = 68))),
                forestryJobs = mapOf(hall.id.toString() to job))
            val barrel = CivPosition(-5, 64, 5)
            h.put(barrel, Material.BARREL)

            h.startCapture()
            // This tree is absent from the immutable snapshot and must wait for a later sweep.
            val later = h.tree(CivPosition(5, 64, -5))
            h.finishCapture()
            if (dense) {
                h.owner.pulse(listOf(h.city))
                h.notifications.size shouldBe 64
                h.planLoads shouldBe 1
            }
            h.drain()

            val protectedRoots = roots.filter { it.x in -2..2 && it.z in -2..2 }.toSet() + setOf(pendingRoot, siteRoot)
            val removed = trees.filterKeys { it !in protectedRoots }.values.flatten().toSet()
            h.notifications shouldBe removed
            removed.forEach { h.type(it) shouldBe Material.AIR }
            (protectedRoots.map(trees::getValue) + listOf(later)).forEach { tree ->
                tree.forEachIndexed { i, p -> h.type(p) shouldBe if (i == 4) Material.OAK_LEAVES else Material.OAK_LOG }
            }
            h.type(barrel) shouldBe Material.BARREL
            h.city.revision shouldBe 0
        }
    }

    for (oldPlan in listOf(false, true)) test("new interior trees survive in an active building oldPlan=$oldPlan") {
        VillageVegetationFixture().use { h ->
            val initial = h.city.buildings.single()
            val expansion = CivPosition(3, 64, 0)
            if (oldPlan) h.retained[initial.id] = CivPlacementPlan(initial.id, h.city.id, h.city.worldId, initial,
                listOf(CivPlanBlock(initial.anchor, "minecraft:air", "minecraft:stone")))
            h.city = h.city.copy(buildings = listOf(initial.copy(level = 3, schematicId = "test-level3",
                bounds = initial.bounds.copy(max = initial.bounds.max.copy(x = expansion.x)))))
            val inside = h.tree(expansion)
            h.put(expansion.copy(y = 63), Material.DIRT)
            val outside = h.tree(CivPosition(5, 64, 5))

            h.startCapture()
            h.finishCapture()
            h.drain()

            inside.forEachIndexed { i, p ->
                h.type(p) shouldBe if (i == inside.lastIndex) Material.OAK_LEAVES else Material.OAK_LOG
            }
            outside.forEach { h.type(it) shouldBe Material.AIR }
            h.notifications shouldBe outside.toSet()
        }
    }

    test("a footprint expansion between capture and apply protects newly covered vegetation") {
        VillageVegetationFixture().use { h ->
            val hall = h.city.buildings.single()
            val tree = h.tree(CivPosition(3, 64, 0))
            h.startCapture()
            h.finishCapture()
            h.city = h.city.copy(buildings = listOf(hall.copy(bounds = hall.bounds.copy(max = hall.bounds.max.copy(x = 3)))))
            h.drain()

            tree.forEachIndexed { i, p -> h.type(p) shouldBe if (i == tree.lastIndex) Material.OAK_LEAVES else Material.OAK_LOG }
            h.notifications shouldBe emptySet()
        }
    }

    test("a changed retained plan fences an already captured sweep and a fresh capture can proceed") {
        VillageVegetationFixture().use { h ->
            val tree = h.tree(CivPosition(5, 64, 5))
            h.startCapture()
            h.finishCapture()
            h.planGeneration++
            h.owner.pulse(listOf(h.city))
            h.notifications shouldBe emptySet()
            tree.forEach { h.type(it).isAir shouldBe false }

            h.now = 59_999
            h.startCapture()
            h.pending.size shouldBe 0
            h.planLoads shouldBe 1
            h.now = 60_000
            h.startCapture()
            h.finishCapture()
            h.drain()
            h.notifications shouldBe tree.toSet()
            tree.forEach { h.type(it) shouldBe Material.AIR }
        }
    }

    test("a retained construction cut clears only a detached branch with no live or paid continuation") {
        VillageVegetationFixture().use { h ->
            val hall = h.city.buildings.single()
            val timber = "minecraft:oak_log[axis=x]"
            val naturalLeaf = "minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]"
            val cut = CivPosition(2, 68, -2)
            val livingCut = cut.copy(z = 2)
            val paidCut = livingCut.copy(x = -2)
            val branch = listOf(cut.copy(x = 3), cut.copy(x = 4))
            val rooted = livingCut.copy(x = 3)
            val paidApproach = paidCut.copy(x = -3)
            val paid = paidCut.copy(x = -4)
            val orphan = CivPosition(5, 68, 5)
            val persistent = orphan.copy(y = 69)
            val annex = hall.copy(id = UUID(0, 12), bounds = CivBox(paid, paid))
            h.city = h.city.copy(buildings = h.city.buildings + annex)
            h.retained[hall.id] = CivPlacementPlan(hall.id, h.city.id, h.city.worldId, hall,
                listOf(cut, livingCut, paidCut).flatMap {
                    listOf(CivPlanBlock(it, timber, "minecraft:air"),
                        CivPlanBlock(it.copy(y = it.y + 1), naturalLeaf, "minecraft:air"))
                })
            h.retained[annex.id] = CivPlacementPlan(annex.id, h.city.id, h.city.worldId, annex,
                listOf(CivPlanBlock(paid, "minecraft:air", timber)))
            (branch + listOf(rooted, paidApproach, paid)).forEach { h.put(it, timber) }
            for (y in 64..67) h.put(rooted.copy(y = y), Material.OAK_LOG)
            h.put(rooted.copy(y = 63), Material.DIRT)
            h.put(orphan, naturalLeaf)
            h.put(persistent, "minecraft:oak_leaves[distance=7,persistent=true,waterlogged=false]")

            h.startCapture()
            h.finishCapture()
            // A fresh native support after the detached capture must block the entire branch.
            val laterSupport = branch.last().copy(y = branch.last().y - 1)
            h.put(laterSupport, Material.STONE)
            h.drain()
            branch.forEach { h.type(it) shouldBe Material.OAK_LOG }
            h.put(laterSupport, Material.AIR)

            h.now = SIX_HOURS
            h.startCapture()
            h.finishCapture()
            h.drain()
            branch.forEach { h.type(it) shouldBe Material.AIR }
            listOf(rooted, paidApproach, paid).forEach { h.type(it) shouldBe Material.OAK_LOG }
            h.type(orphan) shouldBe Material.AIR
            h.type(persistent) shouldBe Material.OAK_LEAVES
            h.notifications shouldBe (branch + orphan).toSet()
        }
    }

    test("a detached stump capture rechecks newly attached support geometry before removal") {
        VillageVegetationFixture().use { h ->
            val stump = CivPosition(-5, 64, -5)
            h.put(stump.copy(y = 63), Material.DIRT)
            h.put(stump, Material.OAK_LOG)
            h.startCapture()
            h.finishCapture()
            h.put(stump.copy(y = 65), Material.BARREL)
            h.drain()
            h.type(stump) shouldBe Material.OAK_LOG
            h.type(stump.copy(y = 65)) shouldBe Material.BARREL
            h.notifications shouldBe emptySet()
        }
    }

    test("vegetation sweep preserves the tree of a native nest and clears only unsupported snow") {
        VillageVegetationFixture().use { h ->
            val root = CivPosition(-5, 64, -5)
            val tree = h.tree(root)
            val nest = root.copy(y = 65, z = -6)
            h.put(nest, "minecraft:bee_nest[facing=north,honey_level=5]")
            val orphan = CivPosition(5, 71, -5)
            val grounded = orphan.copy(x = 4, y = 64)
            val gainedSupport = orphan.copy(x = 3)
            h.put(orphan, Material.SNOW)
            h.put(grounded, Material.SNOW)
            h.put(gainedSupport, Material.SNOW)
            h.startCapture()
            h.finishCapture()
            h.put(gainedSupport.copy(y = gainedSupport.y - 1), Material.STONE)
            h.drain()
            tree.forEachIndexed { i, cell ->
                h.type(cell) shouldBe if (i == tree.lastIndex) Material.OAK_LEAVES else Material.OAK_LOG
            }
            h.type(nest) shouldBe Material.BEE_NEST
            h.type(orphan) shouldBe Material.AIR
            h.type(grounded) shouldBe Material.SNOW
            h.type(gainedSupport) shouldBe Material.SNOW
            h.notifications shouldBe setOf(orphan)
        }
    }

    test("village scope covers spatial plan and outlying buildings while respecting its territory") {
        val building = CivBuilding(UUID(0, 1), BuildingType.TOWN_HALL, 1, CivPosition(0, 64, 0), 0, "test",
            CivBox(CivPosition(-3, 63, -3), CivPosition(3, 68, 3)), CivPosition(0, 64, 4), BuildingPhase.ACTIVE)
        val city = Settlement(UUID(0, 2), UUID(0, 3), "Village", UUID(0, 4), CivPosition(0, 64, 0), 80,
            "nordic", Stock(), listOf(building), emptyList(), autonomy = CivAutonomy(layoutHalfWidth = 24))
        civsVillageVegetationColumn(city, 24, -24) shouldBe true
        civsVillageVegetationColumn(city, 25, 0) shouldBe false
        val edge = building.copy(id = UUID(0, 5), bounds = CivBox(CivPosition(30, 63, 0), CivPosition(35, 69, 5)))
        civsVillageVegetationColumn(city.copy(buildings = city.buildings + edge), 37, 0) shouldBe true
        civsVillageVegetationColumn(city.copy(radius = 12), 13, 0) shouldBe false
        civsVillageVegetationArea(city.copy(autonomy = null)) shouldBe null
        city.autonomy?.paused shouldBe false
        civsVillageVegetationColumn(city.copy(autonomy = city.autonomy?.copy(paused = true)), 24, 0) shouldBe true
    }

    test("completed sweep keeps its next journal read six hours away even after removing trees") {
        VillageVegetationFixture().use { h ->
            val first = h.tree(CivPosition(-5, 64, -5))
            h.startCapture()
            h.finishCapture()
            h.drain()
            first.forEach { h.type(it) shouldBe Material.AIR }
            h.planLoads shouldBe 1

            val next = h.tree(CivPosition(5, 64, 5))
            for (now in listOf(1_001L, 120_001L, SIX_HOURS - 1)) {
                h.now = now
                h.startCapture()
                h.pending.size shouldBe 0
                h.planLoads shouldBe 1
                next.forEach { h.type(it).isAir shouldBe false }
            }
            h.now = SIX_HOURS
            h.startCapture()
            h.finishCapture()
            h.drain()
            h.planLoads shouldBe 2
            next.forEach { h.type(it) shouldBe Material.AIR }
        }
    }

    test("a sweep waits for loaded chunks before reading plans") {
        VillageVegetationFixture().use { h ->
            val tree = h.tree(CivPosition(-5, 64, -5))
            h.unloadArea()
            h.startCapture()
            h.planLoads shouldBe 0
            h.pending.size shouldBe 0
            h.loadArea()
            h.now = 59_999
            h.startCapture()
            h.planLoads shouldBe 0
            h.now = 60_000
            h.startCapture()
            h.finishCapture()
            h.drain()
            h.planLoads shouldBe 1
            tree.forEach { h.type(it) shouldBe Material.AIR }
        }
    }

    test("a queued snapshot yields to the shared budget and rejects a replaced settlement footprint") {
        VillageVegetationFixture(nativeSteps = 1).use { h ->
            val original = h.city
            val tree = h.tree(CivPosition(-5, 64, -5))
            h.owner.pulse(listOf(h.city))
            h.tick(1)
            h.planLoads shouldBe 0
            h.captureAttempts shouldBe 0

            h.city = h.city.copy(radius = 7)
            h.tick(4)
            h.planLoads shouldBe 0
            h.captureAttempts shouldBe 0
            h.notifications shouldBe emptySet()

            h.now = 60_000
            h.city = original
            h.startCapture()
            h.finishCapture()
            h.drain()
            h.notifications shouldBe tree.toSet()
        }
    }

    test("an unloaded chunk is skipped when applying a captured sweep") {
        VillageVegetationFixture().use { h ->
            val unavailable = h.tree(CivPosition(-5, 64, -5))
            val available = h.tree(CivPosition(5, 64, 5))
            h.startCapture()
            h.unloadChunk(-1, -1)
            h.finishCapture()
            h.drain()

            h.isChunkLoaded(-1, -1) shouldBe false
            h.notifications shouldBe available.toSet()
            h.loadArea()
            unavailable.forEach { h.type(it).isAir shouldBe false }
        }
    }

    test("an expanded settlement captures loaded vegetation beyond its founding radius") {
        VillageVegetationFixture(nativeSteps = 64).use { h ->
            val hall = h.city.buildings.single().copy(level = 2)
            val anchor = CivPosition(144, 64, 0)
            val house = hall.copy(id = UUID(0, 7), type = BuildingType.HOUSE, level = 1, anchor = anchor,
                bounds = CivBox(anchor, anchor.copy(x = 146, y = 68, z = 2)), entrance = anchor.copy(z = 3))
            h.city = h.city.copy(radius = 160, buildings = listOf(hall, house))
            val root = CivPosition(136, 64, 5)
            h.loadChunk(root.x shr 4, root.z shr 4)
            val tree = h.tree(root)

            h.owner.pulse(listOf(h.city))
            h.tick(1)
            h.planLoads shouldBe 0
            h.tick(7)
            h.finishCapture()
            h.drain()

            h.planLoads shouldBe 1
            h.notifications shouldBe tree.toSet()
            tree.forEach { h.type(it) shouldBe Material.AIR }
        }
    }

    test("a rejected capture releases preparation and the next sweep can clear the tree") {
        VillageVegetationFixture().use { h ->
            val tree = h.tree(CivPosition(-5, 64, -5))
            h.rejectCaptures = 1
            h.startCapture()
            h.pending.size shouldBe 0
            h.now = 59_999
            h.startCapture()
            h.planLoads shouldBe 1
            h.now = 60_000
            h.startCapture()
            h.finishCapture()
            h.drain()
            h.captureAttempts shouldBe 2
            tree.forEach { h.type(it) shouldBe Material.AIR }
            h.notifications shouldBe tree.toSet()
        }
    }

    test("a temporarily blocked trunk retains its proof through the crown across a fresh owner") {
        VillageVegetationFixture().use { h ->
            val root = CivPosition(-5, 64, -5)
            val tree = h.tree(root)
            val independent = h.tree(CivPosition(5, 64, -5))
            h.blocked += root
            h.startCapture()
            h.finishCapture()
            h.drain()
            tree.forEachIndexed { i, p -> h.type(p) shouldBe if (i == tree.lastIndex) Material.OAK_LEAVES else Material.OAK_LOG }
            independent.forEach { h.type(it) shouldBe Material.AIR }
            h.notifications shouldBe independent.toSet()
            h.blocked.clear()
            h.restartOwner()
            h.startCapture()
            h.finishCapture()
            h.drain()
            tree.forEach { h.type(it) shouldBe Material.AIR }
            h.notifications shouldBe (tree + independent).toSet()
        }
    }

    test("a delayed old capture cannot clear the productive grove of a newly added forester") {
        VillageVegetationFixture().use { h ->
            val tree = h.tree(CivPosition(-5, 64, -5))
            h.startCapture()
            val mill = h.city.buildings.single().copy(id = UUID(0, 9), type = BuildingType.FORESTER,
                anchor = CivPosition(4, 64, 4), bounds = CivBox(CivPosition(4, 63, 4), CivPosition(5, 69, 5)),
                entrance = CivPosition(4, 64, 6), control = null,
                schematicId = "civs/minecolonies/nordic/fundamentals/lumberjack1")
            requireNotNull(CivsWorksiteLayouts.site(mill)).has("forester") shouldBe true
            h.city = h.city.copy(buildings = h.city.buildings + mill)
            h.finishCapture()
            h.owner.pulse(listOf(h.city)) // Discard the old protection frame before any native writes.
            h.notifications shouldBe emptySet()
            h.now = 60_000
            h.startCapture()
            h.finishCapture()
            h.drain()
            tree.forEachIndexed { i, p -> h.type(p) shouldBe if (i == tree.lastIndex) Material.OAK_LEAVES else Material.OAK_LOG }
            h.notifications shouldBe emptySet()
            h.captureAttempts shouldBe 2
        }
    }

    test("founding and paid work postpone sweeps while unqueued sites still protect their bounds") {
        VillageVegetationFixture().use { h ->
            val hall = h.city.buildings.single()
            val constructing = hall.copy(id = UUID(0, 10), phase = BuildingPhase.CONSTRUCTING,
                bounds = CivBox(CivPosition(-5, 64, -5), CivPosition(-5, 65, -5)))
            val planned = hall.copy(id = UUID(0, 11),
                bounds = CivBox(CivPosition(-5, 67, -5), CivPosition(-5, 68, -5)))
            h.city = h.city.copy(buildings = h.city.buildings + constructing,
                construction = CivConstruction(UUID(0, 12), planned.id, 1, 1, 0,
                    ConstructionPhase.CONSTRUCTING, Stock(), plannedBuilding = planned))
            val leaves = (-5..-4).flatMap { x -> (63..70).map { y -> CivPosition(x, y, -5) } }
            leaves.forEach { h.put(it, Material.OAK_LEAVES) }
            h.startCapture()
            h.planLoads shouldBe 0
            h.pending.size shouldBe 0
            leaves.forEach { h.type(it) shouldBe Material.OAK_LEAVES }

            val site = constructing.copy(phase = BuildingPhase.SITE)
            h.city = h.city.copy(construction = null, buildings = listOf(hall.copy(phase = BuildingPhase.SITE), site))
            h.startCapture()
            h.planLoads shouldBe 0
            h.city = h.city.copy(buildings = listOf(hall, site, planned), constructionQueue = listOf(site.id))
            h.startCapture()
            h.planLoads shouldBe 0

            h.city = h.city.copy(constructionQueue = emptyList())
            h.startCapture()
            h.finishCapture()
            h.drain()
            h.planLoads shouldBe 1
            val protectedCells = leaves.filter { it.x == -5 && it.y in setOf(64, 65, 67, 68) }.toSet()
            leaves.forEach { h.type(it) shouldBe if (it in protectedCells) Material.OAK_LEAVES else Material.AIR }
            h.notifications shouldBe leaves.toSet() - protectedCells
        }
    }

    test("a detached sweep clears natural trees and preserves authored timber leaves inventories and denied cells") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            val plugin = paper.createSimplePlugin("VillageVegetationTest")
            val world = CivsWorksiteWorldFixture("village-vegetation")
            paper.server.addWorld(world)
            for (x in -1..0) for (z in -1..0) world.loadChunk(x, z)
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val hall = CivBuilding(UUID(0, 1), BuildingType.TOWN_HALL, 1, CivPosition(0, 64, 0), 0, "test",
                CivBox(CivPosition(-2, 63, -2), CivPosition(2, 69, 2)), CivPosition(0, 64, 3),
                BuildingPhase.ACTIVE, CivPosition(1, 64, 0))
            val city = Settlement(UUID(0, 2), UUID(0, 3), "Village", world.uid, CivPosition(0, 64, 0), 8,
                "nordic", Stock(), listOf(hall), emptyList(), inventory = CivInventory(CivStorageMode.PHYSICAL),
                autonomy = CivAutonomy(layoutHalfWidth = 6))
            fun put(p: CivPosition, material: Material) { world.getBlockAt(p.x, p.y, p.z).type = material }
            val trunk = listOf(CivPosition(-3, 64, 0), CivPosition(-3, 65, 0))
            val crown = CivPosition(-3, 66, 0)
            val authored = CivPosition(1, 64, 1)
            val placedLeaf = CivPosition(3, 66, 0)
            val denied = listOf(CivPosition(4, 64, 4), CivPosition(4, 65, 4), CivPosition(4, 66, 4))
            val stump = CivPosition(-5, 64, 3)
            val cherryStump = CivPosition(-5, 64, 5)
            val strippedTimber = CivPosition(-3, 64, 5)
            val support = CivPosition(-5, 64, 0)
            val timberOnStone = CivPosition(-5, 64, -3)
            listOf(stump, support, timberOnStone).forEach { put(it, Material.OAK_LOG) }
            put(cherryStump, Material.CHERRY_LOG)
            put(strippedTimber, Material.STRIPPED_OAK_LOG)
            listOf(stump, cherryStump, strippedTimber, support, authored).forEach { put(it.copy(y = it.y - 1), Material.DIRT) }
            put(support.copy(y = support.y + 1), Material.BARREL)
            put(timberOnStone.copy(y = timberOnStone.y - 1), Material.STONE)
            (trunk + authored + denied.take(2)).forEach { put(it, Material.OAK_LOG) }
            listOf(crown, placedLeaf, denied.last()).forEach { put(it, Material.OAK_LEAVES) }
            world.getBlockAt(placedLeaf.x, placedLeaf.y, placedLeaf.z).let { block ->
                block.blockData = (block.blockData as Leaves).also { it.isPersistent = true }
            }
            val control = requireNotNull(hall.control)
            put(control, Material.BARREL)
            val inventory = (world.getBlockAt(control.x, control.y, control.z).state as Barrel).inventory
            inventory.setItem(26, ItemStack(Material.BREAD, 37))
            val original = inventory.storageContents.map { it?.clone() }
            val authoredData = world.getBlockAt(authored.x, authored.y, authored.z).blockData.asString
            val retained = CivPlacementPlan(hall.id, city.id, world.uid, hall,
                listOf(CivPlanBlock(authored, "minecraft:air", authoredData)))
            val pending = ArrayDeque<Runnable>()
            val notifications = mutableSetOf<CivPosition>()
            CivsVillageVegetation(plugin, tasks, Executor { pending += it },
                { CompletableFuture.completedFuture(CivVegetationPlanCapture(listOf(retained)) { true }) }, { city }, { _, block -> block.x != 4 }, { _, _ -> false }, { _, _ -> false },
                { _, positions -> notifications += positions }, clock = { 0L }).use { owner ->
                owner.pulse(listOf(city))
                repeat(5) { paper.server.scheduler.performOneTick() }
                pending.size shouldBe 1
                val background = Thread(pending.removeFirst(), "vegetation-detached-test")
                background.start()
                background.join(10_000)
                background.isAlive shouldBe false
                paper.server.scheduler.performOneTick()
                repeat(30) { owner.pulse(listOf(city)); paper.server.scheduler.performOneTick() }
                (trunk + crown + stump + cherryStump).forEach { world.getBlockAt(it.x, it.y, it.z).type shouldBe Material.AIR }
                world.getBlockAt(strippedTimber.x, strippedTimber.y, strippedTimber.z).type shouldBe Material.STRIPPED_OAK_LOG
                world.getBlockAt(support.x, support.y, support.z).type shouldBe Material.OAK_LOG
                world.getBlockAt(timberOnStone.x, timberOnStone.y, timberOnStone.z).type shouldBe Material.OAK_LOG
                world.getBlockAt(authored.x, authored.y, authored.z).blockData.asString shouldBe authoredData
                world.getBlockAt(placedLeaf.x, placedLeaf.y, placedLeaf.z).type shouldBe Material.OAK_LEAVES
                denied.forEachIndexed { index, p -> world.getBlockAt(p.x, p.y, p.z).type shouldBe
                    if (index == 2) Material.OAK_LEAVES else Material.OAK_LOG }
                inventory.storageContents.toList() shouldBe original
                notifications shouldBe (trunk + crown + stump + cherryStump).toSet()
                city.revision shouldBe 0
                city.stock shouldBe Stock()
                pending.size shouldBe 0
            }
            tasks.close()
        }
    }
})

private class VillageVegetationFixture(private val nativeSteps: Int = 4) : AutoCloseable {
    private val paper = MockBukkitTestRuntime.open(CivsWorksiteServerFixture())
    private val plugin = paper.createSimplePlugin("VillageVegetationRegression")
    private val world = CivsWorksiteWorldFixture("village-vegetation-regression").also(paper.server::addWorld)
    private val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
    private val work = BudgetedTaskQueue(tasks, maximumSteps = nativeSteps, nanoTime = { 0L })
    var city = Settlement(UUID(0, 2), UUID(0, 3), "Village", world.uid, CivPosition(0, 64, 0), 8,
        "nordic", Stock(), listOf(CivBuilding(UUID(0, 1), BuildingType.TOWN_HALL, 1, CivPosition(0, 64, 0), 0, "test",
            CivBox(CivPosition(-2, 63, -2), CivPosition(2, 69, 2)), CivPosition(0, 64, 3), BuildingPhase.ACTIVE)),
        emptyList(), autonomy = CivAutonomy(layoutHalfWidth = 6))
    var now = 0L
    var rejectCaptures = 0
    var captureAttempts = 0
    var planGeneration = 0
    var planLoads = 0
        private set
    val pending = ArrayDeque<Runnable>()
    val blocked = hashSetOf<CivPosition>()
    val denied = hashSetOf<CivPosition>()
    val notifications = hashSetOf<CivPosition>()
    val retained = hashMapOf<UUID, CivPlacementPlan>()
    var owner = newOwner()
        private set

    init { loadArea() }

    fun loadArea() { for (x in -1..0) for (z in -1..0) world.loadChunk(x, z) }

    fun unloadArea() { for (x in -1..0) for (z in -1..0) world.unloadChunk(x, z) }

    fun loadChunk(x: Int, z: Int) { world.loadChunk(x, z) }

    fun unloadChunk(x: Int, z: Int) { world.unloadChunk(x, z) }

    fun isChunkLoaded(x: Int, z: Int): Boolean = world.isChunkLoaded(x, z)

    private fun newOwner() = CivsVillageVegetation(plugin, tasks, Executor {
        captureAttempts++
        if (rejectCaptures > 0) { rejectCaptures--; throw RejectedExecutionException("full fixture queue") }
        pending += it
    }, { current ->
        planLoads++
        val generation = planGeneration
        val plans = current.buildings.filter { it.phase == BuildingPhase.ACTIVE }.mapNotNull { retained[it.id] }
        CompletableFuture.completedFuture(CivVegetationPlanCapture(plans) { planGeneration == generation })
    }, { city }, { _, block -> CivPosition(block.x, block.y, block.z) !in denied }, { _, p -> p in blocked }, { _, _ -> false },
        { _, positions -> notifications += positions }, clock = { now }, nanoTime = { 0L }, nativeWork = work)

    fun tree(root: CivPosition): List<CivPosition> = ((0..3).map { root.copy(y = root.y + it) } +
        root.copy(y = root.y + 4)).also { cells -> cells.forEachIndexed { i, p ->
        world.getBlockAt(p.x, p.y, p.z).type = if (i == cells.lastIndex) Material.OAK_LEAVES else Material.OAK_LOG
    } }

    fun type(p: CivPosition): Material = world.getBlockAt(p.x, p.y, p.z).type

    fun put(p: CivPosition, material: Material) { world.getBlockAt(p.x, p.y, p.z).type = material }

    fun put(p: CivPosition, state: String) { world.getBlockAt(p.x, p.y, p.z).blockData = Bukkit.createBlockData(state) }

    fun mushroom(x: Int, red: Boolean): Map<CivPosition, Material> {
        city = city.copy(radius = 10, autonomy = CivAutonomy(layoutHalfWidth = 10))
        put(CivPosition(x, 63, -5), Material.DIRT)
        val top = if (red) listOf("###", "###", "###")
            else listOf(".#####.") + List(5) { "#######" } + ".#####."
        val skirt = listOf(".###.", "#...#", "#...#", "#...#", ".###.")
        return buildMap {
            for (y in 64..69) put(CivPosition(x, y, -5), Material.MUSHROOM_STEM)
            for (y in (if (red) 67 else 70)..70) {
                val rows = if (y == 70) top else skirt
                val radius = rows.size / 2
                rows.forEachIndexed { dz, row -> row.forEachIndexed { dx, cell ->
                    if (cell == '#') put(CivPosition(x + dx - radius, y, -5 + dz - radius),
                        if (red) Material.RED_MUSHROOM_BLOCK else Material.BROWN_MUSHROOM_BLOCK)
                } }
            }
        }.also { cells -> cells.forEach { (p, type) -> put(p, type) } }
    }

    fun recordCuts(cut: List<CivPosition>) {
        val hall = city.buildings.single()
        val cells = cut.map { p ->
            val before = world.getBlockAt(p.x, p.y, p.z).blockData.asString
            put(p, Material.AIR)
            CivPlanBlock(p, before, "minecraft:air")
        }
        retained[hall.id] = CivPlacementPlan(hall.id, city.id, city.worldId, hall, emptyList(),
            terrain = CivTerraformPlan(CivBox(CivPosition(-10, 63, -10), CivPosition(10, 70, 10)), cells,
                listOf(hall.entrance), 63, cells.size, 0))
    }

    fun tick(count: Int) { repeat(count) { paper.server.scheduler.performOneTick() } }

    fun startCapture() { owner.pulse(listOf(city)); tick((4 + nativeSteps - 1) / nativeSteps + 1) }

    fun finishCapture() {
        pending.size shouldBe 1
        val worker = Thread(pending.removeFirst(), "vegetation-regression-worker")
        worker.start()
        worker.join(10_000)
        worker.isAlive shouldBe false
        paper.server.scheduler.performOneTick()
    }

    fun drain() { repeat(4) { owner.pulse(listOf(city)); paper.server.scheduler.performOneTick() } }

    fun restartOwner() { owner.close(); owner = newOwner() }

    override fun close() { owner.close(); work.close(); tasks.close(); paper.close() }
}
