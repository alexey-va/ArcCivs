package ru.arc.civs

import com.google.gson.JsonParser
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import java.util.UUID

class CivsCommandTest : FunSpec({
    test("a count-only curb review binds one console, town, window, floors and cleared plants to one native proof") {
        val town = roadAdmissionCity().let { base ->
            base.copy(name = "Auto4", buildings = listOf(base.buildings.first().copy(type = BuildingType.TOWN_HALL)))
        }
        val scheduler = ru.arc.core.TestTaskScheduler()
        val scope = ru.arc.core.LifecycleTaskScope(scheduler)
        var towns = listOf(town)
        val host = mockk<CivsUiHost> {
            every { ready() } returns true
            every { settlements() } answers { towns }
        }
        val messages = mutableListOf<String>()
        val console = mockk<ConsoleCommandSender>(relaxed = true) {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        val player = mockk<Player>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val cmd = mockk<Command>()
        val calls = mutableListOf<String?>()
        val proof = "f1".repeat(32)
        val router = CivsCommand(host, mockk(), mockk(relaxed = true), scope, repairPlatformEdge = { city, building, window, signature ->
            calls += signature
            java.util.concurrent.CompletableFuture.completedFuture(mapOf(
                "city" to city, "building" to building, "window" to window,
                "state" to if (signature == null) "preview" else "committed",
                "changed_cells" to 9, "eligible_lanes" to 7, "page_size" to 7, "already_finished" to 2,
                "skipped" to 1, "skipped_by_reason" to mapOf("reserved" to 1), "join_step" to 0,
                "source" to UUID.randomUUID(), "profiles" to listOf(listOf(CivPosition(100, 65, 200))),
                "transaction" to UUID.randomUUID(), "proof" to proof,
                "after_materials" to mapOf("minecraft:andesite" to 4, "minecraft:air" to 5)))
        })
        val number = System.currentTimeMillis()
        val review = arrayOf("repair-platform-edge", "review", "name:Auto4", "type:TOWN_HALL", "curb", "0", "31", number.toString())
        val confirm = (review + arrayOf("4", "5")).also { it[1] = "confirm" }
        fun run(args: Array<String>): Map<String, Int> {
            messages.clear()
            router.onCommand(console, cmd, "civs", args) shouldBe true
            scheduler.executeImmediate()
            val receipt = JsonParser.parseString(messages.single().removePrefix("ARCCIVS_STREET_COUNTS ")).asJsonObject
            if (args.contentEquals(review) || args.contentEquals(confirm)) receipt["request"].asLong shouldBe number
            return receipt.entrySet().filter { it.key != "request" }.associate { it.key to it.value.asInt }
        }
        router.onCommand(player, cmd, "civs", review)
        every { console.hasPermission("arccivs.admin") } returns false
        run(review)["rejected"] shouldBe 1
        every { console.hasPermission("arccivs.admin") } returns true
        run(review.copyOf().also { it[4] = "NORTH" })["rejected"] shouldBe 1
        run(review + "bad")["rejected"] shouldBe 1
        run(confirm)["rejected"] shouldBe 1
        calls shouldBe emptyList()
        val summary = mapOf("total" to 7, "size" to 7, "done" to 2, "skipped" to 1,
            "reserved" to 1, "floors" to 4, "covers" to 5)
        run(review) shouldBe summary + ("ready" to 1)
        run(review)["rejected"] shouldBe 1
        every { console.hasPermission("arccivs.use") } returns false
        router.onCommand(console, cmd, "civs", confirm) shouldBe true
        calls shouldBe listOf<String?>(null)
        every { console.hasPermission("arccivs.use") } returns true
        router.onCommand(player, cmd, "civs", confirm)
        towns = listOf(town.copy(id = UUID.randomUUID()))
        run(confirm)["rejected"] shouldBe 1
        towns = listOf(town.copy(buildings = listOf(town.buildings.first().copy(id = UUID.randomUUID()))))
        run(confirm)["rejected"] shouldBe 1
        towns = listOf(town)
        for ((i, other) in mapOf(4 to "street", 5 to "1", 6 to "30", 7 to "722002", 8 to "3", 9 to "4"))
            run(confirm.copyOf().also { it[i] = other })["rejected"] shouldBe 1
        calls shouldBe listOf<String?>(null)
        run(confirm) shouldBe summary + ("committed" to 1)
        run(confirm)["rejected"] shouldBe 1
        calls shouldBe listOf(null, proof)
        CivsCommand.completions(true, true, arrayOf("repair-platform-edge", "c"), true) shouldBe listOf("confirm")
        CivsCommand.completions(true, true, arrayOf("repair-platform-edge", "c"), false) shouldBe emptyList()
    }

    test("a late or expired street review cannot arm a second confirmation or disclose unrelated data") {
        var now = 1L
        val reviews = CivsStreetReview { now }
        val console = mockk<ConsoleCommandSender>(relaxed = true)
        val other = mockk<ConsoleCommandSender>(relaxed = true)
        val town = UUID.randomUUID()
        val hall = UUID.randomUUID()
        val window = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 63, snow = true)
        val page = CivsStreetReview.Page(town, hall, window)
        val proof = "b".repeat(64)
        val answer = mapOf("state" to "preview", "city" to town, "building" to hall, "window" to window,
            "changed_cells" to 5, "eligible_lanes" to 3, "page_size" to 3, "already_finished" to 0,
            "skipped" to 0, "skipped_by_reason" to emptyMap<String, Int>(), "proof" to proof,
            "after_materials" to mapOf("minecraft:dirt_path" to 3, "minecraft:air" to 2), "join_step" to 0)
        fun refused(f: () -> Any) = runCatching { f() }.isFailure shouldBe true
        refused { reviews.begin(console, 2, page, null) }
        val late = reviews.begin(console, 1, page, null)
        now = 2L
        val recent = reviews.begin(console, 2, page, null)
        val counters = reviews.finish(recent, answer)
        counters["floors"] shouldBe 3
        counters["covers"] shouldBe 2
        refused { reviews.finish(late, answer) }
        refused { reviews.begin(other, 2, page, 3 to 2) }
        refused { reviews.begin(console, 1, page, 3 to 2) }
        refused { reviews.begin(console, 2, page.copy(window = window.copy(snow = null)), 3 to 2) }
        now += 180_000
        refused { reviews.begin(console, 2, page, 3 to 2) }
        refused { reviews.begin(console, 2, page, null) }
        val next = reviews.begin(console, now, page, null)
        refused { reviews.finish(next, answer + ("after_materials" to mapOf("minecraft:andesite" to 5))) }
        refused { reviews.begin(console, now, page, 3 to 2) }
        val fresh = reviews.begin(console, ++now, page, null)
        reviews.finish(fresh, answer)
        val restarted = CivsStreetReview { now + 1 }
        refused { restarted.begin(console, now, page, null) }
        refused { restarted.begin(console, now, page, 3 to 2) }
        val commit = reviews.begin(console, now, page, 3 to 2)
        commit.proof shouldBe proof
        refused { reviews.begin(console, now, page, 3 to 2) }
        refused { reviews.finish(commit, answer + mapOf("state" to "committed", "transaction" to UUID.randomUUID(),
            "proof" to "c".repeat(64))) }
        val checked = reviews.begin(console, ++now, page, null)
        val done = reviews.finish(checked, answer + mapOf("state" to "current", "changed_cells" to 0, "already_finished" to 3))
        done["current"] shouldBe 1
        refused { reviews.begin(console, now, page, 0 to 0) }
        val blocked = reviews.finish(reviews.begin(console, ++now, page, null), answer + mapOf(
            "state" to "skipped", "changed_cells" to 0, "already_finished" to 2, "skipped" to 1,
            "skipped_by_reason" to mapOf("obstructed" to 1)))
        blocked["blocked"] shouldBe 1
        blocked["current"] shouldBe null
        blocked["obstructed"] shouldBe 1
        refused { reviews.begin(console, now, page, 0 to 0) }
    }

    test("only the console may resolve an exact unique platform edge pair before preview and again on apply") {
        val base = roadAdmissionCity()
        val plot = base.buildings.last().copy(type = BuildingType.BUILDER_HUT)
        val town = base.copy(name = "Auto2", buildings = listOf(plot))
        var towns = listOf(town)
        var active = true
        val host = mockk<CivsUiHost> {
            every { ready() } answers { active }
            every { settlements() } answers { towns }
        }
        val calls = mutableListOf<Triple<UUID, UUID, String?>>()
        val windows = mutableListOf<CivPlatformEdgeWindow>()
        val router = CivsCommand(host, mockk(), mockk(relaxed = true), mockk(relaxed = true), repairPlatformEdge = { city, building, window, proof ->
            windows += window
            calls += Triple(city, building, proof)
            java.util.concurrent.CompletableFuture()
        })
        val console = mockk<ConsoleCommandSender>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val player = mockk<Player>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val cmd = mockk<Command>()
        val preview = arrayOf("repair-platform-edge", "preview", "name:Auto2", "type:BUILDER_HUT", "WEST", "0", "5")
        val proof = "a".repeat(64)
        val apply = (preview + proof).also { it[1] = "apply" }
        fun run(args: Array<String>) = router.onCommand(console, cmd, "civs", args)
        router.onCommand(player, cmd, "civs", preview)
        every { console.hasPermission("arccivs.admin") } returns false
        run(preview)
        every { console.hasPermission("arccivs.admin") } returns true
        active = false
        run(preview)
        active = true
        run(apply.copyOf().also { it[it.lastIndex] = "invalid" })
        verify(exactly = 0) { host.settlements() }
        run(preview.copyOf().also { it[2] = "name:Auto" })
        run(preview.copyOf().also { it[3] = "type:HOUSE" })
        run(preview.copyOf().also { it[3] = plot.id.toString() })
        calls shouldBe emptyList()
        run(preview)
        towns = listOf(town, town.copy(id = UUID.randomUUID()))
        run(apply)
        towns = listOf(town.copy(buildings = listOf(plot, plot.copy(id = UUID.randomUUID()))))
        run(apply)
        calls shouldBe listOf(Triple(town.id, plot.id, null))
        towns = listOf(town)
        run(apply)
        towns = emptyList()
        run(preview.copyOf().also { it[2] = town.id.toString(); it[3] = plot.id.toString() })
        calls shouldBe listOf(Triple(town.id, plot.id, null), Triple(town.id, plot.id, proof), Triple(town.id, plot.id, null))
        windows shouldBe List(3) { CivPlatformEdgeWindow(CivPlatformEdgeFace.WEST, 0, 5) }
        towns = listOf(town)
        val terrace = preview + "terrace"
        val grade = (terrace + proof).also { it[1] = "apply" }
        router.onCommand(player, cmd, "civs", grade)
        run(terrace + "contour")
        run(grade.copyOf().also { it[it.lastIndex] = "bad" })
        run(terrace)
        run(grade)
        windows.size shouldBe 5
        windows.takeLast(2) shouldBe List(2) { CivPlatformEdgeWindow(CivPlatformEdgeFace.WEST, 0, 5, 2, streetCut = true) }
        calls.takeLast(2) shouldBe listOf(Triple(town.id, plot.id, null), Triple(town.id, plot.id, proof))
        towns = listOf(town.copy(buildings = listOf(plot.copy(type = BuildingType.TOWN_HALL))))
        val street = arrayOf("repair-platform-edge", "preview", "name:Auto2", "type:TOWN_HALL", "street", "0", "95")
        val pave = (street + proof).also { it[1] = "apply" }
        router.onCommand(player, cmd, "civs", pave)
        every { console.hasPermission("arccivs.use") } returns false
        run(street)
        every { console.hasPermission("arccivs.use") } returns true
        every { console.hasPermission("arccivs.admin") } returns false
        run(pave)
        every { console.hasPermission("arccivs.admin") } returns true
        run(pave.copyOf().also { it[it.lastIndex] = "bad" })
        run(street)
        run(pave)
        windows.size shouldBe 7
        windows.takeLast(2) shouldBe List(2) { CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95, landings = true, sharedRoutes = true, retainedOwners = true, sharedEntries = true, throughEntries = true) }
        val slope = arrayOf("repair-platform-edge", "preview", "name:Auto2", "type:TOWN_HALL", "south", "32", "47", "slope")
        val cut = (slope + proof).also { it[1] = "apply" }
        router.onCommand(player, cmd, "civs", cut)
        run(slope + "unexpected")
        run(slope)
        run(cut)
        windows.size shouldBe 9
        windows.takeLast(2) shouldBe List(2) { CivPlatformEdgeWindow(CivPlatformEdgeFace.SOUTH, 32, 47, slope = true) }
        val snow = arrayOf("repair-platform-edge", "preview", "name:Auto2", "type:TOWN_HALL", "street", "0", "63", "snow")
        router.onCommand(player, cmd, "civs", snow)
        run(snow.copyOf().also { it[4] = "east" })
        run(snow)
        run((snow + proof).also { it[1] = "apply" })
        windows.size shouldBe 11
        windows.takeLast(2) shouldBe List(2) {
            CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 63, landings = true, sharedRoutes = true, snow = true, retainedOwners = true, sharedEntries = true, throughEntries = true)
        }
        calls.takeLast(2) shouldBe listOf(Triple(town.id, plot.id, null), Triple(town.id, plot.id, proof))
    }

    test("village search cancellation is suggested only to console administrators during drain") {
        val args = arrayOf("village-search-c")
        CivsCommand.completions(true, true, args, console = true) shouldBe listOf("village-search-cancel")
        CivsCommand.completions(false, true, args, console = true) shouldBe emptyList()
        CivsCommand.completions(true, false, args, console = true) shouldBe emptyList()
        CivsCommand.completions(true, true, args, console = false) shouldBe emptyList()
        CivsCommand.completions(true, true, arrayOf("village-search-cancel", ""), console = true) shouldBe emptyList()
        val router = CivsCommand(mockk(), mockk(), mockk(), mockk(),
            hotloadStatus = { mapOf("state" to "preparing") })
        val console = mockk<ConsoleCommandSender> {
            every { hasPermission(any<String>()) } returns true
        }
        router.onTabComplete(console, mockk(), "civs", args) shouldBe listOf("village-search-cancel")
    }

    test("village search cancellation reports finishing and repeated idle status without requiring readiness") {
        val host = mockk<CivsUiHost> { every { ready() } returns false }
        val messages = mutableListOf<String>()
        var cancellations = 0
        var statuses = 0
        var status = mapOf<String, Any?>("active" to true, "phase" to "founding", "finishing" to false, "created" to 4)
        val router = CivsCommand(host, mockk(), mockk(), mockk(),
            hotloadStatus = { mapOf("state" to "preparing") },
            foundVillages = { _, _, _, _ -> error("cancel must not start another search") },
            cancelVillageSearch = {
                cancellations++
                if (status["active"] == true) status = status + mapOf("phase" to "cancelling-founding", "finishing" to true)
            },
            villageSearchStatus = { statuses++; status })
        val console = mockk<ConsoleCommandSender> {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        val args = arrayOf("village-search-cancel")
        router.onCommand(console, mockk(), "civs", args) shouldBe true
        cancellations shouldBe 1
        statuses shouldBe 1
        val receipt = JsonParser.parseString(messages.single().removePrefix("ARCCIVS_VILLAGE_SEARCH ")).asJsonObject
        receipt["state"].asString shouldBe "cancel-requested"
        receipt["status"].asJsonObject.let { actual ->
            actual["active"].asBoolean shouldBe true
            actual["finishing"].asBoolean shouldBe true
            actual["phase"].asString shouldBe "cancelling-founding"
            actual["created"].asInt shouldBe 4
        }
        status = mapOf("active" to false, "last" to mapOf("reason" to "console-cancelled", "created" to 4))
        val idle = status
        repeat(2) {
            router.onCommand(console, mockk(), "civs", args) shouldBe true
            JsonParser.parseString(messages.last().removePrefix("ARCCIVS_VILLAGE_SEARCH ")).asJsonObject.let { actual ->
                actual["state"].asString shouldBe "cancel-requested"
                actual["status"].asJsonObject["active"].asBoolean shouldBe false
                actual["status"].asJsonObject["last"].asJsonObject["reason"].asString shouldBe "console-cancelled"
            }
            status shouldBe idle
        }
        cancellations shouldBe 3
        statuses shouldBe 3
        messages.size shouldBe 3
        verify(exactly = 0) { host.ready() }
    }

    test("village search cancellation rejects players missing permissions and extra arguments before callbacks") {
        var cancellations = 0
        var statuses = 0
        val messages = mutableListOf<String>()
        val router = CivsCommand(mockk(), mockk(), mockk(), mockk(),
            cancelVillageSearch = { cancellations++ }, villageSearchStatus = { statuses++; emptyMap() })
        for ((sender, denied) in listOf(
            mockk<Player>() to null,
            mockk<CommandSender>() to null,
            mockk<ConsoleCommandSender>() to "arccivs.use",
            mockk<ConsoleCommandSender>() to "arccivs.admin")) {
            every { sender.hasPermission(any<String>()) } returns true
            if (denied != null) every { sender.hasPermission(denied) } returns false
            every { sender.sendMessage(capture(messages)) } returns Unit
            router.onCommand(sender, mockk(), "civs", arrayOf("village-search-cancel")) shouldBe true
            JsonParser.parseString(messages.last().removePrefix("ARCCIVS_VILLAGE_SEARCH ")).asJsonObject.let { receipt ->
                receipt["state"].asString shouldBe "failed"
                receipt["error"].asString shouldBe "not-authorized"
            }
        }
        val console = mockk<ConsoleCommandSender> {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        for (extra in listOf("extra", "", UUID.randomUUID().toString())) {
            router.onCommand(console, mockk(), "civs", arrayOf("village-search-cancel", extra)) shouldBe true
            JsonParser.parseString(messages.last().removePrefix("ARCCIVS_VILLAGE_SEARCH ")).asJsonObject.let { receipt ->
                receipt["state"].asString shouldBe "failed"
                receipt["error"].asString shouldBe "invalid-village-search-arguments"
            }
        }
        cancellations shouldBe 0
        statuses shouldBe 0
    }

    test("village search cancellation reports unavailable or failed callbacks without reading a misleading status") {
        var statuses = 0
        val messages = mutableListOf<String>()
        val status = { statuses++; mapOf<String, Any?>("active" to false) }
        val unavailable = CivsCommand(mockk(), mockk(), mockk(), mockk(), villageSearchStatus = status)
        val rejected = CivsCommand(mockk(), mockk(), mockk(), mockk(),
            cancelVillageSearch = { throw CivsRejection("world-closed") }, villageSearchStatus = status)
        val failed = CivsCommand(mockk(), mockk(), mockk(), mockk(),
            cancelVillageSearch = { error("controlled callback failure") }, villageSearchStatus = status)
        val console = mockk<ConsoleCommandSender> {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        for ((router, error) in listOf(unavailable to "village-search-unavailable", rejected to "world-closed",
                failed to "village-search-cancel-failed")) {
            router.onCommand(console, mockk(), "civs", arrayOf("village-search-cancel")) shouldBe true
            JsonParser.parseString(messages.last().removePrefix("ARCCIVS_VILLAGE_SEARCH ")).asJsonObject.let { receipt ->
                receipt["state"].asString shouldBe "failed"
                receipt["error"].asString shouldBe error
            }
        }
        statuses shouldBe 0
    }

    test("first village bootstrap requires exact console arguments and readiness") {
        val host = mockk<CivsUiHost> { every { ready() } returns true }
        val messages = mutableListOf<String>()
        val calls = mutableListOf<List<Any>>()
        val router = CivsCommand(host, mockk(), mockk(), mockk(relaxed = true),
            foundVillageAt = { owner, world, style, name, anchor ->
                calls += listOf(owner, world, style, name, anchor)
                java.util.concurrent.CompletableFuture<Any>()
            })
        val console = mockk<ConsoleCommandSender>(relaxed = true) {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        val player = mockk<Player>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val owner = UUID(0, 201)
        val valid = arrayOf("found-village-at", owner.toString(), "Lab", "nordic", "LabTown", "32", "63", "-48")
        router.onCommand(player, mockk(), "civs", valid)
        for (args in listOf(valid.dropLast(1).toTypedArray(), valid + "extra", valid.copyOf().also { it[1] = "bad" },
                valid.copyOf().also { it[5] = "1.5" }, valid.copyOf().also { it[7] = "2147483648" }))
            router.onCommand(console, mockk(), "civs", args)
        every { console.hasPermission("arccivs.admin") } returns false
        router.onCommand(console, mockk(), "civs", valid)
        every { console.hasPermission("arccivs.admin") } returns true
        every { host.ready() } returns false
        router.onCommand(console, mockk(), "civs", valid)
        calls shouldBe emptyList()
        every { host.ready() } returns true
        router.onCommand(console, mockk(), "civs", valid)
        calls shouldBe listOf(listOf(owner, "Lab", "nordic", "LabTown", CivPosition(32, 63, -48)))
        JsonParser.parseString(messages.last().removePrefix("ARCCIVS_VILLAGE_BOOTSTRAP ")).asJsonObject["state"].asString shouldBe "accepted"
    }

    test("LAB refounding validates console authority and passes the stable reset epoch") {
        val host = mockk<CivsUiHost> { every { ready() } returns true }
        val owner = UUID(0, 221)
        val epoch = UUID(0, 222)
        val calls = mutableListOf<UUID>()
        val router = CivsCommand(host, mockk(), mockk(), mockk(relaxed = true),
            refoundVillageAt = { actualOwner, world, style, name, anchor, reset ->
                actualOwner shouldBe owner
                world shouldBe "arccivs_lab"
                style shouldBe "nordic"
                name shouldBe "Auto5"
                anchor shouldBe CivPosition(32, 63, -48)
                calls += reset
                java.util.concurrent.CompletableFuture<Any>()
            })
        val console = mockk<ConsoleCommandSender>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val player = mockk<Player>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val args = arrayOf("lab-refound-village-at", owner.toString(), "arccivs_lab", "nordic", "Auto5",
            "32", "63", "-48", epoch.toString())
        router.onCommand(player, mockk(), "civs", args)
        router.onCommand(console, mockk(), "civs", args.copyOf().also { it[2] = "world" })
        router.onCommand(console, mockk(), "civs", args.copyOf().also { it[8] = "not-an-epoch" })
        calls shouldBe emptyList()
        router.onCommand(console, mockk(), "civs", args)
        calls shouldBe listOf(epoch)
    }

    test("automatic village founding requires ready console administration and bounded exact arguments") {
        val host = mockk<CivsUiHost> { every { ready() } returns true }
        val calls = mutableListOf<Pair<Triple<UUID, Int, String>, Int>>()
        val messages = mutableListOf<String>()
        val router = CivsCommand(host, mockk(), mockk(), mockk(relaxed = true), foundVillages = { city, count, prefix, batch ->
            calls += (Triple(city, count, prefix) to batch)
            java.util.concurrent.CompletableFuture<Any>()
        })
        val console = mockk<ConsoleCommandSender>(relaxed = true) {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        val player = mockk<Player>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val reference = UUID.randomUUID()
        val valid = arrayOf("found-villages", reference.toString(), "5", "Auto-")
        router.onCommand(player, mockk(), "civs", valid)
        for (args in listOf(valid.dropLast(1).toTypedArray(), valid + "extra", valid + "-1", valid + "32",
                valid + "2147483647", valid + "2147483648", valid + "1.5", valid + "", valid + arrayOf("2", "extra"),
                arrayOf("found-villages", "invalid", "5", "Auto-"),
                arrayOf("found-villages", reference.toString(), "0", "Auto-"),
                arrayOf("found-villages", reference.toString(), "6", "Auto-"),
                arrayOf("found-villages", reference.toString(), "5", " "))) {
            router.onCommand(console, mockk(), "civs", args)
            JsonParser.parseString(messages.last().removePrefix("ARCCIVS_VILLAGE_SEARCH ")).asJsonObject.let { receipt ->
                receipt["state"].asString shouldBe "failed"
                receipt["error"].asString shouldBe "invalid-village-search-arguments"
            }
        }
        every { console.hasPermission("arccivs.admin") } returns false
        router.onCommand(console, mockk(), "civs", valid)
        every { console.hasPermission("arccivs.admin") } returns true
        every { host.ready() } returns false
        router.onCommand(console, mockk(), "civs", valid)
        calls shouldBe emptyList()
        every { host.ready() } returns true
        router.onCommand(console, mockk(), "civs", valid)
        calls shouldBe listOf(Triple(reference, 5, "Auto-") to 0)
        JsonParser.parseString(messages.last().removePrefix("ARCCIVS_VILLAGE_SEARCH ")).asJsonObject.let { receipt ->
            receipt["state"].asString shouldBe "accepted"
            receipt["batch"].asInt shouldBe 0
        }
        for (batch in 0..31) {
            router.onCommand(console, mockk(), "civs", valid + batch.toString())
            calls.last() shouldBe (Triple(reference, 5, "Auto-") to batch)
            JsonParser.parseString(messages.last().removePrefix("ARCCIVS_VILLAGE_SEARCH ")).asJsonObject["batch"].asInt shouldBe batch
        }
        calls.size shouldBe 33
        CivsCommand.completions(true, true, arrayOf("found-"), console = false) shouldBe emptyList()
        CivsCommand.completions(true, true, arrayOf("found-"), console = true) shouldBe listOf("found-villages", "found-village-at")
        CivsCommand.completions(true, true, valid + "", console = true) shouldBe (0..31).map { it.toString() }
        CivsCommand.completions(true, true, valid + "2", console = true) shouldBe listOf("2") + (20..29).map { it.toString() }
        CivsCommand.completions(true, true, valid + "", console = false) shouldBe emptyList()
        CivsCommand.completions(true, false, valid + "", console = true) shouldBe emptyList()
    }

    test("village search status returns progress without starting or duplicating a founding operation") {
        val messages = mutableListOf<String>()
        val host = mockk<CivsUiHost> { every { ready() } returns true }
        val router = CivsCommand(host, mockk(), mockk(), mockk(),
            foundVillages = { _, _, _, _ -> error("must not mutate") },
            villageSearchStatus = { mapOf("state" to "searching", "created" to 2, "requested" to 5) })
        val console = mockk<ConsoleCommandSender>(relaxed = true) {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        router.onCommand(console, mockk(), "civs", arrayOf("village-search-status"))
        val receipt = JsonParser.parseString(messages.single().removePrefix("ARCCIVS_VILLAGE_SEARCH ")).asJsonObject
        receipt["state"].asString shouldBe "searching"
        receipt["created"].asInt shouldBe 2
    }

    test("terrain-at accepts only the console with both use and admin permissions") {
        var captures = 0
        val router = CivsCommand(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            debugTerrainAt = { _, _, _ -> captures++; emptyMap() })
        val args = arrayOf("debug-terrain-at", UUID.randomUUID().toString(), UUID.randomUUID().toString(), "8", "55", "8")
        for ((sender, denied) in listOf(
            mockk<Player>(relaxed = true) to null,
            mockk<CommandSender>(relaxed = true) to null,
            mockk<ConsoleCommandSender>(relaxed = true) to "arccivs.use",
            mockk<ConsoleCommandSender>(relaxed = true) to "arccivs.admin")) {
            val messages = mutableListOf<String>()
            every { sender.hasPermission(any<String>()) } returns true
            if (denied != null) every { sender.hasPermission(denied) } returns false
            every { sender.sendMessage(capture(messages)) } returns Unit
            router.onCommand(sender, mockk(), "civs", args) shouldBe true
            messages.lastOrNull()?.startsWith("ARCCIVS_TERRAIN_CAPTURE ") shouldBe true
            val receipt = JsonParser.parseString(messages.last().removePrefix("ARCCIVS_TERRAIN_CAPTURE ")).asJsonObject
            receipt["state"].asString shouldBe "failed"
            receipt["error"].asString shouldBe "not-authorized"
        }
        captures shouldBe 0
        CivsCommand.completions(true, true, arrayOf("debug-terrain"), console = false) shouldBe emptyList()
        CivsCommand.completions(true, true, arrayOf("debug-terrain"), console = true) shouldBe listOf("debug-terrain-at", "debug-terrain-file-at")
    }

    test("terrain-at rejects malformed arguments and a stopped runtime before calling the native callback") {
        val messages = mutableListOf<String>()
        var captures = 0
        var state = "active"
        val router = CivsCommand(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            hotloadStatus = { mapOf("state" to state) }, debugTerrainAt = { _, _, _ -> captures++; emptyMap() })
        val console = mockk<ConsoleCommandSender>(relaxed = true) {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        val city = UUID.randomUUID().toString(); val worker = UUID.randomUUID().toString()
        val valid = arrayOf("debug-terrain-at", city, worker, "8", "55", "8")
        val cases = listOf(valid.dropLast(1).toTypedArray() to "invalid-terrain-arguments",
            (valid + "extra") to "invalid-terrain-arguments",
            arrayOf("debug-terrain-at", "bad", worker, "8", "55", "8") to "invalid-city-id",
            arrayOf("debug-terrain-at", city, "bad", "8", "55", "8") to "invalid-worker-id") +
            listOf("2147483648", "-2147483649", "NaN", "1.5").map { value ->
                arrayOf("debug-terrain-at", city, worker, value, "55", "8") to "invalid-terrain-position"
            }
        for ((args, error) in cases) {
            router.onCommand(console, mockk(), "civs", args)
            messages.lastOrNull()?.startsWith("ARCCIVS_TERRAIN_CAPTURE ") shouldBe true
            JsonParser.parseString(messages.last().removePrefix("ARCCIVS_TERRAIN_CAPTURE ")).asJsonObject["error"].asString shouldBe error
        }
        state = "preparing"
        router.onCommand(console, mockk(), "civs", valid)
        JsonParser.parseString(messages.last().removePrefix("ARCCIVS_TERRAIN_CAPTURE ")).asJsonObject["error"].asString shouldBe "not-ready"
        captures shouldBe 0
    }

    test("terrain-at forwards exact coordinates once and returns one structured JSON line for success or failure") {
        val messages = mutableListOf<String>()
        val city = UUID.randomUUID(); val worker = UUID.randomUUID(); val origin = CivPosition(-1889, 55, -2748)
        val calls = mutableListOf<Triple<UUID, UUID, CivPosition>>()
        var reject = false
        val router = CivsCommand(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            debugTerrainAt = { cityId, workerId, point ->
                calls += Triple(cityId, workerId, point)
                if (reject) throw CivsRejection("capture-outside-city")
                mapOf("voxel_count" to 891, "focus_origin" to "operator-request", "capture_center" to point)
            })
        val console = mockk<ConsoleCommandSender>(relaxed = true) {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        val args = arrayOf("debug-terrain-at", city.toString(), worker.toString(), "-1889", "55", "-2748")
        router.onCommand(console, mockk(), "civs", args)
        calls shouldBe listOf(Triple(city, worker, origin))
        messages.size shouldBe 1
        messages.single().startsWith("ARCCIVS_TERRAIN_CAPTURE ") shouldBe true
        messages.single().contains('\n') shouldBe false
        val receipt = JsonParser.parseString(messages.single().removePrefix("ARCCIVS_TERRAIN_CAPTURE ")).asJsonObject
        receipt["state"].asString shouldBe "captured"
        receipt["voxel_count"].asInt shouldBe 891
        receipt["capture_center"].asJsonObject["y"].asInt shouldBe 55
        reject = true
        router.onCommand(console, mockk(), "civs", args)
        messages.size shouldBe 2
        val failed = JsonParser.parseString(messages.last().removePrefix("ARCCIVS_TERRAIN_CAPTURE ")).asJsonObject
        failed["state"].asString shouldBe "failed"
        failed["error"].asString shouldBe "capture-outside-city"
    }

    test("hotload requires a console administrator and exact prepare or status syntax") {
        val messages = mutableListOf<String>()
        var prepares = 0
        var statuses = 0
        val router = CivsCommand(mockk(), mockk(), mockk(), mockk(),
            prepareHotload = { prepares++; mapOf("state" to "preparing") },
            hotloadStatus = { statuses++; mapOf("state" to "active") })
        val command = mockk<Command>()
        for ((sender, denied) in listOf(
            mockk<Player>() to null,
            mockk<CommandSender>() to null,
            mockk<ConsoleCommandSender>() to "arccivs.use",
            mockk<ConsoleCommandSender>() to "arccivs.admin",
        )) {
            every { sender.sendMessage(capture(messages)) } returns Unit
            every { sender.hasPermission("arccivs.use") } returns true
            every { sender.hasPermission("arccivs.admin") } returns true
            if (denied != null) every { sender.hasPermission(denied) } returns false
            router.onCommand(sender, command, "civs", arrayOf("hotload", "prepare")) shouldBe true
            JsonParser.parseString(messages.last().removePrefix("ARCCIVS_HOTLOAD ")).asJsonObject["error"].asString shouldBe "not-authorized"
        }
        val console = mockk<ConsoleCommandSender> {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        for (args in listOf(arrayOf("hotload"), arrayOf("hotload", "other"), arrayOf("hotload", "prepare", "extra"))) {
            router.onCommand(console, command, "civs", args)
            JsonParser.parseString(messages.last().removePrefix("ARCCIVS_HOTLOAD ")).asJsonObject["error"].asString shouldBe "invalid-hotload-arguments"
        }
        prepares shouldBe 0
        statuses shouldBe 0
    }

    test("hotload receipts remain available after prepare closes the runtime task scope") {
        val messages = mutableListOf<String>()
        val console = mockk<ConsoleCommandSender> {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        val tasks = ru.arc.core.LifecycleTaskScope(ru.arc.core.TestTaskScheduler())
        var state = "active"
        var prepares = 0
        val router = CivsCommand(mockk(), mockk(), mockk(), tasks,
            prepareHotload = { prepares++; tasks.close(); state = "preparing"; mapOf("state" to state, "version" to "0.9.3") },
            hotloadStatus = { mapOf("state" to state, "version" to "0.9.3") })
        router.onCommand(console, mockk(), "civs", arrayOf("hotload", "prepare")) shouldBe true
        state = "ready"
        router.onCommand(console, mockk(), "civs", arrayOf("hotload", "status")) shouldBe true
        prepares shouldBe 1
        messages.map { JsonParser.parseString(it.removePrefix("ARCCIVS_HOTLOAD ")).asJsonObject["state"].asString } shouldBe
            listOf("preparing", "ready")
        JsonParser.parseString(messages.last().removePrefix("ARCCIVS_HOTLOAD ")).asJsonObject["version"].asString shouldBe "0.9.3"
        router.onTabComplete(console, mockk(), "civs", arrayOf("")) shouldBe listOf("hotload", "village-search-cancel")
        router.onTabComplete(console, mockk(), "civs", arrayOf("hotload", "")) shouldBe listOf("prepare", "status")
    }

    test("prepared runtime rejects gameplay commands before accessing the stopped service") {
        val player = mockk<Player>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val text = mockk<CivsText>(relaxed = true)
        val router = CivsCommand(mockk(), mockk(), text, mockk(), hotloadStatus = { mapOf("state" to "preparing") })
        for (args in listOf(emptyArray(), arrayOf("preview"), arrayOf("reload"), arrayOf("debug", "all")))
            router.onCommand(player, mockk(), "civs", args) shouldBe true
        verify(exactly = 4) { text.error(player, "reason.not-ready") }
        CivsCommand.completions(true, true, arrayOf("h"), console = false) shouldBe emptyList()
        CivsCommand.completions(true, true, arrayOf("h"), console = true) shouldBe listOf("hotload")
        CivsCommand.completions(true, false, arrayOf("hotload", ""), console = true) shouldBe emptyList()
    }

    test("construction retry accepts only console administrators and an exact city UUID") {
        val calls = mutableListOf<UUID>()
        val router = CivsCommand(mockk(), mockk(), mockk(relaxed = true), mockk(relaxed = true), retryConstruction = { city ->
            calls += city; java.util.concurrent.CompletableFuture<Unit>()
        })
        val console = mockk<ConsoleCommandSender>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val player = mockk<Player>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val city = UUID.randomUUID(); val command = mockk<Command>()
        val args = arrayOf("retry-construction", city.toString())
        router.onCommand(player, command, "civs", args)
        router.onCommand(console, command, "civs", args + "extra")
        router.onCommand(console, command, "civs", arrayOf("retry-construction", "bad"))
        every { console.hasPermission("arccivs.admin") } returns false
        router.onCommand(console, command, "civs", args)
        calls shouldBe emptyList()
        every { console.hasPermission("arccivs.admin") } returns true
        router.onCommand(console, command, "civs", args)
        calls shouldBe listOf(city)
    }

    test("resurrection scroll issuance is admin self-only and never drops items from a full inventory") {
        ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation {
            ru.arc.paper.testing.MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.createSimplePlugin("ScrollCommand")
                val player = paper.addPlayer("Issuer").apply { addAttachment(plugin, "arccivs.use", true) }
                val other = paper.addPlayer("Other")
                val text = CivsText.fromYaml(civsLocaleSource())
                val router = CivsCommand(mockk(relaxed = true), mockk(relaxed = true), text, mockk(relaxed = true))
                val command = mockk<Command>()
                val args = arrayOf("give-resurrection-scroll")
                router.onCommand(player, command, "civs", args)
                player.inventory.isEmpty shouldBe true
                player.addAttachment(plugin, "arccivs.admin", true)
                router.onCommand(player, command, "civs", args + other.name)
                player.inventory.isEmpty shouldBe true
                other.inventory.isEmpty shouldBe true
                router.onCommand(player, command, "civs", args)
                player.inventory.storageContents.filterNotNull().single().let {
                    it.amount shouldBe 1
                    CivsResurrectionScroll.matches(it) shouldBe true
                }
                for (slot in 0..35) player.inventory.setItem(slot, org.bukkit.inventory.ItemStack(org.bukkit.Material.STONE, 64))
                router.onCommand(player, command, "civs", args)
                player.inventory.storageContents.all { it?.type == org.bukkit.Material.STONE && it.amount == 64 } shouldBe true
                other.inventory.isEmpty shouldBe true
                CivsCommand.completions(true, false, arrayOf("give")) shouldBe emptyList()
                CivsCommand.completions(true, true, arrayOf("give")) shouldBe listOf("give-resurrection-scroll")
            }
        }
    }

    test("autonomous placement is admin-only and preserves the whole village name") {
        val player = mockk<Player>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val host = mockk<CivsUiHost>(relaxed = true)
        val ui = mockk<CivsUi>(relaxed = true)
        every { host.beginAutonomousSelection(any(), any(), any()) } returns java.util.concurrent.CompletableFuture<Unit>()
        val router = CivsCommand(host, ui, mockk(relaxed = true), mockk(relaxed = true))
        val command = mockk<Command>()
        router.onCommand(player, command, "civs", arrayOf("autonomous"))
        verify(exactly = 1) { ui.openAutonomous(player, null) }
        router.onCommand(player, command, "civs", arrayOf("autonomous", "nordic", "Free", "Village"))
        verify(exactly = 1) { host.beginAutonomousSelection(player, "Free Village", "nordic") }
        every { player.hasPermission("arccivs.admin") } returns false
        router.onCommand(player, command, "civs", arrayOf("autonomous"))
        router.onCommand(player, command, "civs", arrayOf("autonomous", "nordic", "Other"))
        verify(exactly = 1) { ui.openAutonomous(player, null) }
        verify(exactly = 1) { host.beginAutonomousSelection(any(), any(), any()) }
        CivsCommand.completions(true, false, arrayOf("aut")) shouldBe emptyList()
        CivsCommand.completions(true, true, arrayOf("aut")) shouldBe listOf("autonomous")
        CivsCommand.completions(true, true, arrayOf("autonomous", "n")) shouldBe listOf("nordic")
    }

    test("warehouse maintenance accepts only console administrators and exact city building UUIDs") {
        val calls = mutableListOf<Pair<UUID, UUID>>()
        val router = CivsCommand(mockk(), mockk(), mockk(relaxed = true), mockk(relaxed = true), repairStorageRacks = { city, building ->
            calls += city to building; java.util.concurrent.CompletableFuture<Map<String, Int>>()
        })
        val console = mockk<ConsoleCommandSender>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val player = mockk<Player>(relaxed = true) { every { hasPermission(any<String>()) } returns true }
        val city = UUID.randomUUID(); val building = UUID.randomUUID(); val command = mockk<Command>()
        val args = arrayOf("repair-warehouse", city.toString(), building.toString())
        router.onCommand(player, command, "civs", args)
        router.onCommand(console, command, "civs", args + "extra")
        router.onCommand(console, command, "civs", arrayOf("repair-warehouse", "bad", building.toString()))
        every { console.hasPermission("arccivs.admin") } returns false
        router.onCommand(console, command, "civs", args)
        calls shouldBe emptyList()
        every { console.hasPermission("arccivs.admin") } returns true
        router.onCommand(console, command, "civs", args)
        calls shouldBe listOf(city to building)
        router.onCommand(console, command, "civs", arrayOf("repair-storage-racks", city.toString(), building.toString()))
        calls shouldBe listOf(city to building, city to building)
    }

    test("console settings route has a closed grammar and never accepts player authority") {
        val city = UUID.randomUUID()
        val requests = mutableListOf<Triple<UUID, CivSettlementSetting, Boolean>>()
        val router = CivsCommand(mockk(), mockk(), mockk(relaxed = true), mockk(relaxed = true), configureSetting = { id, setting, enabled ->
            requests += Triple(id, setting, enabled)
            java.util.concurrent.CompletableFuture<Unit>()
        })
        val console = mockk<ConsoleCommandSender>(relaxed = true) {
            every { hasPermission("arccivs.use") } returns true
            every { hasPermission("arccivs.admin") } returns true
        }
        val command = mockk<Command>()
        for (args in listOf(arrayOf("settings", city.toString(), "immortal-residents", "yes"),
            arrayOf("settings", "bad-uuid", "immortal-residents", "on"),
            arrayOf("settings", city.toString(), "other", "on"),
            arrayOf("settings", city.toString(), "immortal-residents", "on", "extra")))
            router.onCommand(console, command, "civs", args)
        requests shouldBe emptyList()
        val player = mockk<Player>(relaxed = true) {
            every { hasPermission(any<String>()) } returns true
        }
        val valid = arrayOf("settings", city.toString(), "immortal-residents", "on")
        router.onCommand(player, command, "civs", valid)
        requests shouldBe emptyList()
        every { console.hasPermission("arccivs.admin") } returns false
        router.onCommand(console, command, "civs", valid)
        requests shouldBe emptyList()
        every { console.hasPermission("arccivs.admin") } returns true
        router.onCommand(console, command, "civs", valid)
        requests shouldBe listOf(Triple(city, CivSettlementSetting.IMMORTAL_RESIDENTS, true))
    }
    test("the bundled city alias opens the same settlement menu as civs") {
        val definition = requireNotNull(CivsCommandTest::class.java.getResourceAsStream("/plugin.yml"))
            .bufferedReader(Charsets.UTF_8).use(YamlConfiguration::loadConfiguration)
        definition.getStringList("commands.civs.aliases") shouldBe listOf("city")
        val player = mockk<Player> { every { hasPermission("arccivs.use") } returns true }
        val ui = mockk<CivsUi>(relaxed = true)
        val router = CivsCommand(mockk(), ui, mockk(), mockk())
        val command = mockk<Command>()
        for (label in listOf("city", "civs")) router.onCommand(player, command, label, emptyArray()) shouldBe true
        verify(exactly = 2) { ui.open(player) }
    }

    test("command rejection and usage guidance have semantic feedback colors") {
        val messages = mutableListOf<net.kyori.adventure.text.Component>()
        val player = mockk<Player>(relaxed = true) {
            every { locale() } returns java.util.Locale.ENGLISH
            every { hasPermission("arccivs.use") } returns false
            every { sendMessage(capture(messages)) } returns Unit
        }
        val router = CivsCommand(mockk(), mockk(), CivsText.fromYaml(civsLocaleSource()), mockk())
        router.onCommand(player, mockk(), "city", emptyArray())
        messages.single().color() shouldBe CivsText.ERROR
        every { player.hasPermission("arccivs.use") } returns true
        router.onCommand(player, mockk(), "city", arrayOf("unknown"))
        messages.last().color() shouldBe CivsText.INFO
    }

    test("console and administrator debug routes preserve the exact system city and worker filters") {
        val city = UUID.randomUUID()
        val worker = UUID.randomUUID()
        val senders = listOf<CommandSender>(mockk<ConsoleCommandSender>(relaxed = true), mockk<Player>(relaxed = true))
        for (sender in senders) {
            val messages = mutableListOf<String>()
            every { sender.hasPermission("arccivs.use") } returns true
            every { sender.hasPermission("arccivs.admin") } returns true
            every { sender.sendMessage(capture(messages)) } returns Unit
            val requests = mutableListOf<Triple<String, UUID?, UUID?>>()
            val router = CivsCommand(mockk(), mockk(), mockk(), mockk(), debugState = { system, cityId, workerId ->
                requests += Triple(system, cityId, workerId)
                mapOf("pending" to 3, "phase" to "working")
            })
            router.onCommand(sender, mockk(), "civs", arrayOf("debug", "citizens", city.toString(), worker.toString())) shouldBe true
            requests shouldBe listOf(Triple("citizens", city, worker))
            messages.single().startsWith("ARCCIVS_DEBUG ") shouldBe true
            val payload = JsonParser.parseString(messages.single().removePrefix("ARCCIVS_DEBUG ")).asJsonObject
            payload["schema"].asInt shouldBe 1
            payload["system"].asString shouldBe "citizens"
            payload["city"].asString shouldBe city.toString()
            payload["worker"].asString shouldBe worker.toString()
            payload.getAsJsonObject("state")["pending"].asInt shouldBe 3
            payload.getAsJsonObject("state")["phase"].asString shouldBe "working"
        }
    }

    test("all debug emits one parseable console line for every supported system") {
        val systems = listOf("overview", "autonomy", "citizens", "worksites", "supply", "storage", "chunks",
            "construction", "resources", "residents", "research", "industry", "route-cache")
        val city = UUID.randomUUID()
        val worker = UUID.randomUUID()
        val messages = mutableListOf<String>()
        val sender = mockk<ConsoleCommandSender> {
            every { hasPermission("arccivs.use") } returns true
            every { hasPermission("arccivs.admin") } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        val requests = mutableListOf<Triple<String, UUID?, UUID?>>()
        val router = CivsCommand(mockk(), mockk(), mockk(), mockk(), debugState = { system, cityId, workerId ->
            requests += Triple(system, cityId, workerId)
            mapOf("source" to system, "note" to "one line\nwith \"quotes\"", "items" to listOf(1, 2))
        })
        router.onCommand(sender, mockk(), "civs", arrayOf("debug", "all", city.toString(), worker.toString())) shouldBe true
        CivsDebug.systems shouldBe systems
        requests shouldBe systems.map { Triple(it, city, worker) }
        messages.size shouldBe systems.size
        messages.map { line ->
            line.startsWith("ARCCIVS_DEBUG ") shouldBe true
            line.contains('\n') shouldBe false
            val payload = JsonParser.parseString(line.removePrefix("ARCCIVS_DEBUG ")).asJsonObject
            payload["schema"].asInt shouldBe 1
            (payload["generated_at_ms"].asLong > 0) shouldBe true
            payload["city"].asString shouldBe city.toString()
            payload["worker"].asString shouldBe worker.toString()
            val system = payload["system"].asString
            val state = payload.getAsJsonObject("state")
            state["source"].asString shouldBe system
            state["note"].asString shouldBe "one line\nwith \"quotes\""
            state.getAsJsonArray("items").map { it.asInt } shouldBe listOf(1, 2)
            system
        } shouldBe systems
    }

    test("debug without filters requests the overview from the console") {
        val messages = mutableListOf<String>()
        val sender = mockk<ConsoleCommandSender> {
            every { hasPermission("arccivs.use") } returns true
            every { hasPermission("arccivs.admin") } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        val requests = mutableListOf<Triple<String, UUID?, UUID?>>()
        val router = CivsCommand(mockk(), mockk(), mockk(), mockk(), debugState = { system, city, worker ->
            requests += Triple(system, city, worker)
            mapOf("ready" to true)
        })
        router.onCommand(sender, mockk(), "civs", arrayOf("debug")) shouldBe true
        requests shouldBe listOf(Triple("overview", null, null))
        messages.single().startsWith("ARCCIVS_DEBUG ") shouldBe true
        val payload = JsonParser.parseString(messages.single().removePrefix("ARCCIVS_DEBUG ")).asJsonObject
        payload["system"].asString shouldBe "overview"
        payload.getAsJsonObject("state")["ready"].asBoolean shouldBe true
    }

    test("stalls and counts are visible only to console and admin players including through aliases") {
        for ((sender, admin) in listOf<Pair<CommandSender, Boolean>>(mockk<Player>(relaxed = true) to true,
            mockk<ConsoleCommandSender>(relaxed = true) to true, mockk<CommandSender>(relaxed = true) to true,
            mockk<Player>(relaxed = true) to false)) {
            every { sender.hasPermission("arccivs.use") } returns true
            every { sender.hasPermission("arccivs.admin") } returns admin
            val allowed = admin && (sender is Player || sender is ConsoleCommandSender)
            val reports = mutableListOf<String>()
            every { sender.sendMessage(capture(reports)) } returns Unit
            var requests = 0
            val router = CivsCommand(mockk(), mockk(), CivsText.fromYaml(civsLocaleSource()), mockk(),
                debugState = { section, city, worker ->
                    requests++
                    Triple(section, city, worker) shouldBe Triple(if (requests == 1) "stalls" else "counts", null, null)
                    mapOf("total" to 0)
                })
            router.onTabComplete(sender, mockk(), "city", arrayOf("d")).contains("debug") shouldBe allowed
            router.onTabComplete(sender, mockk(), "city", arrayOf("debug", "sta")) shouldBe
                if (allowed) listOf("stalls") else emptyList()
            router.onCommand(sender, mockk(), "city", arrayOf("debug", "stalls")) shouldBe true
            requests shouldBe if (allowed) 1 else 0
            router.onTabComplete(sender, mockk(), "city", arrayOf("debug", "cou")) shouldBe
                if (allowed) listOf("counts") else emptyList()
            router.onCommand(sender, mockk(), "city", arrayOf("debug", "counts")) shouldBe true
            requests shouldBe if (allowed) 2 else 0
            reports.count { it.startsWith("ARCCIVS_DEBUG ") } shouldBe requests
        }
    }

    test("debug never invokes its provider when use or administrator permission is denied") {
        for ((use, admin) in listOf(false to true, true to false)) {
            val messages = mutableListOf<net.kyori.adventure.text.Component>()
            val player = mockk<Player>(relaxed = true) {
                every { locale() } returns java.util.Locale.ENGLISH
                every { hasPermission("arccivs.use") } returns use
                every { hasPermission("arccivs.admin") } returns admin
                every { sendMessage(capture(messages)) } returns Unit
            }
            var requests = 0
            val router = CivsCommand(mockk(), mockk(), CivsText.fromYaml(civsLocaleSource()), mockk(),
                debugState = { _, _, _ -> requests++; emptyMap() })
            router.onCommand(player, mockk(), "civs", arrayOf("debug", "all")) shouldBe true
            requests shouldBe 0
            messages.single().color() shouldBe CivsText.ERROR
        }
    }

    test("layout export is asynchronous and permission failures stay bounded and structured") {
        val city = UUID.randomUUID()
        for ((use, admin) in listOf(false to true, true to false, true to true)) {
            val messages = mutableListOf<String>()
            val player = mockk<Player>(relaxed = true) {
                every { hasPermission("arccivs.use") } returns use
                every { hasPermission("arccivs.admin") } returns admin
                every { sendMessage(capture(messages)) } returns Unit
            }
            val scheduler = ru.arc.core.TestTaskScheduler()
            val tasks = ru.arc.core.LifecycleTaskScope(scheduler)
            val completion = java.util.concurrent.CompletableFuture<Map<String, Any?>>()
            val requests = mutableListOf<Pair<UUID, Boolean>>()
            val router = CivsCommand(mockk(), mockk(), mockk(), tasks, debugLayout = { id, terrain ->
                requests += id to terrain
                completion
            })
            router.onCommand(player, mockk(), "civs", arrayOf("debug", "layout", city.toString(), "terrain")) shouldBe true
            if (use && admin) {
                requests shouldBe listOf(city to true)
                messages shouldBe emptyList()
                completion.complete(mapOf("city" to city, "path" to "debug/layout/$city.json", "bytes" to 120))
                scheduler.executeImmediate()
                val receipt = JsonParser.parseString(messages.single().removePrefix("ARCCIVS_DEBUG ")).asJsonObject
                receipt["status"].asString shouldBe "completed"
                receipt["path"].asString shouldBe "debug/layout/$city.json"
                receipt["bytes"].asInt shouldBe 120
            } else {
                requests shouldBe emptyList()
                val denied = JsonParser.parseString(messages.single().removePrefix("ARCCIVS_DEBUG ")).asJsonObject
                denied["system"].asString shouldBe "layout"
                denied["status"].asString shouldBe "failed"
                denied["error"].asString shouldBe "not-authorized"
            }
            tasks.close()
        }
    }

    test("layout export rejects malformed arguments before invoking its provider and reports export failures") {
        val city = UUID.randomUUID()
        val messages = mutableListOf<String>()
        val sender = mockk<ConsoleCommandSender> {
            every { hasPermission(any<String>()) } returns true
            every { sendMessage(capture(messages)) } returns Unit
        }
        val scheduler = ru.arc.core.TestTaskScheduler()
        val tasks = ru.arc.core.LifecycleTaskScope(scheduler)
        var requests = 0
        val router = CivsCommand(mockk(), mockk(), mockk(), tasks, debugLayout = { _, _ ->
            requests++
            java.util.concurrent.CompletableFuture.failedFuture(CivsRejection("city-not-found"))
        })
        for ((args, error) in listOf(
            arrayOf("debug", "layout") to "invalid-layout-arguments",
            arrayOf("debug", "layout", "1-1-1-1-1") to "invalid-city-id",
            arrayOf("debug", "layout", city.toString(), "other") to "invalid-layout-arguments",
            arrayOf("debug", "layout", city.toString(), "terrain", "extra") to "invalid-layout-arguments",
        )) {
            router.onCommand(sender, mockk(), "civs", args)
            scheduler.executeImmediate()
            JsonParser.parseString(messages.last().removePrefix("ARCCIVS_DEBUG ")).asJsonObject["error"].asString shouldBe error
        }
        requests shouldBe 0
        router.onCommand(sender, mockk(), "civs", arrayOf("debug", "layout", city.toString()))
        scheduler.executeImmediate()
        requests shouldBe 1
        JsonParser.parseString(messages.last().removePrefix("ARCCIVS_DEBUG ")).asJsonObject["error"].asString shouldBe "city-not-found"
        tasks.close()
    }

    test("suggestions stay within exact syntax and never request Bukkit player fallback") {
        CivsCommand.completions(false, true, arrayOf("")) shouldBe emptyList()
        CivsCommand.completions(true, false, arrayOf("")) shouldBe listOf("preview", "villages")
        CivsCommand.completions(true, true, arrayOf("r")) shouldBe listOf("reload")
        CivsCommand.completions(true, true, arrayOf("status", "")) shouldBe emptyList()
        CivsCommand.completions(true, true, arrayOf("unknown")) shouldBe emptyList()
        CivsCommand.completions(true, false, arrayOf("debug")) shouldBe emptyList()
        CivsCommand.completions(true, true, arrayOf("debug", "Wo")) shouldBe listOf("worksites")
        CivsCommand.completions(true, true, arrayOf("debug", "all", "")) shouldBe emptyList()
        CivsCommand.completions(true, true, arrayOf("debug", "lay")) shouldBe listOf("layout")
        CivsCommand.completions(true, true, arrayOf("debug", "layout", UUID.randomUUID().toString(), "t")) shouldBe listOf("terrain")
        CivsCommand.completions(true, false, arrayOf("debug", "layout", UUID.randomUUID().toString(), "t")) shouldBe emptyList()
        val systems = listOf("all", "overview", "autonomy", "citizens", "worksites", "supply", "storage", "chunks",
            "construction", "resources", "residents", "research", "industry", "route-cache", "stalls", "terrain", "roads", "counts", "layout")
        val router = CivsCommand(mockk(), mockk(), mockk(), mockk())
        for ((use, admin) in listOf(false to true, true to false, true to true)) {
            val sender = mockk<Player> {
                every { hasPermission("arccivs.use") } returns use
                every { hasPermission("arccivs.admin") } returns admin
            }
            router.onTabComplete(sender, mockk(), "civs", arrayOf("debug", "")) shouldBe
                if (use && admin) systems else emptyList()
        }
    }

    test("the village visit command is public and never opens autonomous management") {
        val ui = mockk<CivsUi>(relaxed = true)
        val player = mockk<Player> { every { hasPermission("arccivs.use") } returns true }
        val router = CivsCommand(mockk(), ui, mockk(), mockk())
        router.onCommand(player, mockk(), "city", arrayOf("villages")) shouldBe true
        verify(exactly = 1) { ui.openVillages(player) }
        verify(exactly = 0) { ui.openAutonomous(any(), any()) }
    }
})
