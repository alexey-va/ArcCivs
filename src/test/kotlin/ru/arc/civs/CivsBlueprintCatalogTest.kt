package ru.arc.civs

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CivsBlueprintCatalogTest : FunSpec({
    test("the inventory records rejections but exposes only complete accepted families") {
        val accepted = catalogFamily("acacia", BuildingType.HOUSE, "fundamentals/citizen")
        val rejected = accepted.first().deepCopy().also { it.addProperty("sourceId", "rejected/source"); it.addProperty("verdict", "REJECTED")
            it.add("reasons", Gson().toJsonTree(listOf("unsafe-source"))) }
        val catalog = parseCatalog(accepted + rejected)
        catalog.sourceCount shouldBe 4
        catalog.rejectedCount shouldBe 1
        catalog.choices(BuildingType.HOUSE).single().size shouldBe listOf(7, 8, 9)
        shouldThrowAny { parseCatalog(accepted.dropLast(1)) }
        shouldThrowAny { parseCatalog(accepted + accepted.first()) }
    }
    test("new automatic sites mix styles when the preferred style lacks a capable family") {
        val local = catalogFamily("shire", BuildingType.HOUSE, "fundamentals/small", maximum = 1)
        val fallback = catalogFamily("caledonia", BuildingType.HOUSE, "fundamentals/citizen")
        val catalog = parseCatalog(local + fallback)
        catalog.default("shire", BuildingType.HOUSE, 1)?.style shouldBe "shire"
        catalog.autonomous("shire", BuildingType.HOUSE)?.style shouldBe "caledonia"
        catalog.autonomous("sandstone", BuildingType.HOUSE)?.id shouldBe fallback.first()["schematicId"].asString
        catalog.choices(BuildingType.HOUSE, "shire").single().maxLevel shouldBe 1
    }
    test("automatic selection keeps style, level and family precedence and compact alternative order") {
        val localLow = catalogFamily("shire", BuildingType.HOUSE, "fundamentals/alpha", maximum = 2)
        val localHigh = catalogFamily("shire", BuildingType.HOUSE, "fundamentals/zeta")
        val foreign = catalogFamily("acacia", BuildingType.HOUSE, "fundamentals/citizen")
        val compact = catalogFamily("tiny", BuildingType.HOUSE, "fundamentals/citizen").onEach {
            it.add("size", Gson().toJsonTree(listOf(6, 8, 9)))
        }
        val catalog = parseCatalog(compact + localLow + foreign + localHigh)
        catalog.autonomous("shire", BuildingType.HOUSE)?.id shouldBe localHigh.first()["schematicId"].asString
        catalog.autonomous("missing", BuildingType.HOUSE)?.id shouldBe foreign.first()["schematicId"].asString
        catalog.autonomousAlternatives("shire", BuildingType.HOUSE).map { it.id } shouldBe
            listOf(localLow, compact, foreign).map { it.first()["schematicId"].asString }
        catalog.autonomous("tiny", BuildingType.HOUSE)?.id shouldBe compact.first()["schematicId"].asString
        catalog.autonomous("shire", BuildingType.HOUSE)?.id shouldBe localHigh.first()["schematicId"].asString
    }
    test("a replacement catalog rebuilds automatic choices while accepted revisions and the old instance stay pinned") {
        val oldLocal = catalogFamily("shire", BuildingType.HOUSE, "fundamentals/citizen", maximum = 1)
        val fallback = catalogFamily("caledonia", BuildingType.HOUSE, "fundamentals/citizen")
        val before = parseCatalog(oldLocal + fallback)
        val newLocal = catalogFamily("shire", BuildingType.HOUSE, "fundamentals/citizen", revision = "b".repeat(20))
        val after = parseCatalog(newLocal + fallback, retained = oldLocal)
        before.autonomous("shire", BuildingType.HOUSE)?.id shouldBe fallback.first()["schematicId"].asString
        after.autonomous("shire", BuildingType.HOUSE)?.id shouldBe newLocal.first()["schematicId"].asString
        after.autonomousAlternatives("shire", BuildingType.HOUSE).map { it.id } shouldBe
            listOf(fallback.first()["schematicId"].asString)
        after.upgrade(oldLocal.first()["schematicId"].asString, 1)?.id shouldBe oldLocal.first()["schematicId"].asString
        before.autonomous("shire", BuildingType.HOUSE)?.id shouldBe fallback.first()["schematicId"].asString
    }
    test("accepted upgrade keeps its exact family and revision even when a new default sorts first") {
        val old = catalogFamily("acacia", BuildingType.HOUSE, "fundamentals/citizen", revision = "b".repeat(20))
        val current = catalogFamily("acacia", BuildingType.HOUSE, "fundamentals/alternative", revision = "c".repeat(20))
        val catalog = parseCatalog(current, retained = old)
        catalog.choices(BuildingType.HOUSE).single().id shouldBe current.first()["schematicId"].asString
        catalog.upgrade(old.first()["schematicId"].asString, 3)?.id shouldBe old.last()["schematicId"].asString
        catalog.upgrade(old.first()["schematicId"].asString, 4) shouldBe null
    }
    test("automatic alternatives prefer compact capable families and never reuse a retained revision") {
        val preferred = catalogFamily("caledonia", BuildingType.CRUSHER, "masonry/crusher")
        val compact = catalogFamily("compact", BuildingType.CRUSHER, "masonry/crusher").onEach {
            it.add("size", Gson().toJsonTree(listOf(6, 8, 9)))
        }
        val incapable = catalogFamily("tiny", BuildingType.CRUSHER, "masonry/crusher", maximum = 1)
        val retained = catalogFamily("old", BuildingType.CRUSHER, "masonry/crusher", revision = "b".repeat(20))
        val catalog = parseCatalog(preferred + compact + incapable, retained)
        catalog.autonomous("caledonia", BuildingType.CRUSHER)?.id shouldBe preferred.first()["schematicId"].asString
        catalog.autonomousAlternatives("caledonia", BuildingType.CRUSHER).map { it.id } shouldBe
            listOf(compact.first()["schematicId"].asString)
        catalog.upgrade(preferred.first()["schematicId"].asString, 3)?.id shouldBe preferred.last()["schematicId"].asString
    }
    test("automatic warehouses skip reviewed rack annexes without hiding manual or accepted entries") {
        fun warehouse(style: String, family: String, size: List<Int>) =
            catalogFamily(style, BuildingType.WAREHOUSE, family).onEach {
                it.add("size", Gson().toJsonTree(size))
                it.add("origin", Gson().toJsonTree(listOf(3, 1, size[2])))
                it.add("control", Gson().toJsonTree(listOf(4, 2, size[2] - 1)))
            }
        val preferred = warehouse("caledonia", "craftsmanship/storage/warehouse", listOf(21, 19, 22))
        val compact = warehouse("fortress", "craftsmanship/storage/warehouse", listOf(10, 15, 19))
        val annexes = listOf("leftwarehouse", "rightwarehouse").map {
            warehouse("farthest-frontier", "craftsmanship/masonry/$it", listOf(23, 5, 7))
        }
        val catalog = parseCatalog(preferred + compact + annexes.flatten())
        catalog.autonomous("caledonia", BuildingType.WAREHOUSE)?.id shouldBe preferred.first()["schematicId"].asString
        catalog.autonomous("farthest-frontier", BuildingType.WAREHOUSE)?.id shouldBe preferred.first()["schematicId"].asString
        catalog.autonomousAlternatives("caledonia", BuildingType.WAREHOUSE).map { it.id } shouldBe
            listOf(compact.first()["schematicId"].asString)
        catalog.choices(BuildingType.WAREHOUSE, "farthest-frontier").map { it.id } shouldBe
            annexes.map { it.first()["schematicId"].asString }
        for (annex in annexes) {
            val id = annex.first()["schematicId"].asString
            catalog.entry(id)?.id shouldBe id
            catalog.upgrade(id, 3)?.id shouldBe annex.last()["schematicId"].asString
        }
        val onlyAnnexes = parseCatalog(annexes.flatten())
        onlyAnnexes.autonomous("farthest-frontier", BuildingType.WAREHOUSE) shouldBe null
        onlyAnnexes.autonomousAlternatives("farthest-frontier", BuildingType.WAREHOUSE) shouldBe emptyList()
    }
    test("frame drift and absent check evidence fail closed before source loading") {
        for (mutation in listOf<(JsonObject) -> Unit>(
            { it.add("origin", Gson().toJsonTree(listOf(2, 2, 9))) },
            { it.add("checks", JsonArray()) },
            { it.addProperty("sha256", "changed") },
        )) {
            val rows = catalogFamily("acacia", BuildingType.HOUSE, "fundamentals/citizen")
            mutation(rows.last())
            shouldThrowAny { parseCatalog(rows) }
        }
    }
    test("decoration variants keep category size and a single supported level") {
        val rows = catalogFamily("acacia", BuildingType.DECORATION, "decorations/fountains/fountain", maximum = 1)
        val catalog = parseCatalog(rows)
        val choice = catalog.choices(BuildingType.DECORATION).single()
        choice.category shouldBe "water"
        choice.maxLevel shouldBe 1
        catalog.smallDecorations("acacia").single().id shouldBe choice.id
        val invalid = rows.single().deepCopy().also { it.addProperty("maxSupportedLevel", 2); it.addProperty("referenceLevel", 2) }
        shouldThrowAny { parseCatalog(listOf(invalid)) }
    }
})

internal fun parseCatalog(rows: List<JsonObject>, retained: List<JsonObject> = emptyList()): CivBlueprintCatalog {
    val document = Gson().toJsonTree(mapOf("schemaVersion" to 2, "completeInventory" to true, "privateAssetsOnly" to true,
        "recipeSha256" to "a".repeat(64), "sourceInventorySha256" to "b".repeat(64), "totalSources" to rows.size,
        "entries" to rows, "retainedEntries" to retained)).asJsonObject
    return CivBlueprintCatalog.parse(document, rows.size)
}

internal fun catalogFamily(style: String, type: BuildingType, family: String, maximum: Int = 3,
    revision: String = "a".repeat(20)): List<JsonObject> = (1..maximum).map { level ->
    Gson().toJsonTree(mapOf("sourceId" to "source/$style/$family$level", "sourceSha256" to "1".repeat(64),
        "convertedSha256" to "2".repeat(64), "schematicId" to "civs/v2/$style/${family.replace('/', '-')}/$revision/level$level",
        "style" to style, "family" to family, "revision" to revision, "type" to type.name, "level" to level,
        "maxSupportedLevel" to maximum, "referenceLevel" to maximum, "size" to listOf(7, 8, 9),
        "origin" to listOf(3, 1, 9), "control" to listOf(4, 2, 8), "surface" to 100, "sha256" to "3".repeat(64),
        "verdict" to "READY", "reasons" to emptyList<String>(), "dining" to emptyList<List<Int>>(),
        "checks" to listOf("source-hashes", "shared-max-level-frame", "ground-origin", "front-door-route", "one-control",
            "storage-provenance", "fluid-boundary", "full-cell-readback"))).asJsonObject
}
