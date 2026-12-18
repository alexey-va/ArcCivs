package ru.arc.civs

import com.google.gson.Gson
import java.util.UUID
import kotlin.math.abs

enum class CivPlatformEdgeFace { NORTH, EAST, SOUTH, WEST, APRON, HALL_VERGE, STREET, CURB }

data class CivPlatformEdgeWindow(val face: CivPlatformEdgeFace, val first: Int, val last: Int, val maxJoinStep: Int = 1,
    val contour: Boolean? = null, val streetCut: Boolean? = null, val slope: Boolean? = null,
    // Omitted on the original STREET receipts. Their ordered pages must replay without any new positions.
    val landings: Boolean? = null,
    // Preserve the original and the landing-only page order for already journaled repairs.
    val sharedRoutes: Boolean? = null,
    // Opt in to lifting one layer of snow over each eligible bed in the same receipt.
    val snow: Boolean? = null,
    // Preserve the original order of every STREET page saved before refitted plots were eligible.
    val retainedOwners: Boolean? = null,
    // Preserve the exact lane order and digest of already signed refit-only pages.
    val sharedEntries: Boolean? = null,
    // Older pages omit shared junctions whose through street also serves other plots.
    val throughEntries: Boolean? = null) {
    internal val roadBank: Boolean get() = slope == true
    internal val terrace: Boolean get() = streetCut == true
    internal val apron: Boolean get() = face == CivPlatformEdgeFace.APRON
    internal val hallVerge: Boolean get() = face == CivPlatformEdgeFace.HALL_VERGE
    internal val finishStreet: Boolean get() = face == CivPlatformEdgeFace.STREET
    internal val curb: Boolean get() = face == CivPlatformEdgeFace.CURB
    internal val streetPage: Boolean get() = finishStreet || curb
    internal val curved: Boolean get() = contour == true
    internal fun axis(p: CivPosition) = if (face == CivPlatformEdgeFace.NORTH || face == CivPlatformEdgeFace.SOUTH) p.x else p.z

    // Include the corner where a paid face ends. The perpendicular edge must already provide
    // a stable join. The window stays inside the same 24-ray survey and transaction budgets.
    internal fun axes(building: CivBuilding): IntRange {
        if (!curved) return first..last
        val start = if (first == axis(building.bounds.min)) first - CivsSlopeContour.REACH else first
        val end = if (last == axis(building.bounds.max)) last + CivsSlopeContour.REACH else last
        return start..end
    }

    // Existing Hall contours keep their saved shape, including fills and straight rays.
    internal fun joinedCut(building: CivBuilding) = curved && building.type != BuildingType.TOWN_HALL

    internal fun contourBand(building: CivBuilding, p: CivPosition): Int {
        if (!joinedCut(building)) return CivsSlopeContour.distance(building.bounds, p.x, p.z)
        val box = building.bounds
        val dx = abs(p.x.toLong() - p.x.coerceIn(box.min.x, box.max.x))
        val dz = abs(p.z.toLong() - p.z.coerceIn(box.min.z, box.max.z))
        return minOf(dx + dz, CivsSlopeContour.REACH.toLong()).toInt()
    }

    /** A cut in this quadrant is justified only by two finished, matching, straight slopes. */
    internal fun joinWitnesses(building: CivBuilding): Map<CivPosition, String> {
        if (!joinedCut(building)) return emptyMap()
        val left = first == axis(building.bounds.min)
        val edge = if (left) first else last
        val sign = if (left) -1 else 1
        return buildMap {
            put(point(building, edge, 0), CivsEntrancePath.GRASS)
            for (dy in 1..3) put(point(building, edge, 0, building.anchor.y + dy), "minecraft:air")
            for (step in 1..CivsSlopeContour.REACH - 2) {
                val y = building.anchor.y + step
                for (p in listOf(point(building, edge, step, y), point(building, edge + sign * step, 0, y))) {
                    put(p, CivsEntrancePath.GRASS)
                    for (dy in 1..3) put(p.copy(y = y + dy), "minecraft:air")
                }
            }
        }
    }

    /** The perpendicular end of a new ray must meet land too, including after a restart. */
    internal fun verifyJoin(floors: Map<Long, CivPosition>, state: (CivPosition) -> String) {
        for (floor in floors.values) for (near in CivsPlatformEdge.neighbors(floor)) {
            if (civsTerrainKey(near.x, near.z) in floors) continue
            val top = (1 downTo -1).map { near.copy(y = near.y + it) }.firstOrNull {
                CivsPlatformEdge.stableSoil(state(it))
            } ?: throw CivsRejection("platform-edge-no-join")
            val cover = state(top.copy(y = top.y + 1))
            val lower = if (top.y < floor.y) top else floor
            edgeRequire((cover == "minecraft:air" || cover == CivsPlatformEdge.THIN_SNOW) &&
                state(top.copy(y = top.y + 2)) == "minecraft:air" &&
                (top.y == floor.y || state(lower.copy(y = lower.y + 3)) == "minecraft:air"), "platform-edge-no-join", near)
        }
    }

    internal fun check(building: CivBuilding) {
        edgeRequire(landings == null || landings && finishStreet, "platform-edge-window")
        edgeRequire(sharedRoutes == null || sharedRoutes && landings == true && finishStreet, "platform-edge-window")
        edgeRequire(throughEntries == null || throughEntries && sharedEntries == true, "platform-edge-window")
        edgeRequire(sharedEntries == null || sharedEntries && retainedOwners == true, "platform-edge-window")
        edgeRequire(retainedOwners == null || retainedOwners && sharedRoutes == true, "platform-edge-window")
        edgeRequire(snow == null || snow && sharedRoutes == true &&
            last.toLong() - first + 1 in 1..CivsPlatformEdge.WRITES / 2, "platform-edge-window")
        if (curb) {
            edgeRequire(building.type == BuildingType.TOWN_HALL && slope == null && contour == null &&
                streetCut == null && maxJoinStep == 1 && first >= 0 && last <= 65535 &&
                last.toLong() - first + 1 in 1..CivsCurbGaps.LIMIT, "platform-edge-window")
            return
        }
        if (slope != null) {
            edgeRequire(roadBank && contour == null && streetCut == null && maxJoinStep == 1 &&
                building.type == BuildingType.TOWN_HALL && last.toLong() - first + 1 in 6..26, "platform-edge-window")
            CivsStreetBank.checkAxis(building, this)
            return
        }
        if (finishStreet) {
            edgeRequire(building.type == BuildingType.TOWN_HALL && contour == null && streetCut == null && maxJoinStep == 1 &&
                first >= 0 && last <= 65_535 && last.toLong() - first + 1 in 1..96, "platform-edge-window")
            return
        }
        edgeRequire(streetCut == null || terrace && !apron && !hallVerge && contour == null &&
            maxJoinStep == 2 && !building.type.isInfrastructure && building.type != BuildingType.TOWN_HALL, "platform-edge-window")
        if (hallVerge) {
            edgeRequire(building.type == BuildingType.TOWN_HALL && building.entrance.y == building.anchor.y + 1 &&
                maxJoinStep == 1 && contour == null &&
                (first == 0 && last in 2..4 || last == 0 && first in -4..-2), "platform-edge-window")
            return
        }
        val oneCorner = (first == axis(building.bounds.min)) xor (last == axis(building.bounds.max))
        edgeRequire(contour == null || curved && !apron && (!joinedCut(building) || oneCorner) &&
            maxJoinStep == 1 && axes(building).let { it.last.toLong() - it.first + 1 in 4..24 }, "platform-edge-window")
        if (apron) {
            edgeRequire(first == -1 && last == 1 && maxJoinStep == 1 && building.entrance.y == building.anchor.y + 1 &&
                !building.type.isInfrastructure && building.type != BuildingType.TOWN_HALL, "platform-edge-window")
            return
        }
        val box = building.bounds
        val span = if (face == CivPlatformEdgeFace.NORTH || face == CivPlatformEdgeFace.SOUTH)
            box.min.x..box.max.x else box.min.z..box.max.z
        edgeRequire(first in span && last in span && last.toLong() - first + 1 in 4..24 && maxJoinStep in 1..3, "platform-edge-window")
    }

    internal fun point(building: CivBuilding, axis: Int, distance: Int, y: Int = building.anchor.y): CivPosition {
        val box = building.bounds
        return when (face) {
            CivPlatformEdgeFace.STREET, CivPlatformEdgeFace.CURB -> throw CivsRejection("platform-edge-window")
            CivPlatformEdgeFace.NORTH -> CivPosition(axis, y, box.min.z - distance)
            CivPlatformEdgeFace.EAST -> CivPosition(box.max.x + distance, y, axis)
            CivPlatformEdgeFace.SOUTH -> CivPosition(axis, y, box.max.z + distance)
            CivPlatformEdgeFace.WEST -> CivPosition(box.min.x - distance, y, axis)
            CivPlatformEdgeFace.APRON, CivPlatformEdgeFace.HALL_VERGE -> {
                val front = CivsAutonomousGeometry.frontage(building)
                CivPosition(building.entrance.x + front.x * (distance + 1) + front.z * axis, y,
                    building.entrance.z + front.z * (distance + 1) - front.x * axis)
            }
        }
    }

    internal val reach: Int get() = when {
        apron -> 3
        hallVerge -> 5
        terrace -> CivsStreetCut.FAR_LANE
        maxJoinStep == 1 -> CivsPlatformEdge.REACH
        else -> 4
    }

    internal fun samples(building: CivBuilding): List<CivPosition> = buildList {
        val ground = building.anchor.y
        val heights = when {
            apron -> ground - 2..ground + 3
            hallVerge -> ground - CivsPlatformEdge.HEIGHT..ground + 3
            else -> ground - CivsPlatformEdge.HEIGHT..ground + CivsPlatformEdge.HEIGHT + 3
        }
        val span = axes(building)
        for (axis in span.first - 1..span.last + 1) for (distance in 0..reach)
            for (y in heights)
                add(point(building, axis, distance, y))
    }
}

/** Only immutable native observations cross the world scan boundary. */
internal data class CivPlatformEdgeCell(val data: String, val support: Boolean, val clear: Boolean, val dry: Boolean) {
    val type: String get() = data.substringBefore('[')
}

data class CivPlatformEdgeWitness(val position: CivPosition, val state: String)

data class CivPlatformEdgeReceipt(
    val buildingId: UUID,
    val window: CivPlatformEdgeWindow,
    val sourceId: UUID,
    val sourceProof: String,
    val cut: Boolean,
    val profiles: List<List<CivPosition>>,
    val witnesses: List<CivPlatformEdgeWitness>,
    val cells: List<CivPlanBlock>,
) {
    internal fun detached() =
        copy(profiles = profiles.map { it.toList() }, witnesses = witnesses.toList(), cells = cells.toList())

    internal fun validated(city: Settlement) {
        val building = CivsPlatformEdge.building(city, buildingId)
        window.check(building)
        edgeRequire(sourceId == CivsWarehouseRefit.retainedPlanId(building) && sourceProof.matches(CivsPlatformEdge.PROOF),
            "platform-edge-source")
        val span = window.axes(building)
        edgeRequire((cut || window.maxJoinStep == 1) &&
            (if (window.curved || window.streetPage) profiles.size in 1..span.count() else profiles.size == span.count()) &&
            cells.size in 1..CivsPlatformEdge.WRITES && witnesses.size in 1..CivsPlatformEdge.WITNESSES, "platform-edge-size")
        val changes = cells.associateBy { it.position }
        val observed = witnesses.associateBy { it.position }
        edgeRequire(changes.size == cells.size && observed.size == witnesses.size &&
            changes.keys.none { it in observed }, "platform-edge-proof")
        if (window.roadBank) {
            val rim = profiles.map { it.firstOrNull() ?: throw CivsRejection("platform-edge-proof") }
            val replay = CivsStreetBank.shape(building, window, sourceId, sourceProof, rim) { p ->
                changes[p]?.before ?: observed[p]?.state ?: throw CivsRejection("platform-edge-proof")
            }
            edgeRequire(this == replay, "platform-edge-proof")
            return
        }
        if (window.curb) return CivsCurbGaps.validate(this)
        if (window.finishStreet) {
            CivsStreetFinish.validate(city.style, building, this)
            return
        }
        if (window.hallVerge) {
            val rim = profiles.map { it.firstOrNull() ?: throw CivsRejection("platform-edge-proof") }
            val expected = CivsHallVerge.shape(city, building, window, sourceId, sourceProof, rim) { p ->
                changes[p]?.before ?: observed[p]?.state ?: throw CivsRejection("platform-edge-proof")
            }
            edgeRequire(this == expected, "platform-edge-proof")
            return
        }
        if (window.apron) {
            val expected = CivsRetiredApron.shape(city, building, window, sourceId, sourceProof) { p ->
                observed[p]?.state ?: throw CivsRejection("platform-edge-proof")
            }
            edgeRequire(this == expected, "platform-edge-proof")
            return
        }
        val allowed = hashMapOf<Long, CivPosition>()
        val used = hashSetOf<CivPosition>()
        val changedColumns = cells.mapTo(hashSetOf()) { civsTerrainKey(it.position.x, it.position.z) }
        val direction = if (cut) 1 else -1
        if (window.joinedCut(building)) {
            edgeRequire(cut, "platform-edge-source")
            for ((p, state) in window.joinWitnesses(building)) {
                edgeRequire(observed[p]?.state == state, "platform-edge-proof", p)
                used += p
            }
        }
        if (window.terrace) {
            edgeRequire(cut && profiles.all { it.size == 4 }, "platform-edge-profile")
            CivsStreetCut.validate(window, building, profiles, witnesses, used)
        }
        var previousAxis = Long.MIN_VALUE
        for ((index, profile) in profiles.withIndex()) {
            edgeRequire(profile.size in 3..window.reach + 1, "platform-edge-profile")
            val axis = if (window.curved) window.axis(profile.first()) else window.first + index
            edgeRequire(axis in span && axis > previousAxis &&
                (!window.joinedCut(building) || axis !in window.first..window.last), "platform-edge-profile")
            previousAxis = axis.toLong()
            val before = allowed.size
            for ((distance, floor) in profile.withIndex()) {
                edgeRequire(floor == window.point(building, axis, distance, floor.y) &&
                    city.contains(floor.x, floor.z) && abs(floor.y.toLong() - building.anchor.y) <= CivsPlatformEdge.HEIGHT,
                    "platform-edge-profile")
                if (distance == 0) {
                    if (axis in window.first..window.last) edgeRequire(floor.y == building.anchor.y, "platform-edge-profile")
                    else edgeRequire(window.curved && CivsPlatformEdge.meetsCorner(building, floor, direction),
                        "platform-edge-profile")
                } else {
                    val delta = floor.y - profile[distance - 1].y
                    val last = distance == profile.lastIndex
                    edgeRequire(if (window.terrace) delta in 1..2
                        else if (last) delta in -1..1 || cut && delta in 2..window.maxJoinStep
                        else if (window.curved) delta in -1..1 else delta == direction, "platform-edge-profile")
                    val key = civsTerrainKey(floor.x, floor.z)
                    if (!last && window.curved) {
                        val band = window.contourBand(building, floor)
                        edgeRequire(band in 1 until CivsSlopeContour.REACH &&
                            floor.y == building.anchor.y + direction * band, "platform-edge-profile")
                    }
                    if (!last && (!window.curved || key in changedColumns)) allowed[key] = floor
                }
                // Validate the witnessed floor and the walking clearance, including the rise into the next tile.
                for (dy in 0..CivsPlatformEdge.clearance(profile, distance)) {
                    val p = floor.copy(y = floor.y + dy)
                    edgeRequire(p in changes || p in observed, "platform-edge-proof")
                    used += p
                }
            }
            edgeRequire(allowed.size > before, "platform-edge-profile")
        }
        if (window.joinedCut(building)) window.verifyJoin(allowed) { p ->
            used += p
            changes[p]?.after ?: observed[p]?.state ?: throw CivsRejection("platform-edge-proof")
        }
        for (cell in cells) {
            val p = cell.position
            val floor = allowed[civsTerrainKey(p.x, p.z)] ?: throw CivsRejection("platform-edge-proof")
            edgeRequire(CivsPlatformEdge.validChange(cell, floor, cut), "platform-edge-material")
            for (neighbor in CivsPlatformEdge.neighbors(p)) {
                edgeRequire(neighbor in changes || neighbor in observed, "platform-edge-proof")
                used += neighbor
            }
        }
        for ((column, group) in cells.groupBy { civsTerrainKey(it.position.x, it.position.z) }) {
            val floor = allowed.getValue(column)
            val levels = group.map { it.position.y }.sorted()
            edgeRequire(levels.last() - levels.first() + 1 == levels.size &&
                group.map { it.position.y } == (if (cut) levels.reversed() else levels) &&
                (if (cut) levels.first() == floor.y || levels.first() == floor.y + 1 else levels.last() == floor.y),
                "platform-edge-profile")
            if (cut) {
                val above = CivsPlatformEdge.cutRoot(group)
                if (window.terrace) {
                    val profile = profiles[window.axis(floor) - window.first]
                    val old = above.copy(y = above.y - 1)
                    edgeRequire((floor != profile[1] || old.y - building.anchor.y >= 4) &&
                        abs(old.y - profile.last().y) <= 1 && CivsStreetCut.turf(changes.getValue(old).before) &&
                        (changes[floor]?.after ?: observed[floor]?.state) == CivsEntrancePath.GRASS,
                        "platform-edge-proof", old)
                }
                val removed = changes[above]
                if (removed == null) {
                    edgeRequire(observed[above]?.state?.let(CivsPlatformEdge::safeCeiling) == true, "platform-edge-proof")
                } else {
                    val ceiling = above.copy(y = above.y + 1)
                    // Legacy grass receipts can lack a separate ceiling witness. Snow never can.
                    if (window.terrace || removed.before == CivsPlatformEdge.THIN_SNOW || ceiling in observed) {
                        edgeRequire(observed[ceiling]?.state?.let(CivsPlatformEdge::safeCeiling) == true, "platform-edge-proof")
                        used += ceiling
                    }
                }
                used += above
            } else {
                val base = floor.copy(y = levels.first() - 1)
                edgeRequire(base in observed, "platform-edge-proof")
                used += base
            }
        }
        edgeRequire(allowed.keys == changedColumns &&
            observed.keys.all { it in used } && witnesses.all { it.state.length in 1..CivsStore.MAX_BLOCK_STATE_CHARS },
            "platform-edge-proof")
    }

    internal fun proof(city: Settlement): String = CivsPlatformEdge.digest(listOf(city.id, city.worldId, city.owner, this))

    internal fun verifyRims(building: CivBuilding, source: CivPlatformEdgeSource) {
        if (window.roadBank) {
            edgeRequire(profiles.map { it.first() } == source.verge, "platform-edge-source")
            val actual = witnesses.associate { it.position to it.state }
            CivsStreetCut.verify(source.street) { p -> actual[p] ?: throw CivsRejection("platform-edge-proof") }
            return
        }
        if (window.curb) return CivsCurbGaps.verify(source, this)
        if (window.finishStreet) {
            val floors = CivsStreetFinish.floors(this)
            val edited = floors.mapTo(hashSetOf()) { it.position }
            edgeRequire(source.lanes.filter { it in edited } == floors.map { it.position } &&
                witnesses.drop(floors.size) == CivsStreetFinish.routeWitnesses(source, floors), "platform-edge-source")
            return
        }
        if (window.apron) return
        if (window.hallVerge) {
            edgeRequire(profiles.map { it.first() } == source.verge, "platform-edge-source")
            return
        }
        if (window.terrace) CivsStreetCut.verify(source.street) { p ->
            witnesses.singleOrNull { it.position == p }?.state ?: throw CivsRejection("platform-edge-street")
        }
        val grade = building.anchor.y
        for (profile in profiles) {
            val axis = window.axis(profile.first())
            val edge = axis.coerceIn(window.first, window.last)
            val evidence = CivsPlatformEdge.rimEvidence(source, edge, grade, cut, window.curved)
            if (evidence.size == 1) {
                val single = cells.singleOrNull { window.axis(it.position) == axis }
                edgeRequire(axis == edge && single?.position == window.point(building, axis, 1, grade - 1),
                    "platform-edge-source", profile.first())
            }
        }
    }
}

internal data class CivPlatformEdgeSource(
    val id: UUID,
    val proof: String,
    val rims: Map<Int, List<CivPlanBlock>>,
    val protected: Set<Long>,
    val verge: List<CivPosition> = emptyList(),
    val street: CivsStreetCut.Street? = null,
    val lanes: List<CivPosition> = emptyList(),
    val totalLanes: Int = 0,
    val landings: Map<CivPosition, List<CivPlatformEdgeWitness>> = emptyMap(),
    val entryWings: Map<CivPosition, List<CivPosition>> = emptyMap(),
    val curbNeighbors: Map<CivPosition, List<CivPlatformEdgeWitness>> = emptyMap(),
)

internal object CivsPlatformEdge {
    const val REACH = 7
    const val HEIGHT = 8
    const val MAX_CHANGE = 5
    const val WRITES = 128
    const val WITNESSES = 768
    val PROOF = Regex("[0-9a-f]{64}")
    private val soils = CivsTerrainPolicy.TERRAFORM_GROUND.mapTo(hashSetOf()) { "minecraft:${it.name.lowercase()}" }
    private val falling = CivsTerrainPolicy.FALLING_GROUND.mapTo(hashSetOf()) { "minecraft:${it.name.lowercase()}" }
    // A companion half must never be dislodged as an unjournaled drop.
    private val cover = setOf("minecraft:short_grass", "minecraft:fern", "minecraft:wildflowers",
        "minecraft:leaf_litter", "minecraft:pink_petals", "minecraft:bush")
    private val air = setOf("minecraft:air", "minecraft:cave_air", "minecraft:void_air")
    private val topsoil = setOf("minecraft:grass_block[snowy=false]", "minecraft:podzol[snowy=false]")
    const val THIN_SNOW = "minecraft:snow[layers=1]"
    private const val DIRT = "minecraft:dirt"
    private const val AIR = "minecraft:air"

    fun digest(value: Any): String = CivsGateRefit.sha256(Gson().toJson(value).toByteArray(Charsets.UTF_8))

    fun building(city: Settlement, id: UUID): CivBuilding {
        val building = city.building(id) ?: throw CivsRejection("building-not-found")
        edgeRequire(city.autonomy?.paused == false && city.pendingDeletion == null &&
            building.phase == BuildingPhase.ACTIVE && building.type in CivsAutonomy.plotTypes &&
            building.type != BuildingType.QUARRY && city.constructionOrder(id) == null && id !in city.constructionQueue.orEmpty(), "platform-edge-busy")
        return building
    }

    fun source(city: Settlement, building: CivBuilding, window: CivPlatformEdgeWindow, plans: List<CivPlacementPlan>): CivPlatformEdgeSource {
        window.check(building)
        val id = CivsWarehouseRefit.retainedPlanId(building)
        val saved = plans.singleOrNull { it.id == id } ?: throw CivsRejection("platform-edge-source")
        val original = saved.building
        val sameSchematic = original.level == building.level && original.schematicId == building.schematicId ||
            building.type == BuildingType.TOWN_HALL && original.level < building.level &&
                original.schematicId.substringBeforeLast('/') == building.schematicId.substringBeforeLast('/') ||
            window.terrace && building.type == BuildingType.BUILDER_HUT && CivsStreetCut.sameFamilyUpgrade(original, building)
        edgeRequire(saved.cityId == city.id && saved.worldId == city.worldId && !saved.adminPlacement &&
            saved.capturedSha256?.matches(PROOF) == true && original.id == building.id && original.type == building.type &&
            original.bounds == building.bounds && original.anchor == building.anchor && original.rotation == building.rotation &&
            original.entrance == building.entrance && sameSchematic, "platform-edge-source")
        if (window.roadBank) return CivsStreetBank.source(city, building, window, saved, plans)
        if (window.curb) return CivsCurbGaps.source(city, building, window, saved, plans)
        if (window.finishStreet) return CivsStreetFinish.source(city, building, window, saved, plans)
        val terrain = saved.terrain ?: throw CivsRejection("platform-edge-source")
        edgeRequire(terrain.groundY == building.anchor.y, "platform-edge-source")
        val rimColumns = (window.first..window.last).associateBy { axis ->
            window.point(building, axis, 0).let { civsTerrainKey(it.x, it.z) }
        }
        val rims = terrain.blocks.asSequence().mapNotNull { cell ->
            val p = cell.position
            rimColumns[civsTerrainKey(p.x, p.z)]?.let { it to cell }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, entries) -> entries.sortedBy { it.position.y } }
        val columns = buildMap {
            for (axis in window.axes(building)) for (distance in 1 until window.reach) {
                val p = window.point(building, axis, distance)
                put(civsTerrainKey(p.x, p.z), p)
            }
        }
        val candidates = columns.keys
        val access = CivAutonomousAccess.from(city, plans)
        val street = if (window.hallVerge) CivsHallVerge.street(building, window, access) else null
        val road = if (window.terrace) {
            val exact = original.copy(phase = BuildingPhase.ACTIVE) == building
            // A completed hut refit can keep the founding terrain and move its barrel.
            // Both controls remain protected. Neither a missing one nor a moved wall is evidence.
            val sameHut = building.type == BuildingType.BUILDER_HUT && original.control != null && building.control != null &&
                original.phase in setOf(BuildingPhase.ACTIVE, BuildingPhase.CONSTRUCTING) &&
                original.copy(phase = BuildingPhase.ACTIVE, control = building.control, production = building.production,
                    level = building.level, schematicId = building.schematicId) == building
            edgeRequire(exact || sameHut, "platform-edge-source")
            val witness = CivsStreetCut.street(city, building, window, access, plans)
            if (exact) witness else witness.copy(proof = digest(listOf(witness.proof, original, building)))
        } else null
        val cap = if (window.apron) {
            edgeRequire(access.routes[building.id] == terrain.route, "platform-edge-source")
            CivsRetiredApron.retained(building, terrain, candidates)
        } else emptyList()
        // Old straight and Hall contour receipts did not sign future routes or ports.
        // Recheck them against the actual edits without invalidating unrelated saved work.
        val extraGuards = hashSetOf<Long>()
        val protected = buildSet<Long> {
            addAll(access.roadColumns(city).filter { it in candidates })
            // Only the Hall's nominal flat reservation may yield to its own signed street.
            // Built and adopted road footprints, real approaches and all paid earthworks stay reserved.
            val except = if (window.hallVerge) building.id else UUID(0, 0)
            addAll(access.standing(city, except).keys.filter { it in candidates })
            if (window.hallVerge) {
                addAll(access.hallApproach(city)?.columns.orEmpty().keys.filter { it in candidates })
            }
            val reservations = if (window.hallVerge || window.joinedCut(building) || window.terrace) this else extraGuards
            for (port in access.reservedFortificationPorts) for ((key, p) in columns)
                if (CivsAutonomousGeometry.horizontalContains(port, p)) reservations.add(key)
            val plannedRoutes = city.autonomy?.plan?.routes.orEmpty().values
            for (route in plannedRoutes) addAll(CivsAutonomousTerraform.roadProfile(route).keys.filter { it in candidates })
            // A proposed decorative grass bank has no paid footprint of its own.
            if (!window.hallVerge) for (route in access.routes.values + plannedRoutes)
                addAll(CivsRoadTerraces.banks(route).keys.filter { it in candidates })
            for (p in plans) {
                // A queued site or the old alignment behind a reroute may have no active road.
                val route = p.terrain?.route.orEmpty()
                if (route.isNotEmpty() && route != access.routes[p.building.id]) {
                    CivsAutonomousTerraform.roadProfile(route).keys.filterTo(reservations) { it in candidates }
                    if (!window.hallVerge) CivsRoadTerraces.banks(route).keys.filterTo(reservations) { it in candidates }
                }
                val entries = p.terrain?.blocks.orEmpty()
                for (cell in entries) {
                    val at = cell.position
                    val key = civsTerrainKey(at.x, at.z)
                    if (key in candidates && !(window.apron && p.id == id)) add(key)
                }
                p.building.control?.let {
                    val key = civsTerrainKey(it.x, it.z)
                    if (key in candidates) add(key)
                }
            }
        }
        return CivPlatformEdgeSource(id, digest(listOf(saved.capturedSha256, original.anchor, original.bounds, original.rotation,
            original.entrance, original.schematicId, terrain.groundY, window, rims.toSortedMap(), protected.sorted(), road ?: street ?: cap)),
            rims, if (extraGuards.isEmpty()) protected else protected + extraGuards, street?.second.orEmpty(), road)
    }

    fun neighbors(p: CivPosition) = listOf(p.copy(x = p.x - 1), p.copy(x = p.x + 1),
        p.copy(z = p.z - 1), p.copy(z = p.z + 1))

    fun clearance(profile: List<CivPosition>, index: Int): Int {
        val floor = profile[index]
        // A bank can finish below an untouched higher surface without offering a climb to its top.
        if (index > 0 && index == profile.lastIndex && floor.y - profile[index - 1].y > 1) return 0
        return if (profile.getOrNull(index - 1)?.y == floor.y + 1 || profile.getOrNull(index + 1)?.y == floor.y + 1) 3 else 2
    }

    fun meetsCorner(building: CivBuilding, p: CivPosition, direction: Int): Boolean {
        val band = CivsSlopeContour.distance(building.bounds, p.x, p.z)
        val delta = direction * (p.y - building.anchor.y)
        return band in 1 until CivsSlopeContour.REACH && delta in band..band + 1
    }

    fun rimEvidence(source: CivPlatformEdgeSource, axis: Int, grade: Int, cut: Boolean,
        curved: Boolean = false): List<CivPlanBlock> {
        val retained = source.rims[axis].orEmpty().associateBy { it.position.y }
        val levels = if (cut) grade + 1..grade + 2 else grade - 1..grade
        return levels.mapNotNull { y ->
            // A one-layer signed fill can cover just one exposed step. Never infer a deeper
            // foundation from its neighbours, or accept an unrelated existing cap.
            if (curved && !cut && y == grade - 1 && y !in retained) return@mapNotNull null
            retained[y]?.takeIf {
                if (cut) it.before.substringBefore('[') in soils && it.after in air
                else (it.before in air || curved && it.before.substringBefore('[') in cover) && it.after.substringBefore('[') in soils
            } ?: throw CivsRejection("platform-edge-source", mapOf("axis" to "$axis", "y" to "$y"))
        }
    }

    /** The old ground's direct cover is proof too, even above the new headroom. */
    fun cutRoot(changes: List<CivPlanBlock>): CivPosition {
        val top = changes.filter { it.after == AIR && it.before.substringBefore('[') in soils }
            .maxByOrNull { it.position.y }?.position ?: throw CivsRejection("platform-edge-proof")
        val root = top.copy(y = top.y + 1)
        // Cover can only occupy the cell immediately above the old soil.
        edgeRequire(changes.none { cutCover(it.before) && it.position != root }, "platform-edge-proof")
        return root
    }

    private fun cutCover(data: String) = data == THIN_SNOW || data.substringBefore('[') in cover

    fun safeCeiling(data: String): Boolean {
        val type = data.substringBefore('[')
        return type in air || type.endsWith("_leaves") && "waterlogged=true" !in data
    }

    fun safeRoot(data: String) = safeCeiling(data) || data.substringBefore('[') in cover

    fun fillable(data: String): Boolean = data in air || data.substringBefore('[') in cover
    fun stableSoil(data: String): Boolean = data.substringBefore('[').let { it in soils && it !in falling }

    fun validChange(cell: CivPlanBlock, floor: CivPosition, cut: Boolean): Boolean {
        val before = cell.before.substringBefore('[')
        val dy = cell.position.y.toLong() - floor.y
        val dry = "waterlogged=true" !in cell.before
        return dry && if (cut) {
            if (dy == 0L) before in soils && before !in falling && cell.after in topsoil
            else dy in 1L..MAX_CHANGE + 1L && (before in soils || before in cover ||
                dy >= 2 && cell.before == THIN_SNOW) && cell.after == AIR
        } else dy in (-MAX_CHANGE + 1).toLong()..0L && fillable(cell.before) &&
            (if (dy == 0L) cell.after in topsoil else cell.after == DIRT)
    }

    fun plan(city: Settlement, building: CivBuilding, window: CivPlatformEdgeWindow, source: CivPlatformEdgeSource,
        native: Map<CivPosition, CivPlatformEdgeCell>, survey: CivsStreetFinish.Survey? = null): CivPlatformEdgeReceipt? {
        if (window.roadBank) {
            fun read(p: CivPosition) = native[p]?.data ?: throw CivsRejection("platform-edge-survey")
            CivsStreetCut.verify(source.street, ::read)
            val receipt = CivsStreetBank.shape(building, window, source.id, source.proof, source.verge, ::read)
                ?: return null
            for (cell in receipt.cells) {
                val p = cell.position
                edgeRequire(civsTerrainKey(p.x, p.z) !in source.protected, "platform-edge-reserved", p)
                edgeRequire(native.getValue(p).dry, "platform-edge-liquid", p)
            }
            return receipt.also { it.validated(city); it.verifyRims(building, source) }
        }
        if (window.curb) return CivsCurbGaps.plan(building, window, source, native, survey)
        if (window.finishStreet) return CivsStreetFinish.plan(building, window, source, native, survey)
            ?.also { it.validated(city); it.verifyRims(building, source) }
        val grade = building.anchor.y
        val changes = linkedMapOf<CivPosition, CivPlanBlock>()
        val witnessed = linkedSetOf<CivPosition>()
        fun at(p: CivPosition) = native[p] ?: throw CivsRejection("platform-edge-survey")
        if (window.hallVerge) {
            val shape = CivsHallVerge.shape(city, building, window, source.id, source.proof, source.verge) { at(it).data }
                ?: return null
            for (cell in shape.cells) {
                val p = cell.position
                edgeRequire(civsTerrainKey(p.x, p.z) !in source.protected, "platform-edge-reserved", p)
                edgeRequire(at(p).dry && at(p).clear, "platform-edge-clearance", p)
                for (near in neighbors(p)) edgeRequire(at(near).dry, "platform-edge-liquid", near)
            }
            return shape.also { it.validated(city); it.verifyRims(building, source) }
        }
        if (window.apron) {
            edgeRequire(source.protected.isEmpty(), "platform-edge-reserved")
            val shape = CivsRetiredApron.shape(city, building, window, source.id, source.proof) { at(it).data }
            if (shape.cells.all { at(it.position).data == it.after }) return null
            for (cell in shape.cells) edgeRequire(at(cell.position).dry && at(cell.position).data == cell.before,
                "platform-edge-world-changed", cell.position)
            return shape.also { it.validated(city) }
        }
        fun requireStable(p: CivPosition, natural: Boolean = true) {
            val old = at(p)
            edgeRequire(old.support && old.dry && (!natural || old.type in soils && old.type !in falling),
                "platform-edge-support", p)
            witnessed += p
        }
        fun surface(axis: Int, distance: Int): CivPosition {
            for (y in grade + HEIGHT downTo grade - HEIGHT) {
                val p = window.point(building, axis, distance, y)
                if (at(p).type in soils) return p
            }
            throw CivsRejection("platform-edge-ground")
        }
        val crests = if (window.terrace) {
            CivsStreetCut.verify(source.street) { p -> witnessed += p; at(p).data }
            val bank = (window.first..window.last).associateWith { axis ->
                val crest = surface(axis, 3)
                CivsStreetCut.verifyLip(crest) { p -> witnessed += p; at(p).data }
                val road = requireNotNull(source.street).tread[axis - window.first].position
                edgeRequire(crest.y - grade in 4..6 && abs(crest.y - road.y) <= 2 &&
                    CivsStreetCut.turf(at(crest).data), "platform-edge-street", crest)
                crest.y
            }
            if (bank.all { (axis, y) -> (1..2).all { d ->
                val p = surface(axis, d)
                p.y == CivsStreetCut.level(grade, y, d) && CivsStreetCut.turf(at(p).data)
            } }) return null
            bank
        } else emptyMap()
        val cut = if (window.curved) {
            // The first ray can already be level and have no receipt. Two different kinds of
            // earthwork belong in separate previews, never a partial "current" result.
            val directions = source.rims.values.asSequence().flatten().mapNotNull { cell ->
                when {
                    cell.position.y == grade + 1 && cell.before.substringBefore('[') in soils && cell.after in air -> true
                    cell.position.y == grade && (cell.before in air || cell.before.substringBefore('[') in cover) &&
                        cell.after.substringBefore('[') in soils -> false
                    else -> null
                }
            }.toSet()
            val above = directions.singleOrNull() ?: throw CivsRejection("platform-edge-source")
            for (axis in window.first..window.last) {
                val old = surface(axis, 1)
                edgeRequire(if (above) old.y >= grade - 1 else old.y <= grade + 1, "platform-edge-incomplete-group", old)
            }
            above
        } else {
            val near = (window.first..window.last).map { surface(it, 1) }
            if (!window.terrace && near.all { abs(it.y - grade) <= 1 }) return null
            val above = near.first().y > grade
            val minimum = if (window.maxJoinStep == 1) 2 else 4
            edgeRequire((above || window.maxJoinStep == 1) && near.all { (it.y - grade) * (if (above) 1 else -1) >= minimum },
                "platform-edge-incomplete-group")
            above
        }
        val sign = if (cut) 1 else -1
        if (window.joinedCut(building)) {
            edgeRequire(cut, "platform-edge-source")
            for ((p, state) in window.joinWitnesses(building)) {
                val old = at(p)
                edgeRequire(old.data == state && old.dry && (if (state == AIR) old.clear else old.support), "platform-edge-no-join", p)
                witnessed += p
            }
        }
        fun change(p: CivPosition, after: String, floor: CivPosition) {
            val old = at(p)
            if (old.data == after) return
            val cell = CivPlanBlock(p, old.data, after)
            edgeRequire(old.dry && validChange(cell, floor, cut), "platform-edge-material", p)
            edgeRequire(changes.putIfAbsent(p, cell) == null && changes.size <= WRITES, "platform-edge-size")
            for (neighbor in neighbors(p)) {
                val beside = at(neighbor)
                edgeRequire(beside.dry, "platform-edge-liquid", neighbor)
                // Physics may refresh adjacent blocks when the journal retires.
                if (after == AIR) edgeRequire(beside.clear || beside.type in soils ||
                    beside.type.endsWith("_leaves"), "platform-edge-side", neighbor)
                witnessed += neighbor
            }
        }
        val profiles = window.axes(building).mapNotNull { axis ->
            val edge = axis.coerceIn(window.first, window.last)
            if (edge == axis && window.joinedCut(building)) return@mapNotNull null
            if (edge != axis) {
                val first = window.point(building, axis, 1)
                if (window.contourBand(building, first) >= CivsSlopeContour.REACH)
                    return@mapNotNull null
            }
            val rim = if (edge == axis) window.point(building, axis, 0) else surface(axis, 0)
            val profile = mutableListOf(rim)
            val surfaces = mutableListOf(rim)
            var changedThrough = 0
            for (distance in 1..window.reach) {
                val old = surface(axis, distance)
                surfaces += old
                val difference = old.y - profile.last().y
                if (window.terrace) {
                    if (distance == 3) { profile += old; break }
                    val crest = crests.getValue(axis)
                    val target = CivsStreetCut.level(grade, crest, distance)
                    edgeRequire(old.y > target && abs(old.y - crest) <= 1 && CivsStreetCut.turf(at(old).data),
                        "platform-edge-incomplete-group", old)
                    profile += old.copy(y = target)
                    changedThrough = distance
                } else if (window.curved) {
                    val band = window.contourBand(building, old)
                    val target = grade + sign * band
                    // Stop at the native hillside. Never dig into a fill, or add soil to a cut.
                    if (band >= CivsSlopeContour.REACH || (old.y - target) * sign < 0) {
                        profile += old
                        break
                    }
                    profile += old.copy(y = target)
                    if (old.y != target) changedThrough = distance
                } else {
                    if (abs(difference) <= 1 || difference in 2..window.maxJoinStep && distance > 1) {
                        profile += old
                        break
                    }
                    edgeRequire(distance < window.reach && difference * sign > 1, "platform-edge-no-join", old)
                    profile += old.copy(y = profile.last().y + sign)
                    changedThrough = distance
                }
            }
            if (changedThrough == 0) return@mapNotNull null
            // Replaying a second side must not include unrelated, already finished rays.
            while (profile.lastIndex > changedThrough + 1) profile.removeLast()
            edgeRequire(profile.lastIndex == changedThrough + 1 && (axis == edge || meetsCorner(building, rim, sign)),
                "platform-edge-no-join", rim)
            val evidence = rimEvidence(source, edge, grade, cut, window.curved)
            if (cut) edgeRequire(evidence.all { at(it.position).data in air }, "platform-edge-source", rim)
            requireStable(rim, natural = axis != edge)
            for (distance in 1..profile.lastIndex) {
                val old = surfaces[distance]
                val floor = profile[distance]
                edgeRequire(!window.curved || abs(floor.y - profile[distance - 1].y) <= 1, "platform-edge-no-join", floor)
                if (floor == old) {
                    requireStable(old)
                    continue
                }
                edgeRequire(abs(old.y - floor.y) <= MAX_CHANGE, "platform-edge-no-join", old)
                edgeRequire(civsTerrainKey(old.x, old.z) !in source.protected, "platform-edge-reserved", old)
                val top = if (at(old).type == "minecraft:podzol") "minecraft:podzol[snowy=false]" else "minecraft:grass_block[snowy=false]"
                if (cut) {
                    val above = old.copy(y = old.y + 1)
                    val rooted = at(above)
                    val remove = cutCover(rooted.data)
                    if (remove) {
                        edgeRequire(rooted.dry && rooted.clear, "platform-edge-tree", above)
                        change(above, AIR, floor)
                    }
                    val ceiling = if (remove) above.copy(y = above.y + 1) else above
                    val head = at(ceiling)
                    edgeRequire(head.dry && safeCeiling(head.data), "platform-edge-tree", ceiling)
                    witnessed += ceiling
                    requireStable(floor)
                    for (y in old.y downTo floor.y + 1) change(old.copy(y = y), AIR, floor)
                    change(floor, top, floor)
                } else {
                    requireStable(old)
                    for (y in old.y + 1..floor.y) {
                        val p = old.copy(y = y)
                        edgeRequire(at(p).clear, "platform-edge-clearance", p)
                        change(p, if (y == floor.y) top else DIRT, floor)
                    }
                }
            }
            for ((indexInRay, floor) in profile.withIndex()) for (dy in 1..clearance(profile, indexInRay)) {
                val p = floor.copy(y = floor.y + dy)
                val changed = changes[p]
                edgeRequire(if (changed == null) at(p).clear else changed.after in air, "platform-edge-clearance", p)
                witnessed += p
            }
            profile
        }
        if (profiles.isEmpty()) return null
        if (window.joinedCut(building)) {
            val edited = changes.keys.mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
            val floors = profiles.flatten().associateBy { civsTerrainKey(it.x, it.z) }.filterKeys { it in edited }
            window.verifyJoin(floors) { p ->
                witnessed += p
                changes[p]?.after ?: at(p).data
            }
        }
        return CivPlatformEdgeReceipt(building.id, window, source.id, source.proof, cut, profiles,
            witnessed.filter { it !in changes }.map { CivPlatformEdgeWitness(it, at(it).data) }, changes.values.toList())
            .also { it.validated(city); it.verifyRims(building, source) }
    }
}

internal fun edgeRequire(condition: Boolean, reason: String, position: CivPosition? = null) {
    if (!condition) throw CivsRejection(reason, position?.let {
        mapOf("x" to "${it.x}", "y" to "${it.y}", "z" to "${it.z}")
    }.orEmpty())
}
