package ru.arc.civs

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.math.abs

/** Authored, pinned work areas; live terrain is still checked before every action. */
internal object CivsWorksiteLayouts {
    class Field(val columns: Set<Pair<Int, Int>>, val bounds: CivBox?,
                val soil: List<CivPosition> = emptyList(), val water: List<CivPosition> = emptyList()) {
        val maxSoilOffset = soil.maxOfOrNull { maxOf(abs(it.x.toLong()), abs(it.y.toLong()), abs(it.z.toLong())) } ?: 0L
    }
    private data class PreviousFarm(val farm: JsonObject, val bounds: CivBox)
    private data class Catalog(val sites: Map<String, JsonObject>, val fields: Map<String, Field>,
        val previousFarms: Map<String, PreviousFarm> = emptyMap())

    @Volatile private var catalog = Catalog(emptyMap(), emptyMap())

    /** Called once by the async catalog owner before resident/city recovery starts. */
    fun installCatalog(values: Map<String, JsonObject>, furniture: Map<String, JsonObject> = emptyMap()) {
        val detached = values.mapValues { it.value.deepCopy() }.toMutableMap()
        val previous = mutableMapOf<String, PreviousFarm>()
        // Only replace the generated exterior square on surveyed payloads. Keep hand-authored layouts intact.
        for (profile in farmBeds) {
            for ((id, hash) in profile.getAsJsonObject("sources").entrySet()) {
                val site = detached[id] ?: continue
                if (site["schematicId"]?.asString != id || site["schematicSha256"] != hash || site["farm"] != profile["before"]) continue
                val old = field(site)
                val bounds = requireNotNull(old.bounds)
                // Each previous field was a filled 9x9 square, including the irrigation column.
                check(bounds.min.y == bounds.max.y && bounds.max.x - bounds.min.x == 8 &&
                    bounds.max.z - bounds.min.z == 8 && old.columns.size == 81)
                previous[id] = PreviousFarm(site.getAsJsonObject("farm"), bounds)
                site.add("farm", profile["farm"].deepCopy())
            }
        }
        furniture.forEach { (id, tavern) ->
            val site = (detached[id] ?: sites[id] ?: JsonObject()).deepCopy()
            site.add("tavern", tavern.deepCopy())
            detached[id] = site
        }
        detached.values.forEach { site -> site.getAsJsonObject("tavern")?.getAsJsonArray("furniture")?.let(CivsTavernFurniture::validate) }
        catalog = Catalog(detached, detached.mapValues { (_, site) -> field(site) }, previous)
    }
    private val farmBeds by lazy {
        checkNotNull(javaClass.getResourceAsStream("/farm-beds.json")).bufferedReader().use {
            JsonParser.parseReader(it).asJsonArray.map { profile -> profile.asJsonObject }
        }
    }

    // Persisted versions must remain readable even when an operator changes the live catalog.
    private val surveyedIds by lazy { farmBeds.flatMapTo(hashSetOf()) { it.getAsJsonObject("sources").keySet() } }
    fun surveyed(id: String): Boolean = id in surveyedIds
    fun newFarmVersion(id: String): Int? = if (id in catalog.previousFarms) CivsFarmFields.BEDS_VERSION else null

    private fun previous(building: CivBuilding): PreviousFarm? =
        if (building.type == BuildingType.FARM && building.farmFieldVersion == null)
            catalog.previousFarms[building.schematicId] else null

    fun previousFarm(building: CivBuilding): JsonObject? = previous(building)?.farm

    /** Preserve pre-survey soil and crops as one exact box, never as new work targets. */
    fun farmProtectionBounds(building: CivBuilding): List<CivBox> = buildList {
        for (soil in field(building) + irrigation(building)) add(CivBox(soil, soil.copy(y = soil.y + 1)))
        previous(building)?.bounds?.let { add(worldBounds(building, it.min, it.max.copy(y = it.max.y + 1))) }
    }

    fun coveredIrrigation(building: CivBuilding): Boolean =
        site(building)?.getAsJsonObject("farm")?.get("coveredIrrigation")?.asBoolean == true

    private val sites: Map<String, JsonObject> by lazy {
        val input = checkNotNull(javaClass.getResourceAsStream("/worksites.json")) { "Missing worksite layouts" }
        val root = input.bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
        require(root["version"].asInt == 1)
        root.getAsJsonObject("sites").entrySet().associate { it.key to it.value.asJsonObject }
    }

    private val fields by lazy { sites.mapValues { (_, site) -> field(site) } }

    private fun field(site: JsonObject): Field {
        val farm = site.getAsJsonObject("farm")
        val soil = farm?.getAsJsonArray("soilCells")?.map(::vector).orEmpty()
        val water = farm?.getAsJsonArray("irrigationCells")?.map(::vector).orEmpty()
        val cells = soil + water
        if (cells.isEmpty()) return Field(emptySet(), null)
        val min = CivPosition(cells.minOf { it.x }, cells.minOf { it.y }, cells.minOf { it.z })
        val max = CivPosition(cells.maxOf { it.x }, cells.maxOf { it.y }, cells.maxOf { it.z })
        return Field(cells.mapTo(hashSetOf()) { it.x to it.z }, CivBox(min, max), soil, water)
    }

    fun site(building: CivBuilding): JsonObject? = catalog.sites[building.schematicId] ?: sites[building.schematicId]

    /** Exterior-only rows attested by the current immutable schematic's worksite. */
    fun forecourt(building: CivBuilding): Map<CivPosition, String> {
        val site = site(building) ?: return emptyMap()
        val rows = site.getAsJsonArray("forecourt") ?: return emptyMap()
        if (building.entrance != point(building, CivPosition(0, 1, 0)) ||
            site["schematicId"].asString != building.schematicId || site["level"].asInt != building.level ||
            site["type"].asString != building.type.name) return emptyMap()
        val bounds = site.getAsJsonObject("schematicBounds")
        if (worldBounds(building, vector(bounds["min"]), vector(bounds["max"])) != building.bounds) return emptyMap()
        return buildMap {
            rows.forEachIndexed { index, row ->
                for (lane in -1..1) {
                    val p = point(building, CivPosition(lane, 0, -index - 1))
                    if (building.control?.let { it.x == p.x && it.z == p.z } != true) put(p, row.asString)
                }
            }
        }
    }

    /** The original forecourt above remains the source contract of already accepted receipts. */
    fun hallRows(building: CivBuilding): Pair<Int, List<String>>? {
        if (building.type != BuildingType.TOWN_HALL) return null
        val site = site(building) ?: return null
        if (site["schematicId"]?.asString != building.schematicId || site["level"]?.asInt != building.level ||
            site["type"]?.asString != building.type.name || building.entrance != point(building, CivPosition(0, 1, 0))) return null
        val bounds = site.getAsJsonObject("schematicBounds") ?: return null
        if (worldBounds(building, vector(bounds["min"]), vector(bounds["max"])) != building.bounds) return null
        val data = site.getAsJsonObject("hallApproach")
        val axis = data?.get("axis")?.asInt ?: 0
        val rows = (data?.getAsJsonArray("rows") ?: site.getAsJsonArray("forecourt"))?.map { it.asString }.orEmpty()
        if (axis !in -1..1 || rows.size > 12 || rows.any { it !in HALL_PAVING }) return null
        return axis to rows
    }

    val HALL_PAVING = setOf("minecraft:dirt_path", "minecraft:cobblestone", "minecraft:stone_bricks")

    private fun authoredField(building: CivBuilding): Field? =
        catalog.fields[building.schematicId] ?: fields[building.schematicId]

    /** Exact family links retain only higher supported cuts, not a history of the whole mine. */
    fun mineFamily(building: CivBuilding): List<Pair<String, Int>> {
        val linked = site(building)?.getAsJsonObject("upgradeSchematics")?.entrySet()?.mapNotNull { (level, id) ->
            level.toIntOrNull()?.takeIf { it in building.level..building.type.maxLevel }?.let { id.asString to it }
        }
        if (linked != null) return linked
        val prefix = building.schematicId.dropLastWhile(Char::isDigit)
        if (building.schematicId != "$prefix${building.level}") return listOf(building.schematicId to building.level)
        return (building.level..building.type.maxLevel).mapNotNull { level ->
            val id = "$prefix$level"
            (id to level).takeIf { site(building.copy(schematicId = id, level = level))?.has("mine") == true }
        }
    }

    fun point(building: CivBuilding, local: CivPosition): CivPosition {
        val (x, z) = when (Math.floorMod(building.rotation / 90, 4)) {
            0 -> local.x to local.z
            1 -> -local.z to local.x
            2 -> -local.x to -local.z
            else -> local.z to -local.x
        }
        return CivPosition(Math.addExact(building.anchor.x, x), Math.addExact(building.anchor.y, local.y), Math.addExact(building.anchor.z, z))
    }

    /** A cardinal rotation maps opposite corners to opposite corners of the exact world envelope. */
    fun worldBounds(building: CivBuilding, first: CivPosition, last: CivPosition): CivBox {
        val a = point(building, first)
        val b = point(building, last)
        return CivBox(CivPosition(minOf(a.x, b.x), minOf(a.y, b.y), minOf(a.z, b.z)),
            CivPosition(maxOf(a.x, b.x), maxOf(a.y, b.y), maxOf(a.z, b.z)))
    }

    fun fieldBounds(building: CivBuilding): CivBox? {
        if (building.farmFieldVersion == CivsFarmFields.VERSION) CivsFarmFields.bounds(building)?.let { return it }
        return authoredField(building)?.bounds?.let { worldBounds(building, it.min, it.max) }
    }

    fun vector(value: com.google.gson.JsonElement): CivPosition = value.asJsonArray.let {
        require(it.size() == 3)
        CivPosition(it[0].asInt, it[1].asInt, it[2].asInt)
    }

    fun points(building: CivBuilding, section: String, key: String): List<CivPosition> =
        site(building)?.getAsJsonObject(section)?.getAsJsonArray(key)?.map { point(building, vector(it)) }.orEmpty()

    /** Local field query; preserves the complete authored field including its water/hay center. */
    fun isField(building: CivBuilding, x: Int, z: Int): Boolean {
        val cells = (if (building.farmFieldVersion == CivsFarmFields.VERSION && CivsFarmFields.supported(building))
            CivsFarmFields.columns(building) else authoredField(building)?.columns)
            ?.takeIf { it.isNotEmpty() } ?: return false
        val local = localColumn(building, x, z)
        return local in cells || previous(building)?.bounds?.let {
            local.first in it.min.x..it.max.x && local.second in it.min.z..it.max.z
        } == true
    }

    private fun localColumn(building: CivBuilding, x: Int, z: Int): Pair<Int, Int> {
        val dx = x - building.anchor.x
        val dz = z - building.anchor.z
        return when (Math.floorMod(building.rotation / 90, 4)) {
            0 -> dx to dz; 1 -> dz to -dx; 2 -> -dx to -dz; else -> -dz to dx
        }
    }

    /** Forestry checks the current soil and its crops at their exact heights. Only expanded farms include water. */
    fun protectsFromForestry(building: CivBuilding, point: CivPosition): Boolean {
        val expanded = building.farmFieldVersion == CivsFarmFields.VERSION
        val y = point.y - building.anchor.y
        if (expanded && CivsFarmFields.supported(building))
            return y in 0..1 && isField(building, point.x, point.z)
        val field = authoredField(building) ?: return false
        val bounds = field.bounds ?: return false
        if (y !in bounds.min.y..bounds.max.y + 1) return false
        val (x, z) = localColumn(building, point.x, point.z)
        if (x !in bounds.min.x..bounds.max.x || z !in bounds.min.z..bounds.max.z) return false
        fun covers(cells: List<CivPosition>) = cells.any { it.x == x && it.z == z && y in it.y..it.y + 1 }
        return covers(field.soil) || expanded && covers(field.water)
    }

    private fun soilField(building: CivBuilding): Field? {
        val expanded = if (building.farmFieldVersion == CivsFarmFields.VERSION) CivsFarmFields.localField(building) else null
        val field = expanded ?: authoredField(building) ?: return null
        if (field.soil.isEmpty()) return null
        // field() transforms every soil cell eagerly. Preserve its checked additions even for an early hit or size query.
        val a = building.anchor
        if (maxOf(abs(a.x.toLong()), abs(a.y.toLong()), abs(a.z.toLong())) + field.maxSoilOffset > Int.MAX_VALUE)
            for (soil in field.soil) point(building, soil)
        return field
    }

    fun soilCount(building: CivBuilding): Int = soilField(building)?.soil?.size ?: 0

    /** A tree scan excludes current soil and its crop, never irrigation or a previous field. */
    fun isSoilOrCrop(building: CivBuilding, point: CivPosition): Boolean {
        val field = soilField(building) ?: return false
        val anchor = building.anchor
        if (abs(point.x.toLong() - anchor.x) > field.maxSoilOffset || abs(point.z.toLong() - anchor.z) > field.maxSoilOffset)
            return false
        val (x, z) = localColumn(building, point.x, point.z)
        for (cell in field.soil) {
            if (cell.x != x || cell.z != z) continue
            val y = anchor.y + cell.y
            if (point.y in y..y + 1) return true
        }
        return false
    }

    fun field(building: CivBuilding): List<CivPosition> = if (building.farmFieldVersion == CivsFarmFields.VERSION &&
        CivsFarmFields.supported(building)) CivsFarmFields.soil(building) else points(building, "farm", "soilCells")
    fun irrigation(building: CivBuilding): List<CivPosition> = if (building.farmFieldVersion == CivsFarmFields.VERSION &&
        CivsFarmFields.supported(building)) CivsFarmFields.water(building) else points(building, "farm", "irrigationCells")
}
