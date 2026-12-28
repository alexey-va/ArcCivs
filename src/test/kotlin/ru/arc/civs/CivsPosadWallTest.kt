package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CivsPosadWallTest : FunSpec({
    val city = settlementPlanCity()
    val hall = city.buildings.single()
    val ground = settlementPlanSurface(city)
    val grid = CivTownGrid(listOf(-64, -18, 18, 64), listOf(-69, -29, 8, 66),
        listOf(CivTownLot(BuildingType.HOUSE, 0, -36, -52, -20, -39, 0)))
    val frame = CivsTownBlocks(hall, grid).frame(hall.entrance)
    val roads = frame.gates.map { gate ->
        val dx = when (gate.side) { 1 -> 1; 3 -> -1; else -> 0 }
        val dz = when (gate.side) { 2 -> 1; 0 -> -1; else -> 0 }
        (-32..7).map { n -> gate.center.copy(x = gate.center.x + dx * n, z = gate.center.z + dz * n) }
    }
    val streets = roads.flatten().mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
    fun outline(survey: CivTerrainSurface = ground, town: CivTownGrid = grid, lines: Set<Long> = streets) =
        requireNotNull(CivsPosadWall.plan(hall, town, survey, lines))
    val flat = outline()

    test("the seven open gates retain both approaches and the first wooden course closes every bend") {
        val changed = frame.copy(posad = true, wallObstacles = flat)
        val layout = CivsSettlementLayout.infrastructure(city, changed, ground, roads)
        layout.rejected shouldBe emptyMap()
        layout.perimeterClosed shouldBe true
        layout.pieces.count { it.type == BuildingType.GATE } shouldBe 7
        (layout.pieces.size <= CivsRules.MAX_INFRASTRUCTURE) shouldBe true
        val walls = layout.pieces.filter { it.type == BuildingType.WALL }
        walls.size shouldBe flat.size
        for ((i, strip) in flat.withIndex()) {
            val sides = listOf(strip.max.x - strip.min.x + 1, strip.max.z - strip.min.z + 1)
            sides.min() shouldBe 3
            (sides.max() in 4..24) shouldBe true
            flat.take(i).none(strip::overlaps) shouldBe true
            frame.gates.none { strip.overlaps(it.passage) } shouldBe true
        }
        // The layout's perimeterClosed covers paid columns, including AIR. Seal only the
        // intended gate openings and flood-fill against actual solid blocks at foot height.
        val solids = walls.flatMap { it.blocks }.filter { it.position.y == hall.entrance.y && it.after != "minecraft:air" }
        val enclosed = changed.copy(wallObstacles = solids.map { CivBox(it.position, it.position) }).interior
        (civsTerrainKey(0, 0) in enclosed) shouldBe true
        for (route in roads) {
            val inside = route.first()
            val outside = route.last()
            (civsTerrainKey(inside.x, inside.z) in enclosed) shouldBe true
            (civsTerrainKey(outside.x, outside.z) in enclosed) shouldBe false
            CivsSettlementLayout.acceptsRoute(changed, route) shouldBe true
        }
    }

    test("a corner follows its future lots, gardens and the full width of a back lane") {
        val corner = CivTownLot(BuildingType.HOUSE, 0, -61, -65, -51, -54, 2)
        val key = civsTerrainKey(corner.minX, corner.minZ)
        (key in frame.copy(wallObstacles = flat).interior) shouldBe false
        val lane = (-65..-29).mapTo(hashSetOf()) { civsTerrainKey(-61, it) }
        for (walls in listOf(outline(town = grid.copy(lots = grid.lots + corner)),
            outline(town = grid.copy(parks = listOf(corner.copy(type = BuildingType.DECORATION)))),
            outline(lines = streets + lane))) {
            val enclosed = frame.copy(wallObstacles = walls).interior
            for (dx in -2..2) for (dz in -2..2)
                (civsTerrainKey(corner.minX + dx, corner.minZ + dz) in enclosed) shouldBe true
        }
    }

    test("an obstructed shoulder or a sudden cliff moves the unpaid wall instead of leaving a hole") {
        val p = flat.first { it.max.x < -38 && it.max.z < -39 }.min
        for (column in listOf(CivTerrainSurfaceColumn(64, false), CivTerrainSurfaceColumn(64, true, loaded = false),
            CivTerrainSurfaceColumn(64, true, waterTopY = 65), CivTerrainSurfaceColumn(69, true))) {
            val terrain = ground.copy(columns = ground.columns + (civsTerrainKey(p.x, p.z) to column))
            val walls = outline(terrain)
            walls.none { it.contains(p.x, p.y, p.z) } shouldBe true
            val rebuilt = CivsSettlementLayout.infrastructure(city, frame.copy(posad = true, wallObstacles = walls), terrain, roads)
            rebuilt.rejected shouldBe emptyMap()
            rebuilt.perimeterClosed shouldBe true
        }
        CivsPosadWall.plan(hall, grid, ground.copy(columns = emptyMap()), streets) shouldBe null
    }

    test("all four hall orientations keep the same setbacks and signed road clearances") {
        fun columns(boxes: List<CivBox>) = buildSet {
            for (box in boxes) for (x in box.min.x..box.max.x) for (z in box.min.z..box.max.z) add(x to z)
        }
        val local = columns(flat)
        for (rotation in listOf(0, 90, 180, 270)) {
            fun rotate(x: Int, z: Int) = when (rotation) {
                90 -> -z to x
                180 -> -x to -z
                270 -> z to -x
                else -> x to z
            }
            val rotated = hall.copy(rotation = rotation)
            val walls = requireNotNull(CivsPosadWall.plan(rotated, grid, ground, streets))
            columns(walls) shouldBe local.mapTo(hashSetOf()) { (x, z) -> rotate(x, z) }
        }
    }
})
