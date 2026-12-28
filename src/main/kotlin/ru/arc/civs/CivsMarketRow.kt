package ru.arc.civs

import kotlin.math.abs

/** Two cloth awnings flank the through lane. The street meets the paving at (0, 0, 0). */
internal object CivsMarketRow {
    const val VARIANT = 3
    const val WIDTH = 15
    const val DEPTH = 9

    fun blocks(): Map<CivPosition, String> = buildMap(WIDTH * DEPTH * 7) {
        fun block(x: Int, y: Int, z: Int, data: String) {
            put(CivPosition(x, y, z), "minecraft:$data")
        }
        for (z in -DEPTH..-1) for (x in -WIDTH / 2..WIDTH / 2) {
            val border = abs(x) == WIDTH / 2 || z == -DEPTH || z == -1
            block(x, 0, z, if (border) "stone_bricks" else "stone")
            for (y in 1..6) block(x, y, z, "air")
        }

        fun stall(center: Int, front: Int, color: String, goods: String) {
            val outside = center.compareTo(0)
            for (dx in -2..2) {
                val x = center + dx
                val end = abs(dx) == 2
                val stripe = if (abs(dx) == 1) "white" else color
                for (z in front - 2..front) {
                    block(x, 0, z, "spruce_planks")
                    val post = end && z != front - 1
                    if (post) {
                        block(x, 1, z, "stripped_spruce_log[axis=y]")
                        for (y in 2..3) block(x, y, z, "spruce_fence[east=false,north=false,south=false,waterlogged=false,west=false]")
                    }
                    // Full timber meets the poles. The thinner spans carry the canvas and its raised ridge.
                    block(x, 4, z, if (post) "spruce_planks" else "spruce_slab[type=top,waterlogged=false]")
                    block(x, 5, z, if (z == front - 1) "${stripe}_wool" else "${stripe}_carpet")
                }
                block(x, 4, front + 1, "${stripe}_wool")
                block(x, 4, front - 3, "${stripe}_wool")
                if (!end) block(x, 1, front, "spruce_stairs[facing=north,half=top,shape=straight,waterlogged=false]")
            }
            // Leave both ends of the aisle behind the counter open. No inventories or shop controls.
            block(center - outside, 2, front, "lantern[hanging=false,waterlogged=false]")
            block(center, 2, front, goods)
            block(center + outside, 2, front, "white_carpet")
            block(center + outside, 1, front - 2, goods)
            block(center + outside, 2, front - 2, "lantern[hanging=false,waterlogged=false]")
        }
        stall(-4, -4, "red", "melon")
        stall(4, -5, "cyan", "hay_block[axis=y]")
    }
}
