package ru.arc.civs

import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.api.ArcSchematicSnapshot

/** Source-local changes only. Existing construction always replays its own immutable capture. */
internal object CivsBlueprintInteriors {
    fun schematic(building: CivBuilding, source: ArcSchematicSnapshot, dataVersion: Int): ByteArray? {
        if (source.volume > 65_536 || maxOf(source.sizeX, source.sizeY, source.sizeZ) > 256) return null
        val changes = when (building.type) {
            BuildingType.WAREHOUSE -> storage(CivsAuthoredInterior(building, source, setOf("barrel", "chest", "trapped_chest")))
            BuildingType.TAVERN -> tables(source, CivsTavernFurniture.records(building))
            BuildingType.DECORATION -> if (building.schematicId == CivsParks.SMALL_PARK) civsParkLayout(source) else return null
            else -> return null
        }
        if (changes.isEmpty()) return null
        fun ArcSchematicPoint.position() = CivPosition(x, y, z)
        val cells = source.blocks().associate { it.position.position() to (changes[it.position] ?: it.blockData) }
        return civsGeneratedSchematic(CivBox(source.minimum.position(), source.maximum.position()), source.origin.position(), cells, dataVersion)
    }

    private val directions = mapOf("north" to (0 to -1), "east" to (1 to 0), "south" to (0 to 1), "west" to (-1 to 0))
    private fun ArcSchematicPoint.step(direction: Pair<Int, Int>) = copy(x = x + direction.first, z = z + direction.second)

    /** Straight banks face a common walkable aisle. Keep every holder, including each existing double chest pair. */
    internal fun storage(interior: CivsAuthoredInterior): Map<ArcSchematicPoint, String> {
        val states = interior.cells.filter { cell ->
            (cell.blockData.startsWith("minecraft:chest[") || cell.blockData.startsWith("minecraft:barrel[")) &&
                civsRetainContainerState(cell.blockData) && "open=true" !in cell.blockData &&
                cell.blockData.substringAfter("facing=").substringBefore(',') in directions
        }.associate { it.position to it.blockData }
        val remaining = states.keys.toMutableSet()
        val changes = mutableMapOf<ArcSchematicPoint, String>()
        while (remaining.isNotEmpty()) {
            val row = mutableListOf(remaining.first())
            remaining.remove(row.first())
            var i = 0
            while (i < row.size) {
                val p = row[i++]
                for (offset in directions.values) {
                    val q = p.step(offset)
                    if (remaining.remove(q)) row += q
                }
            }
            if (row.size < 2) continue
            val alongX = row.all { it.z == row.first().z }
            if (!alongX && !row.all { it.x == row.first().x }) continue
            val sides = if (alongX) listOf("south", "north") else listOf("east", "west")
            fun accessible(p: ArcSchematicPoint) = p in interior.reachable || p.copy(y = p.y - 1) in interior.reachable
            val possible = sides.filter { side -> row.all { accessible(it.step(directions.getValue(side))) } }
            // In mixed rows the barrels are fixed work surfaces. Double chest halves always stay paired.
            val hasChest = row.any { states.getValue(it).startsWith("minecraft:chest[") }
            val fixed = row.mapNotNull { p -> states.getValue(p).takeIf {
                "type=left" in it || "type=right" in it || hasChest && it.startsWith("minecraft:barrel[")
            }?.substringAfter("facing=")?.substringBefore(',') }.distinct()
            val facing = when {
                fixed.isNotEmpty() -> fixed.singleOrNull()?.takeIf { it in possible }
                possible.size == 1 -> possible.single()
                else -> possible.singleOrNull { face -> row.count { "facing=$face," in states.getValue(it) } > row.size / 2 }
            } ?: continue
            // A one-block service gap may separate a matching end unit from a long rack.
            if (row.size >= 3) {
                val axis = if (alongX) listOf("east", "west") else listOf("north", "south")
                for (side in axis) {
                    val step = directions.getValue(side)
                    val end = row.firstOrNull { it.step(step) !in states } ?: continue
                    val gap = end.step(step)
                    val p = gap.step(step)
                    val state = states[p] ?: continue
                    if (state.substringBefore('[') != states.getValue(end).substringBefore('[') ||
                        "type=left" in state || "type=right" in state || directions.values.any { p.step(it) in states }) continue
                    if (accessible(gap) && accessible(p.step(directions.getValue(facing)))) row += p
                }
            }
            for (p in row) {
                val state = states.getValue(p)
                if ("facing=$facing," !in state) changes[p] = state.substringBefore("facing=") + "facing=$facing," + state.substringAfter(',')
            }
        }
        return changes
    }

    /** In the affected dining rooms a wool cube sits at eye height above the carpet or empty chair gap.
     * Exchange the two cells, reusing the carpet as a tablecloth, for every matching pair in that room. */
    internal fun tables(source: ArcSchematicSnapshot, records: List<CivTavernFurniture>): Map<ArcSchematicPoint, String> {
        val table = records.singleOrNull { it.kind == "table" } ?: return emptyMap()
        val wool = CivsTavernFurniture.raisedWool(table.state) ?: return emptyMap()
        val center = ArcSchematicPoint(source.origin.x + table.local.x, source.origin.y + table.local.y, source.origin.z + table.local.z)
        fun state(p: ArcSchematicPoint) = if (p.x in source.minimum.x..source.maximum.x && p.y in source.minimum.y..source.maximum.y &&
            p.z in source.minimum.z..source.maximum.z) source.blockAt(p.x, p.y, p.z).blockData else null
        if (state(center) != table.state) return emptyMap()
        val floor = state(center.copy(y = center.y - 1))
        if (floor !in setOf("minecraft:cobblestone", "minecraft:stone_bricks", "minecraft:smooth_sandstone",
                "minecraft:spruce_slab[type=top,waterlogged=false]")) return emptyMap()
        val changes = mutableMapOf<ArcSchematicPoint, String>()
        for (cell in source.blocks()) {
            val top = cell.position
            if (cell.blockData != wool || top.y != center.y + 1) continue
            val p = top.copy(y = center.y)
            val base = state(p) ?: continue
            if (CivsTavernFurniture.raisedWool(base) != wool || state(p.copy(y = p.y - 1)) != floor) continue
            fun chair(side: String) = state(p.step(directions.getValue(side)))?.endsWith(
                "_stairs[facing=$side,half=bottom,shape=straight,waterlogged=false]") == true
            if (!(chair("north") && chair("south") || chair("west") && chair("east"))) continue
            changes[p] = wool
            changes[top] = base
        }
        if (center !in changes) return emptyMap()
        if (table.state == "minecraft:air") {
            // Frontier's two pairs share one long tabletop. Reuse its leg as a pendant for a spare bar light.
            val middle = center.copy(z = center.z + 1)
            val top = middle.copy(y = middle.y + 1)
            val hook = middle.copy(y = middle.y + 2)
            val light = hook.copy(x = hook.x - 4, z = hook.z + 1)
            val post = state(middle) ?: return emptyMap()
            val lamp = state(light) ?: return emptyMap()
            if (middle.copy(z = middle.z + 1) !in changes || !post.startsWith("minecraft:birch_fence[") ||
                state(top) != wool || state(hook) != "minecraft:air" || lamp != "minecraft:lantern[hanging=true,waterlogged=false]" ||
                state(hook.copy(y = hook.y + 1)) !in setOf("minecraft:stripped_oak_log[axis=z]", "minecraft:smooth_quartz")) return emptyMap()
            changes[middle] = wool
            changes[top] = lamp
            changes[hook] = post
            changes[light] = "minecraft:air"
        }
        return changes
    }
}
