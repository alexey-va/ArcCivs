package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Bukkit
import org.bukkit.Material
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.chunk.PaperChunkKey
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor

class CivsPlatformEdgeRepairTest : FunSpec({
    test("the hillside follows a signed avenue while its whole three-wide staircase and both end rows remain unchanged") {
        edgeScenario { f ->
            val w = f.installAvenue()
            val old = f.city
            val preview = f.terrace(w)
            preview["state"] shouldBe "preview"
            preview["join_step"] shouldBe 1
            f.written shouldBe emptyList()
            val proof = preview["proof"] as String
            f.terrace(w, proof)["state"] shouldBe "committed"
            val receipt = requireNotNull(f.written.single().platformEdge)
            receipt.cells.all { it.position.x in w.first + 1 until w.last && it.position.z in 10..13 } shouldBe true
            for (p in receipt.profiles) {
                val edge = p.first()
                (7..9).map { f.block(edge.copy(z = it)) }.distinct().size shouldBe 1
                val terrain = p[1]
                terrain.y - edge.y shouldBe 1
                f.block(terrain) shouldBe CivsEntrancePath.GRASS
            }
            f.block(CivPosition(8, 73, 10)) shouldBe "minecraft:air"
            f.block(CivPosition(8, 69, 10)) shouldBe CivsEntrancePath.GRASS
            f.block(CivPosition(10, 69, 8)) shouldBe CivsSettlementLayout.pathStair(old.style, -1, 0)
            f.city.copy(revision = old.revision) shouldBe old
            f.terrace(w)["state"] shouldBe "current"
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-stale-preview"
            f.written.size shouldBe 1
        }
    }

    test("a changed middle stair, unsigned owner or outside request prevents a bank repair") {
        edgeScenario { f ->
            val w = f.installAvenue()
            val proof = f.terrace(w)["proof"] as String
            val p = CivPosition(10, 69, 8)
            val tread = f.block(p)
            f.put(p, CivsStreetStairs.BED)
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-street"
            f.put(p, tread)
            f.occupied = true
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-occupied"
            f.occupied = false
            f.changeStreetCapture()
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-stale-preview"
            for (bad in listOf(w.copy(first = -1), w.copy(last = 8), w.copy(first = 5, last = 31),
                w.copy(face = CivPlatformEdgeFace.EAST), w.copy(face = CivPlatformEdgeFace.STREET),
                w.copy(contour = true), w.copy(slope = false), w.copy(maxJoinStep = 2)))
                shouldThrow<CivsRejection> { f.terrace(bad) }.reason shouldBe "platform-edge-window"
            f.reserveBankRoute(11)
            f.reason { f.terrace(w) } shouldBe "platform-edge-reserved"
            f.written shouldBe emptyList()
        }
        edgeScenario { f ->
            val w = f.installAvenue(unsigned = true)
            f.reason { f.terrace(w) } shouldBe "platform-edge-street"
        }
    }

    test("a neighbouring queued flight keeps its shoulder beyond the avenue even if its lanes do not overlap") {
        edgeScenario { f ->
            val w = f.installAvenue()
            val proof = f.terrace(w)["proof"] as String
            f.reserveBankRoute(15, rising = true)
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-reserved"
            f.block(CivPosition(8, 73, 13)) shouldBe CivsEntrancePath.GRASS
            f.written shouldBe emptyList()
        }
    }

    test("a shared level landing remains valid but a partial street cannot claim a conflicting stair") {
        for (drop in listOf(false, true)) edgeScenario { f ->
            val w = f.installAvenue()
            f.addSideApproach(drop)
            if (drop) f.reason { f.terrace(w) } shouldBe "platform-edge-street"
            else f.terrace(w)["state"] shouldBe "preview"
            f.written shouldBe emptyList()
        }
    }

    test("a partially excavated hill replays exactly once and cannot shed a tread witness") {
        edgeScenario { f ->
            val w = f.installAvenue()
            val draft = f.transaction(w)
            val tx = Gson().fromJson(Gson().toJson(draft), CivInventoryTransaction::class.java).validated()
            val r = requireNotNull(tx.platformEdge)
            val trimmed = r.copy(witnesses = r.witnesses.filterNot { it.position == CivPosition(11, 70, 8) })
            shouldThrow<CivsRejection> { trimmed.validated(tx.after) }
            val moved = r.copy(cells = r.cells + CivPlanBlock(CivPosition(9, 68, 8), CivsStreetStairs.BED, "minecraft:air"))
            shouldThrow<CivsRejection> { moved.validated(tx.after) }
            for (cell in r.cells.take(r.cells.size / 2)) f.put(cell.position, cell.after)
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.retired shouldBe listOf(tx.id)
            f.nativePersists shouldBe listOf(tx.id)
            r.cells.all { f.block(it.position) == it.after } shouldBe true
            r.witnesses.all { f.block(it.position) == it.state } shouldBe true
            f.terrace(w)["state"] shouldBe "current"
        }
    }

    test("a flat old street finishes from signed caps in one durable repair, never touching the adjacent curb") {
        edgeScenario { f ->
            val lanes = f.installRoadCaps()
            val old = f.city
            val preview = f.pave()
            preview["state"] shouldBe "preview"
            preview["changed_cells"] shouldBe lanes.size
            f.written shouldBe emptyList()
            f.pave(preview["proof"] as String)["state"] shouldBe "committed"
            f.written.single().worldChanges!!.map { it.position }.toSet() shouldBe lanes.toSet()
            for (p in lanes) f.block(p) shouldBe "minecraft:dirt_path"
            f.block(CivPosition(2, 68, 6)) shouldBe "minecraft:andesite"
            f.city.copy(revision = old.revision) shouldBe old
            f.nativePersists shouldBe listOf(f.written.single().id)
            val again = f.pave()
            // The unsigned natural threshold is absent in this fixture.
            again["state"] shouldBe "skipped"
            again["page_size"] shouldBe lanes.size + 1
            again["already_finished"] shouldBe lanes.size
            again["skipped"] shouldBe 1
            f.reason { f.pave(preview["proof"] as String) } shouldBe "platform-edge-stale-preview"
            f.written.size shouldBe 1
        }
    }

    test("one reserved column in a street page invalidates the old preview and lets neighbours finish once") {
        edgeScenario { f ->
            val caps = f.installRoadCaps()
            val page = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 5, landings = true, sharedRoutes = true)
            val held = CivPosition(0, 68, 8)
            val allowed = caps.filter { it.z >= 7 && it != held }
            val old = f.terrace(page)
            val inventory = requireNotNull(f.city.inventory)
            f.replaceCity(f.city.copy(inventory = inventory.copy(containers = listOf(held.copy(y = 61)))))
            val before = f.city
            val preview = f.terrace(page)
            preview["eligible_lanes"] shouldBe old["eligible_lanes"]
            preview["page_size"] shouldBe 6
            preview["changed_cells"] shouldBe allowed.size
            preview["skipped_by_reason"] shouldBe mapOf("reserved" to 1)
            f.reason { f.terrace(page, old["proof"] as String) } shouldBe "platform-edge-stale-preview"
            f.written shouldBe emptyList()
            f.terrace(page, preview["proof"] as String)["state"] shouldBe "committed"
            val tx = f.written.single()
            requireNotNull(tx.worldChanges).map { it.position }.toSet() shouldBe allowed.toSet()
            f.nativePersists shouldBe listOf(tx.id)
            f.retired shouldBe listOf(tx.id)
            f.city.copy(revision = before.revision) shouldBe before
            allowed.all { f.block(it) == CivsStreetStairs.PATH } shouldBe true
            (caps - allowed.toSet()).all { f.block(it) == CivsStreetStairs.BED } shouldBe true
            val repeat = f.terrace(page)
            repeat["state"] shouldBe "skipped"
            repeat["changed_cells"] shouldBe 0
            repeat["already_finished"] shouldBe allowed.size
            repeat["skipped_by_reason"] shouldBe mapOf("reserved" to 1)
            f.written.size shouldBe 1
        }
    }

    test("the farm rim protects only its own street columns on preview and journal replay") {
        edgeScenario { f ->
            val town = f.installLongStreet()
            val page = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95, landings = true, sharedRoutes = true)
            val former = f.transaction(page)
            val farm = CivBuilding(UUID(78, 35), BuildingType.FARM, 1, CivPosition(20, 68, 18), 180,
                "${FARM_SOURCE}1", CivBox(CivPosition(12, 67, 19), CivPosition(28, 87, 44)), CivPosition(20, 69, 18),
                BuildingPhase.ACTIVE, control = CivPosition(20, 69, 21))
            f.replaceCity(town.copy(buildings = town.buildings + farm))
            val protected = (24..40).map { CivPosition(0, 68, it) }.toSet()
            val expected = requireNotNull(former.worldChanges).map { it.position }.toSet() - protected
            val preview = f.terrace(page)
            (preview["skipped_by_reason"] as Map<*, *>)["reserved"] shouldBe protected.size
            preview["changed_cells"] shouldBe expected.size
            val draft = f.transaction(page)
            val tx = Gson().fromJson(Gson().toJson(draft), CivInventoryTransaction::class.java).validated()
            requireNotNull(tx.worldChanges).map { it.position }.toSet() shouldBe expected
            f.put(expected.first(), CivsStreetStairs.PATH)
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.retired shouldBe listOf(tx.id)
            f.nativePersists shouldBe listOf(tx.id)
            protected.all { f.block(it) == CivsStreetStairs.BED } shouldBe true
            expected.all { f.block(it) == CivsStreetStairs.PATH } shouldBe true
            f.terrace(page)["state"] shouldBe "skipped"
        }
    }

    test("street preview accounts for uncovered beds, snow and protected materials without touching the blocks") {
        edgeScenario { f ->
            val caps = f.installRoadCaps()
            f.put(caps[0], CivsStreetStairs.PATH)
            f.put(caps[1].copy(y = 69), "minecraft:snow[layers=1]")
            f.put(caps[2].copy(y = 69), "minecraft:short_grass")
            f.put(caps[3], CivsRoadCurb.STONE)
            f.put(caps[4].copy(y = 67), "minecraft:air")
            val state = f.pave()
            state["already_finished"] shouldBe 1
            state["skipped_by_reason"] shouldBe mapOf("other-floor" to 1, "snow" to 1,
                "obstructed" to 1, "curb" to 1, "support" to 1)
            state["skipped"] shouldBe 5
            state["changed_cells"] shouldBe caps.size - 5
            f.written shouldBe emptyList()
            f.block(caps[1].copy(y = 69)) shouldBe "minecraft:snow[layers=1]"
        }
    }

    test("a snow page lifts only one natural layer directly over a verified path") {
        edgeScenario { f ->
            val beds = f.installRoadCaps()
            val w = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 63, landings = true,
                sharedRoutes = true, snow = true)
            val caps = beds.map { it.copy(y = it.y + 1) }
            val snow = CivsPlatformEdge.THIN_SNOW
            caps.forEach { f.put(it, snow) }
            f.put(caps[0], "minecraft:snow[layers=2]")
            f.put(caps[1].copy(y = 70), "minecraft:oak_planks")
            f.put(beds[2], CivsRoadCurb.STONE)
            f.put(beds[3].copy(y = 67), "minecraft:air")
            f.put(caps[4], "minecraft:air")
            for (bad in listOf(w.copy(last = 64), w.copy(sharedRoutes = null), w.copy(snow = false)))
                shouldThrow<CivsRejection> { f.terrace(bad) }.reason shouldBe "platform-edge-window"
            val before = f.city
            val preview = f.terrace(w)
            preview["path_cells"] shouldBe 8
            preview["thin_snow"] shouldBe 7
            preview["changed_cells"] shouldBe 15
            preview["after_materials"] shouldBe mapOf("minecraft:dirt_path" to 8, "minecraft:air" to 7)
            f.put(caps[5], "minecraft:snow[layers=2]")
            val proof = preview["proof"] as String
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-stale-preview"
            f.written shouldBe emptyList()
            f.put(caps[5], snow)
            f.terrace(w, proof)["state"] shouldBe "committed"
            for (p in beds.drop(4)) f.block(p) shouldBe CivsStreetStairs.PATH
            for (p in caps.drop(4)) f.block(p) shouldBe "minecraft:air"
            for (p in caps.subList(1, 4)) f.block(p) shouldBe snow
            f.block(caps.first()) shouldBe "minecraft:snow[layers=2]"
            f.block(beds[2]) shouldBe CivsRoadCurb.STONE
            f.city.copy(revision = before.revision) shouldBe before
            val again = f.terrace(w)
            again["state"] shouldBe "skipped"
            again["changed_cells"] shouldBe 0
            f.nativePersists shouldBe listOf(f.written.single().id)
        }
    }

    test("snow recovery binds every lifted layer to a floor in the same receipt and preserves the page order") {
        edgeScenario { f ->
            val beds = f.installRoadCaps()
            val w = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 63, landings = true,
                sharedRoutes = true, snow = true)
            beds.forEach { f.put(it.copy(y = it.y + 1), CivsPlatformEdge.THIN_SNOW) }
            val tx = f.transaction(w)
            val receipt = requireNotNull(tx.platformEdge)
            val cells = receipt.cells
            val first = cells.first()
            val covers = beds.map { it.copy(y = it.y + 1) }.toSet()
            cells.take(beds.size).map { it.position }.toSet() shouldBe covers
            cells.size shouldBe 2 * beds.size
            for (bad in listOf(
                first.copy(position = first.position.copy(y = 70)), first.copy(before = "minecraft:snow[layers=2]"),
                first.copy(position = CivPosition(2, 69, 6)), first.copy(after = "minecraft:stone"),
            )) shouldThrow<CivsRejection> { receipt.copy(cells = listOf(bad) + cells.drop(1)).validated(f.city) }
            shouldThrow<CivsRejection> { receipt.copy(window = w.copy(snow = null)).validated(f.city) }
            shouldThrow<CivsRejection> { receipt.copy(cells = cells.take(2).reversed() + cells.drop(2)).validated(f.city) }
            cells.take(beds.size + 2).forEach { f.put(it.position, it.after) }
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 0
            f.journal.pendingCount shouldBe 0
            f.nativePersists shouldBe listOf(tx.id)
            for (p in covers) f.block(p) shouldBe "minecraft:air"
            for (p in beds) f.block(p) shouldBe CivsStreetStairs.PATH
            f.block(CivPosition(2, 68, 6)) shouldBe "minecraft:andesite"
            f.terrace(w)["changed_cells"] shouldBe 0
        }
    }

    test("pave the three level lanes at the foot of an intact flight without paying for or replacing its treads") {
        edgeScenario { f ->
            f.installAvenue()
            val lower = (7..9).map { z -> CivPosition(9, 68, z) }
            val high = (10..12).flatMap { x -> (7..9).map { z -> CivPosition(x, x + 59, z) } }
            for (p in lower + high) f.put(p.copy(y = p.y - 1), "minecraft:dirt")
            for (p in lower) f.put(p, CivsStreetStairs.BED)
            val actual = high.map(f::block)
            actual.all { "_stairs[" in it } shouldBe true
            val preview = f.pave()
            preview["state"] shouldBe "preview"
            f.pave(preview["proof"] as String)["state"] shouldBe "committed"
            lower.map(f::block) shouldBe List(3) { CivsStreetStairs.PATH }
            high.map(f::block) shouldBe actual
            f.written.single().worldChanges!!.none { it.position in high } shouldBe true
            f.pave()["changed_cells"] shouldBe 0
        }
    }

    test("a signed flat through street can finish the single remaining shoulder under a refitted house turn") {
        edgeScenario { f ->
            val old = f.installSharedEntry()
            val window = old.copy(sharedEntries = true)
            Gson().toJson(old).contains("sharedEntries") shouldBe false
            val row = (5..7).map { CivPosition(it, 68, 7) }
            val mouth = row[1]
            val approach = row.map { it.copy(z = 6) }
            val tx = f.transaction(old)
            val changes = requireNotNull(tx.worldChanges).map { it.position }
            changes.containsAll(approach + row.first() + row.last()) shouldBe true
            (mouth in changes) shouldBe false
            f.recovered = listOf(Gson().fromJson(Gson().toJson(tx), CivInventoryTransaction::class.java).validated())
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.retired shouldBe listOf(tx.id)
            f.block(mouth) shouldBe CivsStreetStairs.BED
            val before = f.city
            val signed = f.transaction(window)
            requireNotNull(signed.worldChanges).map { it.position } shouldBe listOf(mouth)
            requireNotNull(signed.platformEdge).witnesses.filter { it.state == CivsStreetStairs.PATH }
                .map { it.position }.toSet() shouldBe setOf(row.first(), row.last())
            val preview = f.terrace(window)
            f.terrace(window, preview["proof"] as String)["state"] shouldBe "committed"
            f.city.copy(revision = before.revision) shouldBe before
            (row + approach).map(f::block) shouldBe List(6) { CivsStreetStairs.PATH }
            f.terrace(window)["changed_cells"] shouldBe 0
        }
    }

    test("shared turn with two paid wings in the same page replays from a saved prefix") {
        edgeScenario { f ->
            val window = f.installSharedEntry().copy(sharedEntries = true)
            val row = (5..7).map { CivPosition(it, 68, 7) }
            val tx = Gson().fromJson(Gson().toJson(f.transaction(window)), CivInventoryTransaction::class.java).validated()
            requireNotNull(tx.worldChanges).map { it.position }.containsAll(row) shouldBe true
            requireNotNull(tx.platformEdge).witnesses.none { it.position in row } shouldBe true
            val before = f.city
            f.put(row.first(), CivsStreetStairs.PATH)
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.retired shouldBe listOf(tx.id)
            f.nativePersists shouldBe listOf(tx.id)
            f.city.copy(revision = before.revision) shouldBe before
            row.map(f::block) shouldBe List(3) { CivsStreetStairs.PATH }
        }
    }

    test("a short turn can cross another house's through route without borrowing its pavement") {
        edgeScenario { f ->
            val old = f.installSharedEntry(short = true).copy(sharedEntries = true)
            val w = old.copy(throughEntries = true)
            val middle = CivPosition(6, 68, 7)
            val sides = listOf(middle.copy(x = 5), middle.copy(x = 7))
            val peer = f.installThroughHouse()
            Gson().toJson(old).contains("throughEntries") shouldBe false
            shouldThrow<CivsRejection> { f.terrace(w.copy(sharedEntries = null)) }.reason shouldBe "platform-edge-window"
            val first = f.terrace(old)
            f.terrace(old, first["proof"] as String)["state"] shouldBe "committed"
            sides.map(f::block) shouldBe List(2) { CivsStreetStairs.PATH }
            f.block(middle) shouldBe CivsStreetStairs.BED
            f.terrace(old)["changed_cells"] shouldBe 0
            val tx = Gson().fromJson(Gson().toJson(f.transaction(w)), CivInventoryTransaction::class.java).validated()
            requireNotNull(tx.worldChanges).map { it.position } shouldBe listOf(middle)
            requireNotNull(tx.platformEdge).witnesses.filter { it.state == CivsStreetStairs.PATH }
                .map { it.position }.toSet() shouldBe sides.toSet()
            val proof = f.terrace(w)["proof"] as String
            f.alterThroughHouse { peer.copy(capturedSha256 = "7".repeat(64)) }
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-stale-preview"
            f.alterThroughHouse { peer }
            val before = f.city
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.city.copy(revision = before.revision) shouldBe before
            f.block(middle) shouldBe CivsStreetStairs.PATH
            f.terrace(w)["changed_cells"] shouldBe 0
        }
    }

    test("a refitted avenue with a distant paid regrade can lend only the centre between two finished wings") {
        edgeScenario { f ->
            val old = f.installSharedEntry(short = true).copy(sharedEntries = true)
            val w = old.copy(throughEntries = true)
            f.installThroughHouse()
            f.upgradeAvenue(regraded = true)
            val centre = CivPosition(6, 68, 7)
            val left = centre.copy(x = 5)
            val right = centre.copy(x = 7)
            for (x in 5..7) f.put(centre.copy(x = x, z = 6), CivsStreetStairs.PATH)
            f.put(left, CivsStreetStairs.PATH)
            f.terrace(w)["changed_cells"] shouldBe 0
            f.put(right, CivsStreetStairs.PATH)
            f.terrace(old)["changed_cells"] shouldBe 0
            val tx = Gson().fromJson(Gson().toJson(f.transaction(w)), CivInventoryTransaction::class.java).validated()
            requireNotNull(tx.worldChanges).map { it.position } shouldBe listOf(centre)
            requireNotNull(tx.platformEdge).witnesses.filter { it.state == CivsStreetStairs.PATH }
                .map { it.position }.toSet() shouldBe setOf(left, right)
            val preview = f.terrace(w)["proof"] as String
            f.put(left, CivsStreetStairs.BED)
            f.reason { f.terrace(w, preview) } shouldBe "platform-edge-stale-preview"
            f.block(centre) shouldBe CivsStreetStairs.BED
            f.put(left, CivsStreetStairs.PATH)
            val ready = f.terrace(w)
            f.terrace(w, ready["proof"] as String)["state"] shouldBe "committed"
            f.block(centre) shouldBe CivsStreetStairs.PATH
            f.terrace(w)["changed_cells"] shouldBe 0
        }
    }

    test("a through route cannot lend its neighbour a stale, sloping or occupied approach") {
        edgeScenario { f ->
            val w = f.installSharedEntry(short = true).copy(sharedEntries = true, throughEntries = true)
            val p = CivPosition(6, 68, 7)
            val other = f.installThroughHouse()
            val terrain = requireNotNull(other.terrain)
            fun admits() = requireNotNull(f.transaction(w).worldChanges).any { it.position == p }
            admits() shouldBe true
            val tx = Gson().fromJson(Gson().toJson(f.transaction(w)), CivInventoryTransaction::class.java).validated()
            val moved = other.building.copy(anchor = other.building.anchor.copy(x = 12))
            for (bad in listOf(other.copy(adminPlacement = true), other.copy(capturedSha256 = null),
                other.copy(terrain = terrain.copy(route = terrain.route.map {
                    if (it.x == 8 && it.z == 8) it.copy(y = 70) else it })),
                other.copy(terrain = terrain.copy(blocks = listOf(
                    CivPlanBlock(p.copy(x = 5, y = 67), "minecraft:air", "minecraft:dirt")))),
                other.copy(blocks = other.blocks + CivPlanBlock(p.copy(y = 69), "minecraft:air", "minecraft:torch")),
                other.copy(terrain = terrain.copy(paidGateFloors = listOf(p))),
                other.copy(terrain = terrain.copy(paidWaterFloors = listOf(p))),
                other.copy(terrain = terrain.copy(stairPaths = setOf(p))),
                other.copy(building = moved))) {
                f.alterThroughHouse { bad }
                admits() shouldBe false
            }
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 1
            f.nativePersists.size shouldBe 0
            f.block(p) shouldBe CivsStreetStairs.BED
        }
    }

    test("a third retained crossing with a stale anchor cannot disappear on preview or cold replay") {
        edgeScenario { f ->
            val w = f.installSharedEntry().copy(sharedEntries = true)
            val mouth = CivPosition(6, 68, 7)
            val other = f.city.buildings[1].copy(id = UUID(78, 55), anchor = CivPosition(11, 68, 16), rotation = 180,
                entrance = CivPosition(11, 69, 15), bounds = CivBox(CivPosition(10, 68, 16), CivPosition(12, 74, 18)))
            f.replaceCity(CivsRules.validate(f.city.copy(buildings = f.city.buildings + other)))
            val tx = Gson().fromJson(Gson().toJson(f.transaction(w)), CivInventoryTransaction::class.java).validated()
            requireNotNull(tx.worldChanges).any { it.position == mouth } shouldBe true
            val proof = f.terrace(w)["proof"] as String
            val route = (0..8).map { CivPosition(0, 69, it) } + (1..11).map { CivPosition(it, 69, 8) } +
                (9..15).map { CivPosition(11, 69, it) }
            val stale = other.copy(phase = BuildingPhase.CONSTRUCTING, anchor = other.anchor.copy(x = 12))
            f.addRetainedPlan(CivPlacementPlan(other.id, f.city.id, f.city.worldId, stale,
                listOf(CivPlanBlock(stale.anchor, "minecraft:air", "minecraft:oak_planks")), "5".repeat(64),
                CivTerraformPlan(CivBox(CivPosition(-1, 68, 0), CivPosition(12, 69, 16)), emptyList(), route, 68, 0, 0)))
            requireNotNull(f.transaction(w).worldChanges).none { it.position == mouth } shouldBe true
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-stale-preview"
            f.put(mouth.copy(x = 5), CivsStreetStairs.PATH)
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 1
            f.nativePersists.size shouldBe 0
            f.block(mouth) shouldBe CivsStreetStairs.BED
        }
    }

    test("a reserved wing or a changed road beside the turn blocks both commit and replay") {
        edgeScenario { f ->
            val window = f.installSharedEntry().copy(sharedEntries = true)
            val row = (5..7).map { CivPosition(it, 68, 7) }
            val mouth = row[1]
            f.put(row.last(), CivsStreetStairs.PATH)
            val before = f.city
            val inventory = requireNotNull(before.inventory)
            f.replaceCity(before.copy(inventory = inventory.copy(containers = listOf(row.last().copy(y = 61)))))
            requireNotNull(f.transaction(window).worldChanges).none { it.position == mouth } shouldBe true
            f.replaceCity(before)
            val tx = Gson().fromJson(Gson().toJson(f.transaction(window)), CivInventoryTransaction::class.java).validated()
            requireNotNull(tx.worldChanges).any { it.position == mouth } shouldBe true
            val preview = f.terrace(window)
            f.put(row.last(), "minecraft:andesite")
            requireNotNull(f.transaction(window).worldChanges).none { it.position == mouth } shouldBe true
            f.reason { f.terrace(window, preview["proof"] as String) } shouldBe "platform-edge-stale-preview"
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 1
            f.nativePersists.size shouldBe 0
            f.block(mouth) shouldBe CivsStreetStairs.BED
            f.block(row.last()) shouldBe "minecraft:andesite"
        }
    }

    test("only new STREET pages finish the original beds of the refitted owner and preserve the stair row") {
        edgeScenario { f ->
            f.refittedAvenue()
            val old = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95, landings = true, sharedRoutes = true)
            Gson().toJson(old).contains("retainedOwners") shouldBe false
            f.terrace(old)["eligible_lanes"] shouldBe 0
            val window = old.copy(retainedOwners = true)
            shouldThrow<CivsRejection> { f.terrace(window.copy(sharedRoutes = null)) }.reason shouldBe "platform-edge-window"
            val lower = (7..9).map { CivPosition(9, 68, it) }
            val level = (7..9).map { CivPosition(8, 68, it) }
            val row = (7..9).map { CivPosition(10, 69, it) }
            val treads = row.map(f::block)
            val exit = CivPosition(0, 68, 0)
            f.put(exit.copy(y = 67), "minecraft:dirt")
            f.put(exit, CivsEntrancePath.GRASS)
            val tx = Gson().fromJson(Gson().toJson(f.transaction(window)), CivInventoryTransaction::class.java).validated()
            val cells = requireNotNull(tx.worldChanges)
            cells.map { it.position }.containsAll(lower + level) shouldBe true
            cells.all { it.before == CivsStreetStairs.BED && it.after == CivsStreetStairs.PATH } shouldBe true
            requireNotNull(tx.platformEdge).witnesses.filter { it.position in row }.map { it.position } shouldBe row
            val before = f.city
            f.put(lower.first(), CivsStreetStairs.PATH)
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.retired shouldBe listOf(tx.id)
            f.nativePersists shouldBe listOf(tx.id)
            f.city.copy(revision = before.revision) shouldBe before
            (lower + level).map(f::block) shouldBe List(6) { CivsStreetStairs.PATH }
            row.map(f::block) shouldBe treads
            f.block(exit) shouldBe CivsEntrancePath.GRASS
        }
    }

    test("the captured owner must still prove the refit at preview and cold replay") {
        edgeScenario { f ->
            f.refittedAvenue()
            val window = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95,
                landings = true, sharedRoutes = true, retainedOwners = true)
            val plan = f.avenueOwner
            val old = plan.building
            val tx = f.transaction(window)
            val proof = f.terrace(window)["proof"] as String
            for (bad in listOf(old.copy(schematicId = "fixture/other/level1"), old.copy(control = null),
                old.copy(phase = BuildingPhase.SITE), old.copy(rotation = 180))) {
                f.avenueOwner = plan.copy(building = bad)
                f.terrace(window)["eligible_lanes"] shouldBe 0
            }
            f.avenueOwner = plan.copy(building = old.copy(control = CivPosition(19, 72, 7)))
            f.reason { f.terrace(window, proof) } shouldBe "platform-edge-stale-preview"
            f.written shouldBe emptyList()
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 1
            f.nativePersists.size shouldBe 0
            f.block(CivPosition(9, 68, 8)) shouldBe CivsStreetStairs.BED
        }
    }

    test("one changed tread prevents lowering all three landing lanes even after a valid preview or restart") {
        edgeScenario { f ->
            f.installAvenue()
            val lower = (7..9).map { CivPosition(9, 68, it) }
            val row = (7..9).map { CivPosition(10, 69, it) }
            for (p in lower) {
                f.put(p.copy(y = p.y - 1), "minecraft:dirt")
                f.put(p, CivsStreetStairs.BED)
            }
            val window = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95, landings = true)
            val draft = f.transaction(window)
            val tx = Gson().fromJson(Gson().toJson(draft), CivInventoryTransaction::class.java).validated()
            val receipt = requireNotNull(tx.platformEdge)
            receipt.witnesses.filter { it.position in row }.map { it.position } shouldBe row
            shouldThrow<CivsRejection> { receipt.copy(witnesses = receipt.witnesses.dropLast(1)).validated(tx.after) }
            val old = f.terrace(window)["proof"] as String
            val wing = row.first()
            val stair = f.block(wing)
            for (data in listOf(CivsStreetStairs.BED, "minecraft:air", stair.replace("east", "west"))) {
                f.put(wing, data)
                f.terrace(window)["changed_cells"] shouldBe receipt.cells.size - lower.size
                f.reason { f.terrace(window, old) } shouldBe "platform-edge-stale-preview"
                f.written shouldBe emptyList()
            }
            f.put(lower.first(), CivsStreetStairs.PATH)
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 1
            f.retired shouldBe emptyList()
            lower.drop(1).map(f::block) shouldBe List(2) { CivsStreetStairs.BED }
            f.block(wing) shouldBe stair.replace("east", "west")
        }
    }

    test("replay an older street page before admitting the three new landing positions") {
        edgeScenario { f ->
            val bank = f.installAvenue()
            val old = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95)
            val foot = (7..9).map { CivPosition(9, 68, it) }
            val level = (7..9).map { CivPosition(8, 68, it) }
            for (p in foot + level) {
                f.put(p.copy(y = p.y - 1), "minecraft:dirt")
                f.put(p, CivsStreetStairs.BED)
            }
            val proof = f.terrace(old)["proof"] as String
            f.reason { f.pave(proof) } shouldBe "platform-edge-stale-preview"
            shouldThrow<CivsRejection> { f.terrace(bank.copy(landings = true)) }.reason shouldBe "platform-edge-window"
            val json = Gson().toJson(f.transaction(old))
            json.contains("landings") shouldBe false
            val tx = Gson().fromJson(json, CivInventoryTransaction::class.java).validated()
            val targets = tx.worldChanges!!.map { it.position }.toSet()
            targets.containsAll(level) shouldBe true
            targets.intersect(foot.toSet()) shouldBe emptySet()
            f.put(level.first(), CivsStreetStairs.PATH)
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.retired shouldBe listOf(tx.id)
            level.map(f::block) shouldBe List(3) { CivsStreetStairs.PATH }
            foot.map(f::block) shouldBe List(3) { CivsStreetStairs.BED }
            f.pave()["changed_cells"] shouldBe 3
        }
    }

    test("a shared street remains available during another site without releasing any earthwork column") {
        edgeScenario { f ->
            val caps = f.installRoadCaps()
            val held = caps[1]
            f.reserveSharedRoad(held)
            val exit = CivPosition(0, 68, 0)
            f.put(exit.copy(y = 67), "minecraft:dirt")
            f.put(exit, CivsEntrancePath.GRASS)
            val original = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95)
            val landing = original.copy(landings = true)
            val shared = landing.copy(sharedRoutes = true)
            f.terrace(original)["changed_cells"] shouldBe 0
            f.terrace(landing)["changed_cells"] shouldBe 0
            Gson().toJson(landing).contains("sharedRoutes") shouldBe false
            shouldThrow<CivsRejection> { f.terrace(original.copy(sharedRoutes = true)) }.reason shouldBe "platform-edge-window"
            val before = f.city
            val preview = f.terrace(shared)
            preview["changed_cells"] shouldBe caps.size
            f.terrace(shared, preview["proof"] as String)["state"] shouldBe "committed"
            f.city.copy(revision = before.revision) shouldBe before
            f.block(held) shouldBe CivsStreetStairs.BED
            (caps - held + exit).all { f.block(it) == CivsStreetStairs.PATH } shouldBe true
            f.terrace(shared)["changed_cells"] shouldBe 0
        }
    }

    test("a shared route cannot authorize a different grade or an unsigned plan") {
        for (differentGrade in listOf(true, false)) edgeScenario { f ->
            val caps = f.installRoadCaps()
            f.reserveSharedRoad(null, differentGrade, signed = differentGrade)
            val w = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95, landings = true, sharedRoutes = true)
            f.terrace(w)["changed_cells"] shouldBe 0
            caps.all { f.block(it) == CivsStreetStairs.BED } shouldBe true
            f.written shouldBe emptyList()
        }
    }

    test("the public Hall threshold replays a partially paved street with all native neighbour chunks") {
        edgeScenario { f ->
            val caps = f.installRoadCaps()
            val exit = CivPosition(0, 68, 0)
            f.put(exit.copy(y = 67), "minecraft:dirt")
            f.put(exit, CivsEntrancePath.GRASS)
            val window = CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95)
            val draft = f.transaction(window)
            val tx = Gson().fromJson(Gson().toJson(draft), CivInventoryTransaction::class.java).validated()
            val edited = requireNotNull(tx.worldChanges).map { it.position }
            edited.toSet() shouldBe (caps + exit).toSet()
            f.put(caps.first(), CivsStreetStairs.PATH)
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            val requested = f.journal.pendingNativeChunks().single()
            val checked = (edited + edited.flatMap(CivsPlatformEdge::neighbors)).mapTo(hashSetOf()) {
                PaperChunkKey(f.world.uid, it.x shr 4, it.z shr 4)
            }
            requested.containsAll(checked) shouldBe true
            f.journal.recover()
            f.paper.performTicks(25)
            f.retired shouldBe listOf(tx.id)
            f.nativePersists shouldBe listOf(tx.id)
            edited.all { f.block(it) == CivsStreetStairs.PATH } shouldBe true
            f.pave()["state"] shouldBe "current"
        }
    }

    test("a saved land survey cannot sign an occupied, unsigned or moved road surface") {
        edgeScenario { f ->
            f.installRoadCaps(unsigned = true)
            f.pave()["changed_cells"] shouldBe 0
        }
        edgeScenario { f ->
            val lanes = f.installRoadCaps()
            val proof = f.pave()["proof"] as String
            f.occupied = true
            f.reason { f.pave(proof) } shouldBe "platform-edge-occupied"
            f.occupied = false
            f.put(lanes.first(), "minecraft:stone")
            f.reason { f.pave(proof) } shouldBe "platform-edge-stale-preview"
            f.written shouldBe emptyList()
        }
    }

    test("a Hall verge meets its signed street and the lower turf without claiming either road") {
        edgeScenario { f ->
            f.installHallVerge()
            val before = f.city
            val preview = f.verge()
            preview["state"] shouldBe "preview"
            preview["changed_cells"] shouldBe 37
            f.written shouldBe emptyList()
            f.verge(preview["proof"] as String)["state"] shouldBe "committed"
            val tx = f.written.single()
            val cells = requireNotNull(tx.worldChanges)
            cells.map { it.position.x to it.position.z }.distinct().size shouldBe 14
            cells.all { it.position.x in 0..4 && it.position.z in 2..5 } shouldBe true
            for ((x, levels) in listOf(
                listOf(67, 66, 66, 65, 64), listOf(67, 66, 65, 64, 63), listOf(67, 66, 65, 64, 63),
                listOf(66, 65, 64, 64, 64), listOf(65, 64, 64, 64, 64)
            ).withIndex()) for ((i, y) in levels.withIndex()) {
                f.block(CivPosition(x, y, i + 2)) shouldBe CivsEntrancePath.GRASS
                f.block(CivPosition(x, y + 1, i + 2)) shouldBe "minecraft:air"
            }
            f.block(CivPosition(1, 68, 1)) shouldBe "minecraft:coarse_dirt"
            f.block(CivPosition(1, 67, 1)) shouldBe "minecraft:air"
            f.city.copy(revision = before.revision) shouldBe before
            f.verge()["state"] shouldBe "current"
            f.written.size shouldBe 1
        }
    }

    for ((case, expected) in listOf("unsigned" to "platform-edge-source", "blocked" to "platform-edge-material",
        "deep" to "platform-edge-no-join", "reserved" to "platform-edge-reserved", "road" to "platform-edge-reserved",
        "hollow" to "platform-edge-support", "occupied" to "platform-edge-occupied", "lands" to "lands-denied")) {
        test("the Hall verge refuses an unsafe survey ($case)") { edgeScenario { f ->
            f.installHallVerge(unsigned = case == "unsigned")
            when (case) {
                "blocked" -> f.put(CivPosition(1, 65, 2), "minecraft:oak_planks")
                "deep" -> {
                    f.put(CivPosition(1, 62, 2), "minecraft:air")
                    f.put(CivPosition(1, 61, 2), CivsEntrancePath.GRASS)
                }
                "reserved" -> f.reserveVerge()
                "road" -> f.reserveVergeRoad()
                "hollow" -> f.put(CivPosition(0, 61, 2), "minecraft:air")
                "occupied" -> f.occupied = true
                "lands" -> f.denyLands()
            }
            f.reason { f.verge() } shouldBe expected
            f.written shouldBe emptyList()
            f.block(CivPosition(0, 67, 2)) shouldBe "minecraft:air"
        } }
    }

    test("a legitimate change of paving still invalidates the Hall verge preview") {
        edgeScenario { f ->
            f.installHallVerge()
            val proof = f.verge()["proof"] as String
            f.put(CivPosition(1, 68, 1), "minecraft:dirt_path")
            f.reason { f.verge(proof) } shouldBe "platform-edge-stale-preview"
            f.written shouldBe emptyList()
        }
    }

    test("a changed street capture blocks replay before recovering the Hall verge") {
        edgeScenario { f ->
            f.installHallVerge()
            val tx = f.transaction(f.vergeWindow())
            f.changeStreetCapture()
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 1
            tx.worldChanges!!.forEach { f.block(it.position) shouldBe it.before }
            f.nativePersists shouldBe emptyList()
        }
    }

    test("a partial Hall verge journal recovers only the exact signed ramp") {
        edgeScenario { f ->
            f.installHallVerge()
            val tx = Gson().fromJson(Gson().toJson(f.transaction(f.vergeWindow())), CivInventoryTransaction::class.java).validated()
            val cells = requireNotNull(tx.worldChanges)
            val receipt = requireNotNull(tx.platformEdge)
            shouldThrow<CivsRejection> { receipt.copy(cells = cells.drop(1)).validated(f.city) }
            cells.take(7).forEach { f.put(it.position, it.after) }
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.city shouldBe tx.after
            cells.forEach { f.block(it.position) shouldBe it.after }
            f.journal.pendingCount shouldBe 0
            f.verge()["state"] shouldBe "current"
        }
    }

    test("an already level unsigned first ray does not hide a retained cut and mixed cuts and fills must be split") {
        edgeScenario(cut = true) { f ->
            val terrain = f.source.terrain!!
            val retained = terrain.blocks.filterNot { it.position.x == -2 }
            val fill = CivPlanBlock(CivPosition(-2, 68, 4), "minecraft:air", "minecraft:dirt")
            f.source = f.source.copy(terrain = terrain.copy(blocks = retained + fill))
            for (y in 69..74) f.put(CivPosition(-2, y, 5), "minecraft:air")
            f.reason { f.contour(first = -2) } shouldBe "platform-edge-source"
            f.written shouldBe emptyList()
            f.source = f.source.copy(terrain = terrain.copy(blocks = retained))
            val preview = f.contour(first = -2)
            preview["state"] shouldBe "preview"
            f.contour(preview["proof"] as String, first = -2)["state"] shouldBe "committed"
            f.written.single().platformEdge!!.cut shouldBe true
            f.written.single().worldChanges!!.none { it.position.x == -2 } shouldBe true
            f.contour(first = -2)["state"] shouldBe "current"
        }
    }

    test("two finished banks meet across a three-block corner hole without modifying the hall or paying twice") {
        edgeScenario { f ->
            f.installCorner()
            val corner = CivPosition(-5, 64, 5)
            f.block(corner) shouldBe CivsEntrancePath.GRASS
            for (p in listOf(CivPosition(-4, 67, 5), CivPosition(-5, 67, 4))) f.block(p) shouldBe CivsEntrancePath.GRASS
            val preview = f.contour()
            preview["state"] shouldBe "preview"
            f.written shouldBe emptyList()
            f.contour(preview["proof"] as String)["state"] shouldBe "committed"
            f.block(corner.copy(y = 67)) shouldBe CivsEntrancePath.GRASS
            fun top(x: Int, z: Int) = (68 downTo 64).first { y -> f.block(CivPosition(x, y, z)) == CivsEntrancePath.GRASS }
            for (x in -9..-4) for (z in 4..9) {
                if (x != -4) (kotlin.math.abs(top(x, z) - top(x + 1, z)) <= 1) shouldBe true
                if (z != 9) (kotlin.math.abs(top(x, z) - top(x, z + 1)) <= 1) shouldBe true
            }
            val receipt = f.written.single().platformEdge!!
            receipt.cells.none { it.position.z <= 4 } shouldBe true
            Gson().fromJson(Gson().toJson(receipt), CivPlatformEdgeReceipt::class.java).validated(f.city)
            f.contour()["state"] shouldBe "current"
            f.written.size shouldBe 1
        }
    }

    test("a signed cut joins two finished straight banks without rewriting either flank or the plot") {
        edgeScenario { f ->
            val house = f.installJoinedCut()
            val south = CivPlatformEdgeWindow(CivPlatformEdgeFace.SOUTH, 9, 12, contour = true)
            val west = CivPlatformEdgeWindow(CivPlatformEdgeFace.WEST, 7, 10, contour = true)
            fun preview(window: CivPlatformEdgeWindow = south, proof: String? = null) = f.joinedCut(house, window, proof)
            for (window in listOf(south.copy(first = 10, last = 13), south.copy(last = 17), south.copy(maxJoinStep = 2)))
                shouldThrow<CivsRejection> { window.check(house) }
            val proof = preview()["proof"] as String
            for (p in listOf(CivPosition(8, 65, 10), CivPosition(9, 66, 12), CivPosition(7, 67, 10))) {
                val old = f.block(p)
                f.put(p, "minecraft:stone")
                f.reason { preview(proof = proof) } shouldBe "platform-edge-no-join"
                f.put(p, old)
            }
            val base = CivPosition(9, 64, 10)
            f.put(base, "minecraft:air")
            f.reason { preview() } shouldBe "platform-edge-no-join"
            f.put(base, CivsEntrancePath.GRASS)
            // The lateral end cannot leave a two-block step, even outside the last edited ray.
            val high = CivPosition(5, 70, 11)
            f.put(high, CivsEntrancePath.GRASS)
            f.reason { preview(proof = proof) } shouldBe "platform-edge-no-join"
            f.put(high, "minecraft:air")
            val ledge = (67..70).map { high.copy(y = it) }
            val saved = ledge.map(f::block)
            ledge.zip(listOf(CivsEntrancePath.GRASS, "minecraft:air", "minecraft:air", "minecraft:oak_planks"))
                .forEach { (p, state) -> f.put(p, state) }
            f.reason { preview() } shouldBe "platform-edge-no-join"
            ledge.zip(saved).forEach { (p, state) -> f.put(p, state) }
            f.written shouldBe emptyList()
            preview(proof = proof)["state"] shouldBe "committed"
            val receipt = requireNotNull(f.written.single().platformEdge)
            receipt.cells.map { it.position.x to it.position.z }.distinct().size shouldBe 6
            receipt.cells.all { it.position.x < 9 && it.position.z > 10 } shouldBe true
            for (dx in 0..3) for (dz in 0..3) if (dx + dz in 1..4)
                f.block(CivPosition(9 - dx, 64 + dx + dz, 10 + dz)) shouldBe CivsEntrancePath.GRASS
            for (p in listOf(CivPosition(9, 66, 12), CivPosition(9, 65, 10), base, high)) {
                val incomplete = receipt.copy(witnesses = receipt.witnesses.filterNot { it.position == p })
                shouldThrow<CivsRejection> { incomplete.validated(f.city) }
            }
            preview()["state"] shouldBe "current"
            preview(west)["state"] shouldBe "current"
            f.written.size shouldBe 1
        }
    }

    test("one retained fill layer covers only one exposed block in its own column") {
        edgeScenario { f ->
            f.installCorner()
            val terrain = f.source.terrain!!
            f.source = f.source.copy(terrain = terrain.copy(blocks = terrain.blocks.filterNot {
                it.position == CivPosition(0, 67, 4)
            }))
            for (y in 65..67) f.put(CivPosition(0, y, 5), "minecraft:air")
            f.reason { f.contour() } shouldBe "platform-edge-source"
            f.written shouldBe emptyList()
            f.put(CivPosition(0, 65, 5), "minecraft:dirt")
            f.put(CivPosition(0, 66, 5), CivsEntrancePath.GRASS)
            val preview = f.contour()
            f.contour(preview["proof"] as String)["state"] shouldBe "committed"
            f.written.single().worldChanges!!.filter { it.position.x == 0 }.map { it.position } shouldBe
                listOf(CivPosition(0, 67, 5))
        }
    }

    test("a corner never extends a bank into an unverified perpendicular drop or across a protected site") {
        edgeScenario { f ->
            f.installCorner()
            for (y in 65..67) f.put(CivPosition(-5, y, 4), "minecraft:air")
            f.reason { f.contour() } shouldBe "platform-edge-no-join"
            f.written shouldBe emptyList()
        }
        edgeScenario { f ->
            f.installCorner()
            f.put(CivPosition(-5, 65, 5), "minecraft:diamond_block")
            f.reason { f.contour() } shouldBe "platform-edge-clearance"
            f.written shouldBe emptyList()
        }
    }

    test("a raised side apron is shortened once without moving the doorstep or the street") {
        edgeScenario { f ->
            f.installApron()
            val before = f.city
            val preview = f.apron()
            preview["state"] shouldBe "preview"
            preview["changed_cells"] shouldBe 12
            val base = CivPosition(5, 63, 7)
            f.put(base, "minecraft:diamond_block")
            f.reason { f.apron(preview["proof"] as String) } shouldBe "platform-edge-world-changed"
            f.block(base) shouldBe "minecraft:diamond_block"
            f.written shouldBe emptyList()
            f.put(base, "minecraft:dirt")
            f.apron(preview["proof"] as String)["state"] shouldBe "committed"
            f.apron()["state"] shouldBe "current"
            f.written.size shouldBe 1
            f.city.copy(revision = before.revision) shouldBe before
            for (z in 6..8) {
                for (x in 4..5) {
                    f.block(CivPosition(x, 64, z)) shouldBe "minecraft:air"
                    f.block(CivPosition(x, 63, z)) shouldBe CivsEntrancePath.GRASS
                }
                f.block(CivPosition(6, 64, z)) shouldBe "minecraft:dirt_path"
            }
        }
    }

    test("preview and signed apply add one complete Hall shoulder without touching its cobblestone") {
        edgeScenario { f ->
            val before = f.city
            f.crossSection() shouldBe listOf(68, 64, 64, 65)
            val preview = f.request()
            preview["state"] shouldBe "preview"
            preview["changed_cells"] shouldBe 25
            f.written shouldBe emptyList()
            f.crossSection() shouldBe listOf(68, 64, 64, 65)
            val result = f.request(preview["proof"] as String)
            result["state"] shouldBe "committed"
            f.crossSection() shouldBe listOf(68, 67, 66, 65)
            f.block(CivPosition(0, 66, 4)) shouldBe "minecraft:cobblestone"
            f.block(CivPosition(0, 67, 4)) shouldBe "minecraft:cobblestone"
            val tx = f.written.single()
            tx.changes shouldBe emptyList()
            f.city.copy(revision = before.revision) shouldBe before
            tx.worldChanges!!.all { it.position.z > 4 } shouldBe true
            f.request(preview["proof"] as String)["state"] shouldBe "current"
            f.written.size shouldBe 1
        }
    }

    test("a live builder hands off once before the survey without a maintenance lock") {
        edgeScenario { f ->
            val proof = f.request()["proof"] as String
            f.placing = true
            val pending = f.begin(proof)
            f.paper.performTicks(6)
            f.reserved shouldBe false
            pending.isDone shouldBe false
            f.written shouldBe emptyList()
            f.placing = false
            f.await(pending)["state"] shouldBe "committed"
            f.paper.performTicks(35)
            f.written.size shouldBe 1
            f.retired.size shouldBe 1
            f.reserved shouldBe false
        }
    }

    test("the placement handoff rechecks the signed image and never retries a stale order") {
        edgeScenario { f ->
            val proof = f.request()["proof"] as String
            f.placing = true
            val pending = f.begin(proof)
            f.paper.performTicks(2)
            f.put(CivPosition(0, 65, 5), "minecraft:short_grass")
            f.placing = false
            f.reason { f.await(pending) } shouldBe "platform-edge-stale-preview"
            f.paper.performTicks(35)
            f.written shouldBe emptyList()
            f.reserved shouldBe false
        }
    }

    test("a busy or cancelled maintenance request expires without touching the city") {
        edgeScenario { f ->
            val proof = f.request()["proof"] as String
            f.placing = true
            val pending = f.begin(proof)
            f.paper.performTicks(30)
            pending.isDone shouldBe true
            f.reason { f.await(pending) } shouldBe "city-busy"
            val cancelled = f.begin(proof)
            cancelled.cancel(false) shouldBe true
            f.placing = false
            f.paper.performTicks(40)
            f.written shouldBe emptyList()
            f.reserved shouldBe false
            f.crossSection() shouldBe listOf(68, 64, 64, 65)
        }
    }

    test("a changed before-image or source invalidates the signed preview before any journal write") {
        edgeScenario { f ->
            val preview = f.request()
            val p = CivPosition(0, 65, 5)
            f.put(p, "minecraft:short_grass")
            f.reason { f.request(preview["proof"] as String) } shouldBe "platform-edge-stale-preview"
            f.block(p) shouldBe "minecraft:short_grass"
            f.put(p, "minecraft:air")
            f.changeSource()
            f.reason { f.request(preview["proof"] as String) } shouldBe "platform-edge-stale-preview"
            f.source = f.source.copy(capturedSha256 = "c".repeat(64))
            f.reason { f.request() } shouldBe "platform-edge-source"
            f.written shouldBe emptyList()
        }
    }

    test("a protected or unsafe column refuses the whole band before terrain changes") {
        for ((case, expected) in listOf(
            "entity" to "platform-edge-occupied", "lands" to "lands-denied",
            "liquid" to "platform-edge-liquid", "container" to "platform-edge-clearance",
            "route" to "platform-edge-reserved", "building" to "platform-edge-reserved",
            "wrong-source" to "platform-edge-source", "detached" to "platform-edge-incomplete-group"
        )) edgeScenario { f ->
            val point = CivPosition(0, 65, 5)
            when (case) {
                "entity" -> f.occupied = true
                "lands" -> f.denyLands()
                "liquid" -> f.put(point.copy(x = 3), "minecraft:water[level=0]")
                "container" -> f.world.getBlockAt(point.x, point.y, point.z).type = Material.CHEST
                "route" -> f.installAdjacentRoute()
                "building" -> f.reserveAdjacentSite()
                "wrong-source" -> f.source = f.source.copy(building = f.source.building.copy(rotation = 90))
                "detached" -> for (y in 65..67) f.put(point.copy(y = y), "minecraft:dirt")
            }
            f.reason { f.request() } shouldBe expected
            f.written shouldBe emptyList()
            f.block(CivPosition(1, 66, 5)) shouldBe "minecraft:air"
        }
    }

    test("drift while waiting for the durable write retires the untouched receipt") {
        edgeScenario { f ->
            val before = f.city
            val preview = f.request()
            f.journalWrite = CompletableFuture()
            val result = f.begin(preview["proof"] as String)
            f.paper.performTicks(25)
            val tx = f.written.single()
            result.isDone shouldBe false
            val occupied = tx.worldChanges!!.first().position
            f.put(occupied, "minecraft:oak_planks")
            f.journalWrite!!.complete(tx)
            f.reason { f.await(result) } shouldBe "platform-edge-world-changed"
            f.block(occupied) shouldBe "minecraft:oak_planks"
            f.city shouldBe before
            f.journal.pendingCount shouldBe 0
            f.journal.blockedCount shouldBe 0
            f.retired shouldBe listOf(tx.id)
            tx.worldChanges!!.drop(1).forEach { f.block(it.position) shouldBe it.before }
        }
    }

    test("ownership changes invalidate the old preview and a restart with old authority applies nothing") {
        edgeScenario { f ->
            val tx = f.transaction()
            val oldProof = f.request()["proof"] as String
            f.replaceCity(f.city.copy(owner = UUID(78, 20)))
            f.reason { f.request(oldProof) } shouldBe "platform-edge-stale-preview"
            f.written shouldBe emptyList()
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.city.owner shouldBe UUID(78, 20)
            f.journal.blockedCount shouldBe 1
            tx.worldChanges!!.forEach { f.block(it.position) shouldBe it.before }
        }
    }

    test("a receipt remains pending until exactly its native chunks acknowledge the terrain writes") {
        edgeScenario { f ->
            val before = f.city
            val preview = f.request()
            f.nativeFence = CompletableFuture()
            val result = f.begin(preview["proof"] as String)
            f.paper.performTicks(25)
            val tx = f.written.single()
            f.nativePersists shouldBe listOf(tx.id)
            tx.worldChanges!!.forEach { f.block(it.position) shouldBe it.after }
            f.journal.pendingCount shouldBe 1
            f.city shouldBe before
            f.retired shouldBe emptyList()
            result.isDone shouldBe false
            f.nativeFence.complete(Unit)
            f.await(result)["state"] shouldBe "committed"
            f.city shouldBe tx.after
            f.journal.pendingCount shouldBe 0
            f.retired shouldBe listOf(tx.id)
        }
    }

    test("a cold STREET receipt keeps all 79 edits pending when the ninth chunk fails") {
        edgeScenario { f ->
            val before = f.installLongStreet()
            val expected = f.transaction(CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95, landings = true))
            val root = Files.createTempDirectory("street-nine-chunks-")
            try {
                CivsStore(root, Executor(Runnable::run)).use { writer ->
                    writer.save(before).join()
                    writer.saveInventoryTransaction(expected).join()
                }
                CivsStore(root, Executor(Runnable::run)).use { restarted ->
                    f.recovered = restarted.loadInventoryTransactions().join()
                }
            } finally {
                Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
            val tx = f.recovered.single()
            tx shouldBe expected
            val cells = requireNotNull(tx.worldChanges)
            cells.size shouldBe 79
            val keys = cells.map { PaperChunkKey(f.world.uid, it.position.x shr 4, it.position.z shr 4) }.toSet()
            keys.size shouldBe 9
            cells.take(42).forEach { f.put(it.position, it.after) }
            val saves = mutableListOf<List<CivPlanBlock>>()
            val acks = mutableListOf<CompletableFuture<Unit>>()
            f.storage.persistPlatformEdgeNative = { receipt ->
                civsPersistTerrainChunks(requireNotNull(receipt.worldChanges)) { batch ->
                    saves += batch.flatten()
                    CompletableFuture<Unit>().also { acks += it }
                }
            }
            f.await(f.journal.bootstrap())
            val pending = f.journal.pendingNativeChunks().single()
            pending.containsAll(keys) shouldBe true
            pending.contains(PaperChunkKey(f.world.uid, -1, 4)) shouldBe true // neighbour of (0, 68, 64)
            fun pendingAfter(count: Int) {
                f.paper.performTicks(25)
                saves.size shouldBe count
                f.journal.pendingNativeChunks() shouldBe listOf(pending)
                f.journal.blockedCount shouldBe 0
                f.city shouldBe before
                f.retired shouldBe emptyList()
            }
            f.journal.recover()
            pendingAfter(1)
            cells.forEach { f.block(it.position) shouldBe it.after }
            acks[0].complete(Unit)
            pendingAfter(2)
            acks[1].completeExceptionally(CivsNativePersistenceRetry("ninth chunk"))
            pendingAfter(2)
            f.now = 5_000L
            f.journal.recover()
            pendingAfter(3)
            acks[2].complete(Unit)
            pendingAfter(4)
            saves.take(2).flatten().toSet() shouldBe cells.toSet()
            saves.drop(2) shouldBe saves.take(2)
            acks[3].complete(Unit)
            f.paper.performTicks(25)
            f.journal.pendingCount shouldBe 0
            f.retired shouldBe listOf(tx.id)
            f.city shouldBe tx.after
        }
    }

    test("restart proof resumes exact mixed images before and after the city revision was published") {
        for (published in listOf(false, true)) edgeScenario { f ->
            val before = f.city
            val expected = f.transaction()
            val tx = Gson().fromJson(Gson().toJson(expected), CivInventoryTransaction::class.java).validated()
            tx shouldBe expected
            val cells = requireNotNull(tx.worldChanges)
            cells.take(3).forEach { f.put(it.position, it.after) }
            f.recovered = listOf(tx)
            if (published) f.replaceCity(tx.after)
            f.await(f.journal.bootstrap())
            val recoveringChunks = f.journal.pendingNativeChunks().single()
            recoveringChunks.containsAll(requireNotNull(tx.platformEdge).witnesses.map {
                PaperChunkKey(f.world.uid, it.position.x shr 4, it.position.z shr 4)
            }) shouldBe true
            f.journal.recover()
            f.paper.performTicks(25)
            f.city shouldBe tx.after
            f.city.copy(revision = before.revision) shouldBe before
            cells.forEach { f.block(it.position) shouldBe it.after }
            f.journal.pendingCount shouldBe 0
            f.request()["state"] shouldBe "current"
        }
    }

    test("runtime drift refuses a pending receipt before any native write") {
        edgeScenario { f ->
            val tx = f.transaction()
            f.nativePlatformEdgeCompatible = false
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 1
            tx.worldChanges!!.forEach { f.block(it.position) shouldBe it.before }
            f.nativePersists shouldBe emptyList()
        }
    }

    test("a changed witness after restart stops every remaining write") {
        edgeScenario { f ->
            val tx = f.transaction()
            val cells = requireNotNull(tx.worldChanges)
            f.put(cells.first().position, cells.first().after)
            f.put(CivPosition(0, 68, 4), "minecraft:chest")
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 1
            f.block(cells.first().position) shouldBe cells.first().after
            cells.drop(1).forEach { f.block(it.position) shouldBe it.before }
        }
    }

    test("the accepted native receipt round-trips through the disk store before a restart") {
        edgeScenario { f ->
            val root = Files.createTempDirectory("platform-edge-journal-")
            try {
                CivsStore(root, Executor(Runnable::run)).use { writer ->
                    writer.save(f.city).join()
                    f.replaceCity(writer.stage(f.city.copy(revision = f.city.revision + 1)).join())
                    val tx = f.transaction()
                    writer.saveInventoryTransaction(tx).join() shouldBe tx
                    // Recover without the old process's graceful drain or periodic checkpoint.
                    CivsStore(root, Executor(Runnable::run)).use { restarted ->
                        restarted.loadInventoryTransactions().join() shouldBe listOf(tx)
                        restarted.load().join().single() shouldBe f.city
                    }
                }
            } finally {
                Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }
    }

    test("a signed cut removes exactly one snow layer with the soil and refuses a changed cover") {
        edgeScenario(cut = true) { f ->
            val snow = CivPosition(0, 74, 5)
            val soil = snow.copy(y = 73)
            f.put(soil, "minecraft:grass_block[snowy=true]")
            f.put(snow, "minecraft:snow[layers=1]")
            val preview = f.request()
            val proof = preview["proof"] as String
            f.put(snow, "minecraft:snow[layers=2]")
            f.reason { f.request(proof) } shouldBe "platform-edge-tree"
            f.written shouldBe emptyList()
            f.put(snow, "minecraft:air")
            f.reason { f.request(proof) } shouldBe "platform-edge-stale-preview"
            f.written shouldBe emptyList()
            f.put(snow, "minecraft:snow[layers=1]")
            f.request(proof)["state"] shouldBe "committed"
            val cut = f.written.single().worldChanges!!.filter { it.position.x == snow.x && it.position.z == snow.z }
            cut.first() shouldBe CivPlanBlock(snow, "minecraft:snow[layers=1]", "minecraft:air")
            cut[1].position shouldBe soil
            f.block(snow) shouldBe "minecraft:air"
            f.crossSection() shouldBe listOf(68, 69, 70, 71)
            f.request()["state"] shouldBe "current"
        }
    }

    test("a cover cut signs the first untouched cell and verifies it after storage and on cold replay") {
        val snow = CivPosition(0, 74, 5)
        val ceiling = snow.copy(y = 75)
        edgeScenario(cut = true) { f ->
            f.put(snow, "minecraft:snow[layers=1]")
            val proof = f.request()["proof"] as String
            f.put(ceiling, "minecraft:water[level=0]")
            f.reason { f.request(proof) } shouldBe "platform-edge-tree"
            f.written shouldBe emptyList()
            f.put(ceiling, "minecraft:air")
            f.journalWrite = CompletableFuture()
            val pending = f.begin(proof)
            f.paper.performTicks(25)
            val tx = f.written.single()
            val edge = requireNotNull(tx.platformEdge)
            edge.witnesses.single { it.position == ceiling }.state shouldBe "minecraft:air"
            val stripped = edge.copy(witnesses = edge.witnesses.filterNot { it.position == ceiling })
            shouldThrow<IllegalArgumentException> { tx.copy(platformEdge = stripped).validated() }
            f.put(ceiling, "minecraft:sand")
            f.journalWrite!!.complete(tx)
            f.reason { f.await(pending) } shouldBe "platform-edge-world-changed"
            f.nativePersists.size shouldBe 0
            f.block(snow) shouldBe "minecraft:snow[layers=1]"
        }
        edgeScenario(cut = true) { f ->
            f.put(snow, "minecraft:snow[layers=1]")
            f.recovered = listOf(f.transaction())
            f.put(ceiling, "minecraft:water[level=0]")
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 1
            f.nativePersists.size shouldBe 0
            f.block(snow) shouldBe "minecraft:snow[layers=1]"
            f.crossSection() shouldBe listOf(68, 73, 73, 73)
        }
    }

    test("a cut cannot leave a snow layer hanging as a read-only witness") {
        edgeScenario(cut = true) { f ->
            val snow = CivPosition(0, 74, 5)
            f.put(snow, "minecraft:air")
            val tx = f.transaction()
            val edge = requireNotNull(tx.platformEdge)
            edge.witnesses.single { it.position == snow }.state shouldBe "minecraft:air"
            val forged = edge.copy(witnesses = edge.witnesses.map {
                if (it.position == snow) it.copy(state = "minecraft:snow[layers=1]") else it
            })
            shouldThrow<IllegalArgumentException> { tx.copy(platformEdge = forged).validated() }
        }
    }

    test("a later tree or a falling support cancels the entire cut") {
        edgeScenario(cut = true) { f ->
            val above = CivPosition(0, 74, 5)
            f.put(above, "minecraft:air")
            val tx = f.transaction()
            tx.platformEdge!!.witnesses.single { it.position == above }.state shouldBe "minecraft:air"
            f.put(above, "minecraft:oak_log[axis=y]")
            f.reason { f.request() } shouldBe "platform-edge-side"
            f.put(above, "minecraft:air")
            f.put(CivPosition(0, 69, 5), "minecraft:gravel")
            f.reason { f.request() } shouldBe "platform-edge-support"
            f.written shouldBe emptyList()
        }
    }

    test("a street terrace balances the cut and preserves the entire paid lip") {
        edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            val preview = f.terrace(w)
            val proof = preview["proof"] as String
            val tx = f.transaction(w)
            val receipt = requireNotNull(tx.platformEdge)
            receipt.profiles.map { it.map { p -> p.y } }.distinct() shouldBe listOf(listOf(68, 69, 71, 73))
            receipt.cells.all { it.position.z in 5..6 } shouldBe true
            val street = CivPosition(0, 73, 8)
            val incomplete = receipt.copy(witnesses = receipt.witnesses.filterNot { it.position == street })
            shouldThrow<CivsRejection> { incomplete.validated(f.city) }
            val lip = CivPosition(0, 74, 7)
            f.put(lip, "minecraft:water[level=0]")
            f.reason { f.terrace(w) } shouldBe "platform-edge-clearance"
            f.put(lip, "minecraft:air")
            for (p in listOf(lip, lip.copy(y = 75), CivPosition(0, 73, 10))) {
                val missing = receipt.copy(witnesses = receipt.witnesses.filterNot { it.position == p })
                shouldThrow<CivsRejection> { missing.validated(f.city) }
            }
            val outer = CivPosition(0, 73, 10)
            f.put(outer, "minecraft:air")
            f.reason { f.terrace(w) } shouldBe "platform-edge-street"
            f.put(outer, "minecraft:coarse_dirt")
            val centre = CivPosition(0, 73, 9)
            f.put(centre, "minecraft:stone")
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-street"
            f.put(centre, "minecraft:coarse_dirt")
            val ceiling = CivPosition(0, 75, 5)
            f.put(ceiling, "minecraft:barrier")
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-tree"
            f.put(ceiling, "minecraft:air")
            f.put(street, CivsEntrancePath.GRASS)
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-street"
            f.put(street, "minecraft:coarse_dirt")
            f.written shouldBe emptyList()
            f.terrace(w, proof)["state"] shouldBe "committed"
            f.crossSection() shouldBe listOf(68, 69, 71, 73)
            f.terrace(w)["state"] shouldBe "current"
            f.request(maxJoinStep = 3)["state"] shouldBe "current"
            f.block(street) shouldBe "minecraft:coarse_dirt"
        }
    }

    test("an unbuilt route and its stair bank still reserve columns with no paid terrain cells") {
        for (terrace in listOf(false, true)) for (bank in listOf(false, true)) edgeScenario(cut = true) { f ->
            val w = if (terrace) f.installStreet() else CivPlatformEdgeWindow(CivPlatformEdgeFace.SOUTH, -2, 2, 3)
            val proof = f.terrace(w)["proof"] as String
            f.reserveBankRoute(if (bank) 8 else 6, bank)
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-reserved"
            f.written shouldBe emptyList()
            f.crossSection() shouldBe listOf(68, 73, 73, 73)
        }
    }

    test("saved straight cuts reject a crossing SITE but still replay alongside a later untouched reservation") {
        for (crosses in listOf(false, true)) edgeScenario(cut = true) { f ->
            val w = CivPlatformEdgeWindow(CivPlatformEdgeFace.SOUTH, -2, 2, 3)
            val old = f.transaction(w)
            // .418 signed neither SITE routes nor ports. Recreate that journal with a SITE already present.
            f.reserveBankRoute(if (crosses) 6 else 8)
            f.recovered = listOf(old.copy(after = f.city.copy(revision = old.after.revision)).validated())
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe if (crosses) 1 else 0
            f.retired.size shouldBe if (crosses) 0 else 1
            f.crossSection() shouldBe if (crosses) listOf(68, 73, 73, 73) else listOf(68, 69, 70, 73)
        }
    }

    test("two independently captured routes can share exactly one straight terrace street") {
        edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            val one = f.terrace(w)["proof"] as String
            f.changeOwners(true)
            val both = f.terrace(w)["proof"] as String
            (one == both) shouldBe false
            f.reverseOwners()
            f.terrace(w)["proof"] shouldBe both
            f.alterPeer { it.copy(capturedSha256 = "a".repeat(64)) }
            f.reason { f.terrace(w, both) } shouldBe "platform-edge-stale-preview"
            f.written shouldBe emptyList()
            val refreshed = f.terrace(w)["proof"] as String
            f.terrace(w, refreshed)["state"] shouldBe "committed"
            f.terrace(w)["state"] shouldBe "current"
            f.crossSection() shouldBe listOf(68, 69, 71, 73)
            for (x in -2..2) for (z in 8..10)
                f.block(CivPosition(x, 73, z)) shouldBe "minecraft:coarse_dirt"
        }
    }

    test("a rejected street source identifies the missing claim without exporting its coordinates") {
        edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            f.changeOwners(true)
            fun refusedCheck(): Map<String, String> {
                val failure = shouldThrow<CompletionException> { f.terrace(w) }
                val rejection = requireNotNull(CivsDiagnostics.rejection(failure))
                rejection.reason shouldBe "platform-edge-street"
                return rejection.values
            }
            f.alterPeer { plan ->
                val t = requireNotNull(plan.terrain)
                plan.copy(terrain = t.copy(route = t.route.dropWhile { it.x < 0 }))
            }
            refusedCheck() shouldBe mapOf("streetCheck" to "partial-span")
            f.changeOwners(false)
            refusedCheck() shouldBe mapOf("streetCheck" to "missing-route")
            f.written shouldBe emptyList()
        }
    }

    test("a second route needs its own current receipt, full span and matching grade") {
        edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            f.changeOwners(true)
            val proof = f.terrace(w)["proof"] as String
            fun refuse(alter: (CivPlacementPlan) -> CivPlacementPlan) {
                f.alterPeer(alter)
                f.reason { f.terrace(w) } shouldBe "platform-edge-street"
                f.reason { f.terrace(w, proof) } shouldBe "platform-edge-street"
            }
            refuse { it.copy(capturedSha256 = null) }
            refuse { it.copy(adminPlacement = true) }
            refuse { it.copy(building = it.building.copy(schematicId = "fixture/other")) }
            refuse { plan ->
                val t = requireNotNull(plan.terrain)
                plan.copy(terrain = t.copy(route = t.route.dropWhile { it.x < 0 }))
            }
            refuse { plan ->
                val t = requireNotNull(plan.terrain)
                plan.copy(terrain = t.copy(route = t.route.map { if (it.x == 0) it.copy(y = 73) else it }))
            }
            f.written shouldBe emptyList()
        }
    }

    test("an added or missing paid street invalidates preview and recovery even on the same road columns") {
        for (add in listOf(false, true)) edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            val proof = f.terrace(w)["proof"] as String
            f.recovered = listOf(f.transaction(w))
            f.changeOwners(add)
            f.reason { f.terrace(w, proof) } shouldBe
                if (add) "platform-edge-stale-preview" else "platform-edge-street"
            f.written shouldBe emptyList()
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 1
            f.nativePersists.size shouldBe 0
            f.crossSection() shouldBe listOf(68, 73, 73, 73)
        }
    }

    test("the original paid hut rim survives a level and barrel move only with the same occupied footprint") {
        edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            val old = f.source.building.copy(type = BuildingType.BUILDER_HUT, schematicId = "fixture/hut/level1")
            val current = old.copy(phase = BuildingPhase.ACTIVE, level = 2, schematicId = "fixture/hut/level2",
                control = CivPosition(-2, 69, 1))
            f.source = f.source.copy(building = old)
            f.replaceCity(f.city.copy(buildings = f.city.buildings.map { if (it.id == current.id) current else it }))
            val preview = f.terrace(w)
            preview["state"] shouldBe "preview"
            val proof = preview["proof"] as String
            for (bad in listOf(old.copy(control = null), old.copy(schematicId = "fixture/other/level1"),
                old.copy(entrance = current.entrance.copy(x = 1)), old.copy(bounds = current.bounds.copy(max = current.bounds.max.copy(z = 5))))) {
                f.source = f.source.copy(building = bad)
                f.reason { f.terrace(w, proof) } shouldBe "platform-edge-source"
            }
            f.source = f.source.copy(building = old.copy(control = CivPosition(1, 69, 1)))
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-stale-preview"
            f.source = f.source.copy(building = old)
            f.terrace(w, proof)["state"] shouldBe "committed"
            f.crossSection() shouldBe listOf(68, 69, 71, 73)
        }
    }

    test("a retired wall approach sharing permanent paving does not strand a partially applied cut") {
        edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            val old = f.city.buildings.last()
            val wall = old.copy(type = BuildingType.WALL, schematicId = "civs/infrastructure/v1/wall/${old.id}")
            f.replaceCity(CivsRules.validate(f.city.copy(buildings = f.city.buildings.dropLast(1) + wall)))
            val tx = f.transaction(w)
            f.changeOwners(true)
            f.alterPeer { it.copy(building = wall.copy(phase = BuildingPhase.CONSTRUCTING)) }
            tx.worldChanges!!.take(9).forEach { f.put(it.position, it.after) }
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 0
            f.journal.pendingCount shouldBe 0
            f.nativePersists.size shouldBe 1
            f.crossSection() shouldBe listOf(68, 69, 71, 73)
        }
    }

    test("an upgraded co-owner still needs its whole signed section and original geometry") {
        edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            f.changeOwners(true)
            val previous = f.terrace(w)["proof"] as String
            val old = f.city.buildings.last().copy(schematicId = "fixture/road/level1",
                phase = BuildingPhase.CONSTRUCTING, control = CivPosition(7, 74, 14))
            val current = old.copy(level = 2, schematicId = "fixture/road/level2",
                phase = BuildingPhase.ACTIVE, control = CivPosition(8, 74, 14))
            f.replaceCity(f.city.copy(buildings = f.city.buildings.map { if (it.id == current.id) current else it }))
            f.alterPeer { it.copy(building = old) }
            val proof = f.terrace(w)["proof"] as String
            f.reason { f.terrace(w, previous) } shouldBe "platform-edge-stale-preview"
            for (bad in listOf(old.copy(control = null), old.copy(schematicId = "other/road/level1"),
                old.copy(phase = BuildingPhase.SITE), old.copy(transit = listOf(old.entrance)),
                old.copy(bounds = old.bounds.copy(max = old.bounds.max.copy(z = 17))))) {
                f.alterPeer { it.copy(building = bad) }
                f.reason { f.terrace(w, proof) } shouldBe "platform-edge-street"
            }
            f.alterPeer { it.copy(building = old, capturedSha256 = null) }
            f.reason { f.terrace(w) } shouldBe "platform-edge-street"
            f.alterPeer { it.copy(building = old, adminPlacement = true) }
            f.reason { f.terrace(w) } shouldBe "platform-edge-street"
            f.alterPeer { it.copy(building = old, terrain = it.terrain!!.copy(route = it.terrain!!.route.drop(8))) }
            f.reason { f.terrace(w) } shouldBe "platform-edge-street"
            f.alterPeer { it.copy(building = old.copy(control = CivPosition(6, 74, 14))) }
            f.reason { f.terrace(w, proof) } shouldBe "platform-edge-stale-preview"
            f.written shouldBe emptyList()
            f.alterPeer { it.copy(building = old) }
            f.terrace(w, proof)["state"] shouldBe "committed"
            f.crossSection() shouldBe listOf(68, 69, 71, 73)
            for (x in -2..2) for (z in 8..10)
                f.block(CivPosition(x, 73, z)) shouldBe "minecraft:coarse_dirt"
        }
    }

    test("a remote paid grade after a street owner's upgrade does not license a changed local tread") {
        edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            f.changeOwners(true)
            val former = f.city.buildings.last().copy(schematicId = "fixture/road/level1",
                phase = BuildingPhase.CONSTRUCTING, control = CivPosition(7, 74, 14))
            val current = former.copy(level = 2, schematicId = "fixture/road/level2",
                phase = BuildingPhase.ACTIVE, control = CivPosition(8, 74, 14))
            val town = f.city.copy(buildings = f.city.buildings.map { if (it.id == current.id) current else it })
            f.replaceCity(town)
            f.alterPeer { it.copy(building = former) }
            val flat = f.terrace(w)["proof"] as String
            // A valid payment for a different starting road must not silently fall back
            // to the retained flat capture, even if the native surface is still flat.
            f.alterPeer { plan ->
                val route = requireNotNull(plan.terrain).route
                val original = route.map { if (it.z == 9 && (it.x == 0 || it.x == 5)) it.copy(y = it.y + 1) else it }
                val settled = route.map { if (it.z == 9 && it.x == 0) it.copy(y = it.y + 1) else it }
                val different = CivRoadRouteOverride(original, settled)
                different.validated(town, current)
                f.replaceCity(CivsRules.validate(town.copy(roadRouteOverrides = mapOf(current.id.toString() to different))))
                plan.copy(building = former)
            }
            f.reason { f.terrace(w) } shouldBe "platform-edge-street"
            f.reason { f.terrace(w, flat) } shouldBe "platform-edge-street"
            f.alterPeer { plan ->
                val t = requireNotNull(plan.terrain)
                plan.copy(building = former, terrain = t.copy(route = t.route.drop(12)))
            }
            // Only the payment overlaps. The second owner vanished from publicRoutes.
            f.reason { f.terrace(w) } shouldBe "platform-edge-street"
            f.replaceCity(town)
            f.terrace(w)["state"] shouldBe "preview"
            // Conversely, an overlapping capture with a stale anchor cannot disappear
            // just because there is no grade override and another owner covers the road.
            f.alterPeer { it.copy(building = former.copy(anchor = former.anchor.copy(x = 8))) }
            f.reason { f.terrace(w) } shouldBe "platform-edge-street"
            f.written shouldBe emptyList()

            fun paidGrade(x: Int) {
                f.alterPeer { plan ->
                    val t = requireNotNull(plan.terrain)
                    val earlier = t.route.map { if (it.x == x && it.z == 9) it.copy(y = it.y + 1) else it }
                    val grade = CivRoadRouteOverride(earlier, t.route)
                    grade.validated(town, current)
                    f.replaceCity(town.copy(roadRouteOverrides = mapOf(current.id.toString() to grade)))
                    plan.copy(building = former, terrain = t.copy(route = earlier))
                }
            }
            paidGrade(5)
            val before = f.terrace(w)["proof"] as String
            // X=3 is just outside the -2..2 frontage. Its original slope affects the last tread.
            for (x in listOf(0, 3)) {
                paidGrade(x)
                f.reason { f.terrace(w) } shouldBe "platform-edge-street"
                f.reason { f.terrace(w, before) } shouldBe "platform-edge-street"
            }
            paidGrade(4)
            f.reason { f.terrace(w, before) } shouldBe "platform-edge-stale-preview"
            f.written shouldBe emptyList()
            val fresh = f.terrace(w)["proof"] as String
            f.terrace(w, fresh)["state"] shouldBe "committed"
            f.terrace(w)["state"] shouldBe "current"
            f.crossSection() shouldBe listOf(68, 69, 71, 73)
        }
    }

    test("a changed founding road owner invalidates a journal after an upgrade") {
        edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            f.changeOwners(true)
            val old = f.city.buildings.last().copy(schematicId = "fixture/road/level1",
                phase = BuildingPhase.CONSTRUCTING, control = CivPosition(7, 74, 14))
            val current = old.copy(level = 2, schematicId = "fixture/road/level2", phase = BuildingPhase.ACTIVE)
            f.replaceCity(f.city.copy(buildings = f.city.buildings.map { if (it.id == current.id) current else it }))
            f.alterPeer { it.copy(building = old) }
            f.recovered = listOf(f.transaction(w))
            f.alterPeer { it.copy(building = old.copy(control = CivPosition(6, 74, 14))) }
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.journal.blockedCount shouldBe 1
            f.nativePersists.size shouldBe 0
            f.crossSection() shouldBe listOf(68, 73, 73, 73)
        }
    }

    test("a street terrace requires the same target and a single contiguous centreline") {
        edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            val good = f.source
            f.source = good.copy(building = good.building.copy(control = null))
            f.reason { f.terrace(w) } shouldBe "platform-edge-source"
            f.source = good
            f.breakSpan()
            f.reason { f.terrace(w) } shouldBe "platform-edge-street"
            f.written shouldBe emptyList()
        }
    }

    test("a terrace journal must prove the original turf, new grass and ceiling above removed cover") {
        edgeScenario(cut = true) { f ->
            val tx = f.transaction(f.installStreet())
            val receipt = requireNotNull(tx.platformEdge)
            val top = CivPosition(0, 73, 5)
            val floor = CivPosition(0, 69, 5)
            val ceiling = CivPosition(0, 75, 5)
            for (altered in listOf(
                receipt.copy(cells = receipt.cells.map { if (it.position == top) it.copy(before = "minecraft:stone") else it }),
                receipt.copy(cells = receipt.cells.map { if (it.position == floor) it.copy(after = "minecraft:podzol[snowy=false]") else it }),
                receipt.copy(witnesses = receipt.witnesses.filterNot { it.position == ceiling }),
            )) {
                shouldThrow<CivsRejection> { tx.copy(platformEdge = altered, worldChanges = altered.cells).validated() }
            }
            f.recovered = listOf(tx)
            f.await(f.journal.bootstrap())
            f.journal.recover()
            f.paper.performTicks(25)
            f.retired shouldBe listOf(tx.id)
            f.crossSection() shouldBe listOf(68, 69, 71, 73)
        }
    }

    test("an already graded bank is never silently reshaped by the terrace tool") {
        edgeScenario(cut = true) { f ->
            val w = f.installStreet()
            val old = f.terrace(w)["proof"] as String
            val preview = f.request(maxJoinStep = 3)
            f.request(preview["proof"] as String, maxJoinStep = 3)["state"] shouldBe "committed"
            f.reason { f.terrace(w, old) } shouldBe "platform-edge-incomplete-group"
            f.crossSection() shouldBe listOf(68, 69, 70, 73)
            f.written.size shouldBe 1
        }
    }

    test("an explicit shallow cut keeps a signed three-block rise and the original upper bank") {
        edgeScenario(cut = true) { f ->
            val preview = f.request(maxJoinStep = 3)
            preview["join_step"] shouldBe 3
            f.reason { f.request(preview["proof"] as String) } shouldBe "platform-edge-stale-preview"
            f.request(preview["proof"] as String, maxJoinStep = 3)["state"] shouldBe "committed"
            f.crossSection() shouldBe listOf(68, 69, 70, 73)
            f.block(CivPosition(0, 73, 7)) shouldBe "minecraft:grass_block[snowy=false]"
            f.written.single().worldChanges!!.all { it.position.z in 5..6 } shouldBe true
            f.request(maxJoinStep = 3)["state"] shouldBe "current"
        }
    }

    test("the accepted area stays outside authored blocks and clears a dry cut from the top down") {
        edgeScenario(cut = true) { f ->
            f.crossSection() shouldBe listOf(68, 73, 73, 73)
            val preview = f.request()
            val profiles = preview["profiles"] as List<*>
            profiles.size shouldBe 5
            f.request(preview["proof"] as String)["state"] shouldBe "committed"
            f.crossSection() shouldBe listOf(68, 69, 70, 71)
            val cells = f.written.single().worldChanges!!
            cells.all { it.position.z > 4 } shouldBe true
            val first = cells.filter { it.position.x == 0 && it.position.z == 5 }
            first.map { it.position.y } shouldBe listOf(74, 73, 72, 71, 70, 69)
            first.last().after shouldBe "minecraft:grass_block[snowy=false]"
            f.block(CivPosition(0, 78, 5)) shouldBe "minecraft:oak_leaves[distance=7,persistent=true,waterlogged=false]"
        }
    }
})

private fun edgeScenario(cut: Boolean = false, action: (EdgeRepairFixture) -> Unit) =
    failOnUnsupportedMockBukkitOperation { EdgeRepairFixture(cut).use(action) }

private class EdgeRepairFixture(private val cut: Boolean) : AutoCloseable {
    val paper = MockBukkitTestRuntime.open(CivsWorksiteServerFixture())
    val world = CivsWorksiteWorldFixture("platform-edge-repair").also(paper.server::addWorld)
    private val plugin = paper.createSimplePlugin("PlatformEdgeRepair")
    private val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
    private val hall = CivBuilding(UUID(78, 5), BuildingType.TOWN_HALL, 2, CivPosition(0, 68, 2), 180,
        "fixture/family/level2", CivBox(CivPosition(-4, 66, 0), CivPosition(4, 76, 4)), CivPosition(0, 69, -1),
        BuildingPhase.ACTIVE, control = CivPosition(2, 69, 1))
    private val cities = linkedMapOf<UUID, Settlement>()
    val city: Settlement get() = cities.values.single()
    private val busy = hashSetOf<UUID>()
    private val unhealthy = hashSetOf<UUID>()
    private val store = mockk<CivsStore>().also { it.stubCheckpointAcknowledgements() }
    var nativePlatformEdgeCompatible = true
    val storage = CivsStorage(plugin) { emptyArray() }
    private val access = CivsWorld(plugin, tasks, nanoTime = { 0L }) { cities.values }
    val journal: CivsInventoryJournal
    private val repair: CivsPlatformEdgeMaintenance
    private val window = CivPlatformEdgeWindow(CivPlatformEdgeFace.SOUTH, -2, 2)
    private var sourceBytes = "captured hall 1".toByteArray()
    var source: CivPlacementPlan
    private val adjacent = mutableListOf<CivPlacementPlan>()
    var journalWrite: CompletableFuture<CivInventoryTransaction>? = null
    var now = 0L
    var nativeFence = CompletableFuture.completedFuture(Unit)
    val nativePersists = mutableListOf<UUID>()
    val written = mutableListOf<CivInventoryTransaction>()
    val retired = mutableListOf<UUID>()
    var recovered = emptyList<CivInventoryTransaction>()
    var occupied = false
    var placing = false
    val reserved get() = city.id in busy

    init {
        try {
            val worker = CivWorker(UUID(78, 6), "Builder", null)
            replaceCity(CivsRules.validate(spatialCity(world.uid, emptyList(), worker).copy(center = hall.anchor,
                buildings = listOf(hall), inventory = CivInventory(CivStorageMode.PHYSICAL), autonomy = CivAutonomy())))
            for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
            val cuts = if (cut) 69..73 else 67..68
            val cells = (-2..2).flatMap { x -> cuts.map { y ->
                val position = CivPosition(x, y, 4)
                CivPlanBlock(position, if (cut) "minecraft:dirt" else "minecraft:air",
                    if (cut) "minecraft:air" else "minecraft:dirt")
            } }
            source = CivPlacementPlan(hall.id, city.id, city.worldId,
                hall.copy(level = 1, schematicId = "fixture/family/level1", phase = BuildingPhase.CONSTRUCTING,
                    control = CivPosition(-2, 69, 2)),
                listOf(CivPlanBlock(CivPosition(0, 66, 4), "minecraft:air", "minecraft:cobblestone")),
                CivsGateRefit.sha256(sourceBytes), CivTerraformPlan(hall.bounds, cells, emptyList(),
                    68, cells.size.takeIf { cut } ?: 0, cells.size.takeUnless { cut } ?: 0))
            for (x in -3..3) {
                for (y in 66..67) put(CivPosition(x, y, 4), "minecraft:cobblestone")
                put(CivPosition(x, 68, 4), "minecraft:grass_block[snowy=false]")
                for (z in 5..12) {
                    val top = if (cut) 73 else if (z <= 6) 64 else 65
                    for (y in 64..top) put(CivPosition(x, y, z),
                        if (y == top) "minecraft:grass_block[snowy=false]" else "minecraft:dirt")
                }
                if (cut) {
                    put(CivPosition(x, 74, 5), "minecraft:short_grass")
                    put(CivPosition(x, 78, 5), "minecraft:oak_leaves[distance=7,persistent=true,waterlogged=false]")
                }
            }
            storage.replaceCities(listOf(city))
            every { store.planGeneration(any()) } returns 1L
            every { store.loadSchematic(hall.id) } answers { CompletableFuture.completedFuture(sourceBytes) }
            every { store.loadPlan(any()) } answers {
                CompletableFuture.completedFuture((listOf(source) + adjacent).firstOrNull { it.id == firstArg() })
            }
            every { store.saveInventoryTransaction(any()) } answers {
                written += firstArg<CivInventoryTransaction>()
                journalWrite ?: CompletableFuture.completedFuture(firstArg())
            }
            every { store.save(any()) } answers { CompletableFuture.completedFuture(firstArg()) }
            every { store.deleteInventoryTransaction(any()) } answers {
                retired += firstArg<UUID>(); CompletableFuture.completedFuture(true)
            }
            every { store.loadInventoryTransactions() } answers { CompletableFuture.completedFuture(recovered) }
            every { store.loadConsumedItems() } returns CompletableFuture.completedFuture(CivConsumedItemIndex.EMPTY)
            journal = CivsInventoryJournal(plugin, tasks, store, storage, { cities }, busy, unhealthy, { false },
                { saved -> replaceCity(saved); CompletableFuture.completedFuture(Unit) },
                { _, _ -> error("Platform edge cannot create another city mutation") }, {}, {}, { _, _, _ -> null }, {},
                { _, _ -> city }, {}, { now }, verifyPlatformEdgeSource = { tx -> repair.verifySource(tx) })
            val authority = mockk<CivsService>(relaxed = true)
            every { authority.ready() } returns true
            every { authority.tracked<Map<String, Any?>>() } answers { CompletableFuture() }
            every { authority.reserveCity(any()) } answers { busy += firstArg<UUID>(); Unit }
            every { authority.releaseCity(any()) } answers { busy -= firstArg<UUID>(); Unit }
            val records = CivsCityRecords({ cities }, busy, unhealthy, { false }, { false }, { null }, { 0 }, { 0 })
            repair = CivsPlatformEdgeMaintenance(authority, records, tasks, Executor(Runnable::run), store,
                access, storage, journal, { placing }, { _, _ -> occupied })
            storage.validatePlatformEdgeNative = repair::validateNative
            storage.platformEdgePersistenceSupported = { nativePlatformEdgeCompatible }
            storage.persistPlatformEdgeNative = { tx -> nativePersists += tx.id; nativeFence }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun replaceCity(value: Settlement) { cities[value.id] = value; storage.updateCity(value) }

    var avenueOwner: CivPlacementPlan
        get() = adjacent.single()
        set(value) { adjacent[0] = value }

    fun addRetainedPlan(plan: CivPlacementPlan) { adjacent += plan }

    fun installThroughHouse(): CivPlacementPlan {
        val other = city.buildings[1].copy(id = UUID(78, 55), anchor = CivPosition(11, 68, 16), rotation = 180,
            entrance = CivPosition(11, 69, 15), bounds = CivBox(CivPosition(10, 68, 16), CivPosition(12, 74, 18)))
        replaceCity(CivsRules.validate(city.copy(buildings = city.buildings + other)))
        val route = (0..8).map { CivPosition(0, 69, it) } + (1..11).map { CivPosition(it, 69, 8) } +
            (9..15).map { CivPosition(11, 69, it) }
        return CivPlacementPlan(other.id, city.id, city.worldId, other.copy(phase = BuildingPhase.CONSTRUCTING),
            listOf(CivPlanBlock(other.anchor, "minecraft:air", "minecraft:oak_planks")), "5".repeat(64),
            CivTerraformPlan(CivBox(CivPosition(-1, 68, 0), CivPosition(12, 69, 16)), emptyList(), route, 68, 0, 0))
            .also(::addRetainedPlan)
    }

    fun alterThroughHouse(change: (CivPlacementPlan) -> CivPlacementPlan) {
        adjacent[2] = change(adjacent[2])
    }

    fun installSharedEntry(short: Boolean = false): CivPlatformEdgeWindow {
        installAvenue()
        val through = adjacent.single()
        val z = if (short) 5 else 3
        val old = adjacentHouse().copy(id = UUID(78, 39), anchor = CivPosition(6, 68, z), rotation = 0,
            schematicId = "fixture/entry/level1", bounds = CivBox(CivPosition(5, 68, z - 2), CivPosition(7, 74, z)),
            entrance = CivPosition(6, 69, z + 1), phase = BuildingPhase.CONSTRUCTING, control = CivPosition(6, 69, z))
        val route = requireNotNull(through.terrain).route.take(15) + (7 downTo z + 1).map { CivPosition(6, 69, it) }
        val caps = (5..7).map { CivPosition(it, 68, 6) }
        adjacent += CivPlacementPlan(old.id, city.id, city.worldId, old,
            listOf(CivPlanBlock(old.anchor, "minecraft:air", "minecraft:oak_planks")), "c".repeat(64),
            CivTerraformPlan(CivBox(CivPosition(-1, 68, 0), CivPosition(7, 69, 9)),
                caps.map { CivPlanBlock(it, CivsEntrancePath.GRASS, CivsStreetStairs.BED) }, route, 68, 0, 3))
        val current = old.copy(level = 2, schematicId = "fixture/entry/level2", phase = BuildingPhase.ACTIVE)
        replaceCity(CivsRules.validate(city.copy(buildings = city.buildings + current)))
        for (x in 5..7) for (z in 6..7) {
            put(CivPosition(x, 67, z), "minecraft:dirt")
            put(CivPosition(x, 68, z), CivsStreetStairs.BED)
            for (y in 69..70) put(CivPosition(x, y, z), "minecraft:air")
        }
        return CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95,
            landings = true, sharedRoutes = true, retainedOwners = true)
    }

    fun upgradeAvenue(regraded: Boolean = false) {
        val saved = adjacent.first()
        val old = saved.building.copy(schematicId = "fixture/avenue/level1", control = CivPosition(19, 72, 8))
        val land = requireNotNull(saved.terrain)
        val original = if (regraded) land.route.map { if (it.x == 0 && it.z == 4) it.copy(y = 70) else it } else land.route
        adjacent[0] = saved.copy(building = old, terrain = land.copy(route = original))
        val current = old.copy(schematicId = "fixture/avenue/level2", level = 2,
            phase = BuildingPhase.ACTIVE, control = CivPosition(20, 72, 8))
        val town = city.copy(buildings = city.buildings.map { if (it.id == current.id) current else it })
        val grade = if (regraded) mapOf(current.id.toString() to CivRoadRouteOverride(original, land.route)
            .also { it.validated(town, current) }) else town.roadRouteOverrides
        replaceCity(CivsRules.validate(town.copy(roadRouteOverrides = grade)))
    }

    fun refittedAvenue() {
        installAvenue()
        upgradeAvenue()
        for (x in 8..9) for (z in 7..9) {
            put(CivPosition(x, 67, z), "minecraft:dirt")
            put(CivPosition(x, 68, z), CivsStreetStairs.BED)
        }
    }

    fun installAvenue(unsigned: Boolean = false): CivPlatformEdgeWindow {
        installRoadCaps()
        val town = city.building(hall.id)!!
        val house = adjacentHouse().copy(anchor = CivPosition(19, 71, 8), rotation = 90,
            entrance = CivPosition(17, 72, 8), bounds = CivBox(CivPosition(18, 70, 6), CivPosition(21, 76, 10)))
        val route = (0..8).map { CivPosition(0, 69, it) } + (1..17).map { CivPosition(it, 69 + (it - 9).coerceIn(0, 3), 8) }
        val cap = CivsAutonomousTerraform.roadProfile(route)
        val levels = cap.mapValues { it.value.y }
        adjacent.clear()
        adjacent += CivPlacementPlan(house.id, city.id, city.worldId, house.copy(phase = BuildingPhase.CONSTRUCTING),
            listOf(CivPlanBlock(house.anchor, "minecraft:air", "minecraft:oak_planks")), "b".repeat(64),
            CivTerraformPlan(CivBox(CivPosition(-1, 68, 0), CivPosition(21, 76, 10)),
                cap.values.map { CivPlanBlock(it, CivsEntrancePath.GRASS, CivsStreetStairs.BED) }, route, 71, 0, 0),
            adminPlacement = unsigned)
        replaceCity(city.copy(buildings = listOf(town, house)))
        val tops = listOf(69, 70, 71, 72, 73, 73, 73, 73, 73, 72)
        for ((i, top) in tops.withIndex()) {
            val x = i + 4
            for (z in 7..9) {
                val floor = cap.getValue(civsTerrainKey(x, z))
                val target = CivsSettlementLayout.pathPavement(floor, levels, city.style)
                put(floor, if (target == CivsStreetStairs.PATH && i % 2 == 0) CivsStreetStairs.BED else target)
            }
            for (z in 10..14) for (y in 66..top) put(CivPosition(x, y, z),
                if (y < top) "minecraft:dirt" else CivsEntrancePath.GRASS)
        }
        return CivPlatformEdgeWindow(CivPlatformEdgeFace.SOUTH, 4, 13, slope = true)
    }

    fun installRoadCaps(unsigned: Boolean = false): List<CivPosition> {
        val town = hall.copy(anchor = CivPosition(0, 68, 0), rotation = 0, entrance = CivPosition(0, 69, 0),
            bounds = CivBox(CivPosition(-4, 67, -8), CivPosition(6, 79, -1)), control = CivPosition(1, 69, -1))
        source = source.copy(building = town.copy(phase = BuildingPhase.CONSTRUCTING), terrain = null)
        val house = adjacentHouse().copy(anchor = CivPosition(0, 68, 14), rotation = 180, entrance = CivPosition(0, 69, 13),
            bounds = CivBox(CivPosition(-2, 68, 14), CivPosition(2, 75, 16)))
        val route = (0..13).map { CivPosition(0, 69, it) }
        val caps = (5..8).flatMap { z -> (-1..1).map { x -> CivPosition(x, 68, z) } }
        adjacent += CivPlacementPlan(house.id, city.id, city.worldId, house.copy(phase = BuildingPhase.CONSTRUCTING),
            listOf(CivPlanBlock(house.anchor, "minecraft:air", "minecraft:oak_planks")), "b".repeat(64),
            CivTerraformPlan(CivBox(CivPosition(-1, 68, 0), CivPosition(1, 69, 13)),
                caps.map { CivPlanBlock(it, CivsEntrancePath.GRASS, CivsStreetStairs.BED) }, route, 68, 0, 0),
            adminPlacement = unsigned)
        replaceCity(city.copy(center = town.anchor, buildings = listOf(town, house)))
        for (p in caps) {
            put(p.copy(y = 67), "minecraft:dirt")
            put(p, CivsStreetStairs.BED)
        }
        put(CivPosition(2, 68, 6), "minecraft:andesite")
        return caps
    }

    fun installLongStreet(): Settlement {
        installRoadCaps()
        val previous = adjacent.single()
        val house = previous.building.copy(anchor = CivPosition(0, 68, 76), entrance = CivPosition(0, 69, 75),
            bounds = CivBox(CivPosition(-2, 68, 76), CivPosition(2, 75, 78)))
        val caps = (5..64).map { CivPosition(0, 68, it) } + (5..59 step 3).map { CivPosition(-1, 68, it) }
        adjacent[0] = previous.copy(building = house,
            blocks = listOf(CivPlanBlock(house.anchor, "minecraft:air", "minecraft:oak_planks")),
            terrain = CivTerraformPlan(CivBox(CivPosition(-1, 68, 0), CivPosition(1, 69, 75)),
                caps.map { CivPlanBlock(it, CivsEntrancePath.GRASS, CivsStreetStairs.BED) },
                (0..75).map { CivPosition(0, 69, it) }, 68, 0, 0))
        replaceCity(city.copy(buildings = listOf(city.buildings.first(), house.copy(phase = BuildingPhase.ACTIVE))))
        for (x in -1..0) for (z in 0..4) world.loadChunk(x, z)
        for (p in caps) {
            put(p.copy(y = 67), "minecraft:dirt")
            put(p, CivsStreetStairs.BED)
        }
        return city
    }

    fun pave(proof: String? = null) =
        await(repair.request(city.id, hall.id, CivPlatformEdgeWindow(CivPlatformEdgeFace.STREET, 0, 95, landings = true), proof))

    fun denyLands() = paper.server.pluginManager.disablePlugin(paper.createSimplePlugin("Lands"))

    private fun adjacentHouse() = CivBuilding(UUID(78, 7), BuildingType.HOUSE, 1, CivPosition(8, 64, 7), 90,
        "fixture/house", CivBox(CivPosition(8, 64, 6), CivPosition(10, 70, 8)), CivPosition(7, 65, 7), BuildingPhase.ACTIVE)

    private lateinit var sideRoute: CivPlacementPlan

    fun installStreet(): CivPlatformEdgeWindow {
        val yard = hall.copy(type = BuildingType.HOUSE, level = 1, schematicId = "fixture/yard")
        source = source.copy(building = yard.copy(phase = BuildingPhase.CONSTRUCTING))
        val town = hall.copy(id = UUID(78, 20), anchor = CivPosition(-10, 73, 9), entrance = CivPosition(-8, 74, 9),
            bounds = CivBox(CivPosition(-12, 72, 7), CivPosition(-9, 78, 11)), control = CivPosition(-10, 74, 9))
        val east = adjacentHouse().copy(anchor = CivPosition(8, 73, 9), entrance = CivPosition(7, 74, 9),
            bounds = CivBox(CivPosition(8, 72, 8), CivPosition(10, 78, 10)))
        val south = east.copy(id = UUID(78, 21), anchor = CivPosition(7, 73, 14), entrance = CivPosition(7, 74, 13),
            bounds = CivBox(CivPosition(6, 72, 14), CivPosition(8, 78, 16)))
        fun plan(b: CivBuilding, route: List<CivPosition>) = CivPlacementPlan(b.id, city.id, city.worldId,
            b.copy(phase = BuildingPhase.CONSTRUCTING), listOf(CivPlanBlock(b.anchor, "minecraft:air", "minecraft:oak_planks")),
            "b".repeat(64), CivTerraformPlan(b.bounds, emptyList(), route, 73, 0, 0))
        val path = (-8..7).map { x -> CivPosition(x, 74, 9) }
        adjacent += plan(east, path)
        sideRoute = plan(south, path + (10..13).map { z -> CivPosition(7, 74, z) })
        replaceCity(city.copy(center = town.anchor, buildings = listOf(town, yard, east, south)))
        for (x in -3..3) for (z in 8..10) put(CivPosition(x, 73, z), "minecraft:coarse_dirt")
        return window.copy(maxJoinStep = 2, streetCut = true)
    }

    fun terrace(w: CivPlatformEdgeWindow, proof: String? = null) = await(repair.request(city.id, hall.id, w, proof))
    fun addSideApproach(drop: Boolean) {
        val y = if (drop) 68 else 69
        val house = adjacentHouse().copy(id = UUID(78, 100), anchor = CivPosition(17, y - 1, 4),
            entrance = CivPosition(15, y, 4), bounds = CivBox(CivPosition(16, 66, 3), CivPosition(18, 73, 5)))
        val route = (7 downTo 4).map { CivPosition(7, if (it == 7) 69 else y, it) } + (8..15).map { CivPosition(it, y, 4) }
        CivsTerrainPolicy.requireTerrainRoute(route, house)
        adjacent += CivPlacementPlan(house.id, city.id, city.worldId, house.copy(phase = BuildingPhase.CONSTRUCTING),
            listOf(CivPlanBlock(house.anchor, "minecraft:air", "minecraft:oak_planks")), "b".repeat(64),
            CivTerraformPlan(CivBox(CivPosition(6, 66, 3), CivPosition(18, 73, 8)), emptyList(), route, y - 1, 0, 0))
        replaceCity(CivsRules.validate(city.copy(buildings = city.buildings + house)))
    }

    fun reserveBankRoute(z: Int, rising: Boolean = false) {
        val site = adjacentHouse().copy(id = UUID(78, 100), phase = BuildingPhase.SITE,
            anchor = CivPosition(14, 73, z), entrance = CivPosition(12, 74, z),
            bounds = CivBox(CivPosition(13, 72, z - 1), CivPosition(15, 78, z + 1)))
        val route = (-8..12).map { x -> CivPosition(x, if (rising && x < -1) 73 else 74, z) }
        CivsTerrainPolicy.requireTerrainRoute(route, site)
        adjacent += CivPlacementPlan(site.id, city.id, city.worldId, site.copy(phase = BuildingPhase.CONSTRUCTING),
            listOf(CivPlanBlock(site.anchor, "minecraft:air", "minecraft:oak_planks")), "b".repeat(64),
            CivTerraformPlan(CivBox(CivPosition(-9, 72, z - 1), CivPosition(13, 76, z + 1)), emptyList(), route, 73, 0, 0))
        replaceCity(CivsRules.validate(city.copy(buildings = city.buildings + site, constructionQueue = listOf(site.id))))
    }

    fun changeOwners(add: Boolean) { if (add) adjacent += sideRoute else adjacent.clear() }
    fun reverseOwners() = adjacent.reverse()
    fun alterPeer(alter: (CivPlacementPlan) -> CivPlacementPlan) {
        adjacent[adjacent.indexOfFirst { it.id == sideRoute.id }] = alter(sideRoute)
    }
    fun breakSpan() {
        val plan = adjacent.single()
        val route = plan.terrain!!.route.flatMap { p -> when (p.x) {
            -1 -> listOf(p, p.copy(z = 10))
            0 -> listOf(p.copy(z = 10))
            1 -> listOf(p.copy(z = 10), p)
            else -> listOf(p)
        } }
        adjacent[0] = plan.copy(terrain = plan.terrain.copy(route = route))
    }

    fun installAdjacentRoute() {
        val house = adjacentHouse()
        val route = (0..7).map { x -> CivPosition(x, 65, 7) }
        adjacent += CivPlacementPlan(house.id, city.id, city.worldId, house.copy(phase = BuildingPhase.CONSTRUCTING),
            listOf(CivPlanBlock(house.anchor, "minecraft:air", "minecraft:oak_planks")), "b".repeat(64),
            CivTerraformPlan(CivBox(route.first(), route.last()), emptyList(), route, 64, 0, 0))
        replaceCity(city.copy(buildings = city.buildings + house))
    }

    fun installApron() {
        val house = adjacentHouse()
        val route = (12 downTo 7).map { CivPosition(7, 65, it) }
        val cap = buildList {
            for (x in 4..5) for (z in 6..8)
                add(CivPlanBlock(CivPosition(x, 64, z), "minecraft:air", CivsEntrancePath.GRASS))
        }
        adjacent += CivPlacementPlan(house.id, city.id, city.worldId, house.copy(phase = BuildingPhase.CONSTRUCTING),
            listOf(CivPlanBlock(house.anchor, "minecraft:air", "minecraft:oak_planks")), CivsGateRefit.sha256(sourceBytes),
            CivTerraformPlan(CivBox(CivPosition(3, 62, 5), CivPosition(10, 70, 12)), cap, route, 64, 0, cap.size))
        every { store.loadSchematic(house.id) } answers { CompletableFuture.completedFuture(sourceBytes) }
        replaceCity(city.copy(buildings = city.buildings + house))
        for (x in 3..6) for (z in 5..9) for (y in 62..67) {
            val state = when {
                y == 64 && x >= 4 && z in 6..8 -> "minecraft:dirt_path"
                y < 64 && x >= 4 && z in 6..8 -> "minecraft:dirt"
                y == 62 -> CivsEntrancePath.GRASS
                else -> "minecraft:air"
            }
            put(CivPosition(x, y, z), state)
        }
    }

    fun apron(proof: String? = null) = await(repair.request(city.id, adjacentHouse().id,
        CivPlatformEdgeWindow(CivPlatformEdgeFace.APRON, -1, 1), proof))

    fun contour(proof: String? = null, first: Int = -4) = await(repair.request(city.id, hall.id,
        CivPlatformEdgeWindow(CivPlatformEdgeFace.SOUTH, first, first + 4, contour = true), proof))

    fun installJoinedCut(): CivBuilding {
        val house = adjacentHouse().copy(level = 2, anchor = CivPosition(13, 64, 1), entrance = CivPosition(13, 65, 1),
            bounds = CivBox(CivPosition(9, 63, 2), CivPosition(17, 72, 10)), rotation = 180)
        val rim = (65..69).map { y -> CivPlanBlock(CivPosition(9, y, 10), "minecraft:dirt", "minecraft:air") }
        adjacent += CivPlacementPlan(house.id, city.id, city.worldId, house.copy(phase = BuildingPhase.CONSTRUCTING),
            listOf(CivPlanBlock(house.bounds.min, "minecraft:air", "minecraft:oak_planks")), CivsGateRefit.sha256(sourceBytes),
            CivTerraformPlan(house.bounds, rim, emptyList(), 64, rim.size, 0))
        every { store.loadSchematic(house.id) } answers { CompletableFuture.completedFuture(sourceBytes) }
        replaceCity(city.copy(buildings = city.buildings + house))
        for (x in 3..13) for (z in 6..17) {
            val top = if (x < 9 && z > 10) 69 else minOf(69, 64 + maxOf(0, 9 - x, z - 10))
            for (y in 64..69) put(CivPosition(x, y, z), when {
                y < top -> "minecraft:dirt"
                y == top -> CivsEntrancePath.GRASS
                else -> "minecraft:air"
            })
        }
        return house
    }

    fun joinedCut(house: CivBuilding, window: CivPlatformEdgeWindow, proof: String?) =
        await(repair.request(city.id, house.id, window, proof))

    fun installCorner() {
        val terrain = source.terrain!!
        val extension = (-4..-3).flatMap { x -> (67..68).map { y ->
            CivPlanBlock(CivPosition(x, y, 4), if (y == 67) "minecraft:short_grass" else "minecraft:air", "minecraft:dirt")
        } }
        source = source.copy(terrain = terrain.copy(blocks = terrain.blocks + extension, fillCount = terrain.fillCount + extension.size))
        for (x in -10..0) for (z in 4..11) {
            val top = when {
                z == 4 -> maxOf(64, 68 + minOf(0, x + 4))
                x < -4 -> 64
                else -> maxOf(64, 68 - CivsSlopeContour.distance(hall.bounds, x, z))
            }
            for (y in 64..68) put(CivPosition(x, y, z), when {
                y < top -> "minecraft:dirt"
                y == top -> CivsEntrancePath.GRASS
                else -> "minecraft:air"
            })
        }
    }

    fun reserveAdjacentSite() {
        val house = adjacentHouse().copy(bounds = CivBox(CivPosition(0, 65, 5), CivPosition(1, 70, 7)),
            anchor = CivPosition(0, 66, 5), entrance = CivPosition(0, 66, 8))
        adjacent += CivPlacementPlan(house.id, city.id, city.worldId, house, emptyList())
        replaceCity(city.copy(buildings = city.buildings + house))
    }

    fun installHallVerge(unsigned: Boolean = false) {
        val town = hall.copy(anchor = CivPosition(0, 68, 0), rotation = 0, entrance = CivPosition(0, 69, 0),
            bounds = CivBox(CivPosition(-4, 67, -8), CivPosition(6, 79, -1)), control = CivPosition(1, 69, -1))
        source = source.copy(building = town.copy(phase = BuildingPhase.CONSTRUCTING),
            terrain = CivTerraformPlan(town.bounds, emptyList(), emptyList(), 68, 0, 0))
        val east = adjacentHouse().copy(anchor = CivPosition(8, 66, 0), entrance = CivPosition(7, 67, 0),
            bounds = CivBox(CivPosition(8, 66, -1), CivPosition(10, 72, 1)))
        val south = east.copy(id = UUID(78, 8), anchor = CivPosition(-2, 61, 10), rotation = 180,
            entrance = CivPosition(-2, 62, 9), bounds = CivBox(CivPosition(-3, 61, 10), CivPosition(-1, 67, 12)))
        fun road(house: CivBuilding, route: List<CivPosition>) {
            adjacent += CivPlacementPlan(house.id, city.id, city.worldId, house.copy(phase = BuildingPhase.CONSTRUCTING),
                listOf(CivPlanBlock(house.anchor, "minecraft:air", "minecraft:oak_planks")), "b".repeat(64),
                CivTerraformPlan(house.bounds, emptyList(), route, house.anchor.y, 0, 0), adminPlacement = unsigned)
        }
        road(east, (0..7).map { x -> CivPosition(x, 69 - (x - 2).coerceIn(0, 2), 0) })
        road(south, listOf(town.entrance, CivPosition(-1, 69, 0)) +
            (0..9).map { d -> CivPosition(-2, 69 - (d - 1).coerceIn(0, 7), d) })
        replaceCity(city.copy(center = town.anchor, buildings = listOf(town, east, south)))
        // A flat crest, two descending treads, a lower hollow and one intact turf shelf.
        val levels = listOf(
            listOf(68, 62, 62, 65, 64, 63), listOf(68, 62, 62, 66, 64, 64), listOf(68, 62, 63, 63, 63, 63),
            listOf(68, 63, 63, 63, 63, 63), listOf(67, 63, 63, 64, 64, 64), listOf(66, 64, 64, 64, 64, 64),
            listOf(66, 64, 64, 64, 65, 65))
        for (x in -1..5) for (z in 1..6) {
            val y = levels[x + 1][z - 1]
            for (h in 60..71) put(CivPosition(x, h, z), when {
                h > y -> "minecraft:air"
                x == 1 && z == 1 && h in 64..67 -> "minecraft:air"
                h < y -> "minecraft:dirt"
                z != 1 -> CivsEntrancePath.GRASS
                x in 2..3 -> CivsSettlementLayout.pathStair(city.style, 1, 0)
                x == 1 -> "minecraft:coarse_dirt"
                else -> "minecraft:dirt_path"
            })
        }
        put(CivPosition(0, 63, 2), "minecraft:short_grass")
    }

    fun reserveVerge() {
        val site = adjacentHouse().copy(id = UUID(78, 9), bounds = CivBox(CivPosition(1, 61, 3), CivPosition(3, 70, 5)),
            anchor = CivPosition(1, 62, 4), entrance = CivPosition(0, 63, 4))
        adjacent += CivPlacementPlan(site.id, city.id, city.worldId, site, emptyList())
        replaceCity(city.copy(buildings = city.buildings + site))
    }

    fun reserveSharedRoad(held: CivPosition?, differentGrade: Boolean = false, signed: Boolean = true) {
        val site = adjacentHouse().copy(id = UUID(78, 40), phase = BuildingPhase.SITE,
            bounds = CivBox(CivPosition(11, 68, 7), CivPosition(13, 75, 9)),
            anchor = CivPosition(11, 68, 8), entrance = CivPosition(10, 69, 8))
        val road = (0..8).map { CivPosition(0, if (differentGrade && it >= 4) 70 else 69, it) } +
            (1..10).map { CivPosition(it, if (differentGrade && it <= 3) 70 else 69, 8) }
        val blocks = listOfNotNull(held?.let { CivPlanBlock(it.copy(y = 67), "minecraft:dirt", "minecraft:stone") })
        adjacent += CivPlacementPlan(site.id, city.id, city.worldId, site.copy(phase = BuildingPhase.CONSTRUCTING),
            listOf(CivPlanBlock(site.anchor, "minecraft:air", "minecraft:oak_planks")), "b".repeat(64).takeIf { signed },
            CivTerraformPlan(CivBox(CivPosition(-1, 67, 0), CivPosition(13, 75, 10)), blocks, road, 68, 0, blocks.size))
        replaceCity(city.copy(buildings = city.buildings + site))
    }

    fun reserveVergeRoad() {
        val site = adjacentHouse().copy(id = UUID(78, 9), phase = BuildingPhase.SITE,
            bounds = CivBox(CivPosition(8, 64, 3), CivPosition(10, 70, 5)),
            anchor = CivPosition(8, 64, 4), entrance = CivPosition(7, 65, 4))
        val route = (0..4).map { CivPosition(0, 69 - it, it) } + (1..7).map { CivPosition(it, 65, 4) }
        adjacent += CivPlacementPlan(site.id, city.id, city.worldId, site, emptyList(),
            terrain = CivTerraformPlan(site.bounds, emptyList(), route, 64, 0, 0))
        replaceCity(city.copy(buildings = city.buildings + site))
    }

    fun changeStreetCapture() {
        adjacent[0] = adjacent[0].copy(capturedSha256 = "c".repeat(64))
    }

    fun vergeWindow() = CivPlatformEdgeWindow(CivPlatformEdgeFace.HALL_VERGE, 0, 4)
    fun verge(proof: String? = null) = await(repair.request(city.id, hall.id, vergeWindow(), proof))

    fun transaction(window: CivPlatformEdgeWindow = this.window): CivInventoryTransaction {
        val building = requireNotNull(city.building(hall.id))
        val proof = CivsPlatformEdge.source(city, building, window, listOf(source) + adjacent)
        val receipt = requireNotNull(CivsPlatformEdge.plan(city, building, window, proof,
            await(access.capturePlatformEdge(city, building, window, proof))))
        return CivInventoryTransaction(UUID.randomUUID(), city.id, city.revision, city.copy(revision = city.revision + 1),
            emptyList(), worldChanges = receipt.cells, platformEdge = receipt).validated()
    }

    fun changeSource() {
        sourceBytes = "changed capture".toByteArray()
        source = source.copy(capturedSha256 = CivsGateRefit.sha256(sourceBytes))
    }
    fun begin(proof: String?, maxJoinStep: Int = 1): CompletableFuture<Map<String, Any?>> =
        repair.request(city.id, hall.id, window.copy(maxJoinStep = maxJoinStep), proof)
    fun request(proof: String? = null, maxJoinStep: Int = 1): Map<String, Any?> = await(begin(proof, maxJoinStep))
    fun <T> await(future: CompletableFuture<T>): T {
        repeat(150) { if (!future.isDone) paper.performTicks(1) }
        check(future.isDone)
        return future.join()
    }
    fun reason(action: () -> Unit): String? =
        CivsDiagnostics.rejection(shouldThrow<CompletionException>(block = action))?.reason
    fun block(p: CivPosition) = world.getBlockAt(p.x, p.y, p.z).blockData.asString
    fun put(p: CivPosition, data: String) =
        world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(data), false)
    fun crossSection() = (4..7).map { z ->
        (76 downTo 61).first { y -> world.getBlockAt(0, y, z).type in CivsTerrainPolicy.TERRAFORM_GROUND }
    }
    override fun close() { access.close(); storage.close(); tasks.close(); paper.close() }
}
