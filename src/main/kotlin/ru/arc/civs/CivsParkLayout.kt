package ru.arc.civs

import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.api.ArcSchematicSnapshot

/** Local to the Acacia garden. Preserve the footing, both entrance rows and the original paste markers. */
internal fun civsParkLayout(source: ArcSchematicSnapshot): Map<ArcSchematicPoint, String> {
    val min = source.minimum
    fun point(x: Int, y: Int, z: Int) = ArcSchematicPoint(min.x + x, min.y + y, min.z + z)
    if (source.sizeX != 10 || source.sizeY != 7 || source.sizeZ != 11 || source.origin != point(6, 1, 11) ||
        source.blockAt(min.x + 7, min.y + 2, min.z + 10).blockData != "minecraft:structure_void") return emptyMap()
    val changes = mutableMapOf<ArcSchematicPoint, String>()
    for (cell in source.blocks()) {
        if (cell.position.y < min.y + 2 || cell.isBarrier || cell.isAir || cell.blockData == "minecraft:structure_void") continue
        when (cell.blockData.substringBefore('[')) {
            "minecraft:acacia_stairs", "minecraft:acacia_leaves", "minecraft:acacia_fence", "minecraft:torch" ->
                changes[cell.position] = "minecraft:air"
            else -> return emptyMap()
        }
    }
    fun put(x: Int, y: Int, z: Int, state: String) { changes[point(x, y, z)] = "minecraft:$state" }
    // A dirt path bends from the south approach to the west. Gravel joins the seating on the higher, level surface.
    val ground = listOf("ggg+++gggg", "gg++++ddgg", "ggd++ddggg", "ggd.+++g+g", ".....+++dg",
        "d++...++dg", "gddd..++gg", "g+ggg..d+g", "gg+gg+..gg")
    val surfaces = mapOf('g' to "grass_block[snowy=false]", 'd' to "dirt", '.' to "dirt_path", '+' to "gravel")
    ground.forEachIndexed { z, row -> row.forEachIndexed { x, key -> put(x, 1, z, surfaces.getValue(key)) } }

    fun seat(x: Int, z: Int, back: String) = put(x, 2, z, "acacia_stairs[facing=$back,half=bottom,shape=straight,waterlogged=false]")
    for (x in 1..3) seat(x, 6, "south")
    for (x in 5..6) seat(x, 2, "north")
    for (z in 4..5) seat(8, z, "east")
    for ((x, z) in listOf(0 to 5, 7 to 7)) {
        for (y in 2..3) put(x, y, z, "acacia_fence[east=false,north=false,south=false,waterlogged=false,west=false]")
        put(x, 4, z, "torch")
    }
    for (y in 2..4) put(2, y, 3, "acacia_log[axis=y]")
    put(3, 4, 3, "acacia_log[axis=x]")
    fun leaves(x: Int, y: Int, z: Int, distance: Int) = put(x, y, z, "acacia_leaves[distance=$distance,persistent=true,waterlogged=false]")
    // Distances to the branch are encoded so the canopy also matches the settled native states.
    for ((x, z) in listOf(1 to 3, 3 to 4, 4 to 3)) leaves(x, 4, z, 1)
    for ((z, row) in listOf("322 ", "2112", " 22 ").withIndex()) {
        row.forEachIndexed { x, distance -> if (distance != ' ') leaves(x + 1, 5, z + 2, distance.digitToInt()) }
    }
    for (x in 2..3) leaves(x, 6, 3, 2)
    for ((x, z) in listOf(6 to 1, 7 to 1, 1 to 7, 2 to 8, 8 to 7)) leaves(x, 2, z, 7)
    put(3, 2, 7, "poppy")
    put(7, 2, 2, "poppy")
    put(8, 2, 8, "dandelion")
    return changes
}
