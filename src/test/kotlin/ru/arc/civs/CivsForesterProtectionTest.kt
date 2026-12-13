package ru.arc.civs

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.kotest.core.spec.style.FunSpec
import java.util.UUID

class CivsForesterProtectionTest : FunSpec({
    val origin = CivPosition(-12345, 80, 23456)
    // Keep the shell separate so it cannot hide a false positive on a former bed or water cell.
    val farm = CivBuilding(UUID(0, 1), BuildingType.FARM, 1, origin, 0,
        "civs/minecolonies/nordic/agriculture/horticulture/farmer1", CivBox(origin, origin),
        origin.copy(y = origin.y + 1), BuildingPhase.ACTIVE)
    val forester = farm.copy(id = UUID(0, 2), type = BuildingType.FORESTER)
    afterEach { CivsWorksiteLayouts.installCatalog(emptyMap()) }

    fun verify(other: CivBuilding, extra: List<CivPosition> = emptyList()) {
        val soil = CivsWorksiteLayouts.field(other)
        val water = CivsWorksiteLayouts.irrigation(other)
        val old = CivsWorksiteLayouts.previousFarm(other)?.getAsJsonArray("soilCells")?.map {
            CivsWorksiteLayouts.point(other, CivsWorksiteLayouts.vector(it))
        }.orEmpty()
        // The pre-index rule enumerated current soil, adding water only for expanded fields.
        val protected = if (other.farmFieldVersion == 1) soil + water else soil
        for (cell in soil + water + old + extra + other.bounds.min) for (dy in -1..2) {
            val p = cell.copy(y = cell.y + dy)
            val expected = other.bounds.contains(p.x, p.y, p.z) || protected.any {
                it.x == p.x && it.z == p.z && p.y in it.y..it.y + 1
            }
            check(worksiteProtectedByBuilding(forester, other, p, headroom = 1) == expected) {
                "Wrong forestry protection at $p for ${other.schematicId}, rotation=${other.rotation}, version=${other.farmFieldVersion}"
            }
        }
    }

    test("forestry respects rotated built-in fields, retained irrigation and surveyed beds at their own heights") {
        val sites = checkNotNull(CivsWorksiteLayouts::class.java.getResourceAsStream("/farm-beds.json"))
            .bufferedReader().use { JsonParser.parseReader(it).asJsonArray }.flatMap { row ->
                val profile = row.asJsonObject
                profile.getAsJsonObject("sources").entrySet().map { (id, hash) ->
                    id to JsonObject().apply {
                        addProperty("schematicId", id)
                        add("schematicSha256", hash)
                        add("farm", profile["before"])
                    }
                }
            }.toMap()
        CivsWorksiteLayouts.installCatalog(sites)
        for (rotation in listOf(0, 90, 180, 270)) {
            val rotated = farm.copy(rotation = rotation)
            verify(rotated)
            verify(rotated.copy(farmFieldVersion = 1,
                schematicId = "civs/v2/nordic/agriculture-horticulture-farmer/c0ad265fc22f522f22f9/level1"))
            for (id in sites.keys) for (version in listOf(null, 2))
                verify(rotated.copy(schematicId = id, level = id.last().digitToInt(), farmFieldVersion = version))
        }
    }

    test("catalog replacement preserves gaps and multiple soil heights in one column") {
        val site = JsonParser.parseString("""{"farm":{"soilCells":[[-17,2,7],[-17,-3,7],[15,0,8]],
            "irrigationCells":[[-17,-1,7],[15,3,8]]}}""").asJsonObject
        CivsWorksiteLayouts.installCatalog(mapOf(farm.schematicId to site))
        val cells = CivsWorksiteLayouts.field(farm) + CivsWorksiteLayouts.irrigation(farm)
        for (version in listOf(null, 1, 2)) verify(farm.copy(farmFieldVersion = version))
        CivsWorksiteLayouts.installCatalog(mapOf(farm.schematicId to JsonObject()))
        verify(farm, cells)
        CivsWorksiteLayouts.installCatalog(emptyMap())
        verify(farm, cells)
    }
})
