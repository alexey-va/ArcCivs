package ru.arc.civs

import org.bukkit.Chunk
import org.bukkit.HeightMap
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.util.BoundingBox
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor

/** Owning-thread admission state, retry history and bounded native spawn selection. */
internal class CivsCitizenAdmissions(
    private val activeAt: (UUID, UUID, CitizenPoint, List<CitizenViewer>) -> Boolean,
    private val occupied: (UUID, BoundingBox) -> Boolean,
) {
    private val spawnRetries = mutableMapOf<UUID, Pair<CitizenPlan, CitizenRetry>>()
    private val admissions = mutableMapOf<UUID, CitizenAdmission>()
    private val admissionOrigins = mutableMapOf<UUID, Pair<UUID, CivPosition>>()

    private val workerCursor = mutableMapOf<UUID, Int>()
    private var nearbyCursor = 0
    private var backgroundCursor = 0
    private val workerTurn = mutableMapOf<UUID, Long>()
    private val cityTurn = mutableMapOf<UUID, Long>()
    private var plannedLastPulse = 0

    fun retain(workers: Set<UUID>, actors: Set<UUID>, cities: Set<UUID>) {
        workerCursor.keys.retainAll(cities)
        workerTurn.keys.retainAll(workers)
        cityTurn.keys.retainAll(cities)
        spawnRetries.keys.retainAll(workers)
        admissions.keys.removeIf { it !in workers || it in actors }
        admissionOrigins.keys.removeIf { it !in workers || it in actors }
    }

    /** Spend a single plan allowance across both groups. Interleave towns and rotate the first worker even if every slot is full. */
    fun candidates(nearby: List<Settlement>, background: List<Settlement>, absent: (CivWorker) -> Boolean): List<Pair<Settlement, CivWorker>> {
        val selected = ArrayList<Pair<Settlement, CivWorker>>(PLAN_LIMIT)
        fun take(towns: List<Settlement>, cursor: Int, limit: Int): Int {
            if (towns.isEmpty() || limit == 0) return 0
            val start = Math.floorMod(cursor, towns.size)
            val rest = ArrayDeque<Pair<Settlement, Iterator<Int>>>()
            for (offset in towns.indices) {
                val city = towns[(start + offset) % towns.size]
                val size = city.workers.size
                val first = (workerCursor[city.id] ?: 0) % size
                val indices = (0 until size).asSequence().map { (first + it) % size }.filter { absent(city.workers[it]) }.iterator()
                if (!indices.hasNext()) continue
                val index = indices.next()
                workerCursor[city.id] = (index + 1) % size
                selected += city to city.workers[index]
                if (selected.size == limit) break
                rest.addLast(city to indices)
            }
            while (selected.size < limit && rest.isNotEmpty()) {
                val entry = rest.removeFirst()
                val (city, indices) = entry
                if (!indices.hasNext()) continue
                selected += city to city.workers[indices.next()]
                rest.addLast(entry)
            }
            return (start + 1) % towns.size
        }
        // Reserve two probes for the background when a nearby town also has unadmitted residents.
        nearbyCursor = take(nearby, nearbyCursor, if (background.isEmpty()) PLAN_LIMIT else PLAN_LIMIT - 2)
        backgroundCursor = take(background, backgroundCursor, PLAN_LIMIT)
        plannedLastPulse = selected.size
        return selected
    }

    fun lastWorkerTurn(workerId: UUID): Long = workerTurn[workerId] ?: Long.MIN_VALUE
    fun lastCityTurn(cityId: UUID): Long = cityTurn[cityId] ?: Long.MIN_VALUE

    /** A budget wait preserves the previous probe. A different home or a visible depot starts fresh. */
    fun lastHomeMiss(workerId: UUID, watchedHomeOnly: CivPosition?): Long {
        if (watchedHomeOnly == null) return Long.MIN_VALUE
        return admissions[workerId]?.spawn?.takeIf { it.missedHome == watchedHomeOnly }?.at ?: Long.MIN_VALUE
    }

    fun origin(city: Settlement, workerId: UUID, plan: CitizenPlan): CivPosition =
        admissionOrigins[workerId]?.takeIf { it.first == city.id }?.second ?: plan.spawnOrigin

    private fun freeArrival(city: Settlement, worker: CivWorker, plan: CitizenPlan): Boolean =
        plan.idleReason == "unassigned" && worker.assignment == null && !CivsResidents.isChild(worker) &&
            worker.cargo == null && worker.pendingStock == null && worker.hasCollectedItems != true &&
            admissionOrigins[worker.id]?.first != city.id

    /** The sleep fallback can also return the hall or an unassigned bed. Neither is the resident's own home. */
    fun homeEntrance(city: Settlement, worker: CivWorker, plan: CitizenPlan): CivPosition? {
        if (!freeArrival(city, worker, plan)) return null
        return worker.homeId?.let(city::building)?.takeIf { it.phase == BuildingPhase.ACTIVE && it.type.isResidence }?.entrance
    }

    fun requestAt(cityId: UUID, workerId: UUID, point: CivPosition) {
        admissionOrigins[workerId] = cityId to point
        spawnRetries.remove(workerId)
    }

    fun retry(workerId: UUID, plan: CitizenPlan?): CitizenRetry =
        spawnRetries[workerId]?.takeIf { it.first == plan }?.second
            ?: CitizenRetry(exhaustedCooldownMillis = 60_000)

    fun sleeping(workerId: UUID) { spawnRetries.remove(workerId) }

    fun failed(workerId: UUID, plan: CitizenPlan?, retry: CitizenRetry, at: Long) {
        retry.fail(at)
        spawnRetries[workerId] = requireNotNull(plan) to retry
    }

    fun recordTurn(cityId: UUID, workerId: UUID, now: Long) {
        workerTurn[workerId] = now
        cityTurn[cityId] = now
    }

    fun accepted(cityId: UUID, workerId: UUID, now: Long) {
        recordTurn(cityId, workerId, now)
        spawnRetries.remove(workerId)
        admissions.remove(workerId)
        admissionOrigins.remove(workerId)
    }

    fun clear() {
        workerCursor.clear()
        workerTurn.clear()
        cityTurn.clear()
        nearbyCursor = 0
        backgroundCursor = 0
        plannedLastPulse = 0
        spawnRetries.clear()
        admissions.clear()
        admissionOrigins.clear()
    }

    fun debug(cityId: UUID?, workerId: UUID?): Map<String, Any?> {
        val absent = admissions.values.filter { (cityId == null || it.cityId == cityId) && (workerId == null || it.workerId == workerId) }
        return mapOf("source" to "last-observed-admission", "total" to absent.size,
                "global_plans_last_pulse" to plannedLastPulse, "global_plan_limit" to PLAN_LIMIT,
                "truncated" to (absent.size > 8), "entries" to absent.take(8).map { admission -> mapOf(
                    "city" to admission.cityId, "worker" to admission.workerId, "reason" to admission.reason,
                    "observed_at_ms" to admission.at, "origin" to admission.plan?.spawnOrigin,
                    "origin_chunk" to admission.chunk, "required_load_level" to Chunk.LoadLevel.ENTITY_TICKING,
                    "retry_attempts" to admission.retry?.attempts, "retry_exhausted" to admission.retry?.exhausted,
                    "next_retry_at_ms" to admission.retry?.nextAttemptAt,
                    "spawn" to admission.spawn?.let { search -> mapOf("observed_at_ms" to search.at,
                        "candidate_limit" to CITIZEN_SPAWN_CANDIDATE_LIMIT, "inspected" to search.inspected,
                        "rejections" to search.rejections, "sample_limit" to CITIZEN_SPAWN_SAMPLE_LIMIT,
                        "truncated" to (search.inspected > search.samples.size), "samples" to search.samples) }) })
    }

    fun record(city: Settlement, worker: CivWorker, plan: CitizenPlan?, world: World?,
                                reason: String, at: Long, retry: CitizenRetry? = null, spawn: CitizenSpawnSearch? = null) {
        val previous = admissions[worker.id]?.takeIf { it.plan == plan }
        val origin = plan?.spawnOrigin
        val level = if (world == null || origin == null) null else citizenChunkLoadLevel(world, origin.x shr 4, origin.z shr 4)
        admissions[worker.id] = CitizenAdmission(city.id, worker.id, plan, reason, at,
            origin?.let { mapOf("world" to city.worldId, "x" to (it.x shr 4), "z" to (it.z shr 4),
                "loaded" to (level != null), "load_level" to level) },
            retry ?: spawnRetries[worker.id]?.takeIf { it.first == plan }?.second, spawn ?: previous?.spawn)
    }

    fun dormant(city: Settlement, worker: CivWorker, reason: String, at: Long) {
        sleeping(worker.id)
        if (admissions[worker.id]?.let { it.cityId == city.id && it.reason == reason } != true)
            record(city, worker, null, null, reason, at)
    }

    fun spawnPoint(city: Settlement, world: World, storage: CivPosition?, ordinal: Int,
                   viewers: List<CitizenViewer>, at: Long, plan: CitizenPlan? = null, viewerRange: Int = 96,
                   watchedHomeOnly: CivPosition? = null): CitizenSpawnSearch {
        val samples = mutableListOf<CitizenSpawnSample>()
        val rejections = linkedMapOf<String, Int>()
        var inspected = 0
        val worker = city.workers.getOrNull(ordinal)
        val entrance = watchedHomeOnly ?: if (worker != null && plan != null) homeEntrance(city, worker, plan) else null
        val homeCells = if (entrance != null && (watchedHomeOnly != null ||
                citizenChunkReady(world, entrance.x shr 4, entrance.z shr 4))) {
            // A background ticket must not turn a viewer's priority slot into an unseen resident.
            val visible = watchedHomeOnly != null || storage != null && citizenHasViewer(city.worldId, storage.point(), viewers, viewerRange)
            citizenSpawnColumns(entrance, ordinal).filter { point ->
                point != entrance && (!visible || citizenHasViewer(city.worldId, point.point(), viewers, viewerRange)) &&
                    citizenRouteCellAllowed(city, emptySet(), point.x, point.z)
            }.toSet()
        } else emptySet()
        val camp = if (entrance == null && city.autonomy != null && worker != null && plan != null &&
            freeArrival(city, worker, plan)) {
            city.buildings.firstOrNull { it.type == BuildingType.TOWN_HALL }?.takeIf { hall ->
                hall.control == storage && citizenFoundingCamp(city, hall)
            }
        } else null
        val watchedCamp = camp != null && storage != null && citizenHasViewer(city.worldId, storage.point(), viewers, viewerRange)
        val campExits = if (camp == null) null else mutableListOf<CivPosition>()
        // Two admissions per pulse share at most 234 candidate checks and 26 loaded heightmap reads.
        val candidates = sequence {
            yieldAll(homeCells)
            if (storage == null) return@sequence
            val originalFloor = citizenSpawnColumns(storage, ordinal)
            var heightReads = 0
            fun surface(column: CivPosition): CivPosition? {
                if (heightReads == originalFloor.size || !city.contains(column.x, column.z) ||
                    !citizenChunkReady(world, column.x shr 4, column.z shr 4) ||
                    city.buildings.any { it.phase == BuildingPhase.ACTIVE && it.type != BuildingType.ROAD &&
                        CivsAutonomousGeometry.horizontalContains(it.bounds, column) }) return null
                heightReads++
                val feetY = world.getHighestBlockYAt(column.x, column.z, HeightMap.MOTION_BLOCKING_NO_LEAVES).toLong() + 1
                if (feetY <= world.minHeight || feetY + 1 >= world.maxHeight) return null
                return column.copy(y = feetY.toInt())
            }
            if (camp != null) {
                // Before the first road, the prepared doorway can be an island above the forest floor.
                // Try one outward step in each lane of the hall approach, within the same height budget.
                val front = CivsAutonomousGeometry.frontage(camp)
                val door = camp.entrance
                fun ground(lane: Int, depth: Int): CivPosition? {
                    val column = door.copy(x = door.x + front.x * depth + front.z * lane,
                        z = door.z + front.z * depth - front.x * lane)
                    if (!citizenRouteCellAllowed(city, emptySet(), column.x, column.z)) return null
                    val feet = surface(column) ?: return null
                    if (abs(feet.y.toLong() - door.y) > CivsAutonomousTerraform.MAXIMUM_CHANGE) return null
                    // A finished path is walkable even though it is not editable terrain.
                    val floor = world.getBlockAt(feet.x, feet.y - 1, feet.z).type
                    return feet.takeIf { floor == Material.DIRT_PATH || floor in CivsTerrainPolicy.TERRAFORM_GROUND }
                }
                for (lane in intArrayOf(0, -1, 1)) {
                    val start = ground(lane, 1) ?: continue
                    val exit = ground(lane, 2)
                    if (exit != null && citizenIdleTerrain(world, exit)) campExits?.add(exit)
                    // A turn can run along the first row. campExit still requires a traversable
                    // step to a distinct public cell, even when the row ahead is obstructed.
                    yield(start)
                }
                // Sleepers can cover the entire first row. Reuse the surveyed second row before
                // scanning the depot. Each point still needs a distinct, walkable neighbour.
                // Snapshot the size, since testing a candidate can append another foothold.
                if (campExits != null) for (index in campExits.indices) yield(campExits[index])
            }
            // A private column is unavailable at every height. Skip it before spending the
            // shared check budget so a crowded camp can still reach a covered lower exit.
            val columns = if (camp == null) originalFloor else originalFloor.filter {
                citizenRouteCellAllowed(city, emptySet(), it.x, it.z)
            }
            yieldAll(columns)
            // A buried depot can be more than four blocks below its actual outdoor footing.
            for (column in columns) {
                val point = surface(column) ?: continue
                if (point != column && citizenIdleTerrain(world, point)) yield(point)
            }
            yieldAll(citizenSpawnOtherFloors(columns))
        }.distinct().take(CITIZEN_SPAWN_CANDIDATE_LIMIT)
        for (point in candidates) {
            inspected++
            val inside = city.contains(point.x, point.z)
            val clear = inside && citizenControlClear(city, point)
            val feet = if (clear) citizenSpawnFeet(world, point) else null
            val reason = when {
                !inside -> "outside-city"
                !clear -> "control-obstructed"
                feet == null -> "not-standable"
                camp != null && !citizenIdleTerrain(world, point) -> "unsafe-footing"
                camp != null && !citizenRouteCellAllowed(city, emptySet(), point.x, point.z) -> "private-plot"
                watchedCamp && !citizenHasViewer(city.worldId, feet, viewers, viewerRange) -> {
                    // A visible resident can step out of view. A future building footprint is never an exit.
                    campExits?.add(point)
                    "sleeping"
                }
                entrance != null && point in homeCells &&
                    !citizenSafeIdlePosition(world, entrance, feet, city.buildings) -> "unsafe-footing"
                !activeAt(city.id, world.uid, feet, viewers) -> "sleeping"
                occupied(world.uid, citizenStandingBounds(Location(world, feet.x, feet.y, feet.z), 1.0)) -> "occupied"
                campExits != null && !campExit(world, point, feet, campExits) -> "no-camp-exit"
                else -> null
            }
            if (samples.size < CITIZEN_SPAWN_SAMPLE_LIMIT || reason == null) {
                val level = citizenChunkLoadLevel(world, point.x shr 4, point.z shr 4)
                val blocks = if (level != null && point.y > world.minHeight && point.y + 1 < world.maxHeight)
                    listOf(-1, 0, 1).map { world.getBlockAt(point.x, point.y + it, point.z).type.name } else null
                val sample = CitizenSpawnSample(point, reason ?: "accepted", level, blocks?.get(0), blocks?.get(1), blocks?.get(2))
                if (samples.size == CITIZEN_SPAWN_SAMPLE_LIMIT) samples[samples.lastIndex] = sample else samples += sample
            }
            if (reason == null) return CitizenSpawnSearch(feet, at, inspected, rejections, samples)
            rejections[reason] = (rejections[reason] ?: 0) + 1
        }
        return CitizenSpawnSearch(null, at, inspected, rejections, samples, missedHome = if (storage == null) watchedHomeOnly else null)
    }

    /** Reuse the approach or an already admitted foothold; never probe more columns for a fallback. */
    private fun campExit(world: World, point: CivPosition, feet: CitizenPoint, exits: MutableList<CivPosition>): Boolean {
        for (next in exits) {
            if (abs(next.y.toLong() - point.y) > 1 ||
                abs(next.x.toLong() - point.x) + abs(next.z.toLong() - point.z) != 1L) continue
            if (citizenPacketStepClear(world, feet, next.point(), false)) return true
        }
        exits += point
        return false
    }

    companion object {
        const val PLAN_LIMIT = 8
    }
}

private const val CITIZEN_SPAWN_SAMPLE_LIMIT = 16

/** The founding camp still needs an outdoor entrance while its first floor is being built. */
internal fun citizenFoundingCamp(city: Settlement, hall: CivBuilding): Boolean {
    if (!civsFoundingHall(city, hall)) return false
    val order = city.constructionOrder(hall.id)
    return when (hall.phase) {
        BuildingPhase.SITE -> order == null
        BuildingPhase.CONSTRUCTING -> order != null && order.targetLevel == 1 &&
            civsSameBuildingGeometry(hall, order.plannedBuilding)
        BuildingPhase.ACTIVE -> false
    }
}

private data class CitizenAdmission(val cityId: UUID, val workerId: UUID, val plan: CitizenPlan?, val reason: String,
    val at: Long, val chunk: Map<String, Any?>?, val retry: CitizenRetry?, val spawn: CitizenSpawnSearch?)
internal data class CitizenSpawnSample(val point: CivPosition, val reason: String, val loadLevel: Chunk.LoadLevel?,
    val support: String?, val feet: String?, val head: String?)
internal data class CitizenSpawnSearch(val feet: CitizenPoint?, val at: Long, val inspected: Int,
    val rejections: Map<String, Int>, val samples: List<CitizenSpawnSample>, val missedHome: CivPosition? = null) {
    val point: CivPosition? get() = feet?.let { CivPosition(floor(it.x).toInt(), floor(it.y).toInt(), floor(it.z).toInt()) }
    fun location(world: World): Location? = feet?.let { Location(world, it.x, it.y, it.z) }
}

internal fun citizenHasViewer(worldId: UUID, point: CitizenPoint, viewers: List<CitizenViewer>, range: Int): Boolean =
    viewers.any { it.worldId == worldId && it.point.distanceSquared(point) <= range.toDouble() * range }

/** A background ticket keeps the simulation running but cannot see a packet NPC. */
internal fun citizenHasViewer(actor: CitizenActor, viewers: List<CitizenViewer>): Boolean =
    viewers.isNotEmpty() && actor.npc.isValid &&
        citizenHasViewer(actor.worldId, actor.npc.location.point(), viewers, actor.npc.viewRange.toInt())

internal fun citizenSpawnBudget(active: Int, maximum: Int): Int =
    (maximum.coerceIn(0, CivsSettings.MAXIMUM_NPCS) - active).coerceIn(0, 2)

/** A donor must still have greater coverage after yielding. A lone slot takes turns between unrepresented towns. */
internal fun citizenCanShareSlot(active: Int, population: Int, receivingActive: Int, receivingPopulation: Int,
    rotationDue: Boolean): Boolean =
    (active - 1L) * receivingPopulation > receivingActive.toLong() * population || receivingActive == 0 && rotationDue

internal const val CITIZEN_SPAWN_CANDIDATE_LIMIT = 13 * 9
private val spawnOffsets = listOf(0 to 0, 1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, -1 to 1,
    1 to -1, -1 to -1, 2 to 0, -2 to 0, 0 to 2, 0 to -2)

/** Preserve the nearest floor first, then inspect only four blocks above and below it. */
internal fun citizenSpawnCandidates(origin: CivPosition, ordinal: Int): Sequence<CivPosition> = sequence {
    val columns = citizenSpawnColumns(origin, ordinal)
    yieldAll(columns)
    yieldAll(citizenSpawnOtherFloors(columns))
}

private fun citizenSpawnColumns(origin: CivPosition, ordinal: Int) = buildList {
    for (index in spawnOffsets.indices) {
        val (dx, dz) = spawnOffsets[Math.floorMod(index + ordinal, spawnOffsets.size)]
        val x = origin.x.toLong() + dx
        val z = origin.z.toLong() + dz
        if (x in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() && z in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
            add(CivPosition(x.toInt(), origin.y, z.toInt()))
    }
}

private fun citizenSpawnOtherFloors(columns: List<CivPosition>) = sequence {
    for (dy in intArrayOf(1, -1, 2, -2, 3, -3, 4, -4)) for (column in columns) {
        val y = column.y.toLong() + dy
        if (y in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) yield(column.copy(y = y.toInt()))
    }
}

/** Failed native target checks consume an admission too, so they must not monopolize the next pulse. */
internal fun <T> citizenRotateAfterAdmission(actors: MutableMap<UUID, T>, workerId: UUID) {
    val actor = actors.remove(workerId) ?: return
    actors[workerId] = actor
}
