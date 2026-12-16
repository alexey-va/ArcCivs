package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** Two independent construction orders share one immutable, mirrored garden design.
 * The origin is the road's last floor, just outside the protected garden plot. */
internal object CivsHallGarden {
    const val ID = "civs/builtin/hall_garden/v1"
    private val origin = CivPosition(0, 0, 0)
    private val bounds = CivBox(CivPosition(-3, 0, -12), CivPosition(3, 6, -1))
    val template = CivBuilding(UUID(0, 0), BuildingType.DECORATION, 1, origin, 0, ID, bounds,
        CivPosition(0, 1, 0), BuildingPhase.CONSTRUCTING)

    // Measure both sides about the doorway, including the longer side of an off-centre façade.
    fun offset(hall: CivBuilding, sign: Int = 0): Int {
        val front = CivsAutonomousGeometry.frontage(hall)
        fun x(p: CivPosition) = (p.x - hall.entrance.x) * front.z - (p.z - hall.entrance.z) * front.x
        val lo = x(hall.bounds.min)
        val hi = x(hall.bounds.max)
        val width = if (sign == 0 || abs(lo + hi) <= 5) maxOf(abs(lo), abs(hi)) else maxOf(sign * lo, sign * hi)
        return maxOf(CivsTownStreets.SIDE, width + 6)
    }

    fun facesCourt(hall: CivBuilding, plot: CivBuilding): Boolean {
        if (plot.type != BuildingType.DECORATION || plot.schematicId != ID || plot.rotation != hall.rotation) return false
        val front = CivsAutonomousGeometry.frontage(hall)
        val dx = plot.entrance.x - hall.entrance.x
        val dz = plot.entrance.z - hall.entrance.z
        val side = dx * front.z - dz * front.x
        return (abs(side) == offset(hall, side.compareTo(0)) || abs(side) == offset(hall)) &&
            dx * front.x + dz * front.z == CivsTownStreets.CROSS - CivsTownStreets.APRON
    }

    fun schematic(dataVersion: Int): ByteArray = civsGeneratedSchematic(bounds, origin, blocks(), dataVersion)

    fun blocks(): Map<CivPosition, String> = buildMap {
        fun block(x: Int, y: Int, z: Int, data: String) {
            put(CivPosition(x, y, z), "minecraft:$data")
        }
        // Three uninterrupted rows into a small loop. The crown starts above a walker's head.
        for (z in -12..-1) for (x in -3..3) {
            val radius = maxOf(abs(x), abs(z + 9))
            val path = z >= -7 && abs(x) <= 1 || radius == 2
            val ground = when {
                path -> "dirt_path"
                abs(x) == 2 && z in -5..-3 || abs(x) == 3 && z in -6..-1 || x == 0 && z == -9 -> "dirt"
                else -> "grass_block[snowy=false]"
            }
            block(x, 0, z, ground)
            for (y in 1..6) block(x, y, z, "air")
        }
        for (side in listOf(-1, 1)) {
            val facing = if (side > 0) "east" else "west"
            for (z in -5..-3) block(side * 2, 1, z, "spruce_stairs[facing=$facing,half=bottom,shape=straight,waterlogged=false]")
            for (z in -6..-2) block(side * 3, 1, z, "oak_leaves[distance=7,persistent=true,waterlogged=false]")
            block(side * 2, 1, -2, "poppy")
            block(side * 2, 1, -6, "oxeye_daisy")
            block(side * 2, 1, -12, "azure_bluet")
            block(side * 3, 1, -1, "stone_bricks")
            block(side * 3, 2, -1, "lantern[hanging=false,waterlogged=false]")
        }
        for (y in 1..3) block(0, y, -9, "oak_log[axis=y]")
        for (y in 3..5) for (x in -2..2) for (z in -2..2) {
            val distance = abs(x) + abs(z) + y - 3
            if (distance in 1..3) block(x, y, z - 9, "oak_leaves[distance=$distance,persistent=true,waterlogged=false]")
        }
    }
}
