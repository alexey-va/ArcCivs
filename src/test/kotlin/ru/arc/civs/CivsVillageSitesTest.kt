package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.verify
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.bukkit.Chunk
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.plugin.Plugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.api.ArcSchematicBlock
import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.api.ArcSchematicSnapshot
import ru.arc.paper.chunk.PaperChunkKey
import ru.arc.paper.chunk.PaperChunkTicketAcquireResult
import ru.arc.paper.chunk.PaperChunkTicketAddResult
import ru.arc.paper.chunk.PaperChunkTicketBackend
import ru.arc.paper.chunk.PaperChunkTicketRegistry
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.logging.Logger

class CivsVillageSiteScoringTest : FunSpec({
    test("interlaced tiers preserve the original forty eight anchors and fill both radial and angular gaps") {
        val reference = villageReference(UUID(0, 1)).copy(id = UUID(0, 123), center = CivPosition(-1883, 67, -2760))
        val candidates = CivsVillageSiteScoring.candidates(reference, "Auto-")
        val original = candidates.take(48).joinToString(";") { "${it.x},${it.y},${it.z}" }
        MessageDigest.getInstance("SHA-256").digest(original.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) } shouldBe "dd497670ee266802251ee061424277b9f8d69df22c1773acdfcf70842ad55ffb"
        candidates.chunked(CivsVillageSiteScoring.CANDIDATE_BATCH).size shouldBe 4
        candidates.distinct().size shouldBe 192
        fun distance(p: CivPosition): Double = kotlin.math.hypot((p.x - reference.center.x).toDouble(), (p.z - reference.center.z).toDouble())
        (kotlin.math.abs(distance(candidates[48]) - distance(candidates[0])) < 24) shouldBe true
        (distance(candidates[96]) - distance(candidates[0]) in 232.0..280.0) shouldBe true
        CivsVillageSiteScoring.samples(reference.center).let { samples ->
            samples.size shouldBe 25
            samples.minOf { it.x } shouldBe reference.center.x - 90
            samples.maxOf { it.z } shouldBe reference.center.z + 90
            samples.map { it.x }.distinct().sorted().zipWithNext().all { (a, b) -> b - a == 45 } shouldBe true
        }
    }

    test("wet or hilly provincial fringe cannot veto a dry construction core but the same core limits stay strict") {
        val center = CivPosition(0, 63, 0)
        val flat = villageSurface(center, 127)
        for (fringe in listOf("wet", "hill")) {
            val surface = flat.copy(columns = flat.columns.mapValues { (key, column) ->
                val outer = kotlin.math.abs((key shr 32).toInt()) > 90 || kotlin.math.abs(key.toInt()) > 90
                if (!outer) column else column.copy(natural = fringe != "wet", groundY = 95, topY = 95)
            })
            (CivsVillageSiteScoring.score(surface).rejection() != null) shouldBe true
            CivsVillageSiteScoring.coreScore(surface, center).let { score ->
                score.columns shouldBe 181 * 181
                score.rejection() shouldBe null
            }
        }
        val split = flat.copy(columns = flat.columns.mapValues { (key, column) ->
            column.copy(natural = (key shr 32).toInt() != 0)
        })
        CivsVillageSiteScoring.coreScore(split, center).rejection() shouldBe "village-disconnected"
        val wet = flat.copy(columns = flat.columns.mapValues { (_, column) -> column.copy(natural = false) })
        CivsVillageSiteScoring.coreScore(wet, center).rejection() shouldBe "village-wet-or-obstructed"
        val threshold = CivVillageTerrainScore(0, 100, 80, 60, 8, 12, 63)
        threshold.rejection() shouldBe null
        threshold.copy(dryColumns = 79).rejection() shouldBe "village-wet-or-obstructed"
        threshold.copy(connectedColumns = 59).rejection() shouldBe "village-disconnected"
        threshold.copy(relief = 13).rejection() shouldBe null
        threshold.copy(treeColumns = 0).rejection() shouldBe null
        val uniformTrees = flat.copy(columns = flat.columns.mapValues { (_, column) ->
            column.copy(topY = column.groundY + 3)
        })
        val hillside = uniformTrees.copy(columns = uniformTrees.columns.mapValues { (key, column) ->
            val y = 63 + Math.floorDiv(key.toInt() - center.z, 8)
            column.copy(groundY = y, topY = y + 3)
        })
        val flatScore = CivsVillageSiteScoring.coreScore(uniformTrees, center)
        val hillScore = CivsVillageSiteScoring.coreScore(hillside, center)
        hillScore.dryColumns shouldBe flatScore.dryColumns
        hillScore.connectedColumns shouldBe flatScore.connectedColumns
        hillScore.treeColumns shouldBe flatScore.treeColumns
        hillScore.relief shouldBe 18
        hillScore.rejection() shouldBe null
        (flatScore.score - hillScore.score) shouldBe hillScore.relief * 10_000L
    }

    test("usable timber belongs to the first rotated forester work zone and excludes future buildings and roads") {
        val city = villageReference(UUID.randomUUID())
        val source = "civs/minecolonies/nordic/fundamentals/lumberjack1"
        val forester = villageBlueprint(source, UUID.randomUUID(), city.worldId, CivPosition(20, 63, 0), BuildingType.FORESTER).building
        val plan = villageLayout(city).copy(plots = listOf(CivSettlementPlot(forester, forester.bounds)))
        val bare = villageSurface(city.center, 127).let { surface -> surface.copy(
            columns = surface.columns.mapValues { (_, column) -> column.copy(topY = column.groundY) }) }
        fun trees(points: List<CivPosition>): CivTerrainSurface = bare.copy(columns = LinkedHashMap(bare.columns).apply {
            points.forEach { point -> val key = civsTerrainKey(point.x, point.z); this[key] = getValue(key).copy(topY = 68) }
        })
        val remote = (0..7).map { CivPosition(-60 + it, 63, 0) }
        CivsVillageSiteScoring.score(trees(remote)).treeColumns shouldBe 8
        CivsVillageSiteScoring.usableTreeColumns(city, plan, trees(remote)) shouldBe 0
        val usable = (0..7).map { CivPosition(30 + it, 63, 5) }
        CivsVillageSiteScoring.usableTreeColumns(city, plan, trees(usable)) shouldBe 8
        val house = villageBlueprint("house1", UUID.randomUUID(), city.worldId, CivPosition(33, 63, 5), BuildingType.HOUSE).building
        val reserved = plan.copy(plots = plan.plots + CivSettlementPlot(house,
            CivBox(CivPosition(30, 63, 4), CivPosition(37, 68, 6))))
        CivsVillageSiteScoring.usableTreeColumns(city, reserved, trees(usable)) shouldBe 0
        val road = plan.copy(routes = mapOf(forester.id.toString() to usable.map { it.copy(y = 64) }))
        CivsVillageSiteScoring.usableTreeColumns(city, road, trees(usable)) shouldBe 0
        val perimeter = CivBox(CivPosition(30, 63, 5), CivPosition(37, 72, 5))
        CivsVillageSiteScoring.usableTreeColumns(city, plan.copy(walls = listOf(perimeter)), trees(usable)) shouldBe 0
        CivsVillageSiteScoring.usableTreeColumns(city, plan.copy(gates = listOf(perimeter)), trees(usable)) shouldBe 0
        val edge = (0..7).map { CivPosition(30 + it, 63, -25) }
        CivsVillageSiteScoring.usableTreeColumns(city, plan, trees(edge)) shouldBe 8
        val rotated = forester.copy(rotation = 90)
        val turned = plan.copy(plots = listOf(CivSettlementPlot(rotated, rotated.bounds)))
        CivsVillageSiteScoring.usableTreeColumns(city, turned, trees(edge)) shouldBe 0
        val rotatedTrees = (0..7).map { CivsWorksiteLayouts.point(rotated, CivPosition(10 + it, 0, -25)) }
        CivsVillageSiteScoring.usableTreeColumns(city, turned, trees(rotatedTrees)) shouldBe 8
        val unavailable = trees(usable).let { surface -> surface.copy(columns = surface.columns.mapValues { (_, column) ->
            column.copy(loaded = false)
        }) }
        CivsVillageSiteScoring.usableTreeColumns(city, plan, unavailable) shouldBe 0
    }

    test("coarse requests reserve complete proof areas for every missing canonical town at the exact budget boundary") {
        val cap = CivsVillageSites.MAXIMUM_CHUNK_REQUESTS
        val boundary = cap - 25 - 5 * 361
        CivsVillageSiteScoring.probeFits(boundary, 25, 5, 361) shouldBe true
        CivsVillageSiteScoring.probeFits(boundary + 1, 25, 5, 361) shouldBe false
        CivsVillageSiteScoring.probeFits(boundary + 361, 25, 4, 361) shouldBe true
    }

    test("candidate IDs and bounded terrain centres repeat across negative world coordinates") {
        val reference = villageReference(UUID.randomUUID()).copy(center = CivPosition(-1883, 67, -2760))
        val candidates = CivsVillageSiteScoring.candidates(reference, "Auto-")
        candidates shouldBe CivsVillageSiteScoring.candidates(reference, "Auto-")
        candidates.distinct().size shouldBe CivsVillageSiteScoring.MAXIMUM_CANDIDATES
        candidates.all { point ->
            val x = point.x.toLong() - reference.center.x
            val z = point.z.toLong() - reference.center.z
            x * x + z * z in (700L * 700)..(4096L * 4096)
        } shouldBe true
        val ids = (1..5).map { CivsVillageSiteScoring.id(reference.id, "Auto-", it) }
        ids.distinct().size shouldBe 5
        ids shouldBe (1..5).map { CivsVillageSiteScoring.id(reference.id, "Auto-", it) }
        (ids.first() != CivsVillageSiteScoring.id(reference.id, "Other-", 1)) shouldBe true
    }

    test("a reset epoch starts a different identity and repeated execution keeps that new identity") {
        val initial = CivVillageBootstrap(UUID(0, 9), UUID(0, 10), "nordic", "Auto5", CivPosition(32, 63, -48))
        val epoch = UUID(0, 11)
        val reset = initial.copy(resetEpoch = epoch)
        (reset.id != initial.id) shouldBe true
        reset.id shouldBe initial.copy(resetEpoch = epoch).id
        (reset.id != initial.copy(resetEpoch = UUID(0, 12)).id) shouldBe true
        (CivsVillageSiteScoring.id(reset.id, reset.name, 1) != CivsVillageSiteScoring.id(initial.id, initial.name, 1)) shouldBe true
    }

    test("ranking prefers timber but accepts bare connected land and rejects water cliffs and missing chunks") {
        val flat = villageSurface(CivPosition(0, 63, 0), 12)
        val eligible = CivsVillageSiteScoring.score(flat)
        eligible.rejection() shouldBe null
        eligible.connectedColumns shouldBe flat.columns.size
        val wet = flat.copy(columns = flat.columns.mapValues { (key, column) ->
            column.copy(natural = key.toInt() > 0)
        })
        CivsVillageSiteScoring.score(wet).rejection() shouldBe "village-wet-or-obstructed"
        val cliff = flat.copy(columns = flat.columns.mapValues { (key, column) ->
            column.copy(groundY = if ((key shr 32).toInt() > 0) 90 else 63)
        })
        (eligible.score > CivsVillageSiteScoring.score(cliff).score) shouldBe true
        (CivsVillageSiteScoring.score(cliff).rejection() != null) shouldBe true
        val unavailable = flat.copy(columns = flat.columns.mapValues { (_, column) -> column.copy(loaded = false) })
        CivsVillageSiteScoring.score(unavailable).dryColumns shouldBe 0
        CivsVillageSiteScoring.score(unavailable).rejection() shouldBe "village-wet-or-obstructed"
        val treeless = flat.copy(columns = flat.columns.mapValues { (_, column) -> column.copy(topY = column.groundY) })
        val bareScore = CivsVillageSiteScoring.score(treeless)
        bareScore.rejection() shouldBe null
        bareScore.treeColumns shouldBe 0
        (eligible.score > bareScore.score) shouldBe true
    }

    test("a narrow protected cut splits an otherwise dry village and missing profile plots are refused") {
        val flat = villageSurface(CivPosition(0, 63, 0), 12)
        val split = flat.copy(columns = flat.columns.mapValues { (key, column) ->
            column.copy(natural = (key shr 32).toInt() != 0)
        })
        CivsVillageSiteScoring.score(split).rejection() shouldBe "village-disconnected"
        val city = villageReference(UUID.randomUUID())
        val full = villageLayout(city)
        CivsVillageSiteScoring.completeProfile(full) shouldBe true
        CivsVillageSiteScoring.completeProfile(full.copy(plots = full.plots.filter {
            it.building.type != BuildingType.FORESTER
        })) shouldBe false
    }
})

private val villageGrid = CivTownGrid(listOf(-64, -20, 20, 64), listOf(-64, -22, 8, 59), emptyList())

class CivsVillageOrientationTest : FunSpec({
    val city = villageReference(UUID(0, 100)).copy(id = UUID(0, 1))
    val hall = city.buildings.single()
    val template = villageBlueprint(hall.schematicId, hall.id, city.worldId, CivPosition(0, 0, 0),
        BuildingType.TOWN_HALL).building
    val flat = villageSurface(city.center, 90)

    test("on flat land a canonical site repeats its facing and different towns use all four directions") {
        fun directions() = (1L..32L).map { id ->
            CivsVillageOrientation.choose(city.copy(id = UUID(0, id)), template, flat, villageGrid)!!.rotation
        }
        val first = directions()
        directions() shouldBe first
        first.toSet() shouldBe setOf(0, 90, 180, 270)
    }

    test("each facing wins when only its seven future gate approaches avoid a bank") {
        val gates = CivsTownBlocks(hall, villageGrid).frame(city.center).gates
        gates.size shouldBe 7
        val gate = gates.first { it.side == 1 && it.center.z > hall.entrance.z }.center
        val vector = ArcSchematicPoint(gate.x - city.center.x, 0, gate.z - city.center.z)
        for (clear in 0..3) {
            val terrain = flat.copy(columns = flat.columns.toMutableMap().apply {
                for (turn in 0..3) if (turn != clear) {
                    val p = CivsBlueprintGeometry.rotate(vector, turn)
                    put(civsTerrainKey(city.center.x + p.x, city.center.z + p.z), CivTerrainSurfaceColumn(77, true))
                }
            })
            CivsVillageOrientation.choose(city, template, terrain, villageGrid)!!.rotation shouldBe clear * 90
        }
    }

    test("an unloaded foundation column shared by all rotations leaves no eligible hall") {
        val hole = civsTerrainKey(city.center.x - 1, city.center.z)
        val terrain = flat.copy(columns = flat.columns + (hole to CivTerrainSurfaceColumn(63, false, loaded = false)))
        CivsVillageOrientation.choose(city, template, terrain, villageGrid) shouldBe null
    }
})

class CivsVillageSiteRejectionDetailsTest : FunSpec({
    test("validated type stage block and numeric counters survive while arbitrary strings and sample payloads are excluded") {
        val values = linkedMapOf("type" to "HOUSE", "stage" to "route-search", "block" to "OAK_LOG",
            "frontage_candidates" to "64", "frontage_options" to "0", "infill_candidates" to "32", "infill_options" to "4",
            "frontage_filter_autonomy-terrain" to "12", "infill_draft_autonomy-no-path" to "4", "route-state-budget" to "131072",
            "x" to "-1900", "y" to "69", "z" to "-3593", "samples" to "123", "draft_samples" to "456",
            "world_name" to "arc_civs_test", "note" to "unbounded detail", "invalid key" to "9",
            "decimal" to "1.5", "overflow" to "9223372036854775808", "a".repeat(65) to "7")
        val details = CivsVillageSites.rejectionDetails(values)
        details shouldBe mapOf("type" to "HOUSE", "stage" to "route-search", "block" to "OAK_LOG", "frontage_candidates" to "64",
            "frontage_options" to "0", "infill_candidates" to "32", "infill_options" to "4",
            "frontage_filter_autonomy-terrain" to "12", "infill_draft_autonomy-no-path" to "4", "route-state-budget" to "131072",
            "x" to "-1900", "y" to "69", "z" to "-3593")
        values["frontage_options"] = "999"
        values["stage"] = "changed"
        details["frontage_options"] shouldBe "0"
        details["stage"] shouldBe "route-search"
        shouldThrow<UnsupportedOperationException> { (details as MutableMap<String, String>)["type"] = "FARM" }
    }

    test("detail cap preserves validated headers and all four stage totals and bounds every retained field") {
        val values = linkedMapOf("type" to "FARM", "stage" to "fortification-reservation", "block" to "STONE",
            "frontage_candidates" to "0", "frontage_options" to "0", "infill_candidates" to "0", "infill_options" to "0",
            "route-expanded" to "131072")
        repeat(40) { values["reason_$it"] = it.toString() }
        val details = CivsVillageSites.rejectionDetails(values)
        details.size shouldBe 24
        listOf("type", "stage", "block", "frontage_candidates", "frontage_options", "infill_candidates", "infill_options", "route-expanded")
            .all(details::containsKey) shouldBe true
        details.entries.all { it.key.length <= 64 && it.value.length <= 64 } shouldBe true
        CivsVillageSites.rejectionDetails(values.entries.reversed().associate { it.key to it.value }).keys.toList() shouldBe details.keys.toList()
        CivsVillageSites.rejectionDetails(mapOf("type" to "unknown building", "stage" to "x".repeat(65), "block" to "123",
            "world" to "456", "world_name" to "789",
            "samples" to "123", "draft_samples" to "456", "zeros" to "0".repeat(256))) shouldBe mapOf("zeros" to "0")
    }

    test("block details accept only exact Material enum names and never numeric or arbitrary payloads") {
        for (block in listOf("123", "oak_log", "minecraft:oak_log", "OAK_LOG[axis=y]", "UNKNOWN_MATERIAL", "x".repeat(256))) {
            CivsVillageSites.rejectionDetails(mapOf("block" to block, "x" to "262", "samples" to "arbitrary payload")) shouldBe
                mapOf("x" to "262")
        }
    }
})

class CivsVillageSitesTest : FunSpec({
    test("the first explicit village waits for real permission then uses one native candidate and idempotent founding") {
        villageScenario { s ->
            s.cities.clear()
            s.bootstrapAllowed = false
            val request = CivVillageBootstrap(s.reference.owner, s.world.uid, "nordic", "LabTown", CivPosition(32, 63, -48))
            val result = s.subject.bootstrap(request)
            (s.subject.bootstrap(request) === result) shouldBe true
            s.subject.bootstrapSubjects() shouldBe listOf(s.reference.owner to s.world.name)
            s.tick(5)
            s.loads shouldBe emptyList()
            s.surveys shouldBe 0
            s.admissions shouldBe emptyList()
            s.bootstrapAllowed = true
            s.until { result.isDone }
            result.join().complete shouldBe true
            result.join().examined shouldBe 1
            s.coarseCities.size shouldBe 1
            s.coarseCities.single().buildings.single().anchor shouldBe request.anchor
            s.fullCities.size shouldBe 1
            s.siteProofs.size shouldBe 1
            val admitted = s.admissions.single().city
            admitted.name shouldBe request.name
            admitted.owner shouldBe request.owner
            admitted.worldId shouldBe request.worldId
            admitted.buildings.single().phase shouldBe BuildingPhase.SITE
            admitted.buildings.single().rotation shouldBe 0
            verify(exactly = 0) { s.blueprints.townGrid(any()) }
            admitted.workers shouldBe emptyList()
            admitted.construction shouldBe null
            admitted.inventory!!.materials shouldBe mapOf("OAK_LOG" to 96L, "COBBLESTONE" to 96L, "BREAD" to 24L)
            admitted.autonomy!!.plan shouldBe null
            val loads = s.loads.size
            val repeated = s.subject.bootstrap(request)
            s.until { repeated.isDone }
            repeated.join().complete shouldBe true
            repeated.join().created.single().existing shouldBe true
            s.admissions.size shouldBe 1
            s.loads.size shouldBe loads
            s.cities shouldBe listOf(admitted)
            s.registry.activeLeaseCount shouldBe 0
            s.subject.bootstrapSubjects() shouldBe emptyList()
        }
    }

    test("first village permission denial and cancellation never generate or found") {
        for (cancel in listOf(false, true)) villageScenario { s ->
            s.cities.clear()
            s.bootstrapAllowed = false
            val request = CivVillageBootstrap(s.reference.owner, s.world.uid, "nordic", "LabTown", CivPosition(0, 63, 0))
            val result = s.subject.bootstrap(request)
            if (cancel) s.subject.cancel() else s.bootstrapDenied = "not-authorized"
            s.until { result.isDone }
            result.join().complete shouldBe false
            result.join().reason shouldBe if (cancel) "cancelled" else "not-authorized"
            s.loads shouldBe emptyList()
            s.admissions shouldBe emptyList()
            s.cities shouldBe emptyList()
        }
    }

    test("a fifth default village retry prefers supported acacia and preserves the four existing towns") {
        villageScenario { s ->
            every { s.blueprints.availableStyles(any()) } returns
                listOf("medievaldarkoak", "original", "birch", "acacia", "medievaloak", "nordic")
            val existing = s.seedExistingVillages(listOf("nordic", "medievaloak", "birch", "original"))
            val fifth = CivsVillageSiteScoring.id(s.reference.id, "Auto-", 5)
            val result = s.subject.search(s.reference, 5, "Auto-", batch = 2)
            s.until { result.isDone }
            result.join().complete shouldBe true
            result.join().created.take(4).map { it.city } shouldBe existing.map { it.id }
            result.join().created.take(4).map { it.style } shouldBe existing.map { it.style }
            result.join().created.take(4).all { it.existing } shouldBe true
            val receipt = result.join().created.last()
            receipt.city shouldBe fifth
            receipt.name shouldBe "Auto-5"
            receipt.style shouldBe "acacia"
            receipt.existing shouldBe false
            s.fullCities.map { it.id } shouldBe listOf(fifth)
            s.fullCities.single().style shouldBe "acacia"
            s.siteProofs.single().cityId shouldBe fifth
            s.admissions.size shouldBe 1
            val founded = s.admissions.single().city
            founded.id shouldBe fifth
            founded.owner shouldBe s.reference.owner
            founded.worldId shouldBe s.reference.worldId
            founded.style shouldBe "acacia"
            founded.settings shouldBe CivSettlementSettings(chunkLoading = true, immortalResidents = true,
                autoConstructionMaterials = false)
            founded.inventory!!.materials shouldBe mapOf("OAK_LOG" to 96L, "COBBLESTONE" to 96L, "BREAD" to 24L)
            founded.inventory!!.materials.values.sum() shouldBe 216L
            founded.autonomy!!.plan shouldBe null
            s.cities.filter { it.id in existing.map(Settlement::id) } shouldBe existing
            val canonical = s.cities.toList()
            val proofs = s.siteProofs.size
            val surveys = s.surveys
            val replay = s.subject.search(s.reference, 5, "Auto-", batch = 3)
            s.until { replay.isDone }
            replay.join().complete shouldBe true
            replay.join().created.all { it.existing } shouldBe true
            replay.join().created.map { it.style } shouldBe listOf("nordic", "medievaloak", "birch", "original", "acacia")
            s.admissions.size shouldBe 1
            s.siteProofs.size shouldBe proofs
            s.surveys shouldBe surveys
            s.cities shouldBe canonical
            (s.peakRequests <= 8_192) shouldBe true
            (s.peakPending <= 2) shouldBe true
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("founding a proved hall never forecasts future houses routes or perimeter") {
        villageScenario { s ->
            every { CivsSettlementPlans.prepare(any(), any(), any(), any(), any(), any(), any()) } throws
                AssertionError("Future geometry is proved by the next ordinary construction goal")
            every { s.blueprints.fortification(any()) } throws AssertionError("No speculative perimeter at founding")
            val result = s.subject.search(s.reference, 1, "Incremental-", style = "nordic")
            s.until { result.isDone }
            result.join().complete shouldBe true
            s.fullCities.size shouldBe 1
            s.siteProofs.size shouldBe 1
            val admitted = s.admissions.single().city
            admitted.buildings.single().phase shouldBe BuildingPhase.SITE
            admitted.autonomy!!.plan shouldBe null
            admitted.autonomy!!.layoutHalfWidth shouldBe CivsSettlementLayout.frame(admitted).halfWidth
            admitted.workers shouldBe emptyList()
            admitted.construction shouldBe null
            admitted.inventory!!.materials shouldBe mapOf("OAK_LOG" to 96L, "COBBLESTONE" to 96L, "BREAD" to 24L)
            verify(exactly = 0) { CivsSettlementPlans.prepare(any(), any(), any(), any(), any(), any(), any()) }
            s.registry.activeLeaseCount shouldBe 0
        }
    }

    test("an off-centre marker keeps the surveyed chunks and the selected front through height retry and founding") {
        villageScenario { s ->
            s.requireLeasedSurvey = true
            s.hallControlX = 1
            s.fullSurface = { city ->
                val flat = villageSurface(city.center, 127)
                flat.copy(columns = flat.columns.toMutableMap().apply {
                    // Only the westward lead from the door to the court has three dry lanes.
                    for (lane in -3..3) for ((x, z) in listOf(lane to 7, lane to -7, 7 to lane)) {
                        put(civsTerrainKey(city.center.x + x, city.center.z + z), CivTerrainSurfaceColumn(63, false))
                    }
                })
            }
            s.siteProof = { proof ->
                if (s.siteProofs.size == 1) proof.refusedOre() else CompletableFuture.completedFuture(proof.plan())
            }
            val result = s.subject.search(s.reference, 1, "Turn-", style = "nordic")
            s.until { result.isDone }
            result.join().complete shouldBe true
            val surveyed = s.fullCities.single()
            val (base, raised) = s.siteProofs
            base.building.rotation shouldBe 90
            base.building.control shouldBe surveyed.center
            base.building.anchor shouldBe surveyed.center.copy(y = surveyed.center.y - 1, z = surveyed.center.z - 1)
            raised.building shouldBe CivsAutonomousGeometry.atHeight(base.building, base.building.anchor.y + 4)
            val saved = s.admissions.single()
            saved.blueprint.building shouldBe raised.building
            saved.city.buildings.single() shouldBe raised.building.copy(phase = BuildingPhase.SITE)
            saved.city.center shouldBe surveyed.center.copy(y = surveyed.center.y + 4)
            result.join().created.single().center shouldBe saved.city.center
            CivsChunkArea.of(saved.city) shouldBe CivsChunkArea.of(surveyed)
            verify(exactly = 1) { s.blueprints.townGrid(any()) }
            s.registry.activeLeaseCount shouldBe 0
        }
    }

    test("pending ordinals rotate three four five before retrying the first rejected town") {
        villageScenario { s ->
            val existing = s.seedExistingVillages()
            val ids = (1..5).associateWith { CivsVillageSiteScoring.id(s.reference.id, "Auto-", it) }
            s.foundationFailure = CivsRejection("autonomy-terrain", mapOf("block" to "WATER"))
            val result = s.subject.search(s.reference, 5, "Auto-")
            try {
                s.until { s.fullCities.size >= 4 || result.isDone }
                s.fullCities.take(4).map { it.id } shouldBe listOf(ids.getValue(3), ids.getValue(4), ids.getValue(5), ids.getValue(3))
                s.fullCities.take(4).map { it.style } shouldBe listOf("birch", "original", "medievaldarkoak", "birch")
                s.fullCities.take(4).map { it.buildings.single().anchor.let { p -> p.x to p.z } }.distinct().size shouldBe 4
                s.siteProofs shouldBe emptyList()
                s.admissions shouldBe emptyList()
                s.cities shouldBe listOf(s.reference) + existing
                s.subject.status()["requested"] shouldBe 5
                s.subject.status()["candidates"] shouldBe 192
                (s.peakRequests <= 8_192) shouldBe true
                (s.peakPending <= 2) shouldBe true
            } finally {
                s.subject.cancel("pending-ordinal-fixture-cleanup")
                s.until { result.isDone }
            }
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("pending ordinal raised retries remain bound before the next style receives a candidate") {
        villageScenario { s ->
            val existing = s.seedExistingVillages()
            val third = CivsVillageSiteScoring.id(s.reference.id, "Auto-", 3)
            val fourth = CivsVillageSiteScoring.id(s.reference.id, "Auto-", 4)
            val foundations = mutableListOf<Pair<CivBuilding, CivTerraformPlan>>()
            s.foundationTerrain = { building ->
                val p = building.bounds.min
                CivTerraformPlan(CivBox(p, p), listOf(CivPlanBlock(p, "minecraft:air", "minecraft:dirt")),
                    emptyList(), building.anchor.y, 0, 1).also { foundations += building to it }
            }
            s.siteProof = { proof -> if (proof.cityId == third) proof.refusedOre()
                else CompletableFuture.failedFuture(CivsRejection("lands-denied")) }
            val result = s.subject.search(s.reference, 5, "Auto-")
            try {
                s.until { s.siteProofs.size >= 3 || result.isDone }
                val (base, raised, next) = s.siteProofs.take(3)
                s.siteProofs.take(3).map { it.cityId } shouldBe listOf(third, third, fourth)
                raised.building shouldBe CivsAutonomousGeometry.atHeight(base.building, base.building.anchor.y + 4)
                raised.building.id shouldBe base.building.id
                raised.building.schematicId shouldBe base.building.schematicId
                raised.cells.map { it.position } shouldBe base.cells.map {
                    ArcSchematicPoint(it.position.x, it.position.y + 4, it.position.z)
                }
                base.terrain shouldBe foundations[0].second
                raised.terrain shouldBe foundations[1].second
                next.terrain shouldBe foundations[2].second
                s.fullCities.take(2).map { it.id } shouldBe listOf(third, fourth)
                next.building.schematicId.split('/')[2] shouldBe "original"
                next.building.anchor.y shouldBe base.building.anchor.y
                (next.building.anchor.x != base.building.anchor.x || next.building.anchor.z != base.building.anchor.z) shouldBe true
                s.admissions shouldBe emptyList()
                s.cities shouldBe listOf(s.reference) + existing
            } finally {
                s.subject.cancel("pending-raised-fixture-cleanup")
                s.until { result.isDone }
            }
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("pending ordinal four can found before three and canonical replay never grants it again") {
        villageScenario { s ->
            val existing = s.seedExistingVillages()
            val ids = (1..5).associateWith { CivsVillageSiteScoring.id(s.reference.id, "Auto-", it) }
            s.siteProof = { proof -> if (proof.cityId == ids.getValue(4)) CompletableFuture.completedFuture(proof.plan())
                else CompletableFuture.failedFuture(CivsRejection("lands-denied")) }
            val first = s.subject.search(s.reference, 5, "Auto-")
            s.until { first.isDone }
            first.join().complete shouldBe false
            first.join().created.map { it.city } shouldBe listOf(ids.getValue(1), ids.getValue(2), ids.getValue(4))
            first.join().created.map { it.style } shouldBe listOf("nordic", "medievaloak", "original")
            s.admissions.size shouldBe 1
            val admission = s.admissions.single()
            admission.city.id shouldBe ids.getValue(4)
            admission.city.name shouldBe "Auto-4"
            admission.city.style shouldBe "original"
            admission.city.inventory!!.materials shouldBe mapOf("OAK_LOG" to 96L, "COBBLESTONE" to 96L, "BREAD" to 24L)
            admission.city.inventory!!.materials.values.sum() shouldBe 216L
            admission.city.autonomy!!.plan shouldBe null
            s.cities.filter { it.id in existing.map(Settlement::id) } shouldBe existing
            val canonical = s.cities.toList()
            val proofs = s.siteProofs.size
            val replay = s.subject.search(s.reference, 5, "Auto-", batch = 2)
            s.until { replay.isDone }
            replay.join().created.single { it.city == ids.getValue(4) }.existing shouldBe true
            s.siteProofs.drop(proofs).none { it.cityId == ids.getValue(4) } shouldBe true
            s.admissions.size shouldBe 1
            s.cities shouldBe canonical
            (s.peakRequests <= 8_192) shouldBe true
            (s.peakPending <= 2) shouldBe true
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("pending ordinal cancellation fences a held original proof and its late completion") {
        villageScenario { s ->
            val existing = s.seedExistingVillages()
            val third = CivsVillageSiteScoring.id(s.reference.id, "Auto-", 3)
            val fourth = CivsVillageSiteScoring.id(s.reference.id, "Auto-", 4)
            var cancellations = 0
            val held = object : CompletableFuture<CivPlacementPlan>() {
                override fun cancel(mayInterruptIfRunning: Boolean): Boolean { cancellations++; return false }
            }
            s.siteProof = { proof -> if (proof.cityId == fourth) held
                else CompletableFuture.failedFuture(CivsRejection("lands-denied")) }
            val result = s.subject.search(s.reference, 5, "Auto-")
            try {
                s.until { s.siteProofs.size >= 2 || result.isDone }
                s.siteProofs.take(2).map { it.cityId } shouldBe listOf(third, fourth)
                val captured = s.siteProofs[1]
                captured.owner shouldBe s.reference.owner
                captured.worldId shouldBe s.reference.worldId
                captured.building.schematicId.split('/')[2] shouldBe "original"
                result.isDone shouldBe false
                s.admissions shouldBe emptyList()
                val loads = s.loads.size
                val fullProofs = s.fullCities.size
                val tickets = s.added.size
                s.subject.cancel("pending-original-cancel")
                s.until { result.isDone }
                cancellations shouldBe 1
                result.join().reason shouldBe "pending-original-cancel"
                result.join().created.map { it.city } shouldBe existing.map { it.id }
                s.registry.activeLeaseCount shouldBe 0
                held.complete(captured.plan()) shouldBe true
                s.tick(10)
                s.siteProofs.size shouldBe 2
                s.fullCities.size shouldBe fullProofs
                s.loads.size shouldBe loads
                s.added.size shouldBe tickets
                s.admissions shouldBe emptyList()
                s.cities shouldBe listOf(s.reference) + existing
            } finally {
                s.subject.cancel("pending-held-fixture-cleanup")
                held.completeExceptionally(CancellationException("Controlled pending ordinal proof cleanup"))
                s.tick(64)
            }
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("eight finite candidate pages preserve frozen legacy anchors and add a disjoint angular set") {
        val legacy = villageReference(UUID(0, 1)).copy(id = UUID(0, 123), center = CivPosition(-1883, 67, -2760))
        val frozenLegacyPageHashes = listOf(
            "437a57a3fb7646ad65ad054d2856094444de05e7ca477f8d9151438699ea547b",
            "19f8a8ab155dda92e0eb45a5f092cde95c9c3376bbd17afbd235c12c5eccdbbf",
            "7b34dfc24b22e1cdd6c3ea9c356a1037535649db03ac601f9e5f7f23dbbe6f83",
            "81f59ad7a5cd58a63ded954def2c95cd96e0247fb12fd2dde3400e8ec117cff0")
        val references = listOf(legacy,
            legacy.copy(id = UUID(7, 13), center = CivPosition(20_000_000, 81, -20_000_000)),
            legacy.copy(id = UUID(19, 23), center = CivPosition(-20_000_000, 49, 20_000_000)))
        for (reference in references) for (prefix in listOf("Auto-", "Continuation-")) {
            val pages = (0..7).map { page -> CivsVillageSiteScoring.candidates(reference, prefix, page) }
            val pageHashes = pages.map { points ->
                val serialized = points.joinToString(";") { "${it.x},${it.y},${it.z}" }
                MessageDigest.getInstance("SHA-256").digest(serialized.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
            }
            if (reference == legacy && prefix == "Auto-") {
                pageHashes.take(4) shouldBe frozenLegacyPageHashes
                pageHashes.drop(4) shouldBe listOf(
                    "783237e9e05cee10697f6fc1ff34df6fbbb11783d770cafe86a11f9d58b46941",
                    "6ce7e319f4b33407ea37e939e51b093c643af31d47a148e78a28fcdc166fce18",
                    "be0e192cd8d9b289456dfcd854b7d429a918391a49939d9419b6c51387943d5e",
                    "0235f483cf767075a15e8bacaf402ddeca5555005d9ac8bda1b56fbeab0df262")
                pages[4].first() shouldBe CivPosition(-2491, 67, -3224)
            }
            pages.first() shouldBe CivsVillageSiteScoring.candidates(reference, prefix)
            pages.map { it.size } shouldBe List(8) { 192 }
            pages.flatten().distinct().size shouldBe 1_536
            pages.flatten().all { point -> point.y == reference.center.y &&
                (point.x - reference.center.x) % 16 == 0 && (point.z - reference.center.z) % 16 == 0 } shouldBe true
            fun distance(point: CivPosition) = kotlin.math.hypot((point.x - reference.center.x).toDouble(),
                (point.z - reference.center.z).toDouble())
            for (angularGroup in 0..1) {
                val annuli = pages.slice(angularGroup * 4 until angularGroup * 4 + 4)
                    .map { points -> points.minOf(::distance) to points.maxOf(::distance) }
                annuli.zipWithNext().all { (inner, outer) -> inner.second < outer.first } shouldBe true
                val maximumNominalRadii = listOf(3_584.0, 6_656.0, 9_728.0, 12_800.0)
                annuli.map { it.second }.zip(maximumNominalRadii).all { (actual, nominal) ->
                    kotlin.math.abs(actual - nominal) < 16.0
                } shouldBe true
            }
        }
        for (page in listOf(-1, 8, Int.MAX_VALUE)) shouldThrow<IllegalArgumentException> {
            CivsVillageSiteScoring.candidates(legacy, "Auto-", page)
        }
        CivsVillageSiteScoring.id(legacy.id, "Auto-", 1).toString() shouldBe "b4b74cf2-d8e4-35de-b985-e0da0cbaeeaa"
    }

    test("invalid continuation batches are rejected before native loads surveys or founding") {
        villageScenario { s ->
            for (batch in listOf(-1, 32, Int.MIN_VALUE, Int.MAX_VALUE)) {
                val failure = shouldThrow<java.util.concurrent.CompletionException> {
                    s.subject.search(s.reference, 5, "Auto-", batch = batch).join()
                }
                CivsDiagnostics.rejection(failure)?.reason shouldBe "invalid-village-search-arguments"
            }
            s.tick(3)
            s.subject.status()["active"] shouldBe false
            s.loads shouldBe emptyList()
            s.surveys shouldBe 0
            s.admissions shouldBe emptyList()
            s.registry.activeLeaseCount shouldBe 0
        }
    }

    for (batch in listOf(4, 15, 16, 31)) test("continuation batch $batch searches a new bounded outer page instead of replaying the first 192 anchors") {
        villageScenario { s ->
            val original = CivsVillageSiteScoring.candidates(s.reference, "Auto-").mapTo(hashSetOf()) { it.x to it.z }
            val result = s.subject.search(s.reference, 1, "Auto-", batch = batch)
            result.isCompletedExceptionally shouldBe false
            s.until { result.isDone }
            val receipt = result.join()
            receipt.complete shouldBe true
            receipt.batch shouldBe batch
            receipt.created.single().city shouldBe CivsVillageSiteScoring.id(s.reference.id, "Auto-", 1)
            (receipt.examined in 1..192) shouldBe true
            s.coarseCities.isNotEmpty() shouldBe true
            s.coarseCities.all { city -> city.buildings.single().anchor.let { (it.x to it.z) !in original } } shouldBe true
            s.admissions.size shouldBe 1
            (s.peakRequests <= CivsVillageSites.MAXIMUM_CHUNK_REQUESTS) shouldBe true
            (s.peakPending <= 2) shouldBe true
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("a new outer page resumes a canonical first village and replays completed IDs without another founding grant") {
        villageScenario { s ->
            val first = s.subject.search(s.reference, 1, "Auto-")
            s.until { first.isDone }
            first.join().complete shouldBe true
            val saved = s.cities.last()
            val savedReceipt = first.join().created.single()
            val oldAnchors = CivsVillageSiteScoring.candidates(s.reference, "Auto-").mapTo(hashSetOf()) { it.x to it.z }
            val previousCoarse = s.coarseCities.size
            val continued = s.subject.search(s.reference, 2, "Auto-", batch = 4)
            continued.isCompletedExceptionally shouldBe false
            s.until { continued.isDone }
            continued.join().let { result ->
                result.complete shouldBe true
                result.batch shouldBe 4
                result.created.single { it.city == saved.id }.let { existing ->
                    existing.existing shouldBe true
                    existing.name shouldBe savedReceipt.name
                    existing.style shouldBe savedReceipt.style
                    existing.center shouldBe savedReceipt.center
                }
                result.created.map { it.city }.toSet() shouldBe (1..2).mapTo(hashSetOf()) {
                    CivsVillageSiteScoring.id(s.reference.id, "Auto-", it)
                }
            }
            s.cities.single { it.id == saved.id } shouldBe saved
            s.coarseCities.drop(previousCoarse).isNotEmpty() shouldBe true
            s.coarseCities.drop(previousCoarse).all { city ->
                city.buildings.single().anchor.let { (it.x to it.z) !in oldAnchors }
            } shouldBe true
            s.admissions.size shouldBe 2
            s.admissions.count { it.city.id == saved.id } shouldBe 1
            val canonical = s.cities.toList()
            val loads = s.loads.size
            val replay = s.subject.search(s.reference, 2, "Auto-", batch = 15)
            s.until { replay.isDone }
            replay.join().complete shouldBe true
            replay.join().batch shouldBe 15
            replay.join().created.all { it.existing } shouldBe true
            s.cities shouldBe canonical
            s.loads.size shouldBe loads
            s.admissions.size shouldBe 2
            s.registry.activeLeaseCount shouldBe 0
        }
    }

    test("batch two begins at candidate ninety six and continues through the final existing batch within the same budget") {
        villageScenario { s ->
            val flat = s.coarseSurface
            s.coarseSurface = { city, points -> flat(city, points).let { surface ->
                if (s.coarseCities.size > 48) surface else surface.copy(columns = surface.columns.mapValues { (_, column) ->
                    column.copy(natural = false)
                })
            } }
            val candidates = CivsVillageSiteScoring.candidates(s.reference, "Auto-")
            val result = s.subject.search(s.reference, 1, "Auto-", batch = 2)
            s.subject.status()["batch"] shouldBe 2
            s.subject.status()["candidates"] shouldBe 192
            s.until { result.isDone }
            result.join().complete shouldBe true
            result.join().batch shouldBe 2
            result.join().examined shouldBe 96
            s.coarseCities.map { it.buildings.single().anchor } shouldBe candidates.drop(96)
            s.fullCities.size shouldBe 1
            s.admissions.single().city.id shouldBe CivsVillageSiteScoring.id(s.reference.id, "Auto-", 1)
            (s.peakRequests <= CivsVillageSites.MAXIMUM_CHUNK_REQUESTS) shouldBe true
            (s.peakPending <= 2) shouldBe true
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    for (refuseEarly in listOf(false, true)) {
        val outcome = if (refuseEarly) "resumes the same tranche after native refusal" else "founds the best ranked site"
        test("a cold coarse survey $outcome before exhausting the search deadline") {
            villageScenario { s ->
                s.requireLeasedSurvey = true
                val flat = s.coarseSurface
                s.coarseSurface = { city, points ->
                    val surveyed = s.coarseCities.size
                    if (surveyed == 2) s.holdLoads = true
                    val surface = flat(city, points)
                    val edge = surface.columns.keys.first()
                    surface.copy(columns = surface.columns.mapValues { (key, column) ->
                        if (surveyed in 4 until CivsVillageSiteScoring.CANDIDATE_BATCH || surveyed <= 2 && key == edge)
                            column.copy(natural = false) else column
                    })
                }
                s.siteProof = { proof ->
                    if (refuseEarly && s.coarseCities.size == 3) CompletableFuture.failedFuture(CivsRejection("lands-denied"))
                    else CompletableFuture.completedFuture(proof.plan())
                }
                val candidates = CivsVillageSiteScoring.candidates(s.reference, "Auto-")
                val result = s.subject.search(s.reference, 1, "Auto-", allowEarlyNativeProof = true)
                s.until { s.coarseCities.size == 2 && s.subject.status()["pending_loads"] == 2 }
                s.tick(CivsVillageSites.MAXIMUM_TICKS / 3)
                s.holdLoads = false
                s.completeLoads(evictUnticketed = true)

                s.until { s.fullCities.isNotEmpty() }
                s.coarseCities.size shouldBe 3
                s.fullCities.first().buildings.single().anchor.let {
                    (it.x to it.z) shouldBe (candidates[2].x to candidates[2].z)
                }
                s.until { result.isDone }
                val receipt = result.join()
                receipt.complete shouldBe true
                receipt.rejected["lands-denied"] shouldBe if (refuseEarly) 3 else null
                val surveyed = if (refuseEarly) CivsVillageSiteScoring.CANDIDATE_BATCH else 3
                s.coarseCities.map { it.buildings.single().anchor } shouldBe candidates.take(surveyed)
                val admission = s.admissions.single().city
                admission.id shouldBe CivsVillageSiteScoring.id(s.reference.id, "Auto-", 1)
                admission.owner shouldBe s.reference.owner
                (s.peakRequests <= CivsVillageSites.MAXIMUM_CHUNK_REQUESTS) shouldBe true
                s.peakPending shouldBe 2
                s.registry.activeLeaseCount shouldBe 0
                s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
            }
        }
    }

    test("an ordinary cold coarse survey still ranks all forty-eight candidates before full proof") {
        villageScenario { s ->
            val flat = s.coarseSurface
            s.coarseSurface = { city, points ->
                if (s.coarseCities.size == 2) s.holdLoads = true
                flat(city, points)
            }
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { s.coarseCities.size == 2 && s.subject.status()["pending_loads"] == 2 }
            s.tick(CivsVillageSites.MAXIMUM_TICKS / 2)
            s.holdLoads = false
            s.completeLoads(evictUnticketed = true)
            s.until { s.fullCities.isNotEmpty() }
            s.coarseCities.size shouldBe CivsVillageSiteScoring.CANDIDATE_BATCH
            s.until { result.isDone }
            result.join().complete shouldBe true
        }
    }

    test("foundation rejectAt shape retains validated block and coordinates without world identifiers or accepting a town") {
        villageScenario { s ->
            val values = mutableMapOf("block" to "OAK_LOG", "x" to "262", "y" to "69", "z" to "-3593",
                "world" to s.reference.worldId.toString(), "world_name" to "arc_civs_test", "samples" to "123")
            s.foundationFailure = CivsRejection("autonomy-terrain", values)
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { (s.subject.status()["rejected_sites"] as? List<*>)?.filterIsInstance<CivVillageSiteRejection>()
                ?.any { it.phase == "town-hall-foundation" } == true }
            val evidence = (s.subject.status()["rejected_sites"] as List<*>).filterIsInstance<CivVillageSiteRejection>().last()
            evidence.reason shouldBe "autonomy-terrain"
            evidence.details shouldBe mapOf("block" to "OAK_LOG", "x" to "262", "y" to "69", "z" to "-3593")
            values["x"] = "999"
            values["block"] = "AIR"
            evidence.details["x"] shouldBe "262"
            evidence.details["block"] shouldBe "OAK_LOG"
            s.subject.cancel("foundation-details-test")
            s.until { result.isDone }
            result.join().rejectedSites.last() shouldBe evidence
            result.join().created shouldBe emptyList()
            s.admissions shouldBe emptyList()
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("an ownership volume refusal skips layout and founding then admits the next site with the same ordinal") {
        villageScenario { s ->
            val planned = mutableListOf<CivPosition>()
            s.layout = { city -> planned += city.center; villageLayout(city) }
            var rejected: Map<String, String>? = null
            s.siteProof = { proof ->
                if (s.siteProofs.size == 1) {
                    val point = proof.building.bounds.min
                    val details = mapOf("block" to "STONE", "x" to point.x.toString(),
                        "y" to point.y.toString(), "z" to point.z.toString())
                    rejected = details
                    CompletableFuture.failedFuture(CivsRejection("lands-denied", details +
                        mapOf("world" to proof.worldId.toString(), "world_name" to "arc_civs_test")))
                } else CompletableFuture.completedFuture(proof.plan())
            }
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { result.isDone }
            s.siteProofs.size shouldBe 2
            val (refused, accepted) = s.siteProofs
            (refused.building.control != accepted.building.control) shouldBe true
            refused.cityId shouldBe accepted.cityId
            accepted.cityId shouldBe CivsVillageSiteScoring.id(s.reference.id, "Auto-", 1)
            result.join().rejected["lands-denied"] shouldBe 1
            result.join().rejectedSites.single().details shouldBe requireNotNull(rejected)
            result.join().rejectedSites.single().point shouldBe refused.building.control
            planned shouldBe emptyList()
            s.admissions.single().city.center shouldBe accepted.building.control
            result.join().created.single().city shouldBe accepted.cityId
            result.join().complete shouldBe true
            s.cities.size shouldBe 2
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("a held volume proof cannot found and cancellation fences a late successful proof while releasing leases") {
        villageScenario { s ->
            var cancellations = 0
            val held = object : CompletableFuture<CivPlacementPlan>() {
                override fun cancel(mayInterruptIfRunning: Boolean): Boolean { cancellations++; return false }
            }
            val planned = mutableListOf<CivPosition>()
            s.layout = { city -> planned += city.center; villageLayout(city) }
            s.siteProof = { held }
            try {
                val result = s.subject.search(s.reference, 1, "Auto-")
                s.until { s.siteProofs.isNotEmpty() || result.isDone }
                s.siteProofs.size shouldBe 1
                result.isDone shouldBe false
                s.admissions shouldBe emptyList()
                planned shouldBe emptyList()
                (s.registry.activeLeaseCount > 0) shouldBe true
                val loads = s.loads.size
                s.subject.cancel("held-volume-proof-test")
                s.until { result.isDone }
                cancellations shouldBe 1
                result.join().reason shouldBe "held-volume-proof-test"
                result.join().created shouldBe emptyList()
                s.registry.activeLeaseCount shouldBe 0
                s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
                held.complete(s.siteProofs.single().plan()) shouldBe true
                s.tick(10)
                s.loads.size shouldBe loads
                s.admissions shouldBe emptyList()
                planned shouldBe emptyList()
                s.cities shouldBe listOf(s.reference)
                s.registry.activeLeaseCount shouldBe 0
            } finally {
                s.subject.cancel("volume-proof-fixture-cleanup")
                held.completeExceptionally(CancellationException("Controlled proof fixture cleanup"))
                s.tick(64)
            }
        }
    }

    test("volume proof uses the exact foundation blueprint tuple and still enters ordinary founding after success") {
        villageScenario { s ->
            var foundation: CivTerraformPlan? = null
            s.foundationTerrain = { building ->
                val point = building.bounds.min
                CivTerraformPlan(CivBox(point, point), listOf(CivPlanBlock(point, "minecraft:air", "minecraft:dirt")),
                    emptyList(), building.anchor.y, 0, 1).also { foundation = it }
            }
            val held = CompletableFuture<CivPlacementPlan>()
            s.siteProof = { held }
            try {
                val result = s.subject.search(s.reference, 1, "Auto-")
                s.until { s.siteProofs.isNotEmpty() || result.isDone }
                s.siteProofs.size shouldBe 1
                val proof = s.siteProofs.single()
                proof.cityId shouldBe CivsVillageSiteScoring.id(s.reference.id, "Auto-", 1)
                proof.owner shouldBe s.reference.owner
                proof.worldId shouldBe s.reference.worldId
                proof.previous shouldBe null
                proof.terrain shouldBe requireNotNull(foundation)
                s.admissions shouldBe emptyList()
                result.isDone shouldBe false
                val discarded = proof.plan()
                (discarded.id != proof.building.id) shouldBe true
                held.complete(discarded) shouldBe true
                s.until { result.isDone }
                val admitted = s.admissions.single()
                admitted.city.id shouldBe proof.cityId
                admitted.blueprint.worldId shouldBe proof.worldId
                admitted.blueprint.building shouldBe proof.building
                admitted.blueprint.cells shouldBe proof.cells
                admitted.terrain shouldBe proof.terrain
                result.join().created.single().city shouldBe admitted.city.id
                result.join().complete shouldBe true
                s.cities.last() shouldBe admitted.city
                s.registry.activeLeaseCount shouldBe 0
                s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
            } finally {
                s.subject.cancel("volume-proof-fixture-cleanup")
                held.completeExceptionally(CancellationException("Controlled proof fixture cleanup"))
                s.tick(64)
            }
        }
    }

    test("one raised hall retries protected ore with fresh foundation exact geometry and the same founding identity") {
        villageScenario { s ->
            val foundations = mutableListOf<Pair<CivBuilding, CivTerraformPlan>>()
            s.foundationTerrain = { building ->
                val point = building.bounds.min
                CivTerraformPlan(CivBox(point, point), listOf(CivPlanBlock(point, "minecraft:air", "minecraft:dirt")),
                    emptyList(), building.anchor.y, 0, 1).also { foundations += building to it }
            }
            val prepared = mutableListOf<Pair<Settlement, CivTerrainSurface>>()
            every { CivsSettlementPlans.prepare(any(), any(), any(), any(), any(), any(), any()) } answers {
                val city = firstArg<Settlement>()
                prepared += city to arg<CivTerrainSurface>(2)
                villageLayout(city)
            }
            var loadsAtOriginal = 0
            var ticketsAtOriginal = 0
            s.siteProof = { proof ->
                if (s.siteProofs.size == 1) {
                    loadsAtOriginal = s.loads.size
                    ticketsAtOriginal = s.added.size
                    proof.refusedOre()
                } else CompletableFuture.completedFuture(proof.plan())
            }
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { result.isDone }
            s.siteProofs.size shouldBe 2
            val (original, raised) = s.siteProofs
            raised.building shouldBe CivsAutonomousGeometry.atHeight(original.building, original.building.anchor.y + 4)
            raised.cells.map { it.position } shouldBe original.cells.map {
                ArcSchematicPoint(it.position.x, it.position.y + 4, it.position.z)
            }
            raised.cells.map { it.blockData } shouldBe original.cells.map { it.blockData }
            raised.cityId shouldBe original.cityId
            raised.owner shouldBe original.owner
            raised.worldId shouldBe original.worldId
            raised.building.schematicId shouldBe original.building.schematicId
            raised.previous shouldBe null
            foundations.map { it.first } shouldBe listOf(original.building, raised.building)
            original.terrain shouldBe foundations[0].second
            raised.terrain shouldBe foundations[1].second
            (raised.terrain != original.terrain) shouldBe true
            s.fullCities.size shouldBe 1
            s.loads.size shouldBe loadsAtOriginal
            s.added.size shouldBe ticketsAtOriginal
            prepared shouldBe emptyList()
            val admission = s.admissions.single()
            admission.city.id shouldBe CivsVillageSiteScoring.id(s.reference.id, "Auto-", 1)
            admission.city.owner shouldBe s.reference.owner
            admission.city.style shouldBe s.fullCities.single().style
            admission.city.center shouldBe raised.building.control
            admission.blueprint.building shouldBe raised.building
            admission.blueprint.cells shouldBe raised.cells
            admission.terrain shouldBe raised.terrain
            admission.city.inventory!!.materials shouldBe mapOf("OAK_LOG" to 96L, "COBBLESTONE" to 96L, "BREAD" to 24L)
            result.join().complete shouldBe true
            result.join().created.single().city shouldBe original.cityId
            s.cities.size shouldBe 2
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("two refused hall heights stop at plus four and move to the next site without another founding identity") {
        villageScenario { s ->
            val planned = mutableListOf<CivPosition>()
            s.layout = { city -> planned += city.center; villageLayout(city) }
            s.siteProof = { proof ->
                val original = s.siteProofs.first().building.anchor
                if (proof.building.anchor.x == original.x && proof.building.anchor.z == original.z) proof.refusedOre()
                else CompletableFuture.completedFuture(proof.plan())
            }
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { result.isDone }
            s.siteProofs.size shouldBe 3
            val (original, raised, accepted) = s.siteProofs
            raised.building shouldBe CivsAutonomousGeometry.atHeight(original.building, original.building.anchor.y + 4)
            (accepted.building.anchor.x != original.building.anchor.x ||
                accepted.building.anchor.z != original.building.anchor.z) shouldBe true
            s.siteProofs.map { it.cityId }.distinct() shouldBe listOf(original.cityId)
            s.siteProofs.map { it.owner }.distinct() shouldBe listOf(s.reference.owner)
            s.siteProofs.map { it.building.schematicId }.distinct().size shouldBe 1
            (requireNotNull(result.join().rejected["autonomy-terrain"]) >= 1) shouldBe true
            result.join().rejectedSites.any { it.reason == "autonomy-terrain" &&
                it.details["y"] == raised.building.bounds.min.y.toString() } shouldBe true
            planned shouldBe emptyList()
            s.admissions.single().city.center shouldBe accepted.building.control
            result.join().created.single().city shouldBe original.cityId
            result.join().complete shouldBe true
            s.cities.size shouldBe 2
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("cancellation fences a late raised hall proof without another load layout or founding") {
        villageScenario { s ->
            var cancellations = 0
            val held = object : CompletableFuture<CivPlacementPlan>() {
                override fun cancel(mayInterruptIfRunning: Boolean): Boolean { cancellations++; return false }
            }
            val planned = mutableListOf<CivPosition>()
            s.layout = { city -> planned += city.center; villageLayout(city) }
            var loadsAtOriginal = 0
            s.siteProof = { proof ->
                if (s.siteProofs.size == 1) { loadsAtOriginal = s.loads.size; proof.refusedOre() } else held
            }
            try {
                val result = s.subject.search(s.reference, 1, "Auto-")
                s.until { s.siteProofs.size >= 2 || result.isDone }
                s.siteProofs.size shouldBe 2
                val (original, raised) = s.siteProofs
                raised.building shouldBe CivsAutonomousGeometry.atHeight(original.building, original.building.anchor.y + 4)
                s.loads.size shouldBe loadsAtOriginal
                s.admissions shouldBe emptyList()
                planned shouldBe emptyList()
                result.isDone shouldBe false
                s.subject.cancel("raised-volume-proof-test")
                s.until { result.isDone }
                cancellations shouldBe 1
                result.join().reason shouldBe "raised-volume-proof-test"
                result.join().created shouldBe emptyList()
                s.registry.activeLeaseCount shouldBe 0
                s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
                held.complete(raised.plan()) shouldBe true
                s.tick(10)
                s.loads.size shouldBe loadsAtOriginal
                s.siteProofs.size shouldBe 2
                s.admissions shouldBe emptyList()
                planned shouldBe emptyList()
                s.cities shouldBe listOf(s.reference)
                s.registry.activeLeaseCount shouldBe 0
            } finally {
                s.subject.cancel("volume-proof-fixture-cleanup")
                held.completeExceptionally(CancellationException("Controlled proof fixture cleanup"))
                s.tick(64)
            }
        }
    }

    test("a natively proved hall can be founded without provincial or reachable timber") {
        for (withRemoteTrees in listOf(false, true)) villageScenario { s ->
            s.fullSurface = { city ->
                val surface = villageSurface(city.center, 127)
                surface.copy(columns = surface.columns.mapValues { (key, column) ->
                    val timber = withRemoteTrees && (key shr 32).toInt() in city.center.x + 112..city.center.x + 119 &&
                        key.toInt() == city.center.z + 120
                    column.copy(topY = if (timber) 68 else column.groundY)
                })
            }
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { result.isDone }
            result.join().complete shouldBe true
            result.join().created.single().treeColumns shouldBe 0
            s.siteProofs.size shouldBe 1
            val founded = s.admissions.single().city
            founded.autonomy!!.plan shouldBe null
            founded.inventory!!.materials shouldBe mapOf("OAK_LOG" to 96L, "COBBLESTONE" to 96L, "BREAD" to 24L)
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("a bare province still requires native terrain permission before founding") {
        villageScenario { s ->
            s.fullSurface = { city -> villageSurface(city.center, 127).let { surface ->
                surface.copy(columns = surface.columns.mapValues { (_, column) -> column.copy(topY = column.groundY) })
            } }
            s.siteProof = { CompletableFuture.failedFuture(CivsRejection("lands-denied")) }
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { (s.subject.status()["rejected"] as? Map<*, *>)?.containsKey("lands-denied") == true || result.isDone }
            s.siteProofs.size shouldBe 1
            s.admissions shouldBe emptyList()
            s.subject.cancel("bare-native-proof-test")
            s.until { result.isDone }
            result.join().created shouldBe emptyList()
            result.join().rejected["lands-denied"] shouldBe 1
            s.cities shouldBe listOf(s.reference)
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("a later interlaced tier finds five distinct complete towns and replay creates no duplicate grants") {
        villageScenario { s ->
            val flat = s.coarseSurface
            s.coarseSurface = { city, points -> flat(city, points).let { surface ->
                if (s.coarseCities.size > 48) surface else surface.copy(columns = surface.columns.mapValues { (_, column) ->
                    column.copy(natural = false)
                })
            } }
            val result = s.subject.search(s.reference, 5, "Auto-")
            s.until { result.isDone }
            val first = result.join()
            first.complete shouldBe true
            first.created.size shouldBe 5
            first.created.map { it.style }.toSet().size shouldBe 5
            first.created.map { it.city }.toSet() shouldBe (1..5).mapTo(hashSetOf()) {
                CivsVillageSiteScoring.id(s.reference.id, "Auto-", it)
            }
            s.coarseCities.size shouldBe 96
            s.fullCities.size shouldBe 5
            s.admissions.size shouldBe 5
            s.registry.activeLeaseCount shouldBe 0
            (s.peakRequests <= CivsVillageSites.MAXIMUM_CHUNK_REQUESTS) shouldBe true
            (s.peakPending <= 2) shouldBe true
            val canonical = s.cities.toList()
            val loads = s.loads.size
            val tickets = s.added.size
            val replay = s.subject.search(s.reference, 5, "Auto-")
            s.until { replay.isDone }
            replay.join().complete shouldBe true
            replay.join().created.all { it.existing } shouldBe true
            replay.join().created.map { it.city }.toSet() shouldBe first.created.map { it.city }.toSet()
            s.cities shouldBe canonical
            s.loads.size shouldBe loads
            s.added.size shouldBe tickets
            s.admissions.size shouldBe 5
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("exhausted full proofs continue once into the next tier while keeping the final proof inside the request budget") {
        villageScenario { s ->
            var proofs = 0
            s.siteProof = { proof ->
                if (++proofs <= 16) CompletableFuture.failedFuture(CivsRejection("autonomy-no-site"))
                else CompletableFuture.completedFuture(proof.plan())
            }
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { result.isDone }
            result.join().complete shouldBe true
            result.join().created.size shouldBe 1
            result.join().rejected["autonomy-no-site"] shouldBe 16
            proofs shouldBe 17
            s.coarseCities.size shouldBe 82
            s.fullCities.size shouldBe 17
            s.peakRequests shouldBe 8_187 // 82*25 coarse requests + 17*361 complete proof areas.
            s.admissions.size shouldBe 1
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("a partial canonical receipt resumes in another batch without repeating grants or changing its existing town") {
        villageScenario { s ->
            var proofs = 0
            s.siteProof = { proof ->
                proofs++
                if (s.admissions.isNotEmpty()) CompletableFuture.failedFuture(CivsRejection("autonomy-no-site"))
                else CompletableFuture.completedFuture(proof.plan())
            }
            val result = s.subject.search(s.reference, 5, "Auto-")
            s.until { result.isDone }
            result.join().complete shouldBe false
            result.join().batch shouldBe 0
            result.join().reason shouldBe "village-chunk-budget"
            result.join().created.size shouldBe 1
            (requireNotNull(result.join().rejected["autonomy-no-site"]) > 0) shouldBe true
            proofs shouldBe s.fullCities.size
            val saved = s.cities.last()
            val savedReceipt = result.join().created.single()
            saved.id shouldBe CivsVillageSiteScoring.id(s.reference.id, "Auto-", 1)
            CivsVillageSiteScoring.probeFits(s.peakRequests, 25, 4, 361) shouldBe false
            (s.peakRequests <= CivsVillageSites.MAXIMUM_CHUNK_REQUESTS) shouldBe true
            s.registry.activeLeaseCount shouldBe 0
            s.siteProof = { CompletableFuture.completedFuture(it.plan()) }
            val replay = s.subject.search(s.reference, 5, "Auto-", batch = 2)
            s.until { replay.isDone }
            replay.join().complete shouldBe true
            replay.join().batch shouldBe 2
            replay.join().created.first { it.city == saved.id }.existing shouldBe true
            replay.join().created.first { it.city == saved.id }.name shouldBe savedReceipt.name
            replay.join().created.first { it.city == saved.id }.style shouldBe savedReceipt.style
            s.cities.first { it.id == saved.id } shouldBe saved
            s.cities.size shouldBe 6
            s.admissions.size shouldBe 5
            s.cities.drop(1).map { it.id }.toSet().size shouldBe 5
            s.cities.drop(1).map { it.id }.toSet() shouldBe (1..5).mapTo(hashSetOf()) {
                CivsVillageSiteScoring.id(s.reference.id, "Auto-", it)
            }
            val canonical = s.cities.toList()
            val loads = s.loads.size
            val tickets = s.added.size
            val completeReplay = s.subject.search(s.reference, 5, "Auto-", batch = 3)
            s.until { completeReplay.isDone }
            completeReplay.join().complete shouldBe true
            completeReplay.join().batch shouldBe 3
            completeReplay.join().created.all { it.existing } shouldBe true
            s.cities shouldBe canonical
            s.admissions.size shouldBe 5
            s.loads.size shouldBe loads
            s.added.size shouldBe tickets
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("cancelling adaptive continuation fences its late native callbacks and releases the previous tier once") {
        villageScenario { s ->
            val flat = s.coarseSurface
            s.coarseSurface = { city, points ->
                if (s.coarseCities.size == 48) s.holdLoads = true
                flat(city, points).let { surface -> surface.copy(columns = surface.columns.mapValues { (_, column) ->
                    column.copy(natural = false)
                }) }
            }
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { s.coarseCities.size == 48 && s.subject.status()["pending_loads"] == 2 }
            val observations = (s.subject.status()["rejected_sites"] as List<*>).filterIsInstance<CivVillageSiteRejection>()
            observations.size shouldBe 8
            observations.all { it.phase == "coarse-survey" && it.reason == "village-wet-or-obstructed" &&
                it.terrain?.columns == 25 && it.point != null } shouldBe true
            observations.last().point shouldBe s.coarseCities.last().center
            s.subject.cancel("adaptive-cancel")
            s.tick(10)
            s.completeLoads(evictUnticketed = true)
            s.tick(10)
            result.join().reason shouldBe "adaptive-cancel"
            result.join().created shouldBe emptyList()
            result.join().rejectedSites shouldBe observations
            s.admissions shouldBe emptyList()
            s.registry.activeLeaseCount shouldBe 0
            (s.peakPending <= 2) shouldBe true
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    for (change in listOf("removed", "owner", "world", "autonomy", "deletion", "chunk-loading-disabled"))
    test("a committed handoff releases temporary leases and preserves its receipt when the target is $change") {
        villageScenario { s ->
            s.chunksReady = false
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { s.subject.status()["phase"] == "handing-off-chunks" }
            val saved = s.cities.last()
            val receipt = (s.subject.status()["created"] as List<*>).single()
            if (change == "removed") s.cities.remove(saved) else {
                val changed = when (change) {
                    "owner" -> saved.copy(owner = UUID.randomUUID())
                    "world" -> saved.copy(worldId = UUID.randomUUID())
                    "autonomy" -> saved.copy(autonomy = null)
                    "deletion" -> saved.copy(pendingDeletion = CivDeletion(null))
                    else -> saved.copy(settings = saved.settings!!.copy(chunkLoading = false))
                }
                s.cities[s.cities.indexOf(saved)] = changed
            }
            val canonical = s.cities.toList()
            s.until { result.isDone }
            result.join().reason shouldBe "village-handoff-invalidated"
            result.join().complete shouldBe false
            result.join().created.single() shouldBe receipt
            s.cities shouldBe canonical
            s.admissions.size shouldBe 1
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    for (failure in listOf("not-authorized", "chunk-unavailable"))
    test("an observed $failure during committed chunk handoff returns a partial receipt and releases temporary leases") {
        villageScenario { s ->
            s.chunksReady = false
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { s.subject.status()["phase"] == "handing-off-chunks" }
            val saved = s.cities.last()
            val receipt = (s.subject.status()["created"] as List<*>).single()
            s.handoffFailure = failure
            s.until { result.isDone }
            result.join().reason shouldBe failure
            result.join().complete shouldBe false
            result.join().created.single() shouldBe receipt
            s.cities.last() shouldBe saved
            s.admissions.size shouldBe 1
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("a committed town keeps temporary leases beyond the search deadline until permanent chunks are ready") {
        villageScenario { s ->
            s.chunksReady = false
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { s.subject.status()["phase"] == "handing-off-chunks" }
            val saved = s.cities.last()
            val retained = s.registry.activeLeaseCount
            (retained > 0) shouldBe true
            val removed = s.removed.toList()
            s.tick(CivsVillageSites.MAXIMUM_TICKS + 1)
            result.isDone shouldBe false
            s.registry.activeLeaseCount shouldBe retained
            s.removed shouldBe removed
            s.admissions.size shouldBe 1
            s.cities.last() shouldBe saved
            s.chunksReady = true
            s.until { result.isDone }
            result.join().created.single().city shouldBe saved.id
            result.join().complete shouldBe true
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("native load completion owns its ticket before unviewed terrain can unload and keeps it through survey") {
        villageScenario { s ->
            s.holdLoads = true
            s.requireLeasedSurvey = true
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until {
                s.completeLoads(evictUnticketed = true)
                result.isDone
            }
            result.join().complete shouldBe true
            result.join().created.size shouldBe 1
            result.join().rejected["chunks-unloaded"] shouldBe null
            result.join().examined shouldBe CivsVillageSiteScoring.CANDIDATE_BATCH
            s.surveys shouldBe CivsVillageSiteScoring.CANDIDATE_BATCH + 1
            s.admissions.size shouldBe 1
            s.registry.activeLeaseCount shouldBe 0
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    test("a partially completed load cohort cannot admit new work ahead of its late callback") {
        villageScenario { s ->
            s.holdLoads = true
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.tick(30)
            s.loads.size shouldBe 2
            s.completeLoad(0, evictUnticketed = true)
            s.registry.activeLeaseCount shouldBe 1 // The callback owns this before any timer bookkeeping.
            s.tick(1)
            s.loads.size shouldBe 2
            s.subject.status()["pending_loads"] shouldBe 1
            s.completeLoad(1, evictUnticketed = true)
            s.registry.activeLeaseCount shouldBe 2
            s.tick(1)
            s.loads.size shouldBe 3 // One reply plus one new request consumes this pulse's two admissions.
            s.subject.status()["pending_loads"] shouldBe 1
            s.subject.cancel("test-cancel")
            s.tick(3)
            s.completeLoads(evictUnticketed = true)
            result.join().reason shouldBe "test-cancel"
            s.registry.activeLeaseCount shouldBe 0
            s.added.size shouldBe 2
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
        }
    }

    for (stop in listOf("cancel", "close"))
    test("$stop releases a callback-owned lease with an unread reply once and rejects the other stale callback") {
        villageScenario { s ->
            s.holdLoads = true
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.tick(30)
            s.loads.size shouldBe 2
            s.completeLoad(0, evictUnticketed = true)
            s.registry.activeLeaseCount shouldBe 1
            if (stop == "close") s.subject.close() else s.subject.cancel("test-cancel")
            s.tick(3)
            s.completeLoad(1, evictUnticketed = true)
            s.tick(10)
            result.join().reason shouldBe if (stop == "close") "closed" else "test-cancel"
            s.registry.activeLeaseCount shouldBe 0
            s.added.size shouldBe 1
            s.removed shouldBe s.added
            s.admissions shouldBe emptyList()
        }
    }

    test("a callback retention failure releases its successful sibling without admitting a survey") {
        villageScenario { s ->
            s.holdLoads = true
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.tick(30)
            s.completeLoad(0, evictUnticketed = true)
            s.retainFailure = CivsRejection("storage-unavailable")
            s.completeLoad(1, evictUnticketed = true)
            s.registry.activeLeaseCount shouldBe 1
            s.tick(1)
            (s.subject.status()["rejected"] as Map<*, *>)["storage-unavailable"] shouldBe 1
            s.surveys shouldBe 0
            s.subject.cancel("test-cancel")
            s.tick(3)
            result.join().reason shouldBe "test-cancel"
            s.registry.activeLeaseCount shouldBe 0
            s.added.size shouldBe 1
            s.removed shouldBe s.added
            s.admissions shouldBe emptyList()
        }
    }

    test("an injected off-thread completion never acquires a native ticket") {
        villageScenario { s ->
            s.holdLoads = true
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.tick(30)
            val (key, future) = s.loads.first()
            s.world.loadChunk(key.x, key.z)
            CompletableFuture.runAsync { future.complete(mockk<Chunk>()) }.join()
            s.tick(1)
            s.registry.activeLeaseCount shouldBe 0
            s.added shouldBe emptyList()
            s.completeLoad(1, evictUnticketed = true)
            s.tick(1)
            (s.subject.status()["rejected"] as Map<*, *>)["village-search-failed"] shouldBe 1
            s.subject.cancel("test-cancel")
            s.tick(3)
            result.join().reason shouldBe "test-cancel"
            s.registry.activeLeaseCount shouldBe 0
            s.added shouldBe emptyList()
            s.admissions shouldBe emptyList()
        }
    }

    test("explicit preparation has two outstanding loads and cancellation admits no stale lease") {
        villageScenario { s ->
            s.holdLoads = true
            val result = s.subject.search(s.reference, 5, "Auto-", batch = 2)
            s.subject.search(s.reference, 5, "Auto-", batch = 2) shouldBe result
            val otherBatch = shouldThrow<java.util.concurrent.CompletionException> {
                s.subject.search(s.reference, 5, "Auto-", batch = 3).join()
            }
            CivsDiagnostics.rejection(otherBatch)?.reason shouldBe "world-busy"
            s.tick(30)
            s.loads.size shouldBe 2
            s.subject.status()["batch"] shouldBe 2
            s.subject.status()["pending_loads"] shouldBe 2
            (s.subject.status()["styles"] as Map<*, *>).values.toSet().size shouldBe 5
            s.subject.cancel("test-cancel")
            s.tick(3)
            result.join().reason shouldBe "test-cancel"
            result.join().created shouldBe emptyList()
            s.loads.forEach { (key, future) ->
                s.world.loadChunk(key.x, key.z)
                future.complete(mockk<Chunk>())
            }
            s.tick(20)
            s.loads.size shouldBe 2
            s.registry.activeLeaseCount shouldBe 0
            s.admissions shouldBe emptyList()
        }
    }

    test("a failed native hall proof creates no town and returns bounded rejection evidence") {
        villageScenario { s ->
            val values = mutableMapOf("type" to "HOUSE", "frontage_candidates" to "64", "frontage_options" to "0",
                "infill_candidates" to "32", "infill_options" to "0", "route-state-budget" to "8", "draft_samples" to "999")
            s.siteProof = { CompletableFuture.failedFuture(CivsRejection("autonomy-no-site", values)) }
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { result.isDone }
            result.join().complete shouldBe false
            (requireNotNull(result.join().rejected["autonomy-no-site"]) >= CivsVillageSiteScoring.MAXIMUM_SHORTLIST) shouldBe true
            result.join().reason shouldBe "village-chunk-budget"
            (s.peakRequests <= CivsVillageSites.MAXIMUM_CHUNK_REQUESTS) shouldBe true
            result.join().rejectedSites.size shouldBe 8
            result.join().rejectedSites.all { it.phase == "town-hall-capture" && it.reason == "autonomy-no-site" &&
                it.terrain?.columns == 181 * 181 && (it.provinceTreeColumns ?: 0) >= 8 } shouldBe true
            result.join().rejectedSites.last().point shouldBe s.fullCities.last().center
            val observations = result.join().rejectedSites
            observations.all { it.details["type"] == "HOUSE" && it.details["frontage_candidates"] == "64" &&
                it.details["route-state-budget"] == "8" && "draft_samples" !in it.details } shouldBe true
            values["route-state-budget"] = "999"
            observations.all { it.details["route-state-budget"] == "8" } shouldBe true
            result.join().created shouldBe emptyList()
            s.admissions shouldBe emptyList()
            s.cities shouldBe listOf(s.reference)
            s.registry.activeLeaseCount shouldBe 0
            val replay = s.subject.search(s.reference, 1, "Auto-")
            s.subject.cancel("details-replay-test")
            s.until { replay.isDone }
            result.join().rejectedSites shouldBe observations
            observations.all { it.details["route-state-budget"] == "8" } shouldBe true
        }
    }

    for (reason in listOf("storage-unavailable", "autonomy-terrain"))
    test("$reason stops final founding without a height retry and a new search retains the exact requested city identity") {
        villageScenario { s ->
            s.founding = { CompletableFuture.failedFuture(CivsRejection(reason)) }
            val failed = s.subject.search(s.reference, 1, "Auto-")
            s.until { failed.isDone }
            failed.join().reason shouldBe reason
            failed.join().created shouldBe emptyList()
            val first = s.admissions.single().city
            s.siteProofs.size shouldBe 1
            s.registry.activeLeaseCount shouldBe 0
            s.founding = { admission -> s.cities += admission.city; CompletableFuture.completedFuture(admission.city) }
            val retry = s.subject.search(s.reference, 1, "Auto-")
            s.until { retry.isDone }
            retry.join().complete shouldBe true
            retry.join().created.single().city shouldBe first.id
            s.cities.count { it.id == first.id } shouldBe 1
            s.cities.last().inventory!!.materials shouldBe mapOf("OAK_LOG" to 96L, "COBBLESTONE" to 96L, "BREAD" to 24L)
            s.cities.last().settings shouldBe CivSettlementSettings(true, true, false)
        }
    }

    test("cancellation during an entered commit waits for canonical publication and releases its leases once") {
        villageScenario { s ->
            val commit = CompletableFuture<Settlement>()
            s.founding = { commit }
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { s.admissions.isNotEmpty() }
            val admission = s.admissions.single()
            val retained = s.registry.activeLeaseCount
            (retained > 0) shouldBe true
            admission.current() shouldBe true
            s.subject.cancel("operator-cancel")
            s.tick(10)
            admission.current() shouldBe false
            commit.isCancelled shouldBe false
            result.isDone shouldBe false
            s.registry.activeLeaseCount shouldBe retained
            s.cities += admission.city
            commit.complete(admission.city)
            s.until { result.isDone }
            result.join().created.single().city shouldBe admission.city.id
            result.join().reason shouldBe "operator-cancel"
            s.registry.activeLeaseCount shouldBe 0
            // A coarse sample chunk can be acquired again for the final full-area proof.
            // Every native acquisition must be balanced, including those separate lease lifetimes.
            s.removed.groupingBy { it }.eachCount() shouldBe s.added.groupingBy { it }.eachCount()
            val repeated = s.subject.search(s.reference, 1, "Auto-")
            s.until { repeated.isDone }
            repeated.join().created.single().existing shouldBe true
            s.admissions.size shouldBe 1
            s.cities.count { it.id == admission.city.id } shouldBe 1
        }
    }

    test("a colliding existing name is preserved before terrain or a founding grant is requested") {
        villageScenario { s ->
            val other = s.reference.copy(id = UUID.randomUUID(), name = "Auto-1", center = CivPosition(2000, 63, 0))
            s.cities += other
            val result = s.subject.search(s.reference, 1, "Auto-")
            s.until { result.isDone }
            result.join().reason shouldBe "city-name-conflict"
            s.loads shouldBe emptyList()
            s.admissions shouldBe emptyList()
            s.cities.last() shouldBe other
        }
    }
})

class CivsProspectiveVillageSurfaceTest : FunSpec({
    test("coarse founding surveys retained sample chunks with cold terrain between them") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val world = CivsWorksiteWorldFixture("village-coarse").also(paper.server::addWorld)
                val city = villageReference(world.uid).copy(radius = 96)
                val samples = CivsVillageSiteScoring.samples(city.center)
                val sampleChunks = samples.mapTo(linkedSetOf()) { PaperChunkKey(city.worldId, it.x shr 4, it.z shr 4) }
                sampleChunks.size shouldBe 25
                sampleChunks.forEach { world.loadChunk(it.x, it.z) }
                val scheduler = TestTaskScheduler()
                val tasks = LifecycleTaskScope(scheduler)
                val demands = mutableListOf<CivsChunkDemand>()
                CivsWorld(paper.createSimplePlugin("VillageCoarseTest"), tasks, nanoTime = { 0 }) { emptyList() }.use { access ->
                    access.scanChunks = { owner, worldId, keys ->
                        CivsChunkDemand(owner, worldId, keys, 0) { demand ->
                            if (demand.keys.any { !world.isChunkLoaded(it.x, it.z) }) throw CivsRejection("chunk-unavailable")
                            true
                        }.also(demands::add)
                    }
                    val result = access.prospectiveHeightField(city, city.buildings.single(), samples)
                    scheduler.tick()
                    result.isDone shouldBe true
                    val surface = result.join()
                    surface.columns.keys shouldBe samples.mapTo(linkedSetOf()) { civsTerrainKey(it.x, it.z) }
                    surface.columns.values.all { it.loaded && it.natural } shouldBe true
                    demands.single().keys shouldBe sampleChunks
                    demands.single().closed shouldBe true
                    world.isChunkLoaded(1, 1) shouldBe false
                }
                tasks.close()
            }
        }
    }

    test("full founding surveys wait for the complete retained growth area") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val world = CivsWorksiteWorldFixture("village-full").also(paper.server::addWorld)
                val city = villageReference(world.uid).copy(radius = 96)
                CivsVillageSiteScoring.samples(city.center).forEach { world.loadChunk(it.x shr 4, it.z shr 4) }
                val scheduler = TestTaskScheduler()
                val tasks = LifecycleTaskScope(scheduler)
                val demands = mutableListOf<CivsChunkDemand>()
                CivsWorld(paper.createSimplePlugin("VillageFullTest"), tasks, nanoTime = { 0 }) { emptyList() }.use { access ->
                    access.scanChunks = { owner, worldId, keys ->
                        CivsChunkDemand(owner, worldId, keys, 0) { demand ->
                            demand.keys.all { world.isChunkLoaded(it.x, it.z) }
                        }.also(demands::add)
                    }
                    val result = access.prospectiveHeightField(city, city.buildings.single())
                    scheduler.tick(3)
                    result.isDone shouldBe false
                    demands.single().keys shouldBe CivsChunkArea.of(city).keys()
                    demands.single().closed shouldBe false
                    world.isChunkLoaded(1, 1) shouldBe false
                    result.cancel(false) shouldBe true
                    demands.single().closed shouldBe true
                }
                tasks.close()
            }
        }
    }

    test("an unpublished prospective town shares the scan budget and never loads unavailable terrain") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val world = CivsWorksiteWorldFixture("village-prospective").also(paper.server::addWorld)
                world.loadChunk(0, 0)
                val scheduler = TestTaskScheduler()
                val tasks = LifecycleTaskScope(scheduler)
                val cities = mutableListOf<Settlement>()
                CivsWorld(paper.createSimplePlugin("VillageSurfaceTest"), tasks, nanoTime = { 0 }) { cities }.use { access ->
                    val city = villageReference(world.uid)
                    val result = access.prospectiveHeightField(city, city.buildings.single())
                    scheduler.tick()
                    result.isDone shouldBe false
                    scheduler.tick(40)
                    result.join().columns.size shouldBe 255 * 255
                    result.join().at(32, 0)!!.loaded shouldBe false
                    world.isChunkLoaded(2, 0) shouldBe false
                    cities shouldBe emptyList()
                }
                tasks.close()
            }
        }
    }
})

private fun villageSurface(center: CivPosition, radius: Int) = CivTerrainSurface(-64, 320, buildMap {
    for (x in -radius..radius) for (z in -radius..radius) put(civsTerrainKey(center.x + x, center.z + z),
        CivTerrainSurfaceColumn(63, true, topY = if ((x + z) % 11 == 0) 67 else 63))
})

private fun villageReference(world: UUID): Settlement {
    val hall = villageBlueprint("civs/v2/caledonia/town_hall/fixture/level1", UUID.randomUUID(), world,
        CivPosition(0, 63, 0), BuildingType.TOWN_HALL).building
    return CivsAutonomy.found(UUID.randomUUID(), UUID.randomUUID(), "Auto2", world, hall.control!!,
        128, "caledonia", hall, 1_000)
}

private fun villageBlueprint(source: String, id: UUID, world: UUID, anchor: CivPosition,
    type: BuildingType, rotation: Int = 0, controlX: Int = 0): CivBlueprint {
    val bounds = CivBox(anchor.copy(x = anchor.x - 1, z = anchor.z - 1),
        anchor.copy(x = anchor.x + 1, y = anchor.y + 2, z = anchor.z + 1))
    fun point(x: Int, z: Int) = CivsBlueprintGeometry.rotate(ArcSchematicPoint(x, 1, z), rotation / 90).let {
        CivPosition(anchor.x + it.x, anchor.y + it.y, anchor.z + it.z)
    }
    val control = point(controlX, 0)
    val building = CivBuilding(id, type, 1, anchor, rotation, source, bounds,
        point(0, 2), BuildingPhase.CONSTRUCTING, control)
    val cells = buildList {
        for (x in bounds.min.x..bounds.max.x) for (y in bounds.min.y..bounds.max.y) for (z in bounds.min.z..bounds.max.z) {
            val data = if (CivPosition(x, y, z) == control) "minecraft:structure_void" else "minecraft:air"
            add(ArcSchematicBlock(ArcSchematicPoint(x, y, z), data, data == "minecraft:air", false))
        }
    }
    val snapshot = mockk<ArcSchematicSnapshot>()
    every { snapshot.fileSha256 } returns "a".repeat(64)
    return CivBlueprint(building, world, snapshot, cells, cells, byteArrayOf(1))
}

private fun villageLayout(city: Settlement): CivSettlementPlan {
    var next = 0
    val plots = CivsAutonomy.completeProfile.map { type ->
        val hall = city.buildings.single()
        val building = if (type == BuildingType.TOWN_HALL) hall else {
            val anchor = city.center.copy(x = city.center.x - 60 + next % 10 * 12,
                y = 63, z = city.center.z - 48 + next / 10 * 12)
            next++
            villageBlueprint("civs/v2/${city.style}/${type.name.lowercase()}/fixture/level1", UUID.randomUUID(),
                city.worldId, anchor, type).building.copy(phase = BuildingPhase.SITE).let {
                    // The detached fixture retains a real authored forester work zone for usable timber admission.
                    if (type == BuildingType.FORESTER) it.copy(schematicId = "civs/minecolonies/nordic/fundamentals/lumberjack1") else it
                }
        }
        CivSettlementPlot(building, building.bounds)
    }
    return CivSettlementPlan(1, 0, 72, plots, emptyMap(), emptyList(),
        listOf(CivBox(city.center.copy(x = city.center.x + 72), city.center.copy(x = city.center.x + 72))), listOf(1))
}

private data class VillageSiteProof(val cityId: UUID, val owner: UUID, val worldId: UUID,
    val building: CivBuilding, val cells: List<ArcSchematicBlock>, val terrain: CivTerraformPlan?, val previous: CivBuilding?) {
    fun plan() = CivPlacementPlan(UUID.randomUUID(), cityId, worldId, building,
        listOf(CivPlanBlock(building.bounds.min, "minecraft:air", "minecraft:stone")), terrain = terrain)
    fun refusedOre(): CompletableFuture<CivPlacementPlan> = CompletableFuture.failedFuture(CivsRejection("autonomy-terrain",
        mapOf("block" to "COPPER_ORE", "x" to building.bounds.min.x.toString(),
            "y" to building.bounds.min.y.toString(), "z" to building.bounds.min.z.toString())))
}

private class VillageScenario(paper: MockBukkitTestRuntime) : AutoCloseable {
    private val loaded = hashSetOf<Pair<Int, Int>>()
    private val server = mockk<Server>()
    val plugin = mockk<Plugin>()
    val world = mockk<World>()
    private val worldId = UUID.randomUUID()
    init {
        every { plugin.server } returns server
        every { plugin.logger } returns Logger.getLogger("VillageSearchTest")
        every { server.getWorld(worldId) } returns world
        every { world.uid } returns worldId
        every { world.name } returns "arc_civs_test"
        every { world.minHeight } returns -64
        every { world.maxHeight } returns 320
        every { world.isChunkLoaded(any(), any()) } answers { firstArg<Int>() to arg<Int>(1) in loaded }
        every { world.loadChunk(any<Int>(), any<Int>()) } answers { loaded += firstArg<Int>() to arg<Int>(1); Unit }
        // The surrounding Paper fixture supplies the owning-thread contract; no chunk geometry is needed by this loader test.
        paper.server.isPrimaryThread shouldBe true
    }
    val reference = villageReference(world.uid)
    val cities = mutableListOf(reference)
    val scheduler = TestTaskScheduler()
    val tasks = LifecycleTaskScope(scheduler)
    val blueprints = mockk<CivsBlueprints>()
    val access = mockk<CivsWorld>()
    val admissions = mutableListOf<CivVillageSiteAdmission>()
    val loads = mutableListOf<Pair<PaperChunkKey, CompletableFuture<Chunk?>>>()
    val added = mutableListOf<PaperChunkKey>()
    val removed = mutableListOf<PaperChunkKey>()
    private val nativeTickets = hashSetOf<PaperChunkKey>()
    // Admission reads only a non-null completion; the separate world/key own readiness and tickets.
    private val immediateChunk by lazy { mockk<Chunk>() }
    var holdLoads = false
    var requireLeasedSurvey = false
    var hallControlX = 0
    var chunksReady = true
    var bootstrapAllowed = true
    var bootstrapDenied: String? = null
    var handoffFailure: String? = null
    var surveys = 0
    var retainFailure: Throwable? = null
    var foundationFailure: Throwable? = null
    var foundationTerrain: (CivBuilding) -> CivTerraformPlan? = { null }
    val siteProofs = mutableListOf<VillageSiteProof>()
    var siteProof: (VillageSiteProof) -> CompletableFuture<CivPlacementPlan> = { CompletableFuture.completedFuture(it.plan()) }
    val coarseCities = mutableListOf<Settlement>()
    val fullCities = mutableListOf<Settlement>()
    var peakRequests = 0
    var peakPending = 0
    var coarseSurface: (Settlement, List<CivPosition>) -> CivTerrainSurface = { _, samples -> CivTerrainSurface(-64, 320,
        samples.associate { civsTerrainKey(it.x, it.z) to CivTerrainSurfaceColumn(63, true) }) }
    var fullSurface: (Settlement) -> CivTerrainSurface = { villageSurface(it.center, 127) }
    var layout: (Settlement) -> CivSettlementPlan = ::villageLayout
    var founding: (CivVillageSiteAdmission) -> CompletableFuture<Settlement> = { admission ->
        cities += admission.city
        CompletableFuture.completedFuture(admission.city)
    }
    val registry = PaperChunkTicketRegistry(object : PaperChunkTicketBackend {
        override fun add(key: PaperChunkKey): PaperChunkTicketAddResult {
            added += key
            nativeTickets += key
            return PaperChunkTicketAddResult.ADDED
        }
        override fun remove(key: PaperChunkKey): Boolean { removed += key; return nativeTickets.remove(key) }
    })
    val settings = CivsSettings(Path.of("/tmp/village-test"), setOf(world.name), 128, 500, 50_000, 4,
        120, 64, 96, 6144)
    val subject: CivsVillageSites

    init {
        val styles = listOf("nordic", "medievaloak", "birch", "original", "medievaldarkoak")
        every { blueprints.availableStyles(any()) } returns styles
        every { blueprints.autonomousSource(any(), any()) } answers {
            if (arg<BuildingType>(1) == BuildingType.PLAN_BOARD) null
            else "civs/v2/${firstArg<String>()}/${arg<BuildingType>(1).name.lowercase()}/fixture/level1"
        }
        every { blueprints.maximumLevel(any()) } returns 1
        every { blueprints.townGrid(any()) } returns villageGrid
        every { blueprints.prepareEntry(any(), any(), any(), any(), any(), any()) } answers {
            val source = firstArg<String>()
            val type = BuildingType.valueOf(source.split('/')[3].uppercase())
            CompletableFuture.completedFuture(villageBlueprint(source, arg(1), arg(2), arg(3),
                type, arg(5), if (type == BuildingType.TOWN_HALL) hallControlX else 0))
        }
        every { blueprints.prepare(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            CompletableFuture.completedFuture(villageBlueprint(CivsPlanBoardBlueprint.SCHEMATIC_ID,
                arg(3), arg(4), arg(5), arg(1)))
        }
        every { blueprints.fortification(any()) } returns CompletableFuture.completedFuture(null)
        every { blueprints.choices(any(), any()) } returns emptyList()
        every { blueprints.autonomousAlternatives(any(), any()) } returns emptyList()
        every { access.prospectiveHeightField(any(), any(), any()) } answers {
            val city = firstArg<Settlement>()
            val samples = arg<List<CivPosition>?>(2)
            surveys++
            if (requireLeasedSurvey) {
                val keys = samples?.mapTo(hashSetOf()) { PaperChunkKey(city.worldId, it.x shr 4, it.z shr 4) }
                    ?: CivsChunkArea.of(city).keys()
                keys.all { it in nativeTickets && world.isChunkLoaded(it.x, it.z) } shouldBe true
            }
            val surface = if (samples == null) { fullCities += city; fullSurface(city) }
                else { coarseCities += city; coarseSurface(city, samples) }
            CompletableFuture.completedFuture(surface)
        }
        every { access.captureManualFoundation(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            foundationFailure?.let { CompletableFuture.failedFuture<CivTerraformPlan?>(it) }
                ?: CompletableFuture.completedFuture(foundationTerrain(arg(3)))
        }
        every { access.captureAutonomousSite(any(), any(), any(), any(), any(), any(), any()) } answers {
            val proof = VillageSiteProof(firstArg(), arg(1), arg(2), arg(3), arg(4), arg(5), arg(6))
            siteProofs += proof
            siteProof(proof)
        }
        every { CivsSettlementPlans.prepare(any(), any(), any(), any(), any(), any(), any()) } answers {
            layout(firstArg())
        }
        subject = CivsVillageSites(plugin, tasks, settings, blueprints, access, Executor(Runnable::run), { cities },
            { true }, { worldId, center ->
                if (cities.any { it.worldId == worldId && CivsService.areasOverlap(center, 192, it.center,
                        it.radius + (3 - it.level()) * 32) }) throw CivsRejection("city-overlap")
            }, { key ->
                check(org.bukkit.Bukkit.isPrimaryThread())
                check(world.isChunkLoaded(key.x, key.z))
                retainFailure?.let { throw it }
                (registry.acquire(key) as PaperChunkTicketAcquireResult.Acquired).lease
            }, { admission ->
                admissions += admission
                founding(admission)
            }, load = { target, x, z ->
                val future = CompletableFuture<Chunk?>()
                loads += PaperChunkKey(target.uid, x, z) to future
                if (!holdLoads) {
                    target.loadChunk(x, z)
                    future.complete(immediateChunk)
                }
                future
            }, nanoTime = { 0 }, clock = { 1_000 }, bootstrapAllowed = { _, _ -> bootstrapAllowed },
            bootstrapFailure = { _, _ -> bootstrapDenied }, chunksReady = {
                handoffFailure?.let { throw CivsRejection(it) }
                chunksReady
            })
    }

    fun completeLoad(index: Int, evictUnticketed: Boolean) {
        val (key, future) = loads[index]
        world.loadChunk(key.x, key.z)
        future.complete(mockk<Chunk>()) shouldBe true
        // Paper may discard unviewed terrain as soon as its callback returns; a future value is not a ticket.
        if (evictUnticketed && key !in nativeTickets) loaded -= key.x to key.z
    }
    fun completeLoads(evictUnticketed: Boolean) {
        loads.indices.filter { !loads[it].second.isDone }.forEach { completeLoad(it, evictUnticketed) }
    }
    fun tick(count: Int) { repeat(count) {
        scheduler.tick()
        val status = subject.status()
        peakRequests = maxOf(peakRequests, status["chunk_requests"] as? Int ?: 0)
        peakPending = maxOf(peakPending, status["pending_loads"] as? Int ?: 0)
    } }
    fun until(done: () -> Boolean) {
        repeat(12_000) { if (done()) return; tick(1) }
        error("Village search did not finish: ${subject.status()}")
    }
    override fun close() { subject.close(); registry.close(); tasks.close() }
}

private fun villageScenario(action: (VillageScenario) -> Unit) = failOnUnsupportedMockBukkitOperation {
    mockkObject(CivsSettlementPlans)
    try { MockBukkitTestRuntime.open().use { paper -> VillageScenario(paper).use(action) } }
    finally {
        try { unmockkObject(CivsSettlementPlans) }
        finally { clearAllMocks(currentThreadOnly = true) }
    }
}

/** Existing canonical receipts are far from every candidate; they never enter the new founding callback. */
private fun VillageScenario.seedExistingVillages(styles: List<String> = listOf("nordic", "medievaloak")): List<Settlement> = styles.mapIndexed { index, style ->
    val ordinal = index + 1
    val id = CivsVillageSiteScoring.id(reference.id, "Auto-", ordinal)
    val hallId = UUID.nameUUIDFromBytes("arccivs-village-hall/$id".toByteArray(Charsets.UTF_8))
    val hall = villageBlueprint("civs/v2/$style/town_hall/fixture/level1", hallId, reference.worldId,
        CivPosition(20_000 + ordinal * 1_024, 63, 20_000), BuildingType.TOWN_HALL).building
    val saved = CivsAutonomy.found(id, reference.owner, "Auto-$ordinal", reference.worldId, requireNotNull(hall.control),
        128, style, hall, 1_000)
    saved.copy(autonomy = requireNotNull(saved.autonomy).copy(plan = villageLayout(saved))).also(cities::add)
}
