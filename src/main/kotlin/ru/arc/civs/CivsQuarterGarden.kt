package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** The v1 id captures all the inputs, including the shape of the free plot. The street is outside it. */
internal object CivsQuarterGarden {
    private const val PREFIX = "civs/builtin/quarter_garden/v1/"
    private const val AIR = "minecraft:air"
    private const val GRASS = "minecraft:grass_block[snowy=false]"
    private const val PATH = "minecraft:dirt_path"
    private const val LOG = "minecraft:oak_log[axis=y]"
    private val leaves = Array(8) { "minecraft:oak_leaves[distance=$it,persistent=true,waterlogged=false]" }
    private val flowers = listOf("minecraft:poppy", "minecraft:oxeye_daisy", "minecraft:azure_bluet")
    private val origin = CivPosition(0, 0, 0)
    private val entrance = CivPosition(0, 1, 0)

    // Keep every original 7+ plot. Even the shortest new strip (5 × 17) covers at least 84 blocks.
    internal fun valid(width: Int, depth: Int, variant: Int) = when (variant) {
        CivsMarketRow.VARIANT -> width == CivsMarketRow.WIDTH && depth == CivsMarketRow.DEPTH
        in 0..2 -> width in 5..48 && depth in 5..48 && width * depth <= 1200 &&
            (minOf(width, depth) >= 7 || maxOf(width, depth) >= 17)
        else -> false
    }

    fun template(width: Int, depth: Int, variant: Int): CivBuilding {
        require(valid(width, depth, variant))
        val left = -(width / 2)
        val box = CivBox(CivPosition(left, 0, -depth), CivPosition(left + width - 1, 6, -1))
        return CivBuilding(UUID(0, 0), BuildingType.DECORATION, 1, origin, 0, "$PREFIX${width}x$depth/$variant",
            box, entrance, BuildingPhase.CONSTRUCTING)
    }

    // Only canonical ASCII decimal ids. Classification runs on the planner's hot path.
    private fun side(id: String, start: Int, end: Int): Int {
        if (end - start !in 1..2 || id[start] !in '1'..'9' || id[end - 1] !in '0'..'9') return 0
        val first = id[start] - '0'
        return if (end - start == 1) first else first * 10 + (id[end - 1] - '0')
    }

    private inline fun <T> read(id: String, result: (Int, Int, Int) -> T): T? {
        if (id.length !in PREFIX.length + 5..PREFIX.length + 7 || !id.startsWith(PREFIX) || id[id.length - 2] != '/') return null
        val x = id.indexOf('x', PREFIX.length)
        if (x < 0) return null
        val width = side(id, PREFIX.length, x)
        val depth = side(id, x + 1, id.length - 2)
        val variant = id.last() - '0'
        return if (valid(width, depth, variant)) result(width, depth, variant) else null
    }

    fun isGarden(id: String): Boolean = read(id) { _, _, _ -> true } == true
    fun fromId(id: String): CivBuilding? = read(id, ::template)
    fun schematic(id: String, dataVersion: Int): ByteArray = requireNotNull(read(id) { width, depth, variant ->
        civsGeneratedSchematic(template(width, depth, variant).bounds, origin, blocks(width, depth, variant), dataVersion)
    })

    private class Island(val side: Int, val edge: Int, val start: Int, val end: Int, val style: Int) {
        val reach = maxOf(2, edge - 2)
        val center = (start + end) / 2
        val bench = center + (style - 1) * ((end - start) / 8)
        val grove = maxOf(2, reach / 2)
        val alcove = reach >= 9 && end - start >= 12 && style != 1
        val direction = if (style == 0) -1 else 1

        // Turn the two corners, then widen towards the seating bay. Keep a landing in front of every seat.
        fun radius(v: Int): Int {
            val turn = minOf((end - start - 3) / 2, reach / 3)
            val corner = turn - minOf(v - start, end - v)
            val inset = (abs(v - bench) - 1).coerceIn(0, maxOf(corner, reach / 5))
            return reach - inset
        }
    }

    fun blocks(width: Int, depth: Int, variant: Int): Map<CivPosition, String> {
        require(valid(width, depth, variant))
        if (variant == CivsMarketRow.VARIANT) return CivsMarketRow.blocks()
        return buildMap(width * depth * 7) {
            // Lay out the promenade along the long axis. In a wide plot the gate joins it midway.
            val across = width > depth && width >= 15
            val length = if (across) width else depth
            val breadth = if (across) depth else width
            val left = -(breadth / 2)
            val right = left + breadth - 1
            val narrow = breadth <= 10
            val strip = breadth < 7
            fun at(u: Int, v: Int, y: Int = 0) = if (across) CivPosition(v - width / 2, y, left - u - 1)
                else CivPosition(u, y, -1 - v)
            fun clear(u: Int, v: Int) = get(at(u, v)) == GRASS && get(at(u, v, 1)) == AIR
            fun plant(u: Int, v: Int, block: String) {
                if (!clear(u, v)) return
                put(at(u, v, 1), block)
                if (block !in flowers) put(at(u, v), "minecraft:dirt")
            }

            val sides = listOf(-1, 1)
            val margin = if (length >= 19) 2 else 1
            val sections = if (across) (if (length >= 39) 4 else 2) else maxOf(1, (length + 5) / 14)
            val islands = buildList {
                for (side in sides) {
                    fun cut(i: Int) = when {
                        i == 0 -> margin
                        i == sections -> length - 1 - margin
                        narrow || across && 2 * i == sections -> length * i / sections
                        else -> length * i / sections + side * ((i + variant) % 3 - 1) * 2
                    }
                    for (i in 0 until sections) {
                        // Thin strips have room for one island at a time, alternating sides.
                        if (narrow && (i + variant) % 2 == (side + 1) / 2) continue
                        // Leave the transverse entrance and both of its lamps outside the miniature loops.
                        val gap = if (strip && across) 2 else 0
                        val start = cut(i) + if (2 * i == sections) gap else 0
                        val end = cut(i + 1) - if (2 * (i + 1) == sections) gap else 0
                        add(Island(side, if (side > 0) right else -left, start, end, (i + variant + side + 1) % 3))
                    }
                }
            }
            for (v in 0 until length) for (u in left..right) {
                val gate = across && abs(v - length / 2) <= 1
                val avenue = u == 0 || abs(u) == 1 && (!narrow || !across && (v < 2 || v >= length - 2))
                put(at(u, v), if (gate || avenue) PATH else GRASS)
                for (y in 1..6) put(at(u, v, y), AIR)
            }
            for (island in islands) with(island) {
                if (strip) {
                    // Loop just around the oak. The opposite bank widens only in front of the bench.
                    val first = maxOf(start + 1, center - 2)
                    val last = minOf(end - 1, center + 2)
                    for (v in first..last) put(at(2 * side, v), PATH)
                    put(at(side, first), PATH)
                    put(at(side, last), PATH)
                    for (v in bench - 1..bench + 1) put(at(-side, v), PATH)
                    return@with
                }
                if (alcove) for (r in 2..5) put(at(r * side, center + direction * 2), PATH)
                for (v in start..end) {
                    val lane = radius(v)
                    // Fill the inside of a bend even on a single-file path. No diagonal-only links.
                    val inner = if (v == start || v == end) 0 else
                        minOf(lane - (if (reach >= 6) 1 else 0), radius(v - 1), radius(v + 1))
                    for (r in inner..lane) put(at(r * side, v), PATH)
                    if (narrow) put(at(-side, v), PATH)
                }
            }

            val lamps = mutableListOf<CivPosition>()
            fun lamp(u: Int, v: Int, spacing: Int = 0): Boolean {
                if (!clear(u, v)) return false
                val p = at(u, v, 2)
                if (lamps.any { abs(it.x - p.x) + abs(it.z - p.z) < spacing }) return false
                plant(u, v, "minecraft:stone_bricks")
                put(p, "minecraft:lantern[hanging=false,waterlogged=false]")
                return lamps.add(p)
            }
            for (side in sides) {
                if (across) lamp(left, length / 2 + side * 2) else lamp(side * 2, 0)
            }
            val trunks = ArrayDeque<CivPosition>()
            fun oak(u: Int, v: Int, broad: Boolean) {
                if (!clear(u, v)) return
                plant(u, v, LOG)
                val top = if (broad) 6 else 5
                val lean = if ((u + v + variant) % 2 == 0) 1 else -1
                for (y in 1..top - 2) {
                    val p = at(u, v, y)
                    put(p, LOG)
                    trunks.add(p)
                }
                // Vary the skyline without lowering any branch into the three clear walking layers.
                for (y in 4..top) for (a in -2..2) for (b in -2..2) {
                    val radius = if (y == top) 1 else if (y == 4) 2 else 3
                    val shift = if (y == top) lean else 0
                    if (abs(a) + abs(b - shift) > radius || b == -2 * lean && a != 0) continue
                    val p = at(u + a, v + b, y)
                    if (get(p) == AIR) put(p, leaves[7])
                }
            }

            fun seat(u: Int, v: Int, du: Int, dv: Int) {
                val x = if (across) dv else du
                val z = if (across) -du else -dv
                val back = when { x > 0 -> "east"; x < 0 -> "west"; z < 0 -> "north"; else -> "south" }
                plant(u, v, "minecraft:spruce_stairs[facing=$back,half=bottom,shape=straight,waterlogged=false]")
                plant(u + du, v + dv, leaves[7])
            }

            for (island in islands) with(island) {
                val outward = if (narrow) -side else side
                val row = outward * (if (narrow) 2 else reach + 1)
                for (v in bench - 1..bench + 1) seat(row, v, outward, 0)
                lamp(row, bench + direction * 2)
                if (alcove) {
                    for (r in 3..5) seat(r * side, center + direction * 3, 0, direction)
                    lamp(2 * side, center + direction * 3)
                }
                oak(side * (if (narrow) 1 else grove), center, true)
                if (end - start >= 9 && reach >= 6) oak(side * (grove + 1), center - direction * 3, false)
                if (end - start >= 8) {
                    val outer = if (strip) edge else maxOf(3, edge - 1)
                    oak(side * outer, center + direction * ((end - start) / 2 - 1), style == 1)
                }
            }
            // Mark the turns first. Long walks also need light between their ends.
            for (island in islands) with(island) {
                lamp(side * 2, start + 1, 7)
                lamp(side * 2, end - 1, 7)
                lamp(side * (reach - 1), start - 1, 8)
                lamp(side * (reach - 1), end + 1, 8)
            }
            for (v in 0 until length) for (u in left..right) {
                val p = at(u, v)
                if (get(p) != PATH || lamps.any { abs(it.x - p.x) + abs(it.z - p.z) <= 10 }) continue
                nearest@ for (r in 1..6) for (du in -r..r) for (sign in sides) {
                    if (lamp(u + du, v + sign * (r - abs(du)))) break@nearest
                }
            }

            for (side in sides) for (offset in 3..5) {
                val bloom = flowers[(variant + side + 1) % flowers.size]
                if (across) plant(left, length / 2 + side * offset, bloom) else plant(side * offset, 0, bloom)
            }
            for (island in islands) with(island) {
                // Mass one colour against a low hedge, turning the bed around the edge of the lawn.
                fun bed(r: Int, v: Int, turn: Int, color: Int) {
                    val bloom = flowers[color % flowers.size]
                    fun spot(x: Int, z: Int, block: String) = plant(side * (r + x), v + z * turn, block)
                    spot(0, 0, bloom)
                    spot(0, 1, bloom)
                    if (color % 2 == 0) {
                        spot(1, 0, bloom)
                        spot(-1, 1, bloom)
                    } else {
                        spot(0, 2, bloom)
                        spot(1, 1, bloom)
                    }
                    spot(1, -1, leaves[7])
                    spot(0, -1, leaves[7])
                    spot(2, -1, leaves[7])
                    spot(2, 0, leaves[7])
                }
                if (narrow) {
                    bed(edge, start + 1, 1, style + 2)
                    bed(edge, end - 1, -1, style)
                } else if (edge >= 7) {
                    bed(edge - 1, start, 1, style + 1)
                    bed(edge - 2, end, -1, style)
                }
                bed(maxOf(1, grove - 1), start + 2, 1, style)
                bed(if (narrow) 1 else grove, end - 2, -1, style + 1)
                bed(if (narrow) -2 else reach + 1, bench - direction * 3, -direction, style + 2)
                if (reach >= 8) {
                    bed(2, center + direction * 2, -direction, style + 2)
                    bed(reach - 3, center - direction, direction, style)
                }
            }

            // Adjacent crowns and hedges can share a nearest log. Encode the settled native distances.
            for (distance in 1..6) repeat(trunks.size) {
                val p = trunks.removeFirst()
                fun visit(q: CivPosition) {
                    if (get(q) == leaves[7]) {
                        put(q, leaves[distance])
                        trunks.add(q)
                    }
                }
                visit(p.copy(x = p.x - 1)); visit(p.copy(x = p.x + 1))
                visit(p.copy(z = p.z - 1)); visit(p.copy(z = p.z + 1))
                visit(p.copy(y = p.y - 1)); visit(p.copy(y = p.y + 1))
            }
        }
    }
}
