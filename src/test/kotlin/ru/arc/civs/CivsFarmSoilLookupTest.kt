package ru.arc.civs

import com.google.gson.JsonParser
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class CivsFarmSoilLookupTest : FunSpec({
    afterEach { CivsWorksiteLayouts.installCatalog(emptyMap()) }

    test("tree exclusions and sowing reserves follow the current soil cells at every rotation") {
        val layouts = CivsWorksiteLayouts
        val base = spatialBuilding("nordic", "farmer", 1, CivPosition(-12_274, -24, 12_974))
        fun verify(farm: CivBuilding) {
            val soil = layouts.field(farm)
            layouts.soilCount(farm) shouldBe soil.size
            for (p in soil + layouts.irrigation(farm)) for (dy in -1..2) {
                val at = p.copy(y = p.y + dy)
                layouts.isSoilOrCrop(farm, at) shouldBe soil.any {
                    it.x == at.x && it.z == at.z && at.y in it.y..it.y + 1
                }
            }
            val worker = CivWorker(UUID(0, 9), "Farmer", farm.id)
            val city = spatialCity(UUID(0, 10), listOf(farm), worker)
            CivsLogistics.workerWorkReserve(city, worker)["WHEAT_SEEDS"] shouldBe
                (soil.size.toLong().takeIf { it > 0 } ?: 16L)
        }
        installExpandedFarmCatalog()
        for (rotation in listOf(0, 90, 180, 270)) {
            val farm = base.copy(rotation = rotation)
            verify(farm)
            verify(farm.copy(schematicId = FARM_SOURCE + "1"))
            verify(farm.copy(schematicId = FARM_SOURCE + "1", farmFieldVersion = CivsFarmFields.VERSION))
        }
        val hand = JsonParser.parseString("""{"farm":{"soilCells":[[3,1,-1],[3,1,-1],[3,6,-1],[-4,-3,2]],
            "irrigationCells":[[4,1,-1]]}}""").asJsonObject
        layouts.installCatalog(mapOf(base.schematicId to hand))
        for (rotation in listOf(-90, 0, 90, 180, 270)) verify(base.copy(rotation = rotation, farmFieldVersion = CivsFarmFields.BEDS_VERSION))
        layouts.installCatalog(mapOf(base.schematicId to JsonParser.parseString("{}").asJsonObject))
        verify(base)
    }

    test("an overflowing later soil cell fails even when the first matches or only its count is needed") {
        val layouts = CivsWorksiteLayouts
        val base = spatialBuilding("nordic", "farmer", 1, CivPosition(0, 0, 0))
        val hand = JsonParser.parseString("""{"farm":{"soilCells":[[0,0,0],[1,1,1]],"irrigationCells":[]}}""").asJsonObject
        layouts.installCatalog(mapOf(base.schematicId to hand))
        for (anchor in listOf(CivPosition(Int.MAX_VALUE, 0, 0), CivPosition(0, Int.MAX_VALUE, 0), CivPosition(0, 0, Int.MAX_VALUE))) {
            val farm = base.copy(anchor = anchor)
            shouldThrow<ArithmeticException> { layouts.field(farm) }
            shouldThrow<ArithmeticException> { layouts.isSoilOrCrop(farm, anchor) }
            shouldThrow<ArithmeticException> { layouts.soilCount(farm) }
        }
        val safe = base.copy(anchor = CivPosition(Int.MIN_VALUE, Int.MAX_VALUE - 1, Int.MIN_VALUE))
        layouts.soilCount(safe) shouldBe 2
        layouts.isSoilOrCrop(safe, layouts.field(safe).last()) shouldBe false
    }
})
