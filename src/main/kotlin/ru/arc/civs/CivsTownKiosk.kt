package ru.arc.civs

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Material
import org.bukkit.World
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A small public copy for an old hall whose paid map faces away or sits below the exit.
 * It has no interaction, collision, storage or block writes. New squares use the full board.
 */
internal class CivsTownKiosk private constructor(
    private val hall: CivBuilding, private val candidates: List<CivPosition>, private val plan: Component,
) {
    data class Site(val centre: CivPosition, val rotation: Int, val map: Component)

    /** Once when a new map is shown to an observer. No lookup during news or progress changes. */
    fun place(world: World, missing: (CivPosition) -> Unit = {}): Site? {
        val front = CivsAutonomousGeometry.frontage(hall)
        val centre = candidates.firstOrNull { p ->
            (-2..2).all { s ->
                val x = p.x + s * front.z
                val z = p.z - s * front.x
                if (!world.isChunkLoaded(x shr 4, z shr 4)) {
                    missing(CivPosition(x, p.y, z))
                    return@all false
                }
                world.getBlockAt(x, p.y - 1, z).type == Material.GRASS_BLOCK &&
                    (0..2).all { dy ->
                        val type = world.getBlockAt(x, p.y + dy, z).type
                        type.isAir || dy == 0 && (type == Material.SHORT_GRASS || type == Material.FERN)
                    }
            }
        } ?: return null
        return Site(centre, (hall.rotation + 180) % 360, plan)
    }

    companion object {
        const val PARTS = 12
        const val WIDTH = 32
        const val HEIGHT = 28

        /** Only the actual public map, never a queue, private coordinates or an inferred extra route. */
        fun prepare(snapshot: CivPlanBoardSnapshot, layout: CivPlanBoardLayout): CivsTownKiosk? {
            if (snapshot.plan == null || layout.displayParts + PARTS > CivsPlanBoardGeometry.MAX_PARTS) return null
            val hall = snapshot.buildings.singleOrNull { it.type == BuildingType.TOWN_HALL && it.phase == BuildingPhase.ACTIVE }
                ?: return null
            val board = snapshot.buildings.singleOrNull { it.type == BuildingType.PLAN_BOARD && it.phase == BuildingPhase.ACTIVE }
                ?: return null
            val front = CivsAutonomousGeometry.frontage(hall)
            val exit = hall.entrance
            fun side(p: CivPosition) = (p.x - exit.x) * front.z - (p.z - exit.z) * front.x
            val depth = (board.entrance.x - exit.x) * front.x + (board.entrance.z - exit.z) * front.z
            if (board.rotation == (hall.rotation + 180) % 360 && depth in 1..16 &&
                abs(side(board.entrance)) <= 12 && abs(board.entrance.y - exit.y) <= 2) return null

            // The two-block setback is intentional. The authored lawn is inside the
            // registered hall, away from public stairs, the centre aisle and both door jambs.
            val preferred = if (side(hall.bounds.min) + side(hall.bounds.max) >= 0) 1 else -1
            val candidates = buildList {
                for (s in listOf(5 * preferred, -5 * preferred)) {
                    val p = exit.copy(x = exit.x + s * front.z - 2 * front.x, z = exit.z - s * front.x - 2 * front.z)
                    if ((-2..2).all { i ->
                        val x = p.x + i * front.z
                        val z = p.z - i * front.x
                        hall.bounds.contains(x, p.y, z) && hall.bounds.contains(x, p.y + 2, z) &&
                            hall.control?.let { it.x == x && it.z == z } != true &&
                            snapshot.routes.values.none { path -> path.any { it.x == x && it.z == z } }
                    }) add(p)
                }
            }
            if (candidates.isEmpty()) return null
            return CivsTownKiosk(hall, candidates, map(snapshot))
        }

        /** North-up thumbnail. At most 896 glyphs in one text display, produced off-thread. */
        private fun map(snapshot: CivPlanBoardSnapshot): Component {
            val sites = snapshot.buildings.filter { !it.type.isInfrastructure }
            val left = sites.minOf { it.bounds.min.x }
            val top = sites.minOf { it.bounds.min.z }
            val wide = (sites.maxOf { it.bounds.max.x } - left + 1).coerceAtLeast(1)
            val tall = (sites.maxOf { it.bounds.max.z } - top + 1).coerceAtLeast(1)
            val scale = min((WIDTH - 3.0) / wide, (HEIGHT - 3.0) / tall)
            fun x(v: Int) = ((v - left - wide / 2.0) * scale + WIDTH / 2.0).roundToInt()
            fun z(v: Int) = ((v - top - tall / 2.0) * scale + HEIGHT / 2.0).roundToInt()
            val pixels = IntArray(WIDTH * HEIGHT) { 0xF5E5B8 }
            fun draw(i: Int, j: Int, color: Int) {
                if (i in 0 until WIDTH && j in 0 until HEIGHT) pixels[j * WIDTH + i] = color
            }
            for (building in sites) for (p in snapshot.routes[building.id].orEmpty()) draw(x(p.x), z(p.z), 0x805430)
            for (b in sites) {
                val color = when {
                    b.type == BuildingType.TOWN_HALL -> 0xA13F22
                    b.type == BuildingType.PLAN_BOARD -> 0x714A8C
                    b.type == BuildingType.DECORATION && CivsParks.isPark(b.schematicId) -> 0x4C8A42
                    else -> 0x117887
                }
                for (j in z(b.bounds.min.z)..z(b.bounds.max.z))
                    for (i in x(b.bounds.min.x)..x(b.bounds.max.x)) draw(i, j, color)
            }
            val result = Component.text().font(Key.key("minecraft:default")).decoration(TextDecoration.ITALIC, false)
            for (row in 0 until HEIGHT) {
                if (row > 0) result.append(Component.newline())
                var i = row * WIDTH
                while (i < (row + 1) * WIDTH) {
                    var end = i + 1
                    while (end < (row + 1) * WIDTH && pixels[end] == pixels[i]) end++
                    result.append(Component.text("█".repeat(end - i), TextColor.color(pixels[i])))
                    i = end
                }
            }
            return result.build()
        }
    }
}
