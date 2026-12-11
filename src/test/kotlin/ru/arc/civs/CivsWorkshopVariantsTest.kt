package ru.arc.civs

import com.google.gson.Gson
import com.google.gson.JsonObject
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.verify
import ru.arc.paper.api.ArcSchematicContentPolicy
import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.api.ArcSchematicTransform
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

class CivsWorkshopVariantsTest : FunSpec({
    test("only reviewed manual workshops are offered and retained aliases keep the original decoration and revision") {
        for (variant in CivWorkshopVariant.entries) {
            val row = workshopRow(variant)
            val source = row["schematicId"].asString
            val normal = catalogFamily("antique", variant.type, "ordinary/workshop")
            val original = normal.first()["schematicId"].asString
            val catalog = parseCatalog(normal + row)
            val choice = catalog.choices(variant.type, "antique").last()
            choice.workshop shouldBe variant
            choice.maxLevel shouldBe 1
            catalog.sourceCount shouldBe 4
            catalog.choices(variant.type).map { it.id } shouldBe listOf(original, choice.id)
            catalog.default("antique", variant.type, 1)?.id shouldBe original
            catalog.autonomous("antique", variant.type)?.id shouldBe original
            catalog.autonomousAlternatives("antique", variant.type) shouldBe emptyList()
            catalog.choices(BuildingType.DECORATION).single().id shouldBe source
            catalog.entry(source)?.type shouldBe BuildingType.DECORATION
            catalog.worksiteLayouts.getValue(source)["type"].asString shouldBe "DECORATION"
            val alias = requireNotNull(catalog.entry(choice.id))
            alias.libraryId shouldBe source
            alias.hash shouldBe row["sha256"].asString
            alias.sourceId shouldBe row["sourceId"].asString
            val site = catalog.worksiteLayouts.getValue(choice.id)
            site["type"].asString shouldBe variant.type.name
            site["schematicId"].asString shouldBe alias.id
            site.getAsJsonObject("upgradeSchematics")["1"].asString shouldBe alias.id
            catalog.upgrade(alias.id, 2) shouldBe null
            val replacement = parseCatalog(listOf(workshopRow(variant, "f".repeat(20))), retained = listOf(row))
            replacement.entry(alias.id) shouldBe alias
            replacement.upgrade(source, 1)?.type shouldBe BuildingType.DECORATION
            replacement.choices(variant.type) shouldBe emptyList()
            replacement.styles(variant.type) shouldBe emptyList()
        }
    }

    test("previews use verified source bytes, preserve passive captures and admit only unlocked new-site recipes") {
        val catalog = parseCatalog(CivWorkshopVariant.entries.map { workshopRow(it) })
        val anchor = CivPosition(20, 64, 10)
        val town = Settlement(UUID(0, 1), UUID(0, 2), "Test", UUID(0, 3), anchor, 48, "antique", Stock(), emptyList(), emptyList())
        val marker = ArcSchematicPoint(1, 1, -1)
        val cells = buildMap {
            for (x in -3..3) for (z in -9..-1) for (y in listOf(0, 4)) put(ArcSchematicPoint(x, y, z), "minecraft:stone")
            put(ArcSchematicPoint(-1, 1, -6), "minecraft:crafting_table")
            put(marker, "minecraft:structure_void")
        }
        fun snapshot(data: Map<ArcSchematicPoint, String>) = BlueprintCellsSnapshot(ArcSchematicPoint(-3, -1, -9),
            ArcSchematicPoint(3, 6, -1), ArcSchematicPoint(0, 0, 0), data, "3".repeat(64))
        val original = snapshot(cells)
        val policy = ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES
        MockBukkitTestRuntime.open().use {
            mockkObject(CivBlueprintCatalog.Companion) {
                every { CivBlueprintCatalog.load(any()) } returns catalog
                val libraries = BlueprintLibraries()
                every { libraries.source.transform(original, ArcSchematicTransform(0, false)) } returns CompletableFuture.completedFuture(original)
                libraries.subject.use { blueprints ->
                    for (variant in CivWorkshopVariant.entries) {
                        val choice = blueprints.choices(variant.type, "antique").single()
                        val sourceId = requireNotNull(catalog.entry(choice.id)).libraryId
                        catalog.styles(variant.type) shouldBe listOf("antique")
                        catalog.default("antique", variant.type, 1) shouldBe null
                        catalog.autonomous("antique", variant.type) shouldBe null
                        every { libraries.source.loadVerified(sourceId, original.fileSha256, policy) } returns CompletableFuture.completedFuture(original)
                        every { libraries.source.captureSource(sourceId, original.fileSha256) } returns CompletableFuture.completedFuture(byteArrayOf(42))
                        fun prepare(id: String) = blueprints.prepareEntry(id, UUID.randomUUID(), town.worldId, anchor, 2).join()
                        val active = prepare(choice.id)
                        val building = active.building
                        building.schematicId shouldBe choice.id
                        building.type shouldBe variant.type
                        building.control shouldBe CivPosition(21, 65, 9)
                        blueprints.maximumLevel(building) shouldBe 1
                        blueprints.controlPosition(building).join() shouldBe building.control
                        blueprints.workstations(building).join().isNotEmpty() shouldBe true
                        blueprints.interiorControls(building).join().isNotEmpty() shouldBe true
                        CivsRules.slots(building.copy(phase = BuildingPhase.ACTIVE)) shouldBe 1
                        building.placementProduction(town) shouldBe variant.output.takeIf { variant.research == null }
                        val researched = town.copy(research = CivResearchState(CivResearchId.entries.toSet()))
                        building.placementProduction(researched) shouldBe variant.output
                        for (saved in listOf(null, CivsProduction.options(variant.type).first())) {
                            building.placementProduction(researched.copy(buildings = listOf(building.copy(production = saved)))) shouldBe saved
                        }
                        val passive = prepare(sourceId)
                        passive.building.type shouldBe BuildingType.DECORATION
                        passive.building.control shouldBe null
                        passive.building.production shouldBe null
                        passive.cells.none { it.blockData == "minecraft:structure_void" } shouldBe true
                        for (preview in listOf(active, passive)) {
                            preview.sourceBytes.toList() shouldBe listOf(42.toByte())
                            val blocks = preview.cells.filterNot { it.blockData == "minecraft:structure_void" }.map {
                                CivPlanBlock(CivPosition(it.position.x, it.position.y, it.position.z), "minecraft:air", it.blockData)
                            }
                            CivsBlueprints.verifyCapturedPlan(CivPlacementPlan(UUID.randomUUID(), town.id, town.worldId,
                                preview.building, blocks, original.fileSha256), original)
                        }
                        verify(exactly = 0) { libraries.source.loadVerified(choice.id, any(), any()) }
                        verify(exactly = 0) { libraries.source.captureSource(choice.id, any()) }
                        val drift = snapshot(cells - marker + (marker.copy(x = 2) to "minecraft:structure_void"))
                        every { libraries.source.loadVerified(sourceId, original.fileSha256, policy) } returns CompletableFuture.completedFuture(drift)
                        val failure = shouldThrow<CompletionException> { prepare(choice.id) }
                        CivsDiagnostics.rejection(failure)?.reason shouldBe "control-location-changed"
                    }
                    verify(exactly = 0) { libraries.source.load(any(), any()) }
                }
            }
        }
    }
})

internal fun workshopRow(variant: CivWorkshopVariant, revision: String = when (variant) {
    CivWorkshopVariant.GLASSBLOWER -> "407cb8c5fd185b98b0fb"
    CivWorkshopVariant.MECHANIC -> "147609e77b37ced72599"
    CivWorkshopVariant.STONESMELTERY -> "20f100b137d137dce7a9"
}): JsonObject {
    val family = "craftsmanship/test/${variant.name.lowercase()}1"
    return catalogFamily("antique", BuildingType.DECORATION, family, 1, revision).single().also { row ->
        val id = row["schematicId"].asString
        row.addProperty("sourceId", "source/antique/$family")
        row.add("worksite", Gson().toJsonTree(mapOf("schematicId" to id, "schematicSha256" to row["sha256"].asString,
            "family" to family, "type" to "DECORATION", "level" to 1, "maxSupportedLevel" to 1,
            "schematicBounds" to mapOf("min" to listOf(-3, -1, -9), "max" to listOf(3, 6, -1)),
            "entrance" to listOf(0, 1, 0), "upgradeSchematics" to mapOf("1" to id))))
    }
}
