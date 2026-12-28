package ru.arc.civs

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.UUID
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import kotlin.math.abs

/** Adopted spatial intent. Native before-images and payment remain owned by each construction order. */
data class CivSettlementPlan(val version: Int, val revision: Long, val halfWidth: Int,
    val plots: List<CivSettlementPlot>, val routes: Map<String, List<CivPosition>>,
    val walls: List<CivBox>, val gates: List<CivBox>, val gateSides: List<Int>? = null,
    val deferredPerimeter: CivDeferredPerimeter? = null,
    val perimeterEntrances: Map<String, CivPosition>? = null,
    val completedPerimeters: List<CivCompletedPerimeter>? = null, val grid: CivTownGrid? = null)

/** Exact accepted members of a superseded ring. A later native operation must still verify current blocks. */
data class CivCompletedPerimeter(val planRevision: Long, val halfWidth: Int, val walls: List<CivBox>,
    val gates: List<CivBox>, val gateSides: List<Int>, val captures: Map<String, CivPerimeterCapture>)

data class CivPerimeterCapture(val id: UUID, val sha256: String) {
    internal fun valid() = sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }
}

/** A usable ordinary parcel was planned, but its new perimeter was not proven. */
data class CivDeferredPerimeter(val stage: String, val plotId: UUID, val plotAnchor: CivPosition,
    val crossing: CivPosition? = null)

data class CivSettlementFortification(val sourceSha256: String, val recipeSha256: String,
    val proof: CivFortificationProof)

data class CivSettlementPlot(val building: CivBuilding, val envelope: CivBox,
    val fortification: CivSettlementFortification? = null) {
    internal fun isGarden() = building.type == BuildingType.DECORATION &&
        (CivsParks.isPublicGarden(building.schematicId) || CivsQuarterGarden.isGarden(building.schematicId)) && fortification == null
}

internal object CivsSettlementPlans {
    const val VERSION = 1
    internal const val HOUSING_PERIMETER = "housing-perimeter"
    internal const val CIVIC_PERIMETER = "civic-perimeter"
    private val ordinaryParcelTypes = CivsAutonomy.plotTypes - setOf(BuildingType.TOWN_HALL, BuildingType.HOUSE)
    private val deferredPerimeterStages = setOf("no-dry-perimeter", "gate-junction", "infrastructure", HOUSING_PERIMETER, CIVIC_PERIMETER)

    internal fun protectsPaidApproach(stage: String?): Boolean = stage == HOUSING_PERIMETER || stage == CIVIC_PERIMETER
    private val geometricGateOutcomes = setOf("route-target-blocked", "route-disconnected",
        "route-exhausted", "route-length-or-repeat")

    internal fun initialRoadPerimeterMayWait(city: Settlement, failure: CivsRejection): Boolean {
        val values = failure.values
        if (values["fully_loaded"] != "true" || city.buildings.any { it.type.isInfrastructure } ||
            !CivsRetainedGrowthPerimeter.geometric(failure)) return false
        return when (values["stage"]) {
            "retained-road-wall" -> failure.reason == "autonomy-layout-obstructed" &&
                values["first"] != null && values["retained_floor"]?.toIntOrNull() != null
            "gate-junction" -> failure.reason == "autonomy-layout-obstructed" &&
                values["retained_crossing"] == "true" && values["first"] != null &&
                (values["candidate_retained-route"]?.toIntOrNull() ?: 0) > 0
            "gate-connection" -> {
                val outcomes = values.keys.filter { it.startsWith("route-") }
                failure.reason == "autonomy-no-path" && outcomes.isNotEmpty() && outcomes.all { it in geometricGateOutcomes }
            }
            else -> false
        }
    }

    private fun fullyLoadedSurvey(city: Settlement, surface: CivTerrainSurface): Boolean {
        val radius = city.radius.coerceIn(0, 127)
        val diameter = radius * 2 + 1
        // The world owner surveys at most radius 127 even after Hall II expands the claim.
        return surface.columns.size == diameter * diameter && surface.columns.all { (key, column) ->
            column.loaded && abs((key shr 32) - city.center.x.toLong()) <= radius &&
                abs(key.toInt().toLong() - city.center.z.toLong()) <= radius
        }
    }

    fun detached(plan: CivSettlementPlan?): CivSettlementPlan? = runCatching { plan?.copy(
        grid = plan.grid?.let { it.copy(x = it.x.toList(), z = it.z.toList(), lots = it.lots.toList(),
                links = it.links.toList(), parks = it.parks.toList(), posad = it.posad?.toList()) },
        plots = plan.plots.map { it.copy(building = it.building.copy(transit = it.building.transit?.toList()),
            fortification = it.fortification?.let(::detachedFortification)) },
        routes = plan.routes.mapValues { it.value.toList() }, walls = plan.walls.toList(), gates = plan.gates.toList(), gateSides = plan.gateSides?.toList(),
        perimeterEntrances = plan.perimeterEntrances?.toMap(),
        completedPerimeters = plan.completedPerimeters?.map { ring ->
            ring.copy(walls = ring.walls.toList(), gates = ring.gates.toList(), gateSides = ring.gateSides.toList(),
                captures = ring.captures.toMap())
        }) }.getOrNull()

    /** Bad or obsolete unpaid intent never quarantines an otherwise usable settlement. */
    fun current(city: Settlement): CivSettlementPlan? = city.autonomy?.plan?.takeIf {
        runCatching { validate(city, it) }.isSuccess
    }

    fun next(city: Settlement, type: BuildingType): CivSettlementPlot? {
        val missing = current(city)?.plots.orEmpty().filter { it.building.type == type && city.building(it.building.id) == null &&
            (type != BuildingType.QUARRY || CivsSettlementGrowth.outside(city, it.envelope)) }
        return if (type == BuildingType.DECORATION) missing.firstOrNull { it.fortification != null } ?: missing.firstOrNull()
            else missing.firstOrNull()
    }

    internal fun sameFortificationGeometry(a: CivBuilding, b: CivBuilding): Boolean = a.copy(phase = b.phase) == b

    internal fun portReservations(proof: CivFortificationProof): List<CivBox> = proof.wallEndPorts.map { port ->
        val base = port.ground[1]
        val across = CivPosition(-port.outward.z, 0, port.outward.x)
        val points = listOf(1, 3).flatMap { distance -> listOf(-2, 2).map { side ->
            CivPosition(base.x + port.outward.x * distance + across.x * side, base.y,
                base.z + port.outward.z * distance + across.z * side)
        } }
        CivBox(CivPosition(points.minOf { it.x }, base.y, points.minOf { it.z }),
            CivPosition(points.maxOf { it.x }, base.y + 9, points.maxOf { it.z }))
    }

    internal fun matchesFortification(plot: CivSettlementPlot, template: CivFortificationTemplate): Boolean = runCatching {
        validateFortification(plot)
        val metadata = plot.fortification ?: return@runCatching false
        val expected = at(template.building, plot.building.anchor, plot.building.rotation, plot.building.id)
        metadata.sourceSha256 == template.sourceSha256 && metadata.recipeSha256 == template.recipeSha256 &&
            sameFortificationGeometry(plot.building, expected) && plot.envelope == expected.bounds &&
            metadata.proof == template.proofAt(plot.building.anchor, plot.building.rotation)
    }.getOrDefault(false)

    private fun detachedFortification(value: CivSettlementFortification): CivSettlementFortification {
        fun points(values: List<CivPosition>) = Collections.unmodifiableList(values.toList())
        val proof = value.proof
        return value.copy(proof = proof.copy(groundBarrier = Collections.unmodifiableSet(proof.groundBarrier.toSet()),
            wallWalkFloors = Collections.unmodifiableSet(proof.wallWalkFloors.toSet()),
            wallEndPorts = Collections.unmodifiableList(proof.wallEndPorts.map { it.copy(ground = points(it.ground),
                floor = points(it.floor), feet = points(it.feet), head = points(it.head)) }),
            interiorWitnesses = points(proof.interiorWitnesses)))
    }

    private fun validateFortification(plot: CivSettlementPlot) {
        val metadata = plot.fortification ?: return
        val building = plot.building
        require(building.type == BuildingType.DECORATION && building.level == 1 && building.control == null &&
            building.production == null && building.transit == null && plot.envelope == building.bounds)
        require(listOf(metadata.sourceSha256, metadata.recipeSha256).all { it.matches(Regex("[0-9a-f]{64}")) } &&
            building.schematicId == "civs/fortifications/v1/${CivsFortifications.STYLE}/${metadata.recipeSha256}")
        val proof = metadata.proof
        require(proof.groundBarrier.size in 1..1024 && proof.wallEndPorts.size == 2 && proof.interiorWitnesses.size in 1..16)
        require(proof.wallWalkFloors.size in 6..1024 && proof.wallWalkFloors.all {
            it.y == building.anchor.y + 7 && building.bounds.contains(it.x, it.y, it.z)
        })
        require(proof.groundBarrier.all { it.y == building.anchor.y && building.bounds.contains(it.x, it.y, it.z) })
        require(proof.interiorWitnesses.all { it.y == building.anchor.y + 1 && building.bounds.contains(it.x, it.y, it.z) })
        for (port in proof.wallEndPorts) {
            require(port.outward.y == 0 && abs(port.outward.x) + abs(port.outward.z) == 1)
            require(listOf(port.ground, port.floor, port.feet, port.head).all { it.size == 3 && it.distinct().size == 3 })
            require(port.ground.all { it in proof.groundBarrier })
            for (index in 0..2) {
                val base = port.ground[index]
                require(port.floor[index] == base.copy(y = base.y + 7) && port.feet[index] == base.copy(y = base.y + 8) &&
                    port.head[index] == base.copy(y = base.y + 9))
                require(port.floor[index] in proof.wallWalkFloors)
                require(!building.bounds.contains(base.x + port.outward.x, base.y, base.z + port.outward.z))
            }
            require(port.ground.zipWithNext().all { (a, b) -> abs(a.x - b.x) + abs(a.z - b.z) == 1 &&
                (b.x - a.x) * port.outward.x + (b.z - a.z) * port.outward.z == 0 })
        }
    }

    /** A compatible older plan remains usable while its missing unpaid plots wait for safe admission. */
    fun needsExtension(city: Settlement): Boolean {
        if (city.construction != null || city.constructionQueue.orEmpty().isNotEmpty()) return false
        val plan = current(city) ?: return false
        val types = (plan.plots.map { it.building } + city.buildings).distinctBy { it.id }.groupingBy { it.type }.eachCount()
        val goal = CivsAutonomy.nextGoal(city)
        return goal?.takeIf { it.buildingId == null }?.let { next(city, it.type) == null } == true ||
            CivsAutonomy.completeProfile.groupingBy { it }.eachCount().any { (type, count) -> (types[type] ?: 0) < count }
    }

    fun validate(city: Settlement, plan: CivSettlementPlan) {
        require(plan.version == VERSION && plan.revision >= 0 && plan.halfWidth in 24..CivsSettlementLayout.MAXIMUM_HALF_WIDTH)
        plan.grid?.let { grid ->
            require(plan.halfWidth == CivsQuarterPacking.HALF && plan.gateSides != null)
            grid.validate()
        }
        require(plan.plots.size <= CivsRules.MAX_BUILDINGS + CivsRules.decorationLimit(city) &&
            plan.plots.count { it.building.type != BuildingType.DECORATION } <= CivsRules.MAX_BUILDINGS &&
            plan.plots.map { it.building.id }.distinct().size == plan.plots.size)
        if (city.autonomy != null) require(plan.plots.count { it.fortification != null } <= CivsRules.MAX_AUTONOMOUS_FORTIFICATIONS &&
            plan.plots.count { it.building.type == BuildingType.DECORATION && it.fortification == null &&
                !CivsQuarterGarden.isGarden(it.building.schematicId) } <= CivsRules.MAX_AUTONOMOUS_SCENERY)
        require(plan.walls.size <= CivsRules.MAX_INFRASTRUCTURE && plan.gates.size in 1..8)
        require(plan.gateSides?.let { it.size == plan.gates.size && it.all { side -> side in 0..3 } } ?: (plan.gates.size == 3))
        require(plan.routes.size <= CivsRules.MAX_BUILDINGS + CivsRules.decorationLimit(city) + plan.gates.size)
        fun box(b: CivBox) = b.min.x <= b.max.x && b.min.y <= b.max.y && b.min.z <= b.max.z &&
            city.contains(b.min.x, b.min.z) && city.contains(b.max.x, b.max.z)
        require((plan.walls + plan.gates).all(::box))
        require(plan.plots.all { p -> !p.building.type.isInfrastructure && p.building.type in CivsAutonomy.allowedTypes &&
            p.building.level in 1..p.building.type.maxLevel && p.building.rotation in listOf(0, 90, 180, 270) &&
            box(p.building.bounds) && box(p.envelope) && civsContainsBox(p.envelope, p.building.bounds) })
        plan.plots.forEach(::validateFortification)
        plan.perimeterEntrances?.let { entrances ->
            require(plan.deferredPerimeter == null && entrances.size in 1..CivsRules.MAX_INFRASTRUCTURE)
            require(entrances.all { (id, point) ->
                runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false) &&
                    city.contains(point.x, point.z) && point.y in -4095..4095
            })
        }
        plan.completedPerimeters?.let { rings ->
            require(rings.size in 1..CivsRules.MAX_INFRASTRUCTURE &&
                rings.zipWithNext().all { (a, b) -> a.planRevision < b.planRevision && a.halfWidth < b.halfWidth })
            val members = hashSetOf<String>()
            rings.forEach { ring ->
                require(ring.planRevision in 0 until plan.revision && ring.halfWidth in 24 until plan.halfWidth &&
                    ring.walls.size in 1..CivsRules.MAX_INFRASTRUCTURE && ring.gates.size in 1..8 &&
                    ring.gateSides.size == ring.gates.size && ring.gateSides.all { it in 0..3 } &&
                    (ring.walls + ring.gates).all(::box) && ring.captures.size in 1..CivsRules.MAX_INFRASTRUCTURE)
                require(ring.captures.all { (id, capture) ->
                    UUID.fromString(id).toString() == id && members.add(id) && id !in plan.perimeterEntrances.orEmpty() &&
                        capture.valid()
                })
            }
            require(members.size <= CivsRules.MAX_INFRASTRUCTURE)
        }
        plan.deferredPerimeter?.let { deferred ->
            require(deferred.stage in deferredPerimeterStages && plan.plots.any {
                it.building.id == deferred.plotId && it.building.anchor == deferred.plotAnchor && it.fortification == null &&
                    (deferred.stage != CIVIC_PERIMETER || it.building.type in ordinaryParcelTypes)
            })
            require(deferred.crossing?.let { city.contains(it.x, it.z) } != false)
        }
        for (i in plan.plots.indices) {
            val a = plan.plots[i]
            for (j in i + 1 until plan.plots.size)
                require(!CivsAutonomousGeometry.overlaps(a.envelope, plan.plots[j].envelope))
        }
        val routeColumns = LongOpenHashSet()
        for ((id, route) in plan.routes) {
            require(runCatching { UUID.fromString(id) }.isSuccess && route.isNotEmpty() &&
                route.size <= CivsAutonomousTerraform.MAXIMUM_ROUTE_LENGTH)
            routeColumns.clear()
            var previous: CivPosition? = null
            for (point in route) {
                require(city.contains(point.x, point.z) && point.y in -4095..4095 &&
                    routeColumns.add(civsTerrainKey(point.x, point.z)))
                previous?.let { prior ->
                    require(abs(prior.x.toLong() - point.x) + abs(prior.z.toLong() - point.z) == 1L &&
                        abs(prior.y.toLong() - point.y) <= 1L)
                }
                previous = point
            }
        }
    }

    /** Replace an unbuilt outline only after the whole new ring and each ordinary builder approach are proven. */
    fun recoverDeferredPerimeter(city: Settlement, surface: CivTerrainSurface, retained: CivAutonomousAccess,
        executor: Executor, surveyShore: ((List<CivPosition>) -> CompletableFuture<CivTerrainSurface>)? = null):
        CompletableFuture<CivSettlementPlan> {
        val prior = current(city) ?: throw CivsRejection("stale-development")
        val deferred = prior.deferredPerimeter ?: throw CivsRejection("stale-development")
        val origin = city.building(deferred.plotId)
        if (origin?.phase != BuildingPhase.ACTIVE || origin.anchor != deferred.plotAnchor || city.autonomy?.paused != false ||
            city.pendingDeletion != null || city.construction != null || city.constructionQueue.orEmpty().isNotEmpty() ||
            city.pendingControls.orEmpty().isNotEmpty() || city.buildings.any { it.phase != BuildingPhase.ACTIVE } ||
            prior.plots.any { it.fortification != null } ||
            city.buildings.filter { it.type.isInfrastructure }.mapTo(hashSetOf()) { it.id } !=
                retained.infrastructure.mapTo(hashSetOf()) { it.id }) throw CivsRejection("stale-development")
        if (!fullyLoadedSurvey(city, surface)) throw CivsRejection("chunks-unloaded")
        val paidWall = retained.infrastructure.filter { it.type == BuildingType.WALL || it.type == BuildingType.GATE }
        val paidColumns = paidWall.flatMapTo(hashSetOf()) { piece -> piece.blocks.map { civsTerrainKey(it.position.x, it.position.z) } }
        if ((prior.walls + prior.gates).all { box ->
                (box.min.x..box.max.x).all { x -> (box.min.z..box.max.z).all { z -> civsTerrainKey(x, z) in paidColumns } }
            }) throw CivsRejection("autonomy-layout-obstructed", mapOf("stage" to "retained-perimeter-already-built"))

        val reserved = city.copy(buildings = city.buildings + prior.plots.filter { city.building(it.building.id) == null }
            .map { it.building.copy(bounds = it.envelope, phase = BuildingPhase.SITE) })
        val envelopes = prior.plots.associate { it.building.id to it.envelope }
        val routes = prior.routes.mapKeys { UUID.fromString(it.key) } + retained.routes
        val base = CivsSettlementLayout.frame(city)
        fun finish(frame: CivSettlementFrame, surveyed: CivTerrainSurface): CivSettlementPlan {
            val interior = CivsSettlementGrowth.interior(frame)
            if (interior.isEmpty() || paidWall.any { piece ->
                    val box = piece.bounds
                    (box.min.x..box.max.x).any { x -> (box.min.z..box.max.z).any { z -> civsTerrainKey(x, z) !in interior } }
                }) throw CivsRejection("autonomy-layout-obstructed", mapOf("stage" to "retained-growth-paid-quarter"))
            val next = prior.copy(revision = Math.addExact(prior.revision, 1), walls = frame.wallObstacles,
                gates = frame.gates.map { it.passage }, gateSides = frame.gates.map { it.side }, deferredPerimeter = null)
            val forecast = reserved.copy(autonomy = city.autonomy.copy(plan = next))
            val allRoutes = (routes.values + retained.routes.values).distinct()
            val layout = CivsSettlementLayout.infrastructure(forecast, frame, surveyed, allRoutes, retained.infrastructure,
                pavingRoutes = emptyList(), retainedRoutes = retained.routes.values, retainedAccess = retained, protectPaidGateFloors = true)
            if (!layout.perimeterClosed || layout.rejected.isNotEmpty()) throw CivsRejection("autonomy-layout-obstructed",
                mapOf("stage" to "retained-growth-infrastructure") + layout.rejected.mapValues { it.value.toString() })
            CivsRetainedGrowthPerimeter.validateResult(frame, retained, layout, allRoutes)

            val entrances = perimeterEntrances(city, forecast, frame, surveyed, retained, layout, envelopes.values)
            return next.copy(perimeterEntrances = entrances).also { validate(city, it) }
        }
        // This ring already has straight, shared gate axes. The legacy contour search
        // would move the walls over lots reserved for the next district.
        if (prior.grid != null) return CompletableFuture.completedFuture(finish(base, surface))
        var shore: CivPerimeterShore? = null
        val observeShore: ((CivPerimeterShore) -> Unit)? = surveyShore?.let { { survey -> shore = survey } }
        val frame = try {
            CivsSettlementPerimeter.adapt(reserved, base, surface, routes, retained.routes.values,
                envelopes = envelopes, insidePaid = paidWall.map { it.bounds }, surveyShore = observeShore)
        } catch (failure: CivsRejection) {
            val retry = shore ?: throw failure
            return requireNotNull(surveyShore)(retry.columns).thenApplyAsync({ native ->
                val proved = buildMap {
                    for (top in retry.columns) {
                        val column = native.at(top.x, top.z) ?: continue
                        val bottom = column.waterBottomY ?: continue
                        if (column.loaded && !column.natural && column.waterTopY == top.y && column.topY == top.y &&
                            column.groundY == top.y && top.y.toLong() - bottom in 1L..CivsWorld.MAXIMUM_SURFACE_WATER_DEPTH.toLong())
                            put(civsTerrainKey(top.x, top.z), column)
                    }
                }
                try {
                    if (proved.isEmpty() || native.minHeight != surface.minHeight || native.maxHeight != surface.maxHeight)
                        throw failure
                    val enriched = surface.copy(columns = surface.columns + proved)
                    finish(retry.separate(enriched), enriched)
                } catch (refusal: CivsRejection) {
                    throw CivsRejection(refusal.reason, refusal.values + mapOf("shore_requested" to retry.columns.size.toString(),
                        "shore_proved" to proved.size.toString())).also { it.initCause(refusal) }
                }
            }, executor)
        }
        return CompletableFuture.completedFuture(finish(frame, surface))
    }

    private fun completedPerimeter(city: Settlement, prior: CivSettlementPlan,
        retained: CivAutonomousAccess): CivCompletedPerimeter {
        fun incomplete(): Nothing = throw CivsRejection("autonomy-layout-obstructed",
            mapOf("stage" to "retained-growth-old-incomplete"))
        val entrances = prior.perimeterEntrances ?: incomplete()
        if (city.pendingDeletion != null || city.construction != null || city.constructionQueue.orEmpty().isNotEmpty() ||
            city.pendingControls.orEmpty().isNotEmpty() || city.buildings.any { it.phase != BuildingPhase.ACTIVE }) incomplete()
        val accepted = retained.infrastructure.associateBy { it.id }
        if (accepted.keys != city.buildings.filter { it.type.isInfrastructure }.mapTo(hashSetOf()) { it.id }) incomplete()
        val pieces = entrances.map { (id, stance) ->
            val piece = accepted[UUID.fromString(id)] ?: incomplete()
            if (piece.entrance != stance || piece.type !in setOf(BuildingType.GATE, BuildingType.WALL)) incomplete()
            piece
        }
        val captures = entrances.keys.associateWith { id -> retained.perimeterCaptures[UUID.fromString(id)] ?: incomplete() }
        val frame = CivsSettlementLayout.frame(city, prior.halfWidth)
        val edges = frame.wallObstacles + frame.gates.map { it.passage }
        if (pieces.any { piece ->
                (piece.bounds.min.x..piece.bounds.max.x).any { x -> (piece.bounds.min.z..piece.bounds.max.z).any { z ->
                    edges.none { x in it.min.x..it.max.x && z in it.min.z..it.max.z }
                } }
            } || !CivsRetainedGrowthPerimeter.closed(frame, pieces)) incomplete()
        return CivCompletedPerimeter(prior.revision, prior.halfWidth, prior.walls, prior.gates,
            frame.gates.map { it.side }, captures)
    }

    private fun perimeterEntrances(city: Settlement, forecast: Settlement, frame: CivSettlementFrame,
        surface: CivTerrainSurface, retained: CivAutonomousAccess, layout: CivSettlementInfrastructure,
        envelopes: Collection<CivBox>): Map<String, CivPosition> {
        val accepted = retained.infrastructure.mapTo(hashSetOf()) { it.id }
        val paidRoads = retained.roadColumns(city)
        val preferred = retained.publicRoutes(city).values.flatten().mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
        return layout.pieces.filter { it.id !in accepted && it.type in setOf(BuildingType.GATE, BuildingType.WALL) }
            .associate { piece -> piece.id.toString() to perimeterEntrance(forecast, piece, surface, frame, retained,
                envelopes, paidRoads, preferred) }
    }

    private fun perimeterEntrance(city: Settlement, piece: CivSettlementPiece, surface: CivTerrainSurface,
        frame: CivSettlementFrame, retained: CivAutonomousAccess, envelopes: Collection<CivBox>,
        paidRoads: Set<Long>, preferred: Set<Long>): CivPosition {
        val building = CivsInfrastructure.building(piece)
        val floors = piece.floorGrades()
        fun accepts(entrance: CivPosition): Boolean = try {
            CivsAutonomousTerraform.draft(city, CivTerraformOption(building.copy(entrance = entrance), 0),
                surface, retained, frame.wallObstacles, floors, protectedRoadColumns = paidRoads,
                paidGateFloors = piece.paidGateFloors, preferredRoads = preferred, waterFoundations = piece.waterFoundations)
            true
        } catch (rejection: CivsRejection) {
            if (!CivsRetainedGrowthPerimeter.geometric(rejection)) throw rejection
            false
        }
        if (accepts(building.entrance)) return building.entrance
        if (piece.type == BuildingType.WALL) {
            val bounds = piece.bounds
            val obstacles = frame.wallObstacles + envelopes
            val candidates = buildList {
                for (x in bounds.min.x..bounds.max.x) {
                    add(CivPosition(x, 0, bounds.min.z - 1)); add(CivPosition(x, 0, bounds.max.z + 1))
                }
                for (z in bounds.min.z..bounds.max.z) {
                    add(CivPosition(bounds.min.x - 1, 0, z)); add(CivPosition(bounds.max.x + 1, 0, z))
                }
            }.mapNotNull { point ->
                val native = surface.at(point.x, point.z)?.takeIf { it.loaded && (it.natural || it.dirtPath) }
                    ?: return@mapNotNull null
                if (obstacles.any { CivsAutonomousGeometry.horizontalContains(it, point) })
                    return@mapNotNull null
                val adjacent = civsTerrainKey(point.x.coerceIn(bounds.min.x, bounds.max.x),
                    point.z.coerceIn(bounds.min.z, bounds.max.z))
                val floor = floors[adjacent] ?: return@mapNotNull null
                point.copy(y = native.groundY + 1).takeIf { abs(native.groundY - floor) <= 1 && it != building.entrance }
            }.sortedWith(compareBy<CivPosition> { abs(it.x - city.center.x) + abs(it.z - city.center.z) }
                .thenBy { it.x }.thenBy { it.z })
            candidates.asSequence().take(16).firstOrNull(::accepts)?.let { return it }
        }
        throw CivsRejection("autonomy-layout-obstructed",
            mapOf("stage" to "retained-growth-builder-approach", "piece" to piece.id.toString(),
                "type" to piece.type.name, "entrance" to "${piece.entrance.x},${piece.entrance.y},${piece.entrance.z}"))
    }

    /** Same finite frontage, grading and route solver used by single-order placement. No world writes. */
    fun prepare(city: Settlement, templates: Map<BuildingType, Pair<CivBuilding, CivBuilding>>,
        surface: CivTerrainSurface, retained: CivAutonomousAccess,
        fortification: CivFortificationTemplate? = null,
        profile: List<BuildingType> = CivsAutonomy.completeProfile,
        halfWidth: Int? = null,
        inspectRoute: (CivRouteSearchStats) -> Unit = {},
        inspect: ((CivSettlementPlan, CivSettlementInfrastructure) -> Unit)? = null): CivSettlementPlan {
        val newFortifications = fortification != null && city.style == CivsFortifications.STYLE && city.autonomy?.plan == null &&
            city.autonomy != null && city.construction == null && city.constructionQueue.orEmpty().isEmpty() &&
            city.buildings.none { it.type.isInfrastructure } && retained.infrastructure.isEmpty() &&
            CivsSettlementLayout.frame(city).halfWidth > 56 && profile == CivsAutonomy.completeProfile
        val maximum = if (newFortifications) minOf(CivsRules.MAX_AUTONOMOUS_FORTIFICATIONS,
            CivsRules.decorationLimit(city) - city.buildings.count { it.type == BuildingType.DECORATION }) else 0
        for (count in maximum downTo 0) {
            var parkAdded = false
            try {
                return prepareOnce(city, templates, surface, retained, fortification, count, profile, halfWidth, inspectRoute, inspect,
                    parkReserved = { parkAdded = true })
            } catch (failure: CivsRejection) {
                // A new garden may change the dry cut or a gate connector. Retry only after it took a parcel.
                if (!parkAdded) {
                    if (count == 0) throw failure
                    continue
                }
            }
            try { return prepareOnce(city, templates, surface, retained, fortification, count, profile, halfWidth, inspectRoute, inspect) }
            catch (failure: CivsRejection) { if (count == 0) throw failure }
        }
        throw CivsRejection("autonomy-no-site")
    }

    /** A disposable reservation belongs only to an ordinary growth attempt, never to a paid or queued site. */
    private fun releaseUnbuiltPark(city: Settlement, retained: CivAutonomousAccess, profile: List<BuildingType>): Settlement? {
        val prior = current(city) ?: return null
        val gardens = prior.plots.filter { it.isGarden() }
        val ids = gardens.map { it.building.id }
        if (ids.isEmpty() || ids.any { city.building(it) != null || it in retained.routes } ||
            city.construction != null || !city.deferredConstruction.isNullOrEmpty() ||
            !city.constructionQueue.isNullOrEmpty() || !city.pendingControls.isNullOrEmpty() ||
            profile.dropLast(1) != city.buildings.filter { !it.type.isInfrastructure && it.type != BuildingType.DECORATION }
                .map { it.type }) return null
        val plan = prior.copy(plots = prior.plots - gardens.toSet(), routes = prior.routes - ids.map { it.toString() })
        return city.copy(autonomy = requireNotNull(city.autonomy).copy(plan = plan))
    }

    /** Add a quarter only after the next ordinary plot no longer fits the current one. Paid work stays pinned. */
    internal fun prepareDevelopmentGrowth(city: Settlement, templates: Map<BuildingType, Pair<CivBuilding, CivBuilding>>,
        surface: CivTerrainSurface, retained: CivAutonomousAccess, profile: List<BuildingType>,
        fortification: CivFortificationTemplate?, laterGrowth: List<BuildingType>,
        initialGrid: CivTownGrid? = null): CivSettlementPlan {
        val grid = current(city)?.grid ?: initialGrid
        if (grid != null) {
            var first: CivsRejection? = null
            for (type in listOf(profile.last()) + laterGrowth) {
                val request = if (type == profile.last()) profile else profile.dropLast(1) + type
                var prefer = type == BuildingType.BUILDER_HUT && request.size == 2 && city.autonomy?.plan == null &&
                    retained.routes.isEmpty() && retained.infrastructure.isEmpty() && retained.paidHallLeadOut.isEmpty()
                do {
                    var changed = false
                    var forecast: CivSettlementPlan? = null
                    try {
                        return prepareOnce(city, templates, surface, retained, null, 0, request, CivsQuarterPacking.HALF,
                            {}, { plan, _ -> forecast = plan }, parkReserved = {}, newGrid = grid,
                            preferFounding = if (prefer) ({ changed = true }) else null)
                    } catch (failure: CivsRejection) {
                        if (failure.reason == "autonomy-layout-obstructed" && failure.values["stage"] == "infrastructure" &&
                            forecast != null && fullyLoadedSurvey(city, surface))
                            ordinaryGrowth(city, requireNotNull(forecast), retained, type, failure, current(city) == null)?.let { return it }
                        if (!canYieldGrowth(failure)) throw failure
                        if (!changed && first == null) first = failure
                    }
                    // A softer first approach can lose a mandatory plot. Retry its original grade exactly once.
                    prefer = false
                } while (changed)
            }
            throw requireNotNull(first)
        }
        val firstRefusal = try {
            return prepareGrowth(city, templates, surface, retained, profile, fortification)
        } catch (failure: CivsRejection) {
            failure
        }
        if (laterGrowth.isEmpty() || !canYieldGrowth(firstRefusal) || !fullyLoadedSurvey(city, surface)) throw firstRefusal
        val adopted = current(city) ?: throw firstRefusal
        if (adopted.plots.any { !it.isGarden() && city.building(it.building.id) == null } ||
            city.buildings.filter { it.type.isInfrastructure }.mapTo(hashSetOf()) { it.id } !=
                retained.infrastructure.mapTo(hashSetOf()) { it.id }) throw firstRefusal
        // The ordered town profile bounds the work. All projects reuse the same loaded terrain and paid journals.
        val existingTypes = profile.dropLast(1)
        for (type in laterGrowth) {
            try {
                return prepareGrowth(city, templates, surface, retained, existingTypes + type, fortification)
            } catch (failure: CivsRejection) {
                if (!canYieldGrowth(failure)) throw failure
            }
        }
        throw firstRefusal
    }

    private fun canYieldGrowth(failure: CivsRejection): Boolean =
        civicObstruction(failure) && failure.values["stage"] !in setOf("retained-growth-old-incomplete", "retained-growth-capture")

    fun prepareGrowth(city: Settlement, templates: Map<BuildingType, Pair<CivBuilding, CivBuilding>>,
        surface: CivTerrainSurface, retained: CivAutonomousAccess, profile: List<BuildingType>,
        fortification: CivFortificationTemplate? = null): CivSettlementPlan {
        try {
            return growQuarter(city, templates, surface, retained, profile, fortification)
        } catch (failure: CivsRejection) {
            // Retry the whole ordinary admission, including paid approaches and deferred perimeter checks.
            if (!civicObstruction(failure)) throw failure
            val released = releaseUnbuiltPark(city, retained, profile) ?: throw failure
            return growQuarter(released, templates - BuildingType.DECORATION, surface, retained, profile, fortification)
        }
    }

    private fun CivSettlementPlan.unbuiltPerimeter(retained: CivAutonomousAccess) =
        retained.infrastructure.isEmpty() && perimeterEntrances == null &&
            completedPerimeters.isNullOrEmpty() && plots.none { it.fortification != null }

    private fun CivSettlementPlan.deferredExterior(city: Settlement): CivBuilding? {
        val marker = deferredPerimeter?.takeIf { it.stage == "infrastructure" } ?: return null
        return city.building(marker.plotId)?.takeIf { it.phase == BuildingPhase.ACTIVE &&
            it.anchor == marker.plotAnchor && it.type in CivsSettlementLayout.exteriorTypes }
    }

    private fun growQuarter(city: Settlement, templates: Map<BuildingType, Pair<CivBuilding, CivBuilding>>,
        surface: CivTerrainSurface, retained: CivAutonomousAccess, profile: List<BuildingType>,
        fortification: CivFortificationTemplate?): CivSettlementPlan {
        var last: CivsRejection? = null
        val compactFounding = city.autonomy?.let {
            it.plan == null && it.layoutHalfWidth == CivsSettlementGrowth.initialHalfWidth(city)
        } == true
        var deferredInfrastructure: CivsRejection? = null
        var deferredRoadPerimeter: CivsRejection? = null
        val prior = current(city)
        val actual = city.buildings.filter { !it.type.isInfrastructure && it.type != BuildingType.DECORATION }.map { it.type }
        val paidInfrastructure = city.buildings.filter { it.type.isInfrastructure }.mapTo(hashSetOf()) { it.id }
        val foundingStreet = compactFounding && city.buildings.singleOrNull()?.let { civsAutonomousHallSite(city, it) } == true &&
            profile == listOf(BuildingType.TOWN_HALL, BuildingType.BUILDER_HUT) &&
            city.construction == null && city.constructionQueue.isNullOrEmpty() && city.deferredConstruction.isNullOrEmpty() &&
            city.pendingControls.isNullOrEmpty() && retained.infrastructure.isEmpty() && retained.routes.isEmpty()
        var civicFallbackAvailable = paidCivicStage(city, surface, retained, profile) != null
        val exteriorTarget = profile.lastOrNull()?.takeIf { type ->
            prior != null && type in CivsSettlementLayout.exteriorTypes && profile.dropLast(1) == actual &&
                paidInfrastructure.isEmpty() && prior.unbuiltPerimeter(retained) &&
                city.constructionQueue.orEmpty().isEmpty() && city.pendingControls.orEmpty().isEmpty() &&
                CivsAutonomy.nextGoal(city)?.let { it.type == type && it.targetLevel == 1 && it.buildingId == null } == true
        }
        val freshExteriorTarget = exteriorTarget?.takeIf { prior?.deferredPerimeter == null }
        val continuingExterior = exteriorTarget?.let { prior?.deferredExterior(city) }
        // The founding hall cannot become active without timber and stone. On the
        // same deferred, unpaid ring try those two streets before another wall search.
        if (exteriorTarget != null && prior != null && prior.deferredPerimeter?.stage == "infrastructure" &&
            city.buildings.any { civsAutonomousHallSite(city, it) } &&
            foundingProducer(city, prior, exteriorTarget)) {
            val reason = CivsRejection("autonomy-layout-obstructed", mapOf("stage" to "infrastructure"))
            continueDeferredExterior(city, prior, templates, surface, retained, profile, reason)?.let { return it }
        }
        val civicTarget = profile.lastOrNull()?.takeIf {
            profile.dropLast(1) == actual && !it.isInfrastructure && it !in CivsSettlementLayout.exteriorTypes && it != BuildingType.DECORATION &&
                city.buildings.all { building -> building.phase == BuildingPhase.ACTIVE } &&
                paidInfrastructure == retained.infrastructure.mapTo(hashSetOf()) { piece -> piece.id } &&
                (paidInfrastructure.isEmpty() || prior?.deferredPerimeter != null) &&
                prior?.plots?.all { plot -> plot.fortification == null } == true
        }
        val redrawTarget = civicTarget?.takeIf { target ->
            paidInfrastructure.isEmpty() && city.constructionQueue.orEmpty().isEmpty() &&
                city.buildings.none { it.schematicId.startsWith("civs/fortifications/v1/") } &&
                city.pendingControls.orEmpty().isEmpty() && CivsAutonomy.nextGoal(city)?.let { goal ->
                    goal.type == target && goal.targetLevel == 1 && goal.buildingId == null
                } == true && fullyLoadedSurvey(city, surface)
        }
        fun deferredForecast(forecast: CivSettlementPlan?, failure: CivsRejection, routeBudget: Boolean): CivSettlementPlan? =
            if (!routeBudget && civicTarget != null && forecast != null &&
                failure.reason == "autonomy-layout-obstructed" && failure.values["stage"] in deferredPerimeterStages &&
                CivsRetainedGrowthPerimeter.geometric(failure) &&
                failure.values.keys.none { it in setOf("chunks-unloaded", "world-unloaded", "lands-denied") })
                ordinaryGrowth(city, forecast, retained, civicTarget, failure)
            else null
        var ordinaryWithoutNewPerimeter: CivSettlementPlan? = null
        var civicRefusal: CivsRejection? = null
        var retainedJunction: CivsRejection? = null
        var currentWidthRefusal: CivsRejection? = null
        var crampedWidth: Int? = null
        var alternatives = 0
        val widths = CivsSettlementGrowth.halfWidths(city)
        val order = if (compactFounding && profile.lastOrNull() == BuildingType.BUILDER_HUT)
            CivsTownStreets.foundingWidths(city, templates[BuildingType.BUILDER_HUT], widths) else widths
        for (width in order) {
            var routeBudget = false
            val inspectRoute: (CivRouteSearchStats) -> Unit = { if (it.outcome == "route-budget") routeBudget = true }
            var forecast: CivSettlementPlan? = null
            var steepUnbuiltRing = false
            val inspect: ((CivSettlementPlan, CivSettlementInfrastructure) -> Unit)? = when {
                // The optional park can cause a second attempt. Keep the first complete street,
                // never a partial diagnostic snapshot from an unplaced plot or failed gate.
                foundingStreet -> { plan, layout ->
                    if (forecast == null && !layout.perimeterClosed && layout.pieces.size <= CivsRules.MAX_INFRASTRUCTURE &&
                        layout.rejected.isNotEmpty() && layout.rejected.keys.all {
                            it == "infrastructure-slope" || it == "protected-terrain"
                        }) forecast = plan
                }
                freshExteriorTarget != null -> { plan, layout ->
                    if ("gate-connection-failed" in layout.rejected) forecast = plan
                    steepUnbuiltRing = freshExteriorTarget == BuildingType.QUARRY && width == prior?.halfWidth &&
                        !layout.perimeterClosed && layout.rejected.size == 1 && (layout.rejected["infrastructure-slope"] ?: 0) > 0
                }
                civicTarget != null && ordinaryWithoutNewPerimeter == null -> { plan, _ -> forecast = plan }
                else -> null
            }
            try { return prepare(city, templates, surface, retained, fortification, profile, width, inspectRoute, inspect) }
            catch (failure: CivsRejection) {
                if (!routeBudget && failure.reason == "autonomy-search-budget" && failure.values["stage"] == "dry-perimeter") {
                    // A wider cut exhausting its budget does not revoke an earlier geometric refusal.
                    // Reuse only the existing paid civic fallback, with all of its native admission guards.
                    civicRefusal?.let { previous ->
                        deferCivicParcel(city, templates, surface, retained, profile, previous)?.let { return it }
                    }
                    ordinaryWithoutNewPerimeter?.let { return it }
                }
                if (failure.values["stage"] == "retained-growth-old-incomplete" ||
                    failure.reason !in setOf("autonomy-no-site", "autonomy-layout-obstructed", "autonomy-no-path")) throw failure
                if (compactFounding && deferredInfrastructure == null && failure.reason == "autonomy-layout-obstructed" &&
                    failure.values["stage"] == "infrastructure") deferredInfrastructure = failure
                if (compactFounding && deferredRoadPerimeter == null && initialRoadPerimeterMayWait(city, failure))
                    deferredRoadPerimeter = failure
                last = failure
                if ((continuingExterior != null || freshExteriorTarget == BuildingType.QUARRY) && width == prior?.halfWidth)
                    currentWidthRefusal = failure
                val original = forecast
                if (foundingStreet && original != null && !routeBudget && failure.reason == "autonomy-layout-obstructed" &&
                    failure.values["stage"] == "infrastructure" && civicObstruction(failure) && fullyLoadedSurvey(city, surface))
                    ordinaryGrowth(city, original, retained, BuildingType.BUILDER_HUT, failure, founding = true)?.let { return it }
                if (prior != null && freshExteriorTarget != null && original != null)
                    deferExteriorGate(city, prior, original, retained, freshExteriorTarget, failure)?.let { return it }
                // Do not wait for a speculative wider ring before the quarry that supplies the founding hall.
                if (prior != null && steepUnbuiltRing && !routeBudget && failure.reason == "autonomy-layout-obstructed" &&
                    failure.values["stage"] == "infrastructure") {
                    val frontage = foundingExit(city, surface, retained)
                    if (frontage != null)
                        continueDeferredExterior(city, prior, templates, surface, retained, profile, failure, frontage)?.let { return it }
                }
                if (continuingExterior != null && retainedJunction == null && retainedGateJunction(failure, retained))
                    retainedJunction = failure
                if (civicFallbackAvailable && !routeBudget && civicObstruction(failure)) {
                    // The town already owes a ring. If that ring still fails, prove the ordinary parcel
                    // against the paid roads before spending route budgets on speculative wider rings.
                    if (prior?.deferredPerimeter != null && width == prior.halfWidth &&
                        failure.values["stage"] == "infrastructure") {
                        deferCivicParcel(city, templates, surface, retained, profile, failure)?.let { return it }
                        // The fallback already surveyed every width on this immutable capture.
                        civicFallbackAvailable = false
                        civicRefusal = null
                    } else civicRefusal = failure
                }
                if (ordinaryWithoutNewPerimeter == null)
                    ordinaryWithoutNewPerimeter = deferredForecast(forecast, failure, routeBudget)
                if (redrawTarget != null) {
                    if (routeBudget || !CivsRetainedGrowthPerimeter.geometric(failure) || failure.values.keys.any {
                            it.contains("unloaded") || it.contains("lands-denied") || it.contains("storage-unavailable")
                        }) crampedWidth = null
                    else if (width == prior?.halfWidth && failure.reason == "autonomy-no-site" &&
                        failure.values["type"] == redrawTarget.name &&
                        failure.values["frontage_candidates"] == "0" && failure.values["infill_candidates"] == "0" &&
                        failure.values["samples"] == "" && failure.values["draft_samples"] == "") crampedWidth = width
                }
                if (alternatives < 3 && !routeBudget && CivsRetainedGrowthPerimeter.geometric(failure)) {
                    val adopted = current(city)
                    val envelopes = city.buildings.filterNot { it.type.isInfrastructure }.associate { building ->
                        val actual = actualPlot(city, building, templates)
                        val old = adopted?.plots?.firstOrNull { it.building.id == building.id }
                        building.id to if (old == null) actual.envelope else union(actual.envelope, old.envelope)
                    }
                    val nominal = CivsSettlementLayout.frame(city, width)
                    for (candidate in CivsRetainedGrowthPerimeter.candidates(city, nominal, surface, retained, envelopes)) {
                        if (alternatives == 3) break
                        alternatives++
                        routeBudget = false
                        try { return prepareOnce(city, templates, surface, retained, fortification, 0, profile,
                            width, inspectRoute, null, candidate) }
                        catch (alternative: CivsRejection) {
                            if (routeBudget || !CivsRetainedGrowthPerimeter.geometric(alternative)) throw alternative
                            last = alternative
                        }
                    }
                }
            }
        }
        if (prior != null && retainedJunction != null)
            continueDeferredExterior(city, prior, templates, surface, retained, profile, retainedJunction)?.let { return it }
        // The widest ring can simply leave no space at the outer edge. Keep the actual obstruction too.
        if (currentWidthRefusal != null) CivsDiagnostics.event("autonomous_exterior_plan_blocked",
            "city" to city.id, "type" to exteriorTarget, "half_width" to prior?.halfWidth,
            "retained_junction" to (retainedJunction != null), "reason" to currentWidthRefusal.reason,
            "details" to currentWidthRefusal.values)
        civicRefusal?.let { failure ->
            deferCivicParcel(city, templates, surface, retained, profile, failure)?.let { return it }
        }
        ordinaryWithoutNewPerimeter?.let { return it }
        val width = crampedWidth ?: throw requireNotNull(deferredInfrastructure ?: deferredRoadPerimeter ?: last)
        // The adopted dry cut enclosed its earlier civic plots tightly. Redraw only its unpaid outline.
        var forecast: CivSettlementPlan? = null
        var routeBudget = false
        return try {
            prepareOnce(city, templates, surface, retained, null, 0, profile, width,
                { if (it.outcome == "route-budget") routeBudget = true }, { plan, _ -> forecast = plan },
                redrawUnbuiltPerimeter = true)
        } catch (failure: CivsRejection) {
            deferredForecast(forecast, failure, routeBudget) ?: throw failure
        }
    }

    private fun paidCivicStage(city: Settlement, surface: CivTerrainSurface, retained: CivAutonomousAccess,
        profile: List<BuildingType>): String? {
        val target = profile.lastOrNull() ?: return null
        val stage = when (target) {
            BuildingType.HOUSE -> HOUSING_PERIMETER
            in ordinaryParcelTypes -> CIVIC_PERIMETER
            else -> return null
        }
        val prior = current(city) ?: return null
        val ordinary = city.buildings.filter { !it.type.isInfrastructure && it.type != BuildingType.DECORATION }
        return stage.takeIf {
            city.autonomy?.paused == false && city.pendingDeletion == null &&
                city.inventory?.mode == CivStorageMode.PHYSICAL && profile.dropLast(1) == ordinary.map { it.type } &&
                (stage != CIVIC_PERIMETER || CivsAutonomy.nextGoal(city)?.let { goal ->
                    goal.targetLevel == 1 && goal.buildingId == null &&
                        (target == goal.type || target in CivsAutonomy.laterGrowthTypes(city, goal.type))
                } == true) &&
                city.construction == null && city.constructionQueue.orEmpty().isEmpty() && city.pendingControls.orEmpty().isEmpty() &&
                city.buildings.all { it.phase == BuildingPhase.ACTIVE && !it.schematicId.startsWith("civs/fortifications/v1/") } &&
                prior.perimeterEntrances == null && prior.completedPerimeters.isNullOrEmpty() &&
                prior.plots.all { it.fortification == null && (it.isGarden() || city.building(it.building.id) != null) } &&
                city.buildings.filter { it.type.isInfrastructure }.mapTo(hashSetOf()) { it.id } ==
                    retained.infrastructure.mapTo(hashSetOf()) { it.id } && fullyLoadedSurvey(city, surface)
        }
    }

    private fun civicObstruction(failure: CivsRejection): Boolean =
        CivsRetainedGrowthPerimeter.geometric(failure) && failure.values.keys.none {
            it.contains("unloaded") || it.contains("lands-denied") || it.contains("storage-unavailable")
        }

    internal fun compactCivicMayFit(city: Settlement, surface: CivTerrainSurface, retained: CivAutonomousAccess,
        profile: List<BuildingType>, failure: CivsRejection): Boolean =
        failure.reason == "autonomy-no-site" && failure.values["type"] == profile.lastOrNull()?.name &&
            failure.values["frontage_candidates"] == "0" && failure.values["frontage_options"] == "0" &&
            failure.values["infill_candidates"] == "0" && failure.values["infill_options"] == "0" &&
            failure.values["samples"] == "" && failure.values["draft_samples"] == "" && civicObstruction(failure) &&
            paidCivicStage(city, surface, retained, profile) == CIVIC_PERIMETER

    internal fun deferCivicParcel(city: Settlement, templates: Map<BuildingType, Pair<CivBuilding, CivBuilding>>,
        surface: CivTerrainSurface, retained: CivAutonomousAccess, profile: List<BuildingType>, failure: CivsRejection): CivSettlementPlan? {
        val stage = paidCivicStage(city, surface, retained, profile) ?: return null
        if (!civicObstruction(failure)) return null
        val reason = CivsRejection("autonomy-layout-obstructed", failure.values + ("stage" to stage))
        // The parcel and its road still use ordinary native admission. Only the unpaid boundary waits.
        val widths = CivsSettlementGrowth.halfWidths(city)
        for ((width, redraw) in listOf(widths.first() to false) + widths.map { it to true }) {
            val candidate = try {
                prepareOnce(city, templates, surface, retained, null, 0, profile, width,
                    {}, null, redrawUnbuiltPerimeter = redraw, deferPerimeter = reason)
            } catch (rejected: CivsRejection) {
                if (civicObstruction(rejected)) continue
                throw rejected
            }
            CivsDiagnostics.event(if (stage == HOUSING_PERIMETER) "autonomous_housing_perimeter_candidate"
                else "autonomous_civic_perimeter_candidate", "city" to city.id,
                "reason" to failure.reason, "details" to failure.values, "half_width" to width,
                "plot" to candidate.deferredPerimeter?.plotId)
            return candidate
        }
        return null
    }

    private fun retainedGateJunction(failure: CivsRejection, retained: CivAutonomousAccess): Boolean {
        val details = failure.values
        if (failure.reason != "autonomy-layout-obstructed" || details["stage"] != "gate-junction" ||
            details["fully_loaded"] != "true" || details["retained_crossing"] != "true" || !civicObstruction(failure)) return false
        val crossing = details["first"] ?: return false
        return retained.routes.values.any { route -> route.any { point -> "${point.x},${point.z}" == crossing } }
    }

    /** Old dry cuts recorded the portal axis as north/east regardless of which side was outside.
     * Read the direction from the paid walk only for candidate frontage. The saved ring stays pinned. */
    private fun foundingExit(city: Settlement, surface: CivTerrainSurface, retained: CivAutonomousAccess): CivSettlementFrame? {
        val hall = city.buildings.singleOrNull { civsAutonomousHallSite(city, it) } ?: return null
        val forester = city.buildings.singleOrNull { it.type == BuildingType.FORESTER && it.phase == BuildingPhase.ACTIVE } ?: return null
        val walk = retained.routes[forester.id]
        if (walk == null || walk.firstOrNull() != hall.entrance || walk.last() != forester.entrance) {
            CivsDiagnostics.event("autonomous_quarry_exit_unavailable", "city" to city.id,
                "owner" to forester.id, "reason" to "paid-route-unverified")
            return null
        }
        val frame = CivsSettlementLayout.frame(city)
        val gate = frame.gates.singleOrNull() ?: return null
        if (gate.passage.max.x - gate.passage.min.x != 4 || gate.passage.max.z - gate.passage.min.z != 4) return null
        val at = walk.indexOfFirst { it.x == gate.center.x && it.z == gate.center.z }
        if (at < 3 || at + 3 > walk.lastIndex) return null
        // Six steps in a straight line through the five-column gate and both approaches.
        val from = walk[at - 3]
        val to = walk[at + 3]
        val side = when {
            to.z == from.z - 6 -> 0
            to.x == from.x + 6 -> 1
            to.z == from.z + 6 -> 2
            to.x == from.x - 6 -> 3
            else -> return null
        }
        val local = Math.floorMod(side - frame.rotation / 90, 4)
        if (local % 2 != gate.side % 2) return null
        for (i in at - 3..at + 3) {
            val p = walk[i]
            val native = surface.at(p.x, p.z)
            if (native?.loaded != true || native.waterTopY != null || native.groundY != p.y - 1 || native.topY != native.groundY) {
                CivsDiagnostics.event("autonomous_quarry_exit_unavailable", "city" to city.id, "owner" to forester.id,
                    "reason" to "paid-floor-unverified", "feet" to p, "observed" to native)
                return null
            }
        }
        return frame.copy(gates = listOf(gate.copy(side = local)))
    }

    private fun foundingProducer(city: Settlement, prior: CivSettlementPlan, next: BuildingType): Boolean {
        val marker = prior.deferredPerimeter ?: return false
        val built = city.building(marker.plotId) ?: return false
        if (built.anchor != marker.plotAnchor || built.phase != BuildingPhase.ACTIVE) return false
        return next == BuildingType.FORESTER && built.type == BuildingType.BUILDER_HUT ||
            next == BuildingType.QUARRY && built.type == BuildingType.FORESTER
    }

    /** An unbuilt perimeter can wait for another exterior parcel inside the same adopted plan. */
    private fun continueDeferredExterior(city: Settlement, prior: CivSettlementPlan,
        templates: Map<BuildingType, Pair<CivBuilding, CivBuilding>>, surface: CivTerrainSurface,
        retained: CivAutonomousAccess, profile: List<BuildingType>, failure: CivsRejection,
        frontage: CivSettlementFrame? = null): CivSettlementPlan? {
        if (!fullyLoadedSurvey(city, surface)) return null
        val founding = frontage != null && profile.last() == BuildingType.QUARRY || foundingProducer(city, prior, profile.last())
        val retainedPlots = prior.plots.map { old ->
            if (old.isGarden() && city.building(old.building.id) == null) return@map old
            val existing = city.building(old.building.id) ?: return null
            if (existing.phase != BuildingPhase.ACTIVE && !(founding && civsAutonomousHallSite(city, existing))) return null
            // A completed control relocation updates the active building before its adopted parcel.
            old.copy(building = old.building.copy(control = existing.control))
        }
        val reason = CivsRejection(failure.reason, mapOf("stage" to "infrastructure"))
        val prepared = try {
            prepareOnce(city, templates, surface, retained, null, 0, profile, prior.halfWidth,
                {}, null, candidateFrame = frontage, deferPerimeter = reason)
        } catch (rejected: CivsRejection) {
            if (civicObstruction(rejected)) return null
            throw rejected
        }
        val marker = requireNotNull(prepared.deferredPerimeter)
        val plot = prepared.plots.single { it.building.id == marker.plotId }
        // A paid grade correction can postdate the adopted layout. Require both ends of its receipt.
        val retainedRoutes = prior.routes.mapValues { (id, original) ->
            city.roadRouteOverrides?.get(id)?.takeIf {
                it.originalRoute == original && it.route == retained.routes[UUID.fromString(id)]
            }?.route ?: original
        }
        if (prepared.halfWidth != prior.halfWidth || prepared.walls != prior.walls || prepared.gates != prior.gates ||
            prepared.plots.filterNot { it == plot } != retainedPlots || prepared.routes - marker.plotId.toString() != retainedRoutes ||
            (prior.walls + prior.gates).any { CivsAutonomousGeometry.overlaps(it, plot.envelope) }) return null
        val pending = prepared.copy(gateSides = prior.gateSides)
        val adopted = city.copy(autonomy = requireNotNull(city.autonomy).copy(plan = pending))
        if (next(adopted, profile.last()) != plot) return null
        CivsDiagnostics.event("autonomous_exterior_perimeter_candidate", "city" to city.id, "plot" to marker.plotId,
            "stage" to failure.values["stage"], "reason" to failure.reason, "half_width" to pending.halfWidth)
        return pending
    }

    /** A successful ordinary draft can outlive the optional gate search on an unbuilt ring. */
    private fun deferExteriorGate(city: Settlement, prior: CivSettlementPlan, forecast: CivSettlementPlan,
        retained: CivAutonomousAccess, target: BuildingType, failure: CivsRejection): CivSettlementPlan? {
        val details = failure.values
        val exhausted = details["route-budget"]?.toIntOrNull() ?: 0
        if (failure.reason != "autonomy-no-path" || details["stage"] != "gate-connection" ||
            details["fully_loaded"] != "true" || details["type"] != target.name || exhausted <= 0 ||
            forecast.plots.any { it.fortification != null }) return null
        val plot = forecast.plots.singleOrNull { it.building.id.toString() == details["plot"] } ?: return null
        if ((forecast.walls + forecast.gates).any { CivsAutonomousGeometry.overlaps(it, plot.envelope) } ||
            prior.routes.any { (id, route) -> UUID.fromString(id) !in retained.routes && forecast.routes[id] != route })
            return null
        val reason = CivsRejection(failure.reason, mapOf("stage" to "infrastructure"))
        val pending = ordinaryGrowth(city, forecast.copy(revision = Math.addExact(prior.revision, 1L)),
            retained, target, reason)?.takeIf { it.deferredPerimeter?.plotId == plot.building.id } ?: return null
        val autonomy = requireNotNull(city.autonomy).copy(layoutHalfWidth = pending.halfWidth, plan = pending)
        if (next(city.copy(autonomy = autonomy), target)?.building?.id != plot.building.id) return null
        CivsDiagnostics.event("autonomous_exterior_perimeter_candidate", "city" to city.id, "plot" to plot.building.id,
            "stage" to "gate-connection", "reason" to "route-budget", "attempts" to exhausted, "half_width" to pending.halfWidth)
        return pending
    }

    private fun ordinaryGrowth(city: Settlement, forecast: CivSettlementPlan, retained: CivAutonomousAccess,
        target: BuildingType, failure: CivsRejection, founding: Boolean = false): CivSettlementPlan? {
        val prior = current(city)
        // A deferred forecast cannot replace exact perimeter membership or its completed history.
        if (prior?.perimeterEntrances != null || !prior?.completedPerimeters.isNullOrEmpty()) return null
        if (retained.infrastructure.isNotEmpty() && !protectsPaidApproach(failure.values["stage"])) {
            if (prior?.deferredPerimeter == null || forecast.halfWidth != prior.halfWidth || forecast.walls != prior.walls ||
                forecast.gates != prior.gates || forecast.gateSides != prior.gateSides) return null
        }
        // Each unpaid garden and its route must survive ordinary growth unchanged.
        val gardens = prior?.plots.orEmpty().filter { it.isGarden() && city.building(it.building.id) == null }
        if (gardens.any { garden -> garden !in forecast.plots ||
                forecast.routes[garden.building.id.toString()] != prior?.routes?.get(garden.building.id.toString()) }) return null
        val reserved = if (founding) forecast.plots.filter { it.isGarden() } else gardens +
            forecast.plots.filter { forecast.grid != null && CivsQuarterGarden.isGarden(it.building.schematicId) }
        val next = forecast.plots.filter { it !in reserved && city.building(it.building.id) == null }.singleOrNull()
            ?.takeIf { it.building.type == target && it.building.level == 1 && it.fortification == null } ?: return null
        if (!city.buildings.filterNot { it.type.isInfrastructure }.all { actual ->
                civsSameBuildingGeometry(forecast.plots.singleOrNull { it.building.id == actual.id }?.building,
                    actual.copy(phase = BuildingPhase.SITE))
            } || retained.routes.any { (id, route) ->
                city.building(id)?.type?.isInfrastructure == false && forecast.routes[id.toString()] != route
            }) return null
        val approach = forecast.routes[next.building.id.toString()] ?: return null
        if (approach.lastOrNull() != next.building.entrance ||
            city.buildings.none { CivsRules.isDepot(it) && it.entrance == approach.firstOrNull() } ||
            approach.any { p -> forecast.walls.any { CivsAutonomousGeometry.horizontalContains(it, p) } }) return null
        val crossing = failure.values["first"]?.split(',')?.takeIf { it.size == 2 }?.mapNotNull(String::toIntOrNull)
            ?.takeIf { it.size == 2 }?.let { CivPosition(it[0], city.center.y, it[1]) }
        val pending = forecast.copy(deferredPerimeter = CivDeferredPerimeter(requireNotNull(failure.values["stage"]),
            next.building.id, next.building.anchor, crossing))
        return runCatching { validate(city, pending); pending }.getOrNull()
    }

    private fun prepareOnce(city: Settlement, templates: Map<BuildingType, Pair<CivBuilding, CivBuilding>>,
        surface: CivTerrainSurface, retained: CivAutonomousAccess, fortification: CivFortificationTemplate?, count: Int,
        profile: List<BuildingType>, halfWidth: Int?,
        inspectRoute: (CivRouteSearchStats) -> Unit,
        inspect: ((CivSettlementPlan, CivSettlementInfrastructure) -> Unit)?,
        candidateFrame: CivSettlementFrame? = null, redrawUnbuiltPerimeter: Boolean = false,
        deferPerimeter: CivsRejection? = null, parkReserved: (() -> Unit)? = null,
        newGrid: CivTownGrid? = null, preferFounding: (() -> Unit)? = null): CivSettlementPlan {
        val frameCity = if (redrawUnbuiltPerimeter) city.copy(autonomy = city.autonomy?.copy(plan = null)) else city
        val adopted = current(city)
        val garden = templates[BuildingType.DECORATION]?.first
        val foundingGarden = garden?.schematicId == CivsHallGarden.ID && city.inventory?.mode == CivStorageMode.PHYSICAL &&
            parkReserved != null && city.autonomy != null && adopted == null && count == 0 &&
            city.buildings.singleOrNull()?.type == BuildingType.TOWN_HALL && BuildingType.DECORATION !in profile &&
            profile.size in 2 until CivsAutonomy.completeProfile.size
        val grid = adopted?.grid ?: newGrid
        val blocks = grid?.let { CivsTownBlocks(city.buildings.first { b -> b.type == BuildingType.TOWN_HALL }, it) }
        val frame = (blocks?.frame(city.center, adopted, surface) ?: candidateFrame ?: CivsSettlementLayout.frame(frameCity,
            halfWidth ?: city.autonomy?.layoutHalfWidth, hallGarden = foundingGarden))
            .let { if (count > 0) it.copy(fortified = true) else it }
        val expanding = frame.halfWidth > CivsSettlementLayout.frame(city).halfWidth
        val predecessor = adopted?.takeIf { expanding && it.perimeterEntrances != null }?.let {
            if (!fullyLoadedSurvey(city, surface)) throw CivsRejection("chunks-unloaded")
            completedPerimeter(city, it, retained)
        }
        val retainedGrowth = candidateFrame != null || predecessor != null
        val actual = city.buildings.map { city.constructionOrder(it.id)?.plannedBuilding ?: it }
        val actualPlots = actual.filterNot { it.type.isInfrastructure }.map { actualPlot(city, it, templates) }
        val plots = adopted?.plots.orEmpty().filter { old -> city.building(old.building.id) != null || old.isGarden() ||
            !expanding && deferPerimeter == null && (old.building.type != BuildingType.QUARRY ||
                !CivsAutonomousGeometry.overlaps(old.envelope, frame.core, 3)) }
            .map { old -> actualPlots.firstOrNull { it.building.id == old.building.id }
            ?.let { it.copy(envelope = union(old.envelope, it.envelope), fortification = old.fortification) } ?: old }.toMutableList()
        plots += actualPlots.filter { actualPlot -> plots.none { it.building.id == actualPlot.building.id } }
        var projected = city.copy(construction = null, deferredConstruction = null, constructionQueue = emptyList(),
            buildings = actual.map { b -> b.copy(phase = if (plots.any { it.building.id == b.id && it.fortification != null })
                b.phase else BuildingPhase.ACTIVE,
                bounds = plots.firstOrNull { it.building.id == b.id }?.envelope ?: b.bounds) } +
                plots.filter { plot -> actual.none { it.id == plot.building.id } }.map { it.building.copy(bounds = it.envelope,
                    phase = if (it.building.type == BuildingType.WAREHOUSE) BuildingPhase.ACTIVE else it.building.phase) })
        val keptPlots = plots.mapTo(hashSetOf()) { it.building.id.toString() }
        val routes = adopted?.routes.orEmpty().filter { (id, _) -> id in keptPlots || !expanding && !redrawUnbuiltPerimeter &&
            adopted?.plots.orEmpty().none { it.building.id.toString() == id } }.mapKeys { UUID.fromString(it.key) }.toMutableMap()
        routes += retained.routes.filterKeys { city.building(it)?.type?.isInfrastructure == false }
        val preferredRoads = (routes - CivsWallApproachCleanup.retired(city, retained.routes)).values.flatten()
            .mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
        // A re-seeded full forecast arrives in saved plot order (usually hall first).
        // Compare the entire multiset before adding projected ACTIVE warehouses or SITE walks.
        val bulk = profile.size == CivsAutonomy.completeProfile.size &&
            profile.groupingBy { it }.eachCount() == CivsAutonomy.completeProfile.groupingBy { it }.eachCount()
        val baseStreets = if (bulk && adopted == null) null else CivsTownStreets.plan(city, surface, templates[BuildingType.HOUSE])
        val protectedRoadColumns = when {
            deferPerimeter != null -> retained.roadColumns(city)
            baseStreets != null || city.inventory?.mode == CivStorageMode.PHYSICAL -> retained.builtRoadColumns(city)
            else -> emptySet()
        }
        val routeObstacles = when {
            adopted == null && retained.infrastructure.isEmpty() -> emptyList()
            // A paid street can predate an unpaid gate. Never copy a route through its future posts.
            deferPerimeter != null && profile.lastOrNull() == BuildingType.QUARRY &&
                deferPerimeter.values["stage"] == "infrastructure" ->
                frame.wallObstacles + CivsSettlementLayout.gateConnectionObstacles(frame)
            else -> frame.wallObstacles
        }
        fun planningAccess() = retained.copy(routes = if (retainedGrowth) routes + retained.routes else routes,
            reservedFortificationPorts = plots.flatMap { it.fortification?.let { metadata -> portReservations(metadata.proof) }.orEmpty() })
        if (count > 0) {
            val template = requireNotNull(fortification)
            var reserved = 0
            for (quarter in 0..3) {
                if (reserved == count) break
                val id = UUID.nameUUIDFromBytes("arccivs-fortification/${city.id}/${template.recipeSha256}/$quarter".toByteArray(Charsets.UTF_8))
                val rotation = Math.floorMod(frame.rotation / 90 + quarter, 4) * 90
                val candidates = listOf(0, 4, 8).map { inset ->
                    val local = CivPosition(frame.halfWidth - inset - template.building.bounds.max.x, city.center.y,
                        -frame.halfWidth + inset - template.building.bounds.min.z)
                    val offset = when (rotation / 90) { 0 -> local; 1 -> CivPosition(-local.z, local.y, local.x)
                        2 -> CivPosition(-local.x, local.y, -local.z); else -> CivPosition(local.z, local.y, -local.x) }
                    at(template.building, CivPosition(city.center.x + offset.x, offset.y, city.center.z + offset.z), rotation, id)
                }.filter { b -> city.contains(b.bounds.min.x, b.bounds.min.z) && city.contains(b.bounds.max.x, b.bounds.max.z) &&
                    plots.none { CivsAutonomousGeometry.overlaps(b.bounds, it.envelope, 2) } }
                    .map { CivsAutonomousCandidate(it) }
                val draft = CivsAutonomousTerraform.options(projected, candidates, surface).asSequence().mapNotNull { option ->
                    try { CivsAutonomousTerraform.draft(projected, option, surface,
                        planningAccess(), preferredRoads = preferredRoads, inspectRoute = inspectRoute) }
                    catch (_: CivsRejection) { null }
                }.firstOrNull() ?: continue
                val building = draft.building.copy(phase = BuildingPhase.SITE)
                val plot = CivSettlementPlot(building, building.bounds, detachedFortification(CivSettlementFortification(
                    template.sourceSha256, template.recipeSha256, template.proofAt(building.anchor, building.rotation))))
                if (!matchesFortification(plot, template)) throw CivsRejection("invalid-plan")
                plots += plot
                routes[plot.building.id] = draft.route
                draft.route.mapTo(preferredRoads) { civsTerrainKey(it.x, it.z) }
                projected = projected.copy(buildings = projected.buildings + plot.building)
                reserved++
            }
            if (reserved < count) throw CivsRejection("autonomy-no-site", mapOf("stage" to "fortification-reservation"))
        }
        val remaining = profile.toMutableList()
        plots.forEach { remaining.remove(it.building.type) }
        if (plots.count { it.building.type != BuildingType.DECORATION } + remaining.size > CivsRules.MAX_BUILDINGS)
            throw CivsRejection("building-limit")
        // A first worksite of each profession and civic services precede repetitive outskirts and housing.
        // Construction order stays in CivsAutonomy; these are only unpaid spatial reservations.
        val occurrences = plots.groupingBy { it.building.type }.eachCount().toMutableMap()
        val spatialOrder = remaining.map { type ->
            val occurrence = occurrences[type] ?: 0
            occurrences[type] = occurrence + 1
            type to occurrence
        }.sortedWith(compareBy<Pair<BuildingType, Int>> { (type, occurrence) ->
            when { type == BuildingType.HOUSE -> 2; type in CivsSettlementLayout.exteriorTypes && occurrence > 0 -> 1; else -> 0 }
        }.thenByDescending { (type, _) ->
            val box = templates.getValue(type).second.bounds
            (box.max.x.toLong() - box.min.x + 1) * (box.max.z.toLong() - box.min.z + 1)
        })
        // Claim the hall-facing square while its frontage is still open. One failed mandatory plot
        // or gate discards this optional reservation and retries the ordinary plan unchanged.
        val twin = foundingGarden && baseStreets != null && plots.size == 1
        val reservePark = parkReserved != null && city.autonomy != null && spatialOrder.isNotEmpty() &&
            BuildingType.DECORATION !in profile && garden != null && (garden.schematicId == CivsParks.SMALL_PARK || twin) &&
            garden.type == BuildingType.DECORATION && garden.level == 1 &&
            plots.none { CivsParks.isPark(it.building.schematicId) } &&
            plots.count { it.building.type == BuildingType.DECORATION && it.fortification == null } +
                (if (twin) 2 else 1) <= CivsRules.MAX_AUTONOMOUS_SCENERY
        val paired = reservePark && twin || plots.count { it.building.schematicId == CivsHallGarden.ID } == 2
        val streets = if (paired) baseStreets?.withGarden() else baseStreets
        val founding = preferFounding?.takeIf { reservePark && twin && blocks != null && protectedRoadColumns.isEmpty() }
        val initialCourt = streets?.courtY
        val grade = blocks?.grade(surface, requireNotNull(initialCourt), founding)
        val court = if (founding == null) initialCourt else
            requireNotNull(blocks).foundingCourt(surface, requireNotNull(initialCourt), requireNotNull(grade), founding)
        val keepGardenFree = if (paired && streets != null) listOf(streets.readingGarden()) else emptyList()
        // Add at most one optional order while the detached terrain is already available.
        // Never generate a survey, another tick or extra loads just to find a park.
        val green = if (blocks != null && spatialOrder.isNotEmpty() && !reservePark &&
            city.buildings.any { it.type == BuildingType.PLAN_BOARD && it.phase == BuildingPhase.ACTIVE } &&
            city.buildings.count { it.schematicId == CivsHallGarden.ID && it.phase == BuildingPhase.ACTIVE } == 2 &&
            plots.none { it.isGarden() && city.building(it.building.id) == null })
            blocks.remainingParks(plots, protectedRoadColumns) else emptyList()
        val parcels = when {
            // Rotate the bounded shortlist: a refused cliff must not starve
            // an accessible park behind the first three candidates.
            green.isNotEmpty() -> spatialOrder + green.indices.take(3).map {
                BuildingType.DECORATION to ((plots.size + it) % green.size)
            }
            reservePark && twin -> listOf(BuildingType.DECORATION to 0, BuildingType.DECORATION to 1) + spatialOrder
            reservePark -> listOf(BuildingType.DECORATION to 0) + spatialOrder
            else -> spatialOrder
        }
        // A later street must fit after the first one has been paved. Its outer
        // corner extends one column beyond the last point of a shared centreline.
        // These are prospective grades only, never proof of a paid native floor.
        val plannedFloors = Long2ObjectOpenHashMap<CivPosition>()
        fun reserveStreet(route: List<CivPosition>) {
            for ((key, floor) in CivsAutonomousTerraform.roadProfile(route)) plannedFloors.putIfAbsent(key, floor)
        }
        if (streets != null && parcels.isNotEmpty()) for ((id, route) in routes) {
            if (city.building(id)?.phase != BuildingPhase.ACTIVE) reserveStreet(route)
        }
        for ((type, index) in parcels) {
            val gardenSite = if (type == BuildingType.DECORATION) green.getOrNull(index) else null
            val optional = reservePark && type == BuildingType.DECORATION
            val rejected = sortedMapOf<String, Int>()
            val stages = linkedMapOf<String, String>()
            val samples = mutableListOf<String>()
            val draftSamples = mutableListOf<String>()
            val occurrence = plots.count { it.building.type == type }
            val id = UUID.nameUUIDFromBytes("arccivs-plan/${city.id}/$type/$occurrence".toByteArray(Charsets.UTF_8))
            val pair = gardenSite?.let { CivsTownGreen.template(it).let { b -> b to b } } ?: templates.getValue(type)
            val current = pair.first.copy(id = id)
            val future = pair.second.copy(id = id)
            val access = planningAccess()
            val bootstrap = occurrence == 0 && type in CivsSettlementLayout.exteriorTypes + BuildingType.BUILDER_HUT
            val firstStage = occurrence == 0 || type == BuildingType.HOUSE && occurrence < 3
            val firstWarehouse = plots.firstOrNull { it.building.type == BuildingType.WAREHOUSE }?.building?.id
            // Spatial order reserves large depots early. Native goal order still owns when each one can supply a route.
            val navigable = projected.copy(buildings = projected.buildings.map { building ->
                val actual = city.building(building.id)?.let(CivsRules::isDepot) == true
                val forecast = !bootstrap && (!firstStage || building.id == firstWarehouse)
                if (building.type == BuildingType.WAREHOUSE && !actual && !forecast) building.copy(phase = BuildingPhase.SITE) else building
            })
            val reachable: (CivTerraformOption) -> Boolean = { !bootstrap || CivsRules.workRouteWithinReach(city, it.building.entrance) }
            val standing = access.standing(navigable, id)
            val extendFarmFrontage = type == BuildingType.FARM && occurrence == 0 &&
                frame.gates.size == 1 && !frame.fortified && adopted?.halfWidth == frame.halfWidth &&
                adopted.gates.singleOrNull() == frame.gates.single().passage &&
                city.buildings.none { it.type.isInfrastructure } && adopted.unbuiltPerimeter(retained) &&
                adopted.deferredExterior(city) != null
            val obstacles = if (type == BuildingType.PLAN_BOARD || keepGardenFree.isEmpty()) routeObstacles
                else routeObstacles + keepGardenFree
            var chosen: CivTerraformDraft? = null
            var firstAttempted: CivBuilding? = null
            val addresses = if (gardenSite == null) blocks?.addresses(current, future, occurrence, plots).orEmpty()
                else listOf(requireNotNull(blocks).address(gardenSite, current))
            val passes = if (blocks != null) listOf("grid") else buildList {
                if (streets?.supports(current) == true) {
                    val useLanes = streets.supportsLanes(future, occurrence)
                    if (useLanes && type == BuildingType.WAREHOUSE) add("lane")
                    add("street")
                    if (useLanes && type != BuildingType.WAREHOUSE) add("lane")
                }
                if (!optional || !twin) add("frontage")
                if (!optional) add("infill")
            }
            for (stage in passes) {
                val preset = stage == "street" || stage == "lane" || stage == "grid"
                val lanes = if (stage == "lane") requireNotNull(streets).lanes(navigable, current, future, standing) else emptyList()
                if (stage == "lane" && lanes.isEmpty()) continue
                // Keep the same finite 64-option budget, after rejecting unusable native footprints.
                // Otherwise the closest wet parcels can hide every dry plot farther from the square.
                val eligible: (CivBuilding) -> Boolean = { candidate ->
                    CivsAutonomousTerraform.options(navigable, listOf(CivsAutonomousCandidate(candidate)), surface, standing = standing,
                        rejected = { reason, at ->
                            rejected.merge("${stage}_filter_$reason", 1, Int::plus)
                            if (samples.size < 4) samples += "$stage:$reason:${at.x},${at.y},${at.z}"
                        }).any(reachable)
                }
                val candidates = when (stage) {
                    "grid" -> CivsSettlementLayout.gridBays(projected, current, future, access, frame, addresses)
                    "street", "lane" -> CivsSettlementLayout.streetBays(projected, current, future, access, frame,
                        requireNotNull(streets), lanes, if (optional && twin) occurrence * 2 - 1 else 0)
                    "infill" -> CivsSettlementLayout.infill(projected, current, future, access, frame, eligible)
                    else -> CivsSettlementLayout.frontages(projected, current, future, access, frame, extendFarmFrontage, bulk, eligible)
                }
                if (preset && candidates.isEmpty()) continue
                stages["${stage}_candidates"] = candidates.size.toString()
                val streetFeet = if (preset) requireNotNull(court) else null
                val options = CivsAutonomousTerraform.gradedOptions(navigable, candidates, surface, standing, streetFeet,
                    legacyForecast = bulk, rejected = { reason, at ->
                    rejected.merge(reason, 1, Int::plus)
                    rejected.merge("${stage}_footprint_$reason", 1, Int::plus)
                    if (samples.size < 4) samples += "$stage:$reason:${at.x},${at.y},${at.z}"
                }).filter(reachable).take(if (blocks != null) 32 else if (optional || preset) 8 else 64)
                stages["${stage}_options"] = options.size.toString()
                val gentle = CivsAutonomousTerraform.preferGentleEdges(navigable, options, surface)
                for (option in grade?.fronts(gentle, standing, protectedRoadColumns, plannedFloors) ?: gentle) {
                    if (optional && twin && option.building.entrance.y != streetFeet) continue
                    if (firstAttempted == null) firstAttempted = option.building
                    val direct = if (blocks != null) {
                        val b = option.building
                        val address = addresses.first { it.entry.x == b.entrance.x && it.entry.z == b.entrance.z && it.turns * 90 == b.rotation }
                        blocks.walks(address).firstNotNullOfOrNull { line ->
                            if (gardenSite != null && !blocks.walkToGarden(line, protectedRoadColumns, plannedFloors))
                                return@firstNotNullOfOrNull null
                            requireNotNull(grade).street(line, b, requireNotNull(streetFeet), standing, protectedRoadColumns, plannedFloors)
                        } ?: run { rejected.merge("grid-grade", 1, Int::plus); continue }
                    } else if (preset) {
                        val path = requireNotNull(streets).route(option.building, surface, standing, protectedRoadColumns,
                            plannedFloors, lanes) ?: continue
                        if (stage == "lane" || type == BuildingType.HOUSE)
                            streets.supplyRoute(navigable, access, standing, path) else path
                    } else null
                    val draft = try { CivsAutonomousTerraform.draft(navigable, option, surface, access, obstacles,
                        reservedRoute = direct, preferredRoads = preferredRoads,
                        protectedRoadColumns = protectedRoadColumns, plannedFloors = plannedFloors, inspectRoute = inspectRoute) }
                    catch (failure: CivsRejection) {
                        rejected.merge(failure.reason, 1, Int::plus)
                        rejected.merge("${stage}_draft_${failure.reason}", 1, Int::plus)
                        failure.values.forEach { (key, value) -> if (key.startsWith("route-"))
                            value.toIntOrNull()?.let { rejected.merge(key, it, Int::plus) } }
                        if (draftSamples.size < 12) draftSamples += "${option.building.entrance}:${failure.values}"
                        null
                    }
                    if (draft != null) { chosen = draft; break }
                }
                if (chosen != null) break
            }
            if (chosen == null && (gardenSite != null || optional && !twin)) continue
            if (chosen == null && optional) parkReserved() // Retry without either wing, including on a refused first plot.
            val draft = chosen ?: run {
                inspect?.invoke(CivSettlementPlan(VERSION, (city.autonomy?.plan?.revision ?: -1) + 1, frame.halfWidth,
                    plots + listOfNotNull(firstAttempted?.let { CivSettlementPlot(it.copy(phase = BuildingPhase.SITE), it.bounds) }),
                    routes.mapKeys { it.key.toString() }, frame.wallObstacles, frame.gates.map { it.passage }, frame.gates.map { it.side }),
                    CivSettlementInfrastructure(emptyList(), rejected + ("unplaced-target" to if (firstAttempted == null) 0 else 1), false))
                throw CivsRejection("autonomy-no-site", mapOf("type" to type.name) +
                    rejected.mapValues { it.value.toString() } + stages + mapOf("samples" to samples.joinToString(";"),
                        "draft_samples" to draftSamples.joinToString(";")))
            }
            val building = at(current, draft.building.anchor, draft.building.rotation, id).copy(phase = BuildingPhase.SITE)
            plots += CivSettlementPlot(building, draft.building.bounds)
            if (optional) parkReserved()
            routes[id] = draft.route
            if (gardenSite != null) break
            if (streets != null && parcels.size > 1) reserveStreet(draft.route)
            draft.route.mapTo(preferredRoads) { civsTerrainKey(it.x, it.z) }
            projected = projected.copy(buildings = projected.buildings + draft.building.copy(
                phase = if (type == BuildingType.WAREHOUSE) BuildingPhase.ACTIVE else BuildingPhase.SITE))
        }
        if (deferPerimeter != null) {
            val forecast = CivSettlementPlan(VERSION, (adopted?.revision ?: -1) + 1, frame.halfWidth, plots.toList(),
                routes.mapKeys { it.key.toString() }, frame.wallObstacles, frame.gates.map { it.passage }, frame.gates.map { it.side })
            return ordinaryGrowth(city, forecast, retained, profile.last(), deferPerimeter) ?: throw deferPerimeter
        }
        val fortificationProofs = plots.mapNotNull { plot -> plot.fortification?.let { plot.building.id to it.proof } }.toMap()
        val exteriorRoutes = routes.keys.any { projected.building(it)?.type in CivsSettlementLayout.exteriorTypes }
        val adoptedFrame = if (grid != null || adopted != null && !expanding && !redrawUnbuiltPerimeter) frame else if (retained.infrastructure.isEmpty() && exteriorRoutes)
            try { CivsSettlementPerimeter.adapt(projected, frame, surface, routes, retained.routes.values, fortificationProofs) }
            catch (failure: CivsRejection) {
                if (inspect != null) runCatching {
                    inspect(CivSettlementPlan(VERSION, (city.autonomy?.plan?.revision ?: -1) + 1, frame.halfWidth,
                        plots.toList(), routes.mapKeys { it.key.toString() }, frame.wallObstacles,
                        frame.gates.map { it.passage }, frame.gates.map { it.side }),
                        CivSettlementInfrastructure(emptyList(), mapOf("perimeter-failed" to 1), false))
                }.onFailure(failure::addSuppressed)
                if (failure.reason == "autonomy-layout-obstructed" && (failure.values["stage"] == "retained-road-wall" ||
                        failure.values["stage"] == "gate-junction" && failure.values["retained_crossing"] == "true"))
                    throw CivsRejection(failure.reason, failure.values +
                        mapOf("fully_loaded" to fullyLoadedSurvey(city, surface).toString(),
                            "half_width" to frame.halfWidth.toString())).also { it.initCause(failure) }
                throw failure
            }
            else CivsPerimeterCrossings.adapt(frame, planningAccess().routes.values, retained.infrastructure)
        if (retainedGrowth) CivsRetainedGrowthPerimeter.validate(city, adoptedFrame, surface, retained,
            plots.map { it.envelope })
        if (grid == null && retained.infrastructure.isEmpty()) {
            if (adoptedFrame.fortified) for ((index, gate) in adoptedFrame.gates.withIndex()) {
                for (other in adoptedFrame.gates.drop(index + 1)) {
                    if (abs(gate.center.x - other.center.x) + abs(gate.center.z - other.center.z) <= 16)
                        throw CivsRejection("autonomy-layout-obstructed", mapOf("stage" to "gate-spacing",
                            "first" to "${gate.center.x},${gate.center.z}",
                            "second" to "${other.center.x},${other.center.z}"))
                }
            }
            val obstacles = adoptedFrame.wallObstacles + CivsSettlementLayout.gateConnectionObstacles(adoptedFrame) +
                keepGardenFree
            val streetGates = adoptedFrame.gates.filter { gate -> retained.routes.values.none { route ->
                route.any { CivsAutonomousGeometry.horizontalContains(gate.passage, it) } } }
            val streets = streetGates.map { gate -> CivRouteStreet(gate.center,
                Math.floorMod(gate.side + adoptedFrame.rotation / 90, 2) == 1) }
            val reconnectObstacles = obstacles + streetGates.map { it.passage }
            // Full depot-to-plot routes include their shared prefixes, so this also removes every
            // provisional dependent before selecting shared streets, including legal edge lanes.
            val reconnect = routes.filter { (id, route) -> city.building(id) == null && id !in retained.routes &&
                (adopted == null || id.toString() !in adopted.routes) &&
                route.any { p -> reconnectObstacles.any { CivsAutonomousGeometry.horizontalContains(it, p) } } }
            reconnect.keys.forEach(routes::remove)
            for ((id, previous) in reconnect) {
                val target = requireNotNull(projected.building(id))
                // Keep the original source's admission: an early worksite cannot acquire a new
                // dependency on a forecast warehouse merely because its approach was redirected.
                // This new plot is still a draft. Passing it as a paid SITE disables
                // the three-lane flight check when a gate redirects its approach.
                val navigable = projected.copy(buildings = projected.buildings.mapNotNull { building ->
                    if (building.id == id) return@mapNotNull null
                    if (building.type == BuildingType.WAREHOUSE && city.building(building.id)?.let(CivsRules::isDepot) != true &&
                        building.entrance != previous.first()) building.copy(phase = BuildingPhase.SITE) else building
                })
                val endpoints = navigable.buildings.filter { CivsRules.isDepot(it) || it.type == BuildingType.TOWN_HALL }
                    .map { it.entrance } + target.entrance
                val centreObstacles = streetGates.flatMap { gate ->
                    // Keep four approach steps straight beyond each portal edge, including
                    // deeper fortified walls. Only new road proposals use this restriction.
                    val acrossX = Math.floorMod(gate.side + adoptedFrame.rotation / 90, 2) == 0
                    val box = if (acrossX) gate.passage.copy(min = gate.passage.min.copy(z = gate.passage.min.z - 4),
                        max = gate.passage.max.copy(z = gate.passage.max.z + 4))
                    else gate.passage.copy(min = gate.passage.min.copy(x = gate.passage.min.x - 4),
                        max = gate.passage.max.copy(x = gate.passage.max.x + 4))
                    val apron = CivBox(box.min.copy(x = box.min.x - 1, z = box.min.z - 1),
                        box.max.copy(x = box.max.x + 1, z = box.max.z + 1))
                    // An actual source or destination beside this short channel may still
                    // enter from its own forecourt, rather than being trapped behind a mask.
                    if (endpoints.any { CivsAutonomousGeometry.horizontalContains(apron, it) }) emptyList()
                    else if (acrossX)
                        listOf(box.copy(max = box.max.copy(x = gate.center.x - 1)), box.copy(min = box.min.copy(x = gate.center.x + 1)))
                    else listOf(box.copy(max = box.max.copy(z = gate.center.z - 1)), box.copy(min = box.min.copy(z = gate.center.z + 1)))
                }
                // Keep the street on the gate axis; place a short transverse branch beside the
                // worksite instead of letting an equal-length search turn along the gate flank.
                val frontage = if (target.type !in CivsSettlementLayout.exteriorTypes) null else
                    streetGates.mapNotNull { gate ->
                        val acrossX = Math.floorMod(gate.side + adoptedFrame.rotation / 90, 2) == 0
                        val entry = target.entrance
                        val normal = if (acrossX) entry.z - gate.center.z else entry.x - gate.center.x
                        val sourceNormal = if (acrossX) previous.first().z - gate.center.z else previous.first().x - gate.center.x
                        val shift = if (acrossX) abs(entry.x - gate.center.x) else abs(entry.z - gate.center.z)
                        if (shift !in 1..6 || abs(normal) < 6 || normal.toLong() * sourceNormal >= 0)
                            null else (if (acrossX) entry.copy(x = gate.center.x) else entry.copy(z = gate.center.z)) to abs(normal)
                    }.minByOrNull { it.second }?.first
                val routeOutcomes = linkedMapOf<String, Int>()
                var lastConnection: CivRouteSearchStats? = null
                routes[id] = try {
                    val access = planningAccess()
                    val connected = CivsAutonomousTerraform.connection(navigable, target, surface,
                        access, obstacles + centreObstacles, { stats ->
                            inspectRoute(stats)
                            lastConnection = stats
                            routeOutcomes.merge(stats.outcome, 1, Int::plus)
                        }, frontage, streets, protectedRoadColumns)
                    val paid = retained.copy(reservedFortificationPorts = access.reservedFortificationPorts)
                    val otherPlots = plots.filter { it.building.id != id }.map { it.envelope }
                    val reuse = CivsAutonomousTerraform.paidApproach(city, target, connected, adoptedFrame,
                        surface, paid, otherPlots, routes.values)
                    if (reuse == null) connected else try {
                        // A real SITE hall owns its entrance, not the projected ACTIVE hall's flat apron.
                        // Validate the paid grades against the actual town and physical obstacles.
                        CivsAutonomousTerraform.draft(city, CivTerraformOption(target, 0), surface, paid,
                            obstacles + otherPlots, reservedRoute = reuse.route, protectedRoadColumns = protectedRoadColumns).route
                    } catch (failure: CivsRejection) {
                        if (failure.reason !in setOf("autonomy-no-path", "autonomy-terrain", "autonomy-slope",
                                "building-overlap", "outside-world", "autonomy-search-budget")) throw failure
                        connected
                    }
                }
                catch (failure: CivsRejection) {
                    if (inspect != null) runCatching {
                        inspect(CivSettlementPlan(VERSION, 0, adoptedFrame.halfWidth, plots.toList(),
                            (routes + reconnect).mapKeys { it.key.toString() }, adoptedFrame.wallObstacles,
                            adoptedFrame.gates.map { it.passage }, adoptedFrame.gates.map { it.side }),
                            CivSettlementInfrastructure(emptyList(), mapOf("gate-connection-failed" to 1), false))
                    }.onFailure(failure::addSuppressed)
                    if (failure.reason != "autonomy-no-path") throw failure
                    fun coordinates(p: CivPosition) = "${p.x},${p.y},${p.z}"
                    throw CivsRejection(failure.reason, failure.values +
                        mapOf("stage" to "gate-connection", "fully_loaded" to fullyLoadedSurvey(city, surface).toString(),
                            "half_width" to adoptedFrame.halfWidth.toString()) +
                        routeOutcomes.mapValues { it.value.toString() } +
                        mapOf("type" to target.type.name, "plot" to id.toString(),
                            "entrance" to coordinates(target.entrance), "from" to coordinates(lastConnection?.from ?: previous.first()),
                            "to" to coordinates(lastConnection?.to ?: target.entrance)))
                        .also { it.initCause(failure) }
                }
            }
        }
        // A legacy accepted frame keeps its gate approaches. New gates already lie on real exterior routes.
        val connectionFrame = if (retainedGrowth) adoptedFrame else frame
        // An incomplete outline may have paid wall pieces but no safe gate approach yet.
        val retainingDeferred = adopted?.deferredPerimeter != null && !expanding && candidateFrame == null
        for (gate in if (retained.infrastructure.isEmpty() || retainingDeferred) emptyList() else connectionFrame.gates) {
            val id = UUID.nameUUIDFromBytes("arccivs-plan/${city.id}/gate/${gate.side}/${gate.center.x}/${gate.center.z}".toByteArray(Charsets.UTF_8))
            val existing = retained.infrastructure.filter { it.type == BuildingType.GATE }.flatMap { it.transit }
                .firstOrNull { it.x == gate.center.x && it.z == gate.center.z }
            val paid = if (!retainedGrowth) null else retained.routes.values.asSequence().flatten()
                .firstOrNull { it.x == gate.center.x && it.z == gate.center.z && surface.at(it.x, it.z)?.let { native ->
                    native.loaded && native.topY == native.groundY && native.groundY == it.y - 1
                } == true }
            val point = existing ?: paid ?: run {
                val native = surface.at(gate.center.x, gate.center.z)?.takeIf { it.loaded }
                    ?: throw CivsRejection("chunks-unloaded")
                if (!native.natural) throw CivsRejection("autonomy-layout-obstructed",
                    mapOf("stage" to "gate-approach", "first" to "${gate.center.x},${gate.center.z}",
                        "half_width" to connectionFrame.halfWidth.toString()))
                gate.center.copy(y = native.groundY + 1)
            }
            val target = CivBuilding(id, BuildingType.GATE, 1, point, 0, "civs/generated/gate",
                CivBox(point, point), point, BuildingPhase.CONSTRUCTING, transit = listOf(point))
            routes[id] = CivsAutonomousTerraform.connection(projected, target, surface,
                planningAccess(), connectionFrame.wallObstacles + CivsSettlementLayout.gateConnectionObstacles(connectionFrame), inspectRoute,
                protectedRoadColumns = protectedRoadColumns)
        }
        val roads = routes.values.toList()
        val plan = CivSettlementPlan(VERSION, (city.autonomy?.plan?.revision ?: -1) + 1, frame.halfWidth,
            plots.toList(), routes.mapKeys { it.key.toString() }.mapValues { it.value.toList() },
            adoptedFrame.wallObstacles.toList(), adoptedFrame.gates.map { it.passage }, adoptedFrame.gates.map { it.side },
            perimeterEntrances = adopted?.perimeterEntrances?.takeIf {
                adoptedFrame.wallObstacles == adopted.walls && adoptedFrame.gates.map { gate -> gate.passage } == adopted.gates
            }, completedPerimeters = if (predecessor == null) adopted?.completedPerimeters
                else adopted.completedPerimeters.orEmpty() + predecessor, grid = grid)
        val forecast = projected.copy(autonomy = projected.autonomy?.copy(plan = plan, layoutHalfWidth = plan.halfWidth))
        val protectedRoads = if (retainedGrowth) roads + retained.routes.values else roads
        val infrastructure = CivsSettlementLayout.infrastructure(forecast, adoptedFrame, surface, protectedRoads,
            retained.infrastructure, roads, retained.routes.values, acceptedFortifications = retained.acceptedFortifications,
            forecastFortifications = fortificationProofs.keys, retainedAccess = retained,
            protectPaidGateFloors = predecessor != null)
        inspect?.invoke(plan, infrastructure)
        if (!infrastructure.perimeterClosed || infrastructure.rejected.isNotEmpty() || infrastructure.pieces.size > CivsRules.MAX_INFRASTRUCTURE)
            throw CivsRejection("autonomy-layout-obstructed", infrastructure.rejected.mapValues { it.value.toString() } +
                mapOf("stage" to "infrastructure", "closed" to "${infrastructure.perimeterClosed}",
                    "pieces" to "${infrastructure.pieces.size}", "wall_strips" to "${adoptedFrame.wallObstacles.size}") +
                infrastructure.pieces.groupingBy { it.type.name }.eachCount().mapValues { it.value.toString() })
        if (retainedGrowth) CivsRetainedGrowthPerimeter.validateResult(adoptedFrame, retained, infrastructure, protectedRoads)
        val result = if (predecessor == null) plan else plan.copy(perimeterEntrances =
            perimeterEntrances(city, forecast, adoptedFrame, surface, retained, infrastructure, plots.map { it.envelope }))
        return result.also { validate(city, it) }
    }

    private fun actualPlot(city: Settlement, building: CivBuilding,
        templates: Map<BuildingType, Pair<CivBuilding, CivBuilding>>): CivSettlementPlot {
        // Catalog levels share a frame. A city default from another family cannot enlarge a paid parcel.
        val future = templates[building.type]?.second?.takeIf {
            building.type != BuildingType.DECORATION && (!building.schematicId.startsWith("civs/v2/") ||
                it.schematicId.substringBeforeLast('/') == building.schematicId.substringBeforeLast('/'))
        }?.let { at(it, building.anchor, building.rotation, building.id) }
        val bounds = if (building.type == BuildingType.PLAN_BOARD) CivsPlanBoardBlueprint.futureBounds(building)
            else union(CivsAutonomousGeometry.futureBounds(city, building), future?.bounds ?: building.bounds)
        return CivSettlementPlot(building.copy(phase = BuildingPhase.SITE), bounds)
    }

    internal fun at(template: CivBuilding, anchor: CivPosition, rotation: Int, id: UUID = template.id): CivBuilding {
        fun point(p: CivPosition): CivPosition {
            val q = when (rotation / 90) {
                0 -> p; 1 -> CivPosition(-p.z, p.y, p.x); 2 -> CivPosition(-p.x, p.y, -p.z)
                else -> CivPosition(p.z, p.y, -p.x)
            }
            return CivPosition(anchor.x + q.x, anchor.y + q.y, anchor.z + q.z)
        }
        val corners = listOf(template.bounds.min, template.bounds.max,
            template.bounds.min.copy(z = template.bounds.max.z), template.bounds.max.copy(z = template.bounds.min.z)).map(::point)
        return template.copy(id = id, anchor = anchor, rotation = rotation,
            bounds = CivBox(CivPosition(corners.minOf { it.x }, corners.minOf { it.y }, corners.minOf { it.z }),
                CivPosition(corners.maxOf { it.x }, corners.maxOf { it.y }, corners.maxOf { it.z })),
            entrance = point(template.entrance), control = template.control?.let(::point))
    }

    private fun union(a: CivBox, b: CivBox) = CivBox(
        CivPosition(minOf(a.min.x, b.min.x), minOf(a.min.y, b.min.y), minOf(a.min.z, b.min.z)),
        CivPosition(maxOf(a.max.x, b.max.x), maxOf(a.max.y, b.max.y), maxOf(a.max.z, b.max.z)))
}
