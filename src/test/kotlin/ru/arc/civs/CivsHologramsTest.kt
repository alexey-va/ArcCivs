package ru.arc.civs

import com.google.gson.GsonBuilder
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import org.bukkit.Location
import org.bukkit.entity.Display
import org.bukkit.metadata.FixedMetadataValue
import org.bukkit.util.Transformation
import org.joml.Vector3f
import ru.arc.paper.npc.PacketPlayerNpc
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplay
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.Locale
import java.util.concurrent.CompletableFuture

class CivsHologramsTest : FunSpec({
    test("every sleeping bedroll rotation stays inside the reserved lying footprint") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = ResidentRuntimeWorld().also(paper.server::addWorld)
            world.loadChunk(0, 0)
            val ground = Location(world, 2.5, 64.0, 3.5)
            val displays = mockk<PaperPacketDisplays>(relaxed = true)
            val parts = mutableListOf<Pair<Location, Transformation>>()
            every { displays.spawnBlock(any(), any()) } answers {
                val origin = firstArg<Location>().clone()
                mockk<PacketBlockDisplay>(relaxed = true).also { handle ->
                    every { handle.transformation = any() } answers {
                        parts += origin to firstArg<Transformation>()
                        Unit
                    }
                }
            }
            val renderer = CivsSleepBedrollRenderer(displays)
            val violations = mutableListOf<Pair<Float, String>>()
            for ((candidate, yaw) in listOf(0f, 90f, 180f, 270f).withIndex()) {
                var observed = 0
                val pose = requireNotNull(citizenSleepPose(world, ground, 1.0,
                    floorLift = CIVS_SLEEP_PAD_HEIGHT) { observed++ == candidate })
                pose.position.yaw shouldBe yaw
                parts.clear()
                renderer.show(ground, yaw, 1.0).use {
                    parts.size shouldBe 2
                    for ((origin, transform) in parts) for (x in listOf(0f, 1f))
                        for (y in listOf(0f, 1f)) for (z in listOf(0f, 1f)) {
                            val point = Vector3f(x, y, z).rotate(transform.rightRotation).mul(transform.scale)
                                .rotate(transform.leftRotation).add(transform.translation)
                                .add(origin.x.toFloat(), origin.y.toFloat(), origin.z.toFloat())
                            val body = pose.bounds
                            val epsilon = .00001
                            if (point.x.toDouble() !in body.minX - epsilon..body.maxX + epsilon ||
                                point.z.toDouble() !in body.minZ - epsilon..body.maxZ + epsilon ||
                                point.y < ground.y - epsilon || point.y > body.minY + epsilon)
                                violations += yaw to "point=$point reserved=$body"
                        }
                }
            }
            withClue(violations.take(4).joinToString()) {
                violations.map { it.first }.distinct() shouldBe emptyList()
            }
        }
    }

    test("actual sleep owns a stable floor bedroll and centred label then restores native attachment on wake") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("CivsSleepVisualTest")
            val world = ResidentRuntimeWorld().also(paper.server::addWorld)
            world.loadChunk(0, 0)
            paper.addPlayer("SleepViewer").teleport(Location(world, 2.5, 64.0, 3.5))
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val work = BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0 })
            val displays = mockk<PaperPacketDisplays>(relaxed = true)
            val label = mockk<PacketTextDisplay>(relaxed = true)
            val blocks = mutableListOf<PacketBlockDisplay>()
            val parts = mutableListOf<Map<String, Any>>()
            every { displays.spawnText(any(), any()) } returns label
            every { displays.spawnBlock(any(), any()) } answers {
                val at = firstArg<Location>().clone()
                val material = secondArg<org.bukkit.block.data.BlockData>().asString
                mockk<PacketBlockDisplay>(relaxed = true).also { handle ->
                    blocks += handle
                    every { handle.transformation = any() } answers {
                        val transform = firstArg<Transformation>()
                        parts += mapOf("material" to material, "origin" to listOf(at.x, at.y, at.z),
                            "translation" to listOf(transform.translation.x, transform.translation.y, transform.translation.z),
                            "scale" to listOf(transform.scale.x, transform.scale.y, transform.scale.z),
                            "rotation" to listOf(transform.leftRotation.x, transform.leftRotation.y,
                                transform.leftRotation.z, transform.leftRotation.w))
                        Unit
                    }
                }
            }
            every { displays.closeAsync() } returns CompletableFuture.completedFuture(null)
            val actor = mockk<PacketPlayerNpc> { every { isValid } returns true }
            val standing = CivsNpcHologramSnapshot(UUID(0, 296), world.uid, 2.5, 64.0, 3.5, "Семён",
                "workers.status.sheltering", 20.0, 20.0, actor = actor)
            val ground = Location(world, 2.5, 64.0, 3.5)
            val pose = requireNotNull(citizenSleepPose(world, ground, 1.0, floorLift = CIVS_SLEEP_PAD_HEIGHT))
            val sleep = CivSleepPresentation(ground.x, ground.y, ground.z, pose.position.yaw, 1.0,
                (pose.bounds.minX + pose.bounds.maxX) / 2, pose.bounds.maxY, (pose.bounds.minZ + pose.bounds.maxZ) / 2)
            var values = listOf(standing)
            val renderer = CivsHolograms(plugin, tasks, CivsText.fromYaml(civsLocaleSource()), { values }, displays, work)
            try {
                renderer.pulse(); paper.performTicks(4)
                blocks.size shouldBe 0 // Standing sheltering is not a sleeping presentation.
                verify { label.attachTo(actor) }
                values = listOf(standing.copy(sleep = sleep, nativeHeight = .2, status = "workers.status.sleeping"))
                renderer.pulse(); paper.performTicks(4)
                blocks.size shouldBe 2
                verify { label.detach(); label.teleport(match {
                    kotlin.math.abs(it.x - 1.555) < .000001 && kotlin.math.abs(it.y - 64.89) < .000001 && it.z == 3.5
                }) }
                verify { label.transformation = match { it.translation.y == 0f } }
                values = listOf(values.single().copy(hunger = 19))
                renderer.pulse(); paper.performTicks(4)
                blocks.size shouldBe 2
                blocks.forEach { verify(exactly = 0) { it.remove() } }
                System.getenv("CIVS_SLEEP_VISUAL_OUT")?.let { directory ->
                    val output = Path.of(directory)
                    Files.createDirectories(output)
                    Files.writeString(output.resolve("sleep.json"), GsonBuilder().setPrettyPrinting().create().toJson(mapOf(
                        "schema" to 1, "source" to "production sleep geometry and captured BlockDisplay transformations",
                        "ground" to listOf(ground.x, ground.y, ground.z), "yaw" to pose.position.yaw, "scale" to 1.0,
                        "pose" to listOf(pose.position.x, pose.position.y, pose.position.z),
                        "body" to listOf(pose.bounds.minX, pose.bounds.minY, pose.bounds.minZ,
                            pose.bounds.maxX, pose.bounds.maxY, pose.bounds.maxZ),
                        "label" to listOf(sleep.centreX, sleep.topY + CIVS_NPC_TEXT_GAP, sleep.centreZ), "parts" to parts)))
                }
                values = listOf(standing)
                renderer.pulse(); paper.performTicks(4)
                blocks.forEach { verify(exactly = 1) { it.remove() } }
                verify(atLeast = 2) { label.attachTo(actor) }
                values = listOf(standing.copy(sleep = sleep, nativeHeight = .2))
                renderer.pulse(); paper.performTicks(4)
                blocks.size shouldBe 4
                values = emptyList()
                renderer.pulse(); paper.performTicks(4)
                blocks.forEach { verify(exactly = 1) { it.remove() } }
                verify(exactly = 1) { label.remove() }
            } finally { renderer.close(); work.close(); tasks.close() }
        }
    }

    test("background residents keep their scene information while labels cargo and workplaces follow real viewers") {
        residentRuntime { h ->
            h.background = true
            val viewer = h.paper.server.getPlayer(0)
            val near = viewer.location
            val elsewhere = h.paper.addSimpleWorld("other-viewer-world")
            val plugin = h.paper.createSimplePlugin("ResidentDisplayAudience")
            h.paper.addPlayer("SceneNPC").apply {
                teleport(near)
                setMetadata("NPC", FixedMetadataValue(plugin, true))
            }
            val hall = h.city.buildings.single().let { it.copy(control = it.entrance) }
            h.city = h.city.copy(buildings = listOf(hall))
            val text = CivsText.fromYaml(civsLocaleSource())
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val work = BudgetedTaskQueue(tasks, maximumSteps = 8, nanoTime = { 0 })
            val displays = mockk<PaperPacketDisplays>(relaxed = true)
            val handles = mutableListOf<PacketDisplay>()
            every { displays.spawnText(any(), any()) } answers { mockk<PacketTextDisplay>(relaxed = true).also(handles::add) }
            every { displays.spawnBlock(any(), any()) } answers { mockk<PacketBlockDisplay>(relaxed = true).also(handles::add) }
            every { displays.spawnItem(any(), any()) } answers { mockk<PacketItemDisplay>(relaxed = true).also(handles::add) }
            every { displays.closeAsync() } returns CompletableFuture.completedFuture(null)
            var residentReads = 0
            var workplaceReads = 0
            val labels = CivsHolograms(plugin, tasks, text, { viewers ->
                residentReads++
                h.owner.visibleHologramSnapshots(viewers).map { it.copy(courierCart = true, cargo = mapOf("PAPER" to 1)) }
            }, displays, work, { viewers -> workplaceReads++; h.owner.visibleWorkplaceSnapshots(viewers) })
            try {
                fun pulse() { labels.pulse(); h.paper.performTicks(4) }
                pulse()
                val shown = handles.toList()
                shown.size shouldBe 10 // Label, parcel and its sample, and seven workplace pieces.
                viewer.teleport(near.clone().add(80.0, 0.0, 0.0))
                pulse()
                shown.forEach { verify(exactly = 1) { it.remove() } }
                viewer.teleport(Location(elsewhere, near.x, near.y, near.z))
                pulse()
                handles.size shouldBe shown.size
                viewer.teleport(near)
                pulse()
                val restored = handles.drop(shown.size)
                restored.size shouldBe shown.size
                viewer.disconnect()
                val reads = residentReads to workplaceReads
                pulse()
                (residentReads to workplaceReads) shouldBe reads
                restored.forEach { verify(exactly = 1) { it.remove() } }

                h.owner.activeCount() shouldBe 1
                h.owner.hologramSnapshots().single().workerId shouldBe h.workerId
                h.owner.workplaceSnapshots().single().buildingId shouldBe hall.id
                val npc = h.actor().npc
                every { npc.isVisibleByDefault } returns true
                val bounds = ru.arc.paper.api.ArcSceneBounds(h.world.uid, -16.0, 0.0, -16.0, 16.0, 128.0, 16.0)
                h.owner.sceneEntityInformation(text, bounds, setOf("packet-npc:${npc.uniqueId}"), 1).size shouldBe 1

                h.paper.addPlayer("ReturningViewer").teleport(near)
                pulse()
                handles.size shouldBe shown.size * 3
            } finally {
                labels.close()
                work.close()
                tasks.close()
            }
        }
    }

    test("packet carriers move nameplates without a second teleport follower and despawn removes the label") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("CivsHologramsTest")
            val player = paper.addPlayer("Viewer").apply { setLocale(Locale.forLanguageTag("ru-RU")) }
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val budget = BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0 })
            val displays = mockk<PaperPacketDisplays>(relaxed = true)
            val handles = mutableListOf<PacketTextDisplay>()
            val spawned = mutableListOf<Location>()
            val poses = java.util.IdentityHashMap<PacketTextDisplay, Transformation>()
            every { displays.spawnText(any(), any()) } answers {
                spawned += firstArg<Location>().clone()
                mockk<PacketTextDisplay>(relaxed = true).also { handle ->
                    handles += handle
                    every { handle.transformation = any() } answers { poses[handle] = firstArg(); Unit }
                }
            }
            every { displays.closeAsync() } returns CompletableFuture.completedFuture(null)
            val carrier = mockk<PacketPlayerNpc> { every { isValid } returns true }
            val npc = CivsNpcHologramSnapshot(UUID(0, 1), player.world.uid, 2.0, 64.0, 3.0, "Василий", "working", 18.5, 20.0,
                actor = carrier, profession = "farmer")
            var values = listOf(npc, npc.copy(workerId = UUID(0, 2), x = 5.0))
            val renderer = CivsHolograms(plugin, tasks, CivsText.fromYaml(civsLocaleSource()), { values }, displays, budget)
            try {
                renderer.pulse()
                paper.performTicks(1)
                handles.size shouldBe 1
                paper.performTicks(3)
                handles.size shouldBe 2
                spawned.first().y shouldBe 65.8
                verify { handles.first().billboard = Display.Billboard.CENTER; handles.first().viewRange = 1f }
                verify { handles.first().transformation = match {
                    kotlin.math.abs(spawned.first().y + it.translation.y - (npc.y + 2.00)) < 0.00001 &&
                        kotlin.math.abs(it.translation.y - .20f) < .00001f
                } }
                verify { handles.first().attachTo(carrier) }
                values = listOf(npc.copy(x = 2.5, status = "walking", health = 17.0), values[1])
                renderer.pulse(); paper.performTicks(3)
                handles.size shouldBe 2
                verify { handles.first().text(any()) }
                verify(exactly = 0) { handles.first().teleport(any()) }
                values = listOf(values.first().copy(x = 30.0), values[1])
                renderer.pulse(); paper.performTicks(3)
                verify { handles.first().teleportDuration = 0 }
                verify(exactly = 0) { handles.first().teleport(any()) }
                // Pose and child scale come from the actual carrier, not the status string.
                for ((height, bottom) in listOf(1.5 to 1.7, .2 to .4, .9 to 1.1, .75 to .95, 1.8 to 2.0)) {
                    values = listOf(values.first().copy(nativeHeight = height), values[1])
                    renderer.pulse(); paper.performTicks(3)
                    val pose = poses.getValue(handles.first())
                    (kotlin.math.abs(height + pose.translation.y - bottom) < .00001) shouldBe true
                    pose.scale.x shouldBe .55f
                }
                handles.size shouldBe 2
                verify(exactly = 0) { handles.first().teleport(any()) }
                values = listOf(values[1])
                renderer.pulse(); paper.performTicks(3)
                verify(exactly = 1) { handles.first().remove() }
                renderer.close()
                paper.performTicks(8)
                verify(exactly = 1) { displays.closeAsync() }
                handles.size shouldBe 2
            } finally { renderer.close(); budget.close(); tasks.close() }
        }
    }

    test("only the current speaker gets an attached bubble above the ordinary label") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("CivsSpeechTest")
            val player = paper.addPlayer("Viewer")
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val budget = BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0 })
            val displays = mockk<PaperPacketDisplays>(relaxed = true)
            val handles = mutableListOf<PacketTextDisplay>()
            val messages = mutableListOf<Component>()
            every { displays.spawnText(any(), any()) } answers {
                messages += secondArg<Component>()
                mockk<PacketTextDisplay>(relaxed = true).also { handles += it }
            }
            every { displays.closeAsync() } returns CompletableFuture.completedFuture(null)
            val a = mockk<PacketPlayerNpc> { every { isValid } returns true }
            val b = mockk<PacketPlayerNpc> { every { isValid } returns true }
            val npc = CivsNpcHologramSnapshot(UUID(0, 1), player.world.uid, 2.0, 64.0, 3.0,
                "Василий", "talking", 20.0, 20.0, actor = a)
            val reply = npc.copy(workerId = UUID(0, 2), x = 5.0, name = "Ангелина", actor = b)
            val first = "workers.conversation.topic-0.line-0"
            val second = "workers.conversation.topic-0.line-1"
            var values = listOf(npc.copy(speech = first), reply)
            val text = CivsText.fromYaml(civsLocaleSource())
            val renderer = CivsHolograms(plugin, tasks, text, { values }, displays, budget)
            try {
                renderer.pulse(); paper.performTicks(6)
                handles.size shouldBe 3
                val greeting = handles[messages.indexOf(text.render(first))]
                verify { greeting.attachTo(a) }
                verify { greeting.transformation = match { it.translation.y > CIVS_NPC_TEXT_GAP } }
                values = listOf(npc, reply.copy(speech = second))
                renderer.pulse(); paper.performTicks(6)
                val answer = handles[messages.indexOf(text.render(second))]
                verify(exactly = 1) { greeting.remove() }
                verify { answer.attachTo(b) }
                values = listOf(npc, reply)
                renderer.pulse(); paper.performTicks(6)
                verify(exactly = 1) { answer.remove() }
                handles.size shouldBe 4
            } finally { renderer.close(); budget.close(); tasks.close() }
        }
    }

    test("nameplates use literal actor name observed action and actual health without a percentage") {
        MockBukkitTestRuntime.open().use { paper ->
            val player = paper.addPlayer("Viewer").apply { setLocale(Locale.forLanguageTag("ru-RU")) }
            val text = CivsText.fromYaml(civsLocaleSource())
            val npc = CivsNpcHologramSnapshot(UUID(0, 1), player.world.uid, 0.0, 64.0, 0.0, "Семён", "working", 18.5, 20.0,
                profession = "farmer")
            val label = civsNpcHologramText(text, npc)
            val vitals = "\uE601 18.5/20   \uE603 20/20"
            plainText(label).lines() shouldBe listOf("Фермер Семён", "Работает", vitals)
            val english = CivsText.fromYaml(civsLocaleSource(), "en")
            plainText(civsNpcHologramText(english, npc)).lines() shouldBe listOf("Farmer Семён", "Working", vitals)
            for ((role, state, ru, en) in listOf(
                listOf("builder", "no-construction", "Ждёт нового задания", "Waiting for a project"),
                listOf("builder", "queued-construction", "Стройка в очереди", "Construction queued"),
                listOf("builder", "placing", "Строит", "Building"),
                listOf("builder", "repairing-road", "Ремонтирует дорогу", "Maintaining road"),
                listOf("courier", "waiting-orders", "Ждёт заказа", "Waiting for an order"),
                listOf("farmer", "watering", "Поливает", "Watering"),
                listOf("forester", "felling-tree", "Рубит дерево", "Felling a tree"),
                listOf("unassigned", "talking", "Общается", "Talking"),
                listOf("unassigned", "unassigned", "Нет работы", "No work"),
            )) {
                val sample = npc.copy(profession = role, status = "workers.status.$state")
                plainText(civsNpcHologramText(text, sample)).lines().drop(1) shouldBe listOf(ru, vitals)
                plainText(civsNpcHologramText(english, sample)).lines().drop(1) shouldBe listOf(en, vitals)
            }
            for ((status, caption) in mapOf("route-preparing" to "Готовится идти", "route-searching" to "Ищет путь",
                "route-blocked" to "Ждёт свободный проход", "route-stopped" to "Остановился")) {
                plainText(civsNpcHologramText(text, npc.copy(status = status))).lines()[1] shouldBe caption
                plainText(civsNpcHologramText(text, npc.copy(status = status, profession = "unassigned"))).lines()[1] shouldBe caption
                plainText(civsNpcHologramText(text, npc.copy(status = status, child = true))).lines()[1] shouldBe caption
            }
            plainText(civsNpcHologramText(text, npc.copy(hunger = 6))) shouldContain "\uE604 6/20"
            plainText(civsNpcHologramText(text, npc.copy(health = 28.0, maxHealth = 28.0))) shouldContain
                "\uE600 28/28   \uE603 20/20"
            plainText(civsNpcHologramText(text, npc.copy(health = 4.0, maxHealth = 28.0, hunger = 0))) shouldContain
                "\uE601 4/28   \uE605 0/20"
            plainText(civsNpcHologramText(text, npc.copy(health = 0.0, hunger = 0))) shouldContain
                "\uE602 0/20   \uE605 0/20"
            fun components(value: Component): List<Component> = listOf(value) + value.children().flatMap(::components)
            val icons = components(label).filterIsInstance<TextComponent>().filter { it.content() in setOf("\uE601", "\uE603") }
            icons.size shouldBe 2
            icons.forEach {
                it.color() shouldBe TextColor.color(0xFFFFFF)
                it.font() shouldBe Key.key("minecraft:default")
            }
            plainText(civsNpcHologramText(text, npc.copy(child = true, status = "playing"))).lines() shouldBe
                listOf("Ребёнок Семён", "Играет", vitals)
            plainText(civsNpcHologramText(text, npc.copy(profession = "unassigned", status = "sleeping"))).lines() shouldBe
                listOf("Житель Семён", "Спит", vitals)
            plainText(civsNpcHologramText(text, npc.copy(status = "workers.status.waiting-tool"))) shouldContain "Нужна мотыга"
            plainText(civsNpcHologramText(text, npc.copy(status = "workers.status.waiting-inputs",
                statusInputs = listOf("COBBLESTONE", "CHARCOAL")))) shouldContain "Ждёт: Булыжник, Древесный уголь"
            plainText(civsNpcHologramText(text, npc.copy(profession = "courier"))).lines().first() shouldBe "Грузчик Семён"
            plainText(civsNpcHologramText(text, npc.copy(name = "<red>Worker</red>"))) shouldContain "<red>Worker</red>"
            val building = CivBuilding(UUID(0, 2), BuildingType.FARM, 1, CivPosition(0, 64, 0), 0, "fixture/farm",
                CivBox(CivPosition(-4, 64, -6), CivPosition(4, 70, 0)), CivPosition(0, 64, 1), BuildingPhase.CONSTRUCTING)
            val city = Settlement(UUID(0, 3), player.uniqueId, "Fixture", player.world.uid, CivPosition(0, 64, 0), 96,
                "fixture", Stock(), listOf(building), emptyList(), construction =
                    CivConstruction(UUID(0, 4), building.id, 1, 400, 25, ConstructionPhase.CONSTRUCTING, Stock(),
                        blocksPlaced = 37, blocksRequired = 826))
            val construction = text.buildingHologram(player, city, building)
            plainText(construction) shouldContain "37 / 826 блоков"
            plainText(text.buildingHologram(player, city.copy(construction = city.construction!!.copy(blocksPlaced = null)), building))
                .contains("826") shouldBe false
            plainText(text.buildingHologram(player, city.copy(constructionQueue = listOf(building.id)),
                building, "building-status.queued")) shouldContain "В очереди · №1"
            System.getenv("CIVS_NATIVE_PREVIEW_OUT")?.let { directory ->
                val serializer = LegacyComponentSerializer.builder().character('§').hexColors().useUnusualXRepeatedCharacterHexFormat().build()
                val out = Path.of(directory)
                Files.createDirectories(out)
                Files.writeString(out.resolve("nameplates.json"), GsonBuilder().setPrettyPrinting().create().toJson(mapOf(
                    "evidence" to "compiled TextDisplay text and transforms, not native-client acceptance",
                    "npc" to mapOf("text" to serializer.serialize(label), "scale" to CIVS_NPC_TEXT_SCALE,
                        "lineWidth" to CIVS_NPC_TEXT_WIDTH, "offset" to CIVS_NPC_TEXT_OFFSET,
                        "viewRangeBlocks" to 64,
                        "background" to CIVS_NPC_TEXT_BACKGROUND.run { listOf(red, green, blue, alpha) }),
                    "hungry" to mapOf("text" to serializer.serialize(civsNpcHologramText(text,
                        npc.copy(health = 6.0, hunger = 3, status = "eating"))), "scale" to CIVS_NPC_TEXT_SCALE,
                        "lineWidth" to CIVS_NPC_TEXT_WIDTH, "offset" to CIVS_NPC_TEXT_OFFSET),
                    "courier" to mapOf("text" to serializer.serialize(civsNpcHologramText(text,
                        npc.copy(profession = "courier", status = "carrying-cargo"))), "scale" to CIVS_NPC_TEXT_SCALE,
                        "lineWidth" to CIVS_NPC_TEXT_WIDTH, "offset" to CIVS_NPC_TEXT_OFFSET),
                    "vitalsFull" to mapOf("text" to serializer.serialize(civsNpcHologramText(text,
                        npc.copy(health = 28.0, maxHealth = 28.0, hunger = 20))), "scale" to CIVS_NPC_TEXT_SCALE,
                        "lineWidth" to CIVS_NPC_TEXT_WIDTH, "offset" to CIVS_NPC_TEXT_OFFSET),
                    "vitalsPartial" to mapOf("text" to serializer.serialize(civsNpcHologramText(text,
                        npc.copy(health = 4.0, maxHealth = 28.0, hunger = 7))), "scale" to CIVS_NPC_TEXT_SCALE,
                        "lineWidth" to CIVS_NPC_TEXT_WIDTH, "offset" to CIVS_NPC_TEXT_OFFSET),
                    "vitalsEmpty" to mapOf("text" to serializer.serialize(civsNpcHologramText(text,
                        npc.copy(health = 0.0, maxHealth = 28.0, hunger = 0))), "scale" to CIVS_NPC_TEXT_SCALE,
                        "lineWidth" to CIVS_NPC_TEXT_WIDTH, "offset" to CIVS_NPC_TEXT_OFFSET),
                    "building" to mapOf("text" to serializer.serialize(text.buildingHologram(player, city, building)),
                        "scale" to CIVS_CONTROL_TEXT_SCALE, "lineWidth" to CIVS_CONTROL_TEXT_WIDTH,
                        "offset" to CIVS_CONTROL_TEXT_OFFSET),
                )))
            }
        }
    }

    test("movement reuses nameplate text and text changes reuse vitals until their inputs change") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("CivsHologramTextReuseTest")
            val world = paper.addPlayer("Viewer").world
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val displays = mockk<PaperPacketDisplays>(relaxed = true)
            every { displays.closeAsync() } returns CompletableFuture.completedFuture(null)
            val freshText = CivsText.fromYaml(civsLocaleSource())
            val text = spyk(CivsText.fromYaml(civsLocaleSource()))
            val rendered = mutableListOf<Component>()
            every { text.render("hologram.npc", null, *anyVararg()) } answers {
                callOriginal().also { rendered += it }
            }
            val inputs = mutableListOf("COBBLESTONE")
            var npc = CivsNpcHologramSnapshot(UUID(0, 1), world.uid, 2.0, 64.0, 3.0, "Василий",
                "workers.status.waiting-inputs", 18.5, 20.0, profession = "farmer", statusInputs = inputs)
            var present = true
            fun assertRendered(nameplates: Int, vitals: Int) {
                rendered.size shouldBe nameplates
                verify(exactly = vitals) { text.residentVitals(null, any(), any(), any()) }
                // Full component equality includes styles, glyph fonts and hover contents.
                rendered.last() shouldBe civsNpcHologramText(freshText, npc)
            }
            val owner = CivsHolograms(plugin, tasks, text, { if (present) listOf(npc) else emptyList() }, displays)
            var nameplates = 1
            var vitals = 1
            owner.use {
                owner.pulse()
                assertRendered(nameplates, vitals)
                plainText(rendered.single()) shouldContain "Булыжник"
                npc = npc.copy(x = 3.0, yaw = 10f, nativeHeight = 1.5, courierCart = true, cargo = mapOf("DIRT" to 4))
                owner.pulse()
                assertRendered(nameplates, vitals)

                inputs[0] = "CHARCOAL"
                owner.pulse()
                assertRendered(++nameplates, vitals)
                plainText(rendered.last()) shouldContain "Древесный уголь"
                val textChanges = listOf<(CivsNpcHologramSnapshot) -> CivsNpcHologramSnapshot>(
                    { it.copy(name = "Фёдор") }, { it.copy(status = "walking") }, { it.copy(profession = "forester") },
                    { it.copy(child = true) },
                )
                for (change in textChanges) {
                    npc = change(npc)
                    owner.pulse()
                    assertRendered(++nameplates, vitals)
                }
                val vitalsChanges = listOf<(CivsNpcHologramSnapshot) -> CivsNpcHologramSnapshot>(
                    { it.copy(health = 17.0) }, { it.copy(maxHealth = 28.0) }, { it.copy(hunger = 6) },
                    { it.copy(health = -0.0) }, { it.copy(health = 0.0) },
                )
                for (change in vitalsChanges) {
                    npc = change(npc)
                    owner.pulse()
                    assertRendered(++nameplates, ++vitals)
                }

                present = false
                owner.pulse()
                assertRendered(nameplates, vitals)
                present = true
                owner.pulse()
                assertRendered(++nameplates, ++vitals)
            }
            owner.pulse()
            assertRendered(nameplates, vitals)
            CivsHolograms(plugin, tasks, text, { listOf(npc) }, displays).use { recreated ->
                recreated.pulse()
                assertRendered(++nameplates, ++vitals)
            }
            tasks.close()
        }
    }
})
