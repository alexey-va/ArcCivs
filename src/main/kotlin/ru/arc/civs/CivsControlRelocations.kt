package ru.arc.civs

import org.bukkit.Material
import org.bukkit.block.Barrel
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.logging.Level

internal data class CivControlCandidate(val position: CivPosition, val standing: CivPosition, val existing: Boolean,
    val retirePrevious: Boolean = true, val route: List<CivPosition> = emptyList(), val support: CivPlanBlock? = null)

/** Finish the matching authored half slab only beneath new furniture; actor support rules stay unchanged. */
internal fun civsControlSupport(position: CivPosition, before: String): CivPlanBlock? =
    if (before.substringBefore('[').endsWith("_slab") && before.substringAfter('[', "") == "type=bottom,waterlogged=false]")
        CivPlanBlock(position.copy(y = position.y - 1), before, before.replace("type=bottom", "type=double")) else null

internal fun civsControlOccupied(plugin: Plugin, worldId: UUID, point: CivPosition,
    blocked: (UUID, CivPosition) -> Boolean): Boolean = blocked(worldId, point) || plugin.server.onlinePlayers.any {
    it.world.uid == worldId && it.boundingBox.overlaps(BoundingBox(point.x.toDouble(), point.y.toDouble(), point.z.toDouble(),
        point.x + 1.0, point.y + 1.0, point.z + 1.0))
}

/** One bounded native route proof per pulse; each city owns its pending relocation until acknowledgement. */
internal class CivsControlRelocations(
    private val plugin: Plugin,
    private val tasks: LifecycleTaskScope,
    private val world: CivsWorld,
    private val storage: CivsStorage,
    private val installations: CivsControlInstallations,
    private val candidates: (CivBuilding) -> CompletableFuture<List<CivControlCandidate>>,
    private val cityProvider: () -> Collection<Settlement>,
    private val available: (Settlement) -> Boolean,
    private val transfer: (Settlement, CivBuilding, CivPosition, CivPosition) -> CompletableFuture<Settlement>,
    private val mutate: (UUID, (Settlement) -> Settlement) -> CompletableFuture<Settlement>,
    private val clock: () -> Long,
    private val blocked: (UUID, CivPosition) -> Boolean = { _, _ -> false },
) : AutoCloseable {
    private companion object {
        const val MAX_PENDING_ROUTES = 8
        const val MAX_ROUTE_PAUSE_MILLIS = 10_000L
    }

    private val sources = linkedMapOf<CivBuilding, CompletableFuture<List<CivControlCandidate>>>()
    private val awaiting = linkedSetOf<CivBuilding>()
    private val active = mutableMapOf<UUID, CompletableFuture<Settlement>>()
    private data class Failure(val reason: String, val after: Long)
    private val failures = mutableMapOf<UUID, Failure>()
    private var cursor = 0
    private var after = 0L
    private var closed = false
    private class Proof(city: Settlement, val building: CivBuilding, val candidates: List<CivControlCandidate>, var checkedAt: Long) {
        val cityId = city.id
        private val owner = city.owner
        private val worldId = city.worldId
        var index = 0
        var route = CivsControlRouteProof(candidates.first().route)
        val candidate get() = candidates[index]

        fun current(city: Settlement) = city.owner == owner && city.worldId == worldId && city.pendingDeletion == null &&
            city.autonomy != null && city.inventory?.mode == CivStorageMode.PHYSICAL && city.building(building.id) == building &&
            city.construction?.buildingId != building.id && building.id !in city.constructionQueue.orEmpty() &&
            city.pendingControls.orEmpty().none { it.buildingId == building.id }
    }
    // At most one short-lived walk per city. A save can interrupt a walk without
    // throwing away its progress or holding up a different city's maintenance.
    private val proofs = linkedMapOf<UUID, Proof>()

    fun pulse() {
        checkCitizenMainThread()
        val now = clock()
        if (closed) return
        if (proofs.isEmpty() && now < after) return
        val cities = cityProvider()
        if (advanceProof(cities, now)) return
        if (now < after) return
        after = now + 1_000L
        // Keep completed source work until its exact live building changes or disappears. A fixed
        // FIFO smaller than the settlement set can evict every answer before the next rotation.
        val current = cities.flatMap { it.buildings }.toSet()
        sources.entries.removeIf { (building, source) ->
            (building !in current).also { removed -> if (removed) source.cancel(false) }
        }
        awaiting.retainAll(current)
        failures.keys.retainAll(current.map { it.id }.toSet())
        val choices = cities.filter { it.id !in active && it.id !in proofs && it.autonomy != null && it.inventory?.mode == CivStorageMode.PHYSICAL &&
            it.pendingDeletion == null && available(it) }.flatMap { city ->
            city.buildings.filter { building ->
                val pending = city.pendingControls.orEmpty().firstOrNull { it.buildingId == building.id }
                val hallHandoff = pending?.retire?.let {
                    civsAutonomousHallHandoff(city, building, it.position, pending.position)
                } == true
                now >= (failures[building.id]?.after ?: 0L) && (hallHandoff ||
                    building.phase == BuildingPhase.ACTIVE && CivsBuildingControls.supported(building.type) &&
                    building.control?.let { p -> building.bounds.contains(p.x, p.y, p.z) } == true &&
                    city.construction?.buildingId != building.id &&
                    (building.id !in city.constructionQueue.orEmpty() || pending?.retire != null) &&
                    (pending == null || pending.retire != null))
            }.map { city to it }
        }
        if (choices.isEmpty()) return
        val recovering = choices.filter { (city, building) -> city.pendingControls.orEmpty().any { it.buildingId == building.id && it.retire != null } }
        if (recovering.isEmpty() && proofs.size >= MAX_PENDING_ROUTES) return
        val queue = recovering.ifEmpty { choices }
        // A decode finishing between pulses is consumed promptly. An unfinished decode does not
        // stall other buildings, and already checked sources do not monopolize this priority.
        val (city, building) = queue.firstOrNull { (_, building) ->
            building in awaiting && sources[building]?.isDone == true
        } ?: queue[Math.floorMod(cursor++, queue.size)]
        runCatching {
            val pending = city.pendingControls.orEmpty().firstOrNull { it.buildingId == building.id && it.retire != null }
            if (pending != null) track(city, building, resume(city, building, pending))
            else select(city, building)?.let { proofs[city.id] = Proof(city, building, it, now) }
        }.onFailure { report(city, building, it) }
    }

    private fun track(city: Settlement, building: CivBuilding, operation: CompletableFuture<Settlement>) {
        active[city.id] = operation
        operation.whenCompleteSync(tasks) { _, failure ->
            active.remove(city.id, operation)
            if (failure == null) failures.remove(building.id) else report(city, building, failure)
        }
    }

    private fun advanceProof(cities: Collection<Settlement>, now: Long): Boolean {
        val iterator = proofs.values.iterator()
        while (iterator.hasNext()) {
            val pending = iterator.next()
            val city = cities.firstOrNull { it.id == pending.cityId }
            if (city == null || city.id in active || !pending.current(city) ||
                now - pending.checkedAt !in 0L..MAX_ROUTE_PAUSE_MILLIS) {
                iterator.remove()
                continue
            }
            if (!available(city)) continue
            iterator.remove()
            pending.checkedAt = now
            prove(city, pending)
            return true
        }
        return false
    }

    private fun prove(city: Settlement, pending: Proof) {
        runCatching {
            val native = plugin.server.getWorld(city.worldId) ?: throw CivsRejection("world-unavailable")
            when (pending.route.advance(native)) {
                null -> proofs[city.id] = pending
                true -> {
                    track(city, pending.building, move(city, pending.building, pending.candidate))
                }
                false -> {
                    if (++pending.index == pending.candidates.size) throw CivsRejection("control-interior-route-blocked")
                    pending.route = CivsControlRouteProof(pending.candidate.route)
                    proofs[city.id] = pending
                }
            }
        }.onFailure { report(city, pending.building, it) }
    }

    private fun sourcePoints(building: CivBuilding): List<CivControlCandidate>? {
        var source = sources[building]
        if (source == null) {
            source = candidates(building)
            sources[building] = source
            awaiting += building
        }
        if (!source.isDone) return null
        awaiting -= building
        val points = try { source.getNow(emptyList()) } catch (failure: CompletionException) {
            sources.remove(building)
            throw failure
        }
        return points
    }

    private fun select(city: Settlement, building: CivBuilding): List<CivControlCandidate>? {
        val points = sourcePoints(building) ?: return null
        if (points.isEmpty()) throw CivsRejection("control-no-interior")
        if (points.any { it.position == building.control }) return null
        val native = plugin.server.getWorld(city.worldId) ?: throw CivsRejection("world-unavailable")
        val old = requireNotNull(building.control)
        reject(!native.isChunkLoaded(old.x shr 4, old.z shr 4), "chunk-unloaded")
        val occupied = (native.getBlockAt(old.x, old.y, old.z).state as? Barrel)?.inventory?.isEmpty == false
        // A fresh receiver holds all 27 exact source slots; authored furniture must not crowd it out.
        val legal = points.take(CivsWorkstations.MAXIMUM_POINTS).filter { usable(city, building, it) }
        // The source is already bounded. Each route still gets a separate budgeted pulse.
        return (if (occupied) legal.sortedBy { it.existing } else legal).takeIf { it.isNotEmpty() }
            ?: throw CivsRejection("control-interior-blocked")
    }

    private fun usable(city: Settlement, building: CivBuilding, candidate: CivControlCandidate): Boolean {
        val native = plugin.server.getWorld(city.worldId) ?: return false
        val p = candidate.position
        if (!native.isChunkLoaded(p.x shr 4, p.z shr 4) || p == building.control ||
            civsControlOccupied(plugin, city.worldId, p, blocked)) return false
        val block = native.getBlockAt(p.x, p.y, p.z)
        if (!world.canModify(city.owner, block, Material.BARREL)) return false
        val feet = CivsControlRouteProof.standing(native, candidate.standing) ?: return false
        return if (candidate.existing) CivsWorkstations.valid(city, building, native,
            CivWorkstation(candidate.standing, p, "minecraft:barrel"), feet)
        else block.type.isAir && CivsWorkstations.valid(city, building, native, CivWorkstation(candidate.standing), feet) &&
            (candidate.support?.let { cell ->
                cell == civsControlSupport(p, cell.before) && building.bounds.contains(cell.position.x, cell.position.y, cell.position.z) &&
                    !civsControlOccupied(plugin, city.worldId, cell.position, blocked) &&
                    native.getBlockAt(cell.position.x, cell.position.y, cell.position.z).let { floor ->
                        floor.blockData.asString in setOf(cell.before, cell.after) && world.canModify(city.owner, floor, floor.type)
                    }
            } ?: citizenStandable(native, p)) && citizenPacketBodyClear(native, p.point(), false)
    }

    private fun move(city: Settlement, building: CivBuilding, candidate: CivControlCandidate): CompletableFuture<Settlement> {
        reject(!usable(city, building, candidate), "worksite-blocked")
        return stage(city, building, candidate.position, candidate.existing, candidate.retirePrevious, candidate.support)
    }

    /** Called only after the immutable terrain prefix and before the last authored row's debit. */
    fun handoffHall(city: Settlement, order: CivConstruction): CompletableFuture<Settlement> {
        checkCitizenMainThread()
        reject(closed || !available(city), "world-busy")
        reject(civsAutonomousHallHandoff(city) != order, "stale-construction")
        val source = requireNotNull(city.building(order.buildingId))
        val point = requireNotNull(order.plannedBuilding?.control)
        reject(city.pendingControls.orEmpty().any { it.buildingId == source.id }, "world-busy")
        if (source.control == point) {
            installations.requirePresent(city.worldId, source)
            return CompletableFuture.completedFuture(city)
        }
        reject(city.id in active, "world-busy")
        return stage(city, source, point, existing = false, retirePrevious = true, support = null, order = order)
            .also { track(city, source, it) }
    }

    private fun stage(city: Settlement, building: CivBuilding, point: CivPosition, existing: Boolean,
        retirePrevious: Boolean, support: CivPlanBlock?, order: CivConstruction? = null): CompletableFuture<Settlement> {
        val old = requireNotNull(building.control)
        if (order != null) reject(!civsAutonomousHallHandoff(city, building, old, point), "stale-construction")
        val native = plugin.server.getWorld(city.worldId) ?: throw CivsRejection("world-unavailable")
        reject(!native.isChunkLoaded(old.x shr 4, old.z shr 4), "chunk-unloaded")
        val source = native.getBlockAt(old.x, old.y, old.z)
        reject(source.type != Material.BARREL, "control-obstructed")
        if (order != null) {
            reject(!world.canModify(city.owner, source, Material.AIR), "lands-denied")
            reject(civsControlOccupied(plugin, city.worldId, old, blocked), "world-busy")
        }
        val placement = installations.prepare(city.id, city.worldId, city.owner, building.copy(control = point), false)
            .copy(retire = if (retirePrevious) CivPlanBlock(old, source.blockData.asString, "minecraft:air") else null,
                approach = support?.let(::listOf))
        val destination = native.getBlockAt(point.x, point.y, point.z)
        reject(if (existing) destination.type != Material.BARREL else !destination.type.isAir, "control-obstructed")
        reject(civsControlOccupied(plugin, city.worldId, point, blocked),
            if (order == null) "worksite-blocked" else "world-busy")
        return mutate(city.id) { fresh ->
            val currentOrder = fresh.construction?.takeIf { it.buildingId == building.id }
            reject(fresh != city || currentOrder != order || building.id in fresh.constructionQueue.orEmpty() ||
                fresh.pendingControls.orEmpty().any { it.buildingId == building.id }, "control-location-changed")
            CivsRules.validate(fresh.copy(
                // This durable intent protects both cells before the empty receiver is created.
                buildings = if (retirePrevious) fresh.buildings else fresh.buildings.map {
                    if (it.id == building.id) it.copy(control = point) else it },
                inventory = if (retirePrevious) fresh.inventory else
                    fresh.inventory?.copy(containers = fresh.inventory.containers - point),
                pendingControls = fresh.pendingControls.orEmpty() + placement, revision = fresh.revision + 1))
        }.thenCompose { saved ->
            if (closed) CompletableFuture.completedFuture(saved)
            else if (placement.retire != null) resume(saved, requireNotNull(saved.building(building.id)), placement)
            else installations.install(saved.id, building.id)
        }
    }

    private fun resume(city: Settlement, building: CivBuilding, pending: CivControlPlacement): CompletableFuture<Settlement> {
        val old = requireNotNull(pending.retire).position
        val native = plugin.server.getWorld(city.worldId) ?: throw CivsRejection("world-unavailable")
        reject(!native.isChunkLoaded(old.x shr 4, old.z shr 4), "chunk-unloaded")
        val block = native.getBlockAt(old.x, old.y, old.z)
        if (block.type.isAir) {
            reject(building.control != pending.position, "world-changed")
            return installations.install(city.id, building.id)
        }
        reject(block.type != Material.BARREL || !civsSameRelocationContainerState(block.blockData.asString, pending.retire.before), "world-changed")
        if (building.control == old) {
            replanFullReceiver(city, building, pending)?.let { return it }
            return installations.install(city.id, building.id).thenCompose { staged ->
                if (closed) CompletableFuture.completedFuture(staged)
                else transfer(staged, requireNotNull(staged.building(building.id)), old, pending.position).thenCompose { evacuated ->
                    if (closed) CompletableFuture.completedFuture(evacuated)
                    else publish(evacuated, pending).thenCompose { installations.install(it.id, building.id) }
                }
            }
        }
        reject(building.control != pending.position, "control-location-changed")
        // Receipts saved by the earlier implementation already published the new control.
        return transfer(city, building, old, pending.position).thenCompose { installations.install(it.id, building.id) }
    }

    /** An unchanged authored receiver created no new barrel: only its failed intent may be retired. */
    private fun replanFullReceiver(city: Settlement, building: CivBuilding, pending: CivControlPlacement): CompletableFuture<Settlement>? {
        if (failures[building.id]?.reason != "storage-full" || !available(city) ||
            pending.before.substringBefore('[') != "minecraft:barrel" || !pending.approach.isNullOrEmpty()) return null
        val old = requireNotNull(pending.retire)
        val native = plugin.server.getWorld(city.worldId) ?: return null
        fun unchanged(point: CivPosition, before: String): Boolean = native.isChunkLoaded(point.x shr 4, point.z shr 4) &&
            native.getBlockAt(point.x, point.y, point.z).let {
                it.type == Material.BARREL && civsSameRelocationContainerState(it.blockData.asString, before)
            }
        if (building.control != old.position || !unchanged(old.position, old.before) || !unchanged(pending.position, pending.before)) return null
        val points = sourcePoints(building) ?: return null
        if (points.none { it.position == building.control } &&
            points.take(CivsWorkstations.MAXIMUM_POINTS).none { !it.existing && usable(city, building, it) }) return null
        return mutate(city.id) { fresh ->
            reject(closed || fresh != city || !available(fresh) || fresh.building(building.id)?.control != old.position ||
                pending !in fresh.pendingControls.orEmpty() || !unchanged(old.position, old.before) ||
                !unchanged(pending.position, pending.before), "control-location-changed")
            CivsRules.validate(fresh.copy(pendingControls = fresh.pendingControls.orEmpty() - pending, revision = fresh.revision + 1))
        }
    }

    private fun publish(city: Settlement, receipt: CivControlPlacement): CompletableFuture<Settlement> {
        val retired = requireNotNull(receipt.retire)
        val native = plugin.server.getWorld(city.worldId) ?: throw CivsRejection("world-unavailable")
        reject(listOf(retired.position, receipt.position).any { !native.isChunkLoaded(it.x shr 4, it.z shr 4) }, "chunk-unloaded")
        val source = native.getBlockAt(retired.position.x, retired.position.y, retired.position.z)
        reject(source.type != Material.BARREL || !civsSameRelocationContainerState(source.blockData.asString, retired.before), "world-changed")
        val contents = (source.state as? Barrel)?.inventory ?: throw CivsRejection("control-obstructed")
        reject(contents.storageContents.any { it != null && !it.type.isAir && it.amount > 0 }, "storage-busy")
        reject(native.getBlockAt(receipt.position.x, receipt.position.y, receipt.position.z).type != Material.BARREL, "control-obstructed")
        return mutate(city.id) { fresh ->
            reject(fresh != city || receipt !in fresh.pendingControls.orEmpty() ||
                fresh.building(receipt.buildingId)?.control != retired.position, "control-location-changed")
            CivsRules.validate(fresh.copy(buildings = fresh.buildings.map {
                if (it.id == receipt.buildingId) it.copy(control = receipt.position) else it },
                inventory = fresh.inventory?.copy(containers = fresh.inventory.containers - retired.position - receipt.position),
                revision = fresh.revision + 1))
        }
    }

    private fun report(city: Settlement, building: CivBuilding, failure: Throwable) {
        val reason = CivsDiagnostics.rejection(failure)?.reason ?: failure.javaClass.name
        if (failures.put(building.id, Failure(reason, clock() + 5_000L))?.reason != reason) CivsDiagnostics.record(Level.WARNING, city.id,
            "ArcCivs control relocation waiting building=${building.id} schematic=${building.schematicId} reason=$reason retry_ms=5000", plugin.logger, failure)
    }

    fun drained(): CompletableFuture<Unit> = CompletableFuture.allOf(*active.values.toTypedArray()).handle { _, _ -> Unit }
    override fun close() {
        checkCitizenMainThread()
        closed = true
        proofs.clear()
        sources.values.forEach { it.cancel(false) }
        sources.clear()
        awaiting.clear()
    }
    private fun reject(condition: Boolean, reason: String) { if (condition) throw CivsRejection(reason) }
}
