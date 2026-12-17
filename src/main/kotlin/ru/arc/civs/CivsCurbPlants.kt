package ru.arc.civs

/** Plants rooted on a flat sidewalk. Deliberately separate from the soil and snow
 * rules for arbitrary cuts, foundations and garden beds. No BlockData parsing here. */
internal object CivsCurbPlants {
    private val singles = setOf("bush", "firefly_bush", "dead_bush", "short_grass", "short_dry_grass",
        "tall_dry_grass", "fern", "closed_eyeblossom", "open_eyeblossom", "dandelion", "poppy",
        "blue_orchid", "allium", "azure_bluet", "red_tulip", "orange_tulip", "white_tulip", "pink_tulip",
        "oxeye_daisy", "cornflower", "lily_of_the_valley", "moss_carpet").mapTo(hashSetOf()) { "minecraft:$it" }.apply {
        // Only a flat base is independent of the neighbouring wall and a possible upper block.
        add("minecraft:pale_moss_carpet[bottom=true,east=none,north=none,south=none,west=none]")
        for (face in listOf("north", "east", "south", "west")) for (n in 1..4) {
            add("minecraft:leaf_litter[facing=$face,segment_amount=$n]")
            add("minecraft:pink_petals[facing=$face,flower_amount=$n]")
            add("minecraft:wildflowers[facing=$face,flower_amount=$n]")
        }
    }
    private val pairs = listOf("tall_grass", "large_fern", "rose_bush", "peony", "sunflower", "lilac")
        .associate { "minecraft:$it[half=lower]" to "minecraft:$it[half=upper]" }
    private val tips = pairs.values.toHashSet()

    fun single(state: String) = state in singles
    fun tip(base: String) = pairs[base]
    fun upper(state: String) = state in tips
    fun grounded(state: String) = single(state) || state in pairs || upper(state)
    fun curb(column: CivTerraformColumn) =
        column.streetEdge?.surface == CivsRoadCurb.STONE && column.surfaceY == column.groundY

    fun clearing(column: CivTerraformColumn, y: Int, state: String): Boolean {
        if (!curb(column)) return false
        return when (y - column.groundY) {
            1 -> single(state) || state in pairs
            2 -> upper(state)
            else -> false
        }
    }

    /** A cover edit newly permitted on the curb cannot be replayed as an
     * independent cut. Sign both halves, in removal order, and the same floor. */
    fun validate(cells: List<CivPlanBlock>, index: Int, edges: Set<CivPosition>) {
        val cell = cells[index]
        if (cell.after != "minecraft:air" || CivsAutonomousTerraform.hallCover(cell.before) ||
            !grounded(cell.before)) return
        val first = if (upper(cell.before)) index + 1 else index
        val base = requireNotNull(cells.getOrNull(first))
        val p = base.position
        require(p in edges && base.after == "minecraft:air")
        val tip = tip(base.before)
        if (tip != null) {
            val top = p.copy(y = p.y + 1)
            require(top in edges && cells.getOrNull(first - 1) == CivPlanBlock(top, tip, "minecraft:air"))
        } else require(first == index && single(base.before))
        val floor = requireNotNull(cells.getOrNull(first + 1))
        require(floor.position in edges && floor.position == p.copy(y = p.y - 1) &&
            floor.after == CivsRoadCurb.STONE && CivsPlatformEdge.stableSoil(floor.before))
    }
}
