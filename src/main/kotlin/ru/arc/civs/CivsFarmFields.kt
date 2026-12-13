package ru.arc.civs

/** Frozen retained-field geometry for the exact authored fields that support a wider two-bed layout. */
internal object CivsFarmFields {
    const val VERSION = 1
    const val BEDS_VERSION = 2

    private class Profile(family: String, revisions: Set<String>, val dx: Int, val dz: Int) {
        private fun point(x: Int, z: Int) = CivPosition(x + dx, 0, z + dz)
        val originalWater = listOf(point(15, -14))
        val originalSoil = (11..19).flatMap { x -> (-18..-10).map { z -> point(x, z) } } - originalWater.toSet()
        val water = buildList { for (z in -21..-7) add(point(15, z)) }
        val soil = buildList { for (x in 11..19) if (x != 15) for (z in -21..-7) add(point(x, z)) }
        val columns = java.util.Collections.unmodifiableSet((soil + water).mapTo(hashSetOf()) { it.x to it.z })
        val draining = originalSoil.filter { it in water }
        val added = (soil + water).filter { it !in originalSoil && it !in originalWater }
        val bounds = CivBox(point(11, -21), point(19, -7))
        val field = CivsWorksiteLayouts.Field(columns, bounds, soil, water)
        val corners = listOf(bounds.min, point(11, -7), point(19, -21), bounds.max)
        val rim = (10..20).flatMap { x -> listOf(point(x, -22), point(x, -6)) } +
            (-21..-7).flatMap { z -> listOf(point(10, z), point(20, z)) }

        val schematicIds = revisions.flatMap { revision ->
            (1..3).map { level -> "$family/$revision/level$level" }
        }
    }

    private val profiles = listOf(
        // The Nordic captures share field and entrance geometry. Only generated exterior gravel changed.
        Profile("civs/v2/nordic/agriculture-horticulture-farmer",
            setOf("c0ad265fc22f522f22f9", "660de08515ed8f6e5b27"), dx = 0, dz = 0),
        Profile("civs/v2/medievaloak/agriculture-horticulture-altfarmer",
            setOf("b2847c45d9139927e715"), dx = 1, dz = 3),
    ).flatMap { profile -> profile.schematicIds.map { it to profile } }.toMap()

    private fun profile(building: CivBuilding): Profile? =
        if (building.type == BuildingType.FARM && building.schematicId.lastOrNull()?.digitToIntOrNull() == building.level)
            profiles[building.schematicId] else null

    private fun world(building: CivBuilding, local: List<CivPosition>): List<CivPosition> =
        local.map { CivsWorksiteLayouts.point(building, it) }

    fun supported(building: CivBuilding): Boolean = profile(building) != null

    fun originalMetadata(building: CivBuilding): Boolean {
        val profile = profile(building) ?: return false
        return CivsWorksiteLayouts.points(building, "farm", "soilCells").toSet() == world(building, profile.originalSoil).toSet() &&
            CivsWorksiteLayouts.points(building, "farm", "irrigationCells") == world(building, profile.originalWater)
    }

    /** An ordinary upgrade keeps its original immutable site journal and its field profile. */
    fun matchesRetainedProfile(retained: CivBuilding, active: CivBuilding): Boolean =
        retained.level <= active.level && profile(active)?.let { it === profile(retained) } == true &&
            originalMetadata(retained)

    fun localField(building: CivBuilding): CivsWorksiteLayouts.Field? = profile(building)?.field
    fun columns(building: CivBuilding): Set<Pair<Int, Int>> = requireNotNull(profile(building)).columns
    fun soil(building: CivBuilding): List<CivPosition> = world(building, requireNotNull(profile(building)).soil)
    fun water(building: CivBuilding): List<CivPosition> = world(building, requireNotNull(profile(building)).water)
    fun hydrates(water: CivPosition, soil: CivPosition): Boolean = water.y == soil.y &&
        kotlin.math.abs(water.x.toLong() - soil.x) <= 4 && kotlin.math.abs(water.z.toLong() - soil.z) <= 4

    fun draining(building: CivBuilding): Set<CivPosition> = world(building, requireNotNull(profile(building)).draining).toSet()
    fun added(building: CivBuilding): List<CivPosition> = world(building, requireNotNull(profile(building)).added)
    fun corners(building: CivBuilding): List<CivPosition> = world(building, requireNotNull(profile(building)).corners)
    fun bounds(building: CivBuilding): CivBox? = profile(building)?.bounds?.let {
        CivsWorksiteLayouts.worldBounds(building, it.min, it.max)
    }
    fun rim(building: CivBuilding): List<CivPosition> = world(building, requireNotNull(profile(building)).rim)

    fun validReference(city: Settlement, building: CivBuilding): Boolean = when (building.farmFieldVersion) {
        null -> true
        BEDS_VERSION -> building.type == BuildingType.FARM && building.schematicId.endsWith("/level${building.level}") &&
            CivsWorksiteLayouts.surveyed(building.schematicId)
        VERSION -> supported(building) && building.phase != BuildingPhase.SITE &&
            city.autonomy != null && city.inventory?.mode == CivStorageMode.PHYSICAL &&
            corners(building).all { city.contains(it.x, it.z) }
        else -> false
    }
}
