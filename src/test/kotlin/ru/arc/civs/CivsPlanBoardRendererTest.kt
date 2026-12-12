package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.scene.PacketDisplayScene
import ru.arc.paper.scene.SceneFrame
import ru.arc.paper.scene.ScenePart
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

class CivsPlanBoardRendererTest : FunSpec({
    test("a bulletin refresh reuses the drawn routes until the map or its placement changes") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("CivsBoardRefresh")
            val player = paper.addPlayer("BoardReader")
            val scheduler = TestTaskScheduler()
            val tasks = LifecycleTaskScope(scheduler)
            val anchor = player.location.let { CivPosition(it.blockX, it.blockY, it.blockZ) }
            val board = planBoardFixtureBuilding().copy(anchor = anchor)
            player.location.chunk.load()
            val frames = mutableListOf<SceneFrame<String>>()
            var fail = false
            mockkConstructor(PacketDisplayScene::class, localToThread = true) {
                every { anyConstructed<PacketDisplayScene<String>>().isValid() } returns true
                every { anyConstructed<PacketDisplayScene<String>>().apply(capture(frames)) } answers {
                    check(!fail) { "scene reset" }
                }
                val displays = mockk<PaperPacketDisplays>(relaxed = true) {
                    every { closeAsync() } returns CompletableFuture.completedFuture(null)
                }
                for ((prefix, source) in listOf("road-" to planBoardTightFixture(), "route-" to planBoardRasterFixture())) {
                    frames.clear()
                    var city = Settlement(source.cityId, UUID.randomUUID(), source.name, player.world.uid, source.center,
                        source.radius, "fixture", Stock(), listOf(board), emptyList())
                    CivsPlanBoardRenderer(plugin, tasks, null, Executor { it.run() }) {
                        CompletableFuture.completedFuture(source.copy(worldId = city.worldId,
                            layoutKey = civsPlanBoardLayoutKey(city)))
                    }.use { renderer ->
                        renderer.javaClass.getDeclaredField("displays").apply { isAccessible = true }.set(renderer, displays)
                        fun pulse() { renderer.pulse(listOf(city)); scheduler.executeAll() }
                        fun part(key: String) = frames.last().parts.single { it.key == key }
                        pulse()
                        pulse()
                        frames.size shouldBe 1
                        val original = frames.single().parts.filter { it.key.startsWith(prefix) }
                        val residents = frames.single().parts.first {
                            it.key == "residents-title" || it.key == "residents-jobs"
                        }.key
                        val population = (part(residents) as ScenePart.Text).text
                        city = city.copy(workers = listOf(CivWorker(UUID.randomUUID(), "Fixture", null)))
                        pulse()
                        frames.size shouldBe 2
                        original.isNotEmpty() shouldBe true
                        original.all { part(it.key) === it } shouldBe true
                        ((part(residents) as ScenePart.Text).text != population) shouldBe true

                        fail = true
                        val populated = city
                        city = city.copy(workers = emptyList())
                        shouldThrow<IllegalStateException> { pulse() }
                        fail = false
                        city = populated
                        pulse()
                        frames.size shouldBe 4

                        city = city.copy(buildings = listOf(board.copy(rotation = 90)))
                        pulse()
                        original.all { part(it.key).pose != it.pose } shouldBe true
                        val key = original.first().key
                        val rotated = part(key)
                        val refit = board.copy(rotation = 90, schematicId = CivsPlanBoardBlueprint.REFIT_V1)
                        city = city.copy(buildings = listOf(refit))
                        pulse()
                        // The old layout can still be displayed with the updating title on the new body.
                        val loading = frames[frames.lastIndex - 1].parts
                        val updating = loading.single { it.key == key }
                        (updating.pose != rotated.pose) shouldBe true
                        updating.pose shouldBe part(key).pose
                        (updating === part(key)) shouldBe false
                        val title = loading.single { it.key == "title" } as ScenePart.Text
                        (title.text != (part("title") as ScenePart.Text).text) shouldBe true

                        val other = paper.addSimpleWorld("board-" + prefix)
                        player.teleport(player.location.apply { world = other })
                        player.location.chunk.load()
                        city = city.copy(worldId = other.uid)
                        pulse()
                        val moved = part(key)
                        moved.pose.location().world shouldBe other
                        renderer.pulse(emptyList())
                        pulse()
                        (part(key) === moved) shouldBe false
                    }
                }
            }
            tasks.close()
        }
    }
})
