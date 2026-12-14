package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID
import kotlin.math.abs

class CivsSlopeContourTest : FunSpec({
    test("the shelf varies between spans and keeps continuous one-step joins on negative coordinates too") {
        val bank = CivBox(CivPosition(-120, 63, -32), CivPosition(120, 70, 32))
        fun profile(x: Int) = (0..6).map { CivsSlopeContour.distance(bank, x, -32 - it) }
        val widths = (-120..120).associateWith(::profile)
        widths.any { (x, row) -> x + 28 in widths && widths[x + 28] != row } shouldBe true
        for ((x, row) in widths) {
            row.first() shouldBe 0
            row[1] shouldBe 1
            row.last() shouldBe CivsSlopeContour.REACH
            row.zipWithNext().all { (a, b) -> b - a in 0..1 } shouldBe true
            widths[x + 1]?.let { next ->
                row.indices.all { abs(row[it] - next[it]) <= 1 } shouldBe true
            }
        }
    }

    val bounds = CivBox(CivPosition(12240, 66, 9618), CivPosition(12269, 94, 9646))
    val hall = CivBuilding(UUID(394, 41), BuildingType.TOWN_HALL, 1, CivPosition(12257, 68, 9647), 0,
        "fixture/town_hall_1", bounds, CivPosition(12257, 69, 9647), BuildingPhase.CONSTRUCTING)

    test("Auto1's southwest corner joins both sides and each free band gains at most one block") {
        fun step(x: Int, z: Int) = CivsSlopeContour.distance(bounds, x, z)
        // The captured native floors at x=12239,z=9646..9647 were 67 and 64.
        (12240 downTo 12235).map { x -> 68 - step(x, 9647) } shouldBe listOf(67, 67, 66, 65, 64, 64)
        for (z in 9612..9652) for (x in 12234..12275) {
            val distance = step(x, z)
            val dx = abs(x - x.coerceIn(12240, 12269))
            val dz = abs(z - z.coerceIn(9618, 9646))
            val band = maxOf(dx, dz) + minOf(dx, dz) / 2
            check(if (band == 0) distance == 0 else if (band > 5) distance >= 5
                else distance in maxOf(1, band - 1)..band)
            check(abs(distance - step(x + 1, z)) <= 1 && abs(distance - step(x, z + 1)) <= 1)
        }
        val shelf = (12240..12269).filter { step(it, 9648) == 1 }
        (shelf.size in 3..25 && shelf == (shelf.first()..shelf.last()).toList()) shouldBe true
    }

    test("resume accepts a former straight face and the rounded grade but never a deeper forged corner") {
        fun valid(x: Int, y: Int, z: Int) = CivsAutonomousTerraform.validPlatformEdgeCell(hall,
            CivPlanBlock(CivPosition(x, y, z), "minecraft:air", "minecraft:grass_block[snowy=false]"), roadless = true)
        valid(12250, 66, 9648) shouldBe true
        valid(12250, 67, 9648) shouldBe true
        valid(12239, 67, 9647) shouldBe true
        valid(12239, 66, 9647) shouldBe false
        valid(12235, 64, 9646) shouldBe true
        valid(12234, 64, 9646) shouldBe false
        valid(12257, 67, 9647) shouldBe false
    }

    test("a fully raised hall visits every corner before the optional budget and never repeats a column") {
        val city = Settlement(UUID(394, 42), UUID(394, 43), "Auto1", UUID(394, 44), hall.anchor, 96, "nordic",
            Stock(), listOf(hall.copy(phase = BuildingPhase.SITE)), emptyList(), autonomy = CivAutonomy())
        val rim = CivTerrainSurface(-64, 320, buildMap {
            for (x in 12240..12269) for (z in 9618..9646) put(civsTerrainKey(x, z), CivTerrainSurfaceColumn(64, true))
        })
        val probes = CivsAutonomousTerraform.hallShoulders(city, hall, rim, CivAutonomousAccess())
        probes.size shouldBe 512
        val seen = hashSetOf<Long>()
        for (probe in probes) {
            val parent = requireNotNull(probe.platformShoulderFrom)
            check(CivsAutonomousGeometry.horizontalContains(bounds, parent) || civsTerrainKey(parent.x, parent.z) in seen)
            check(abs(parent.x - probe.x) + abs(parent.z - probe.z) == 1 && parent.y - probe.groundY in 0..1)
            check(seen.add(civsTerrainKey(probe.x, probe.z)))
        }
        for (x in listOf(12239, 12270)) for (z in listOf(9617, 9647))
            (civsTerrainKey(x, z) in seen) shouldBe true
    }
})
