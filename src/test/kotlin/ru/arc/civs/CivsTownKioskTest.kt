package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.scene.PacketDisplayScene
import ru.arc.paper.scene.SceneFrame
import ru.arc.paper.scene.ScenePart
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.util.concurrent.CompletableFuture

class CivsTownKioskTest : FunSpec({
    test("a viewer arriving before the lawn chunk gets one deferred publication without changing the map") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val world = CivsWorksiteWorldFixture("loading-court").also(paper.server::addWorld)
                val player = paper.addPlayer("CourtReader")
                world.loadChunk(-1, 0)
                player.teleport(org.bukkit.Location(world, -9.5, 65.0, 7.5))
                val town = settlementPlanCity().copy(worldId = world.uid)
                val hall = town.buildings.first().copy(bounds = CivBox(CivPosition(-4, 62, -35), CivPosition(26, 87, -1)))
                val local = CivsSettlementPlans.at(planBoardFixtureBuilding(), CivPosition(-3, 0, -3), 0)
                val board = CivsSettlementPlans.at(local, CivPosition(-10, 57, 7), 0)
                val city = town.copy(buildings = listOf(hall, board))
                val plan = CivSettlementPlan(1, 1, 56, emptyList(), emptyMap(), emptyList(), emptyList())
                val snapshot = CivPlanBoardSnapshot(city.id, city.name, civsPlanBoardLayoutKey(city), world.uid, town.center,
                    town.radius, city.buildings, emptyList(), emptyMap(), plan)
                val scheduler = TestTaskScheduler()
                val tasks = LifecycleTaskScope(scheduler)
                val frames = mutableListOf<SceneFrame<String>>()
                var requests = 0
                val plugin = paper.createSimplePlugin("CivsDeferredLawn")
                mockkConstructor(PacketDisplayScene::class, localToThread = true) {
                    every { anyConstructed<PacketDisplayScene<String>>().isValid() } returns true
                    every { anyConstructed<PacketDisplayScene<String>>().apply(capture(frames)) } returns Unit
                    val displays = mockk<PaperPacketDisplays>(relaxed = true) {
                        every { closeAsync() } returns CompletableFuture.completedFuture(null)
                    }
                    CivsPlanBoardRenderer(plugin, tasks, null, Runnable::run) {
                        requests++
                        CompletableFuture.completedFuture(snapshot)
                    }.use { renderer ->
                        renderer.javaClass.getDeclaredField("displays").apply { isAccessible = true }.set(renderer, displays)
                        fun pulse() { renderer.pulse(listOf(city)); scheduler.executeAll() }
                        world.isChunkLoaded(0, -1) shouldBe false
                        repeat(3) { pulse() }
                        frames.single().parts.none { it.key.startsWith("court-") } shouldBe true
                        world.isChunkLoaded(0, -1) shouldBe false
                        world.loadChunk(0, -1)
                        for (x in 3..7) world.getBlockAt(x, 64, -2).type = Material.GRASS_BLOCK
                        repeat(3) { pulse() }
                        frames.size shouldBe 2
                        frames.last().parts.count { it.key.startsWith("court-") } shouldBe CivsTownKiosk.PARTS
                        requests shouldBe 1
                    }
                }
                tasks.close()
            }
        }
    }

    test("a paid board down the hill gets one hall-facing bulletin, never another world building") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val world = CivsWorksiteWorldFixture("old-court").also(paper.server::addWorld)
                for (cx in -2..2) for (cz in -2..2) world.loadChunk(cx, cz)
                val town = settlementPlanCity().copy(worldId = world.uid)
                val local = town.buildings.single().copy(anchor = CivPosition(0, 0, 0), entrance = CivPosition(0, 1, 0),
                    bounds = CivBox(CivPosition(-4, -2, -35), CivPosition(26, 23, -1)))
                val board = CivsSettlementPlans.at(planBoardFixtureBuilding(), CivPosition(-3, 0, -3), 0)
                val plan = CivSettlementPlan(1, 1, 56, emptyList(), emptyMap(), emptyList(), emptyList())
                val tasks = LifecycleTaskScope(TestTaskScheduler())
                val plugin = paper.createSimplePlugin("CivsOldCourt")
                val catalog = CivsText.fromYaml(civsLocaleSource())
                val reader = PlainTextComponentSerializer.plainText()
                CivsPlanBoardRenderer(plugin, tasks, null, Runnable::run) { error("no file work") }.use { renderer ->
                    for (r in listOf(0, 90, 180, 270)) {
                        val hall = CivsSettlementPlans.at(local, town.center, r)
                        fun slot(x: Int, z: Int, h: Int = 0) = CivsWorksiteLayouts.point(hall, CivPosition(x, h, z))
                        val paid = CivsSettlementPlans.at(board, slot(-10, 7, -7), r)
                        val snapshot = CivPlanBoardSnapshot(town.id, town.name, "old", world.uid, town.center, town.radius,
                            listOf(hall, paid), emptyList(), mapOf(paid.id to listOf(hall.entrance, paid.entrance)), plan)
                        val layout = CivsPlanBoardGeometry.layout(snapshot)
                        val onAxis = CivsSettlementPlans.at(board, slot(-8, 10), (r + 180) % 360)
                        CivsTownKiosk.prepare(snapshot.copy(buildings = listOf(hall, onAxis)), layout) shouldBe null
                        CivsTownKiosk.prepare(snapshot.copy(plan = null), layout) shouldBe null
                        CivsTownKiosk.prepare(snapshot.copy(routes = mapOf(paid.id to listOf(slot(5, -2, 1)))), layout) shouldBe null
                        CivsTownKiosk.prepare(snapshot, layout.copy(patches = List(244) { layout.patches.first() })) shouldBe null
                        val preview = requireNotNull(CivsTownKiosk.prepare(snapshot, layout))
                        for (x in 3..7) slot(x, -2).let { world.getBlockAt(it.x, it.y, it.z).type = Material.GRASS_BLOCK }
                        val p = slot(5, -2, 1)
                        val block = world.getBlockAt(p.x, p.y, p.z)
                        block.type = Material.BARREL
                        preview.place(world) shouldBe null
                        block.type = Material.AIR
                        val placed = requireNotNull(preview.place(world))
                        placed.centre shouldBe p
                        placed.rotation shouldBe (r + 180) % 360
                        val rows = reader.serialize(placed.map).lines()
                        rows.size shouldBe CivsTownKiosk.HEIGHT
                        rows.all { it.length == CivsTownKiosk.WIDTH } shouldBe true
                        val news = civsPlanBoardNews(town).copy(population = 7, employed = 5)
                        val frame = renderer.frame(world, paid, snapshot, layout, catalog, news, false, null, placed)
                        frame.parts.size shouldBe layout.displayParts + CivsTownKiosk.PARTS
                        frame.parts.map { it.key }.distinct().size shouldBe frame.parts.size
                        fun label(key: String) = reader.serialize((frame.parts.single { it.key == "court-$key" } as ScenePart.Text).text)
                        label("title").contains(town.name) shouldBe true
                        label("people").contains("С работой · 5") shouldBe true
                        block.type shouldBe Material.AIR
                    }
                }
                tasks.close()
            }
        }
    }
})
