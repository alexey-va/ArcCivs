package ru.arc.civs

import kotlin.math.abs

/** The upper courses of the third-stage posad. Footings, piers, arches and route checks stay in the shared profile. */
internal object CivsPosadMasonry {
    const val WALL_TOP = 6
    const val GATE_TOP = 12

    fun wall(stone: String, axis: Int, dy: Int, shoulder: Boolean, edge: Boolean, inward: String): String {
        val bay = Math.floorMod(axis, 4)
        val turret = Math.floorMod(axis + 1, 16) < 3
        return when {
            dy == 3 && shoulder && bay == 2 -> "minecraft:air"
            dy == 3 && bay == 2 -> "minecraft:cobblestone"
            dy == 4 && shoulder && bay != 0 -> CivsInfrastructureRebuild.stairs("stone_brick", inward, "top")
            dy <= 4 -> stone
            dy == 5 && edge && (turret || bay % 2 == 0) -> stone
            dy == 6 && edge && turret && bay != 0 -> "minecraft:stone_bricks"
            else -> "minecraft:air"
        }
    }

    /** A 3×3 guard room sits on the old timber deck. Its eaves still support the four hanging lamps. */
    fun tower(cells: MutableMap<CivPosition, String>, center: CivPosition, stone: String, wood: String) {
        for (x in -2..2) for (z in -2..2) {
            val r = maxOf(abs(x), abs(z))
            val corner = abs(x) == abs(z)
            fun put(dy: Int, state: String) {
                cells[center.copy(x = center.x + x, y = center.y + dy, z = center.z + z)] = state
            }
            if (r == 1) {
                put(6, if (corner) stone else "minecraft:stone_brick_slab[type=bottom,waterlogged=false]")
                if (corner) put(7, stone)
                put(8, if (corner) stone else "minecraft:stone_brick_slab[type=top,waterlogged=false]")
            }
            if (r > 0) {
                val inward = when {
                    x == -r -> "east"
                    x == r -> "west"
                    z < 0 -> "south"
                    else -> "north"
                }
                put(11 - r, if (corner) "minecraft:${wood}_slab[type=bottom,waterlogged=false]"
                    else CivsInfrastructureRebuild.stairs(wood, inward))
            }
            if (r <= 1) put(9, "minecraft:${wood}_planks")
            if (r == 0) {
                put(10, "minecraft:${wood}_planks")
                put(11, "minecraft:${wood}_log[axis=y]")
                put(GATE_TOP, "minecraft:${wood}_fence[east=false,north=false,south=false,waterlogged=false,west=false]")
            }
        }
    }
}
