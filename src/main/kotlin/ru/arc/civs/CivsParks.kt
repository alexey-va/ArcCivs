package ru.arc.civs

/** Existing garden and seating schemes, with a walkable approach outside their protected plot. */
internal object CivsParks {
    const val SMALL_PARK = "civs/v2/acacia/decorations-parks-smallpark/cfb1a1b9d54cff3b2cc3/level1"
    const val BENCH = "civs/v2/acacia/decorations-parks-bench/d00b2cf955ffcfd21556/level1"
    private val gardens = setOf(
        SMALL_PARK,
        "civs/v2/ancientathens/decorations-parks-small_park1/6da13a10aa01a84c3f62/level1",
        "civs/v2/ancientathens/decorations-parks-small_park2/e1f66721c8c9b461e16a/level1",
        "civs/v2/ancientathens/decorations-parks-seating_area_rural/5b758eb754505b9445ac/level1",
        "civs/v2/ancientathens/decorations-parks-seating_area_urban/21c098b5330bb0fca4b9/level1",
        "civs/v2/high-magic/decorations-misc-parkbench/a8296dc42db415bab839/level1",
        BENCH,
        "civs/v2/shire/decorations-parks-small/97e2dbaebd2cedd9f611/level1",
    )

    fun isPark(id: String) = id in gardens

    /** Same-style first. Keep one compact alternative for a style with no park or too little space. */
    fun choices(local: List<CivBlueprintChoice>, compact: List<CivBlueprintChoice>): List<CivBlueprintChoice> =
        buildList<CivBlueprintChoice> {
            addAll(local.filter { isPark(it.id) }.sortedBy { it.id == BENCH })
            for (fallback in compact) if (none { it.id == fallback.id }) add(fallback)
            addAll(local.filterNot { isPark(it.id) })
        }.take(32)
}
