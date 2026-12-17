package ru.arc.civs

import org.bukkit.Bukkit
import org.bukkit.block.Block
import org.bukkit.block.data.Waterlogged
import org.bukkit.util.BoundingBox
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/** Explicit console admission. The inventory journal owns every native write and restart recovery. */
internal class CivsPlatformEdgeMaintenance(
    private val authority: CivsService,
    private val records: CivsCityRecords,
    private val tasks: LifecycleTaskScope,
    private val executor: Executor,
    private val store: CivsStore,
    private val world: CivsWorld,
    private val storage: CivsStorage,
    private val journal: CivsInventoryJournal,
    private val placing: (UUID) -> Boolean,
    private val occupied: (UUID, CivPosition) -> Boolean,
) {
    fun request(cityId: UUID, buildingId: UUID, window: CivPlatformEdgeWindow, applyProof: String?): CompletableFuture<Map<String, Any?>> {
        authority.checkMain()
        edgeRequire(authority.ready() && !records.closed, "not-ready")
        edgeRequire(cityId !in records.busy && cityId !in records.unhealthy && !journal.pending(cityId), "city-busy")
        edgeRequire(applyProof == null || applyProof.matches(CivsPlatformEdge.PROOF), "platform-edge-invalid-proof")
        val city = records.cities[cityId] ?: throw CivsRejection("no-city")
        val building = CivsPlatformEdge.building(city, buildingId)
        window.check(building)
        val result = authority.tracked<Map<String, Any?>>()
        if (!placing(cityId)) return admit(city, building, window, applyProof, result)

        // A builder can still own its short placement batch after the general city queue drains.
        // Wait without a reservation. Never retry a survey, a write or an inventory transaction.
        fun poll(ticksLeft: Int) {
            if (result.isDone) return
            runCatching {
                edgeRequire(authority.ready() && !records.closed, "not-ready")
                edgeRequire(cityId !in records.unhealthy && !journal.pending(cityId), "city-busy")
                if (placing(cityId) || cityId in records.busy) {
                    edgeRequire(ticksLeft > 0, "city-busy")
                    edgeRequire(tasks.runLater(1) { poll(ticksLeft - 1) } != null, "not-ready")
                    return
                }
                val current = records.cities[cityId] ?: throw CivsRejection("no-city")
                val target = CivsPlatformEdge.building(current, buildingId)
                window.check(target)
                admit(current, target, window, applyProof, result)
            }.onFailure(result::completeExceptionally)
        }
        poll(30)
        return result
    }

    private fun admit(city: Settlement, building: CivBuilding, window: CivPlatformEdgeWindow, applyProof: String?,
                      result: CompletableFuture<Map<String, Any?>>): CompletableFuture<Map<String, Any?>> {
        val cityId = city.id
        authority.reserveCity(cityId)
        fun finish(value: Map<String, Any?>? = null, failure: Throwable? = null) {
            authority.releaseCity(cityId)
            if (failure != null) result.completeExceptionally(failure) else result.complete(requireNotNull(value))
        }
        fun checkCurrent() = edgeRequire(authority.ready() && !records.closed && !result.isCancelled &&
            records.cities[cityId] == city && !placing(cityId), "stale-city")
        runCatching { loadSource(city, building, window) }.getOrElse { finish(failure = it); return result }
            .whenCompleteSync(tasks) sourceReady@ { source, error ->
                if (error != null) { finish(failure = error); return@sourceReady }
                val acceptedSource = requireNotNull(source)
                runCatching {
                    checkCurrent()
                    world.capturePlatformEdge(city, building, window, acceptedSource).thenApplyAsync({
                        val receipt = CivsPlatformEdge.plan(city, building, window, acceptedSource, it)
                        val finished = acceptedSource.lanes.count { p -> it.getValue(p).data == CivsStreetStairs.PATH }
                        receipt to finished
                    }, executor)
                }.getOrElse { finish(failure = it); return@sourceReady }.whenCompleteSync(tasks) planReady@ { survey, problem ->
                    if (problem != null) { finish(failure = problem); return@planReady }
                    runCatching {
                        checkCurrent()
                        val (receipt, finished) = requireNotNull(survey)
                        val pending = receipt?.cells.orEmpty().size
                        val skipped = acceptedSource.lanes.size - finished - pending
                        val summary = mapOf("city" to city.id, "building" to building.id, "window" to window,
                            "revision" to city.revision, "changed_cells" to pending) +
                            if (window.finishStreet) mapOf("eligible_lanes" to acceptedSource.totalLanes,
                                "page_size" to acceptedSource.lanes.size, "already_finished" to finished, "skipped" to skipped)
                            else emptyMap()
                        if (receipt == null) {
                            edgeRequire(!(window.finishStreet || window.roadBank) || applyProof == null, "platform-edge-stale-preview")
                            finish(summary + ("state" to if (window.finishStreet && skipped > 0) "skipped" else "current"))
                            return@planReady
                        }
                        val proof = receipt.proof(city)
                        val id = UUID.randomUUID()
                        val tx = CivInventoryTransaction(id, cityId, city.revision, city.copy(revision = city.revision + 1),
                            emptyList(), worldChanges = receipt.cells, platformEdge = receipt).validated()
                        requirePlatformEdgeNative(validateNative(tx, fresh = true))
                        val preview = summary + mapOf("proof" to proof, "source" to receipt.sourceId, "profiles" to receipt.profiles,
                            "join_step" to if (window.finishStreet) 0 else
                                receipt.profiles.maxOf { kotlin.math.abs(it.last().y - it[it.lastIndex - 1].y) },
                            "after_materials" to receipt.cells.groupingBy { it.after.substringBefore('[') }.eachCount().toSortedMap())
                        if (applyProof == null) {
                            finish(preview + ("state" to "preview"))
                            return@planReady
                        }
                        edgeRequire(proof == applyProof, "platform-edge-stale-preview")
                        edgeRequire(storage.platformEdgePersistenceSupported(), "platform-edge-persistence-unavailable")
                        storage.reserve(city, id)
                        try { storage.seal(tx, keepViewersOpen = true) }
                        catch (failure: Exception) { storage.unlock(id); throw failure }
                        journal.submit(tx).whenCompleteSync(tasks) { after, journalFailure ->
                            if (journalFailure != null) result.completeExceptionally(journalFailure)
                            else {
                                CivsDiagnostics.event("platform_edge_repaired", "city" to cityId, "building" to building.id,
                                    "proof" to proof, "transaction" to id, "cells" to receipt.cells.size)
                                result.complete(preview + mapOf("state" to "committed", "transaction" to id,
                                    "revision" to requireNotNull(after).revision))
                            }
                        }
                    }.onFailure { finish(failure = it) }
                }
            }
        return result
    }

    private fun loadSource(city: Settlement, building: CivBuilding, window: CivPlatformEdgeWindow): CompletableFuture<CivPlatformEdgeSource> {
        val orders = city.constructionOrders().map { it.id }
        val sites = city.buildings.filter { it.phase == BuildingPhase.SITE }.map { it.id }
        val upgrades = city.constructionQueue.orEmpty().mapNotNull { id ->
            city.building(id)?.takeIf { it.phase == BuildingPhase.ACTIVE && city.constructionOrder(id) == null }?.let(::queuedDesignId)
        }
        val required = (orders + sites + upgrades).toSet()
        val ids = (city.buildings.filter { it.phase == BuildingPhase.ACTIVE }.map(CivsWarehouseRefit::retainedPlanId) + required).distinct()
        val generation = store.planGeneration(ids)
        val reads = ids.map(store::loadPlan)
        val root = CivsWarehouseRefit.retainedPlanId(building)
        val capture = store.loadSchematic(root)
        return CompletableFuture.allOf(*(reads + capture).toTypedArray()).thenApplyAsync({
            edgeRequire(generation == store.planGeneration(ids), "platform-edge-source-changed")
            val plans = reads.mapNotNull { it.join() }
            val hash = capture.join()?.let(CivsGateRefit::sha256)
            edgeRequire(hash != null && plans.singleOrNull { it.id == root }?.capturedSha256 == hash &&
                plans.mapTo(hashSetOf()) { it.id }.containsAll(required) &&
                plans.all { it.cityId == city.id && it.worldId == city.worldId }, "platform-edge-source")
            CivsPlatformEdge.source(city, building, window, plans)
        }, executor)
    }

    fun verifySource(tx: CivInventoryTransaction): CompletableFuture<Unit> {
        val receipt = requireNotNull(tx.platformEdge)
        receipt.validated(tx.after)
        val building = CivsPlatformEdge.building(tx.after, receipt.buildingId)
        return loadSource(tx.after, building, receipt.window).thenApply { source ->
            edgeRequire(source.id == receipt.sourceId && source.proof == receipt.sourceProof &&
                receipt.cells.none { civsTerrainKey(it.position.x, it.position.z) in source.protected },
                "platform-edge-source-changed")
            receipt.verifyRims(building, source)
        }
    }

    fun validateNative(tx: CivInventoryTransaction, fresh: Boolean = false): CivInventoryApplyResult? {
        authority.checkMain()
        val receipt = requireNotNull(tx.platformEdge)
        val city = records.cities[tx.cityId] ?: return CivInventoryApplyResult.Conflict(mapOf("reason" to "no-city"))
        val previous = tx.after.copy(revision = tx.beforeRevision)
        val native = world.scanWorld(city.worldId) ?: return CivInventoryApplyResult.Retry(mapOf("reason" to "world-unloaded"))
        val error = runCatching {
            edgeRequire(city == previous || !fresh && city == tx.after, "stale-city")
            val building = CivsPlatformEdge.building(city, receipt.buildingId)
            edgeRequire(!placing(city.id), "platform-edge-busy")
            val changes = receipt.cells.associateBy { it.position }
            val columns = receipt.cells.groupBy { civsTerrainKey(it.position.x, it.position.z) }
            val representatives = columns.values.map { it.first().position }
            checkLand(city, building, representatives, changes.keys)
            val checked = hashMapOf<CivPosition, Block>()
            fun read(p: CivPosition): Block = checked.getOrPut(p) {
                edgeRequire(p.y in native.minHeight until native.maxHeight, "outside-world", p)
                edgeRequire(native.isChunkLoaded(p.x shr 4, p.z shr 4), "chunks-unloaded", p)
                native.getBlockAt(p.x, p.y, p.z).also {
                    edgeRequire(native.worldBorder.isInside(it.location), "outside-border", p)
                }
            }
            for (witness in receipt.witnesses) {
                val p = witness.position
                val block = read(p)
                edgeRequire(block.blockData.asString == witness.state, "platform-edge-world-changed", p)
            }
            for (cell in receipt.cells) {
                val p = cell.position
                val block = read(p)
                val data = block.blockData
                edgeRequire(data.asString == cell.before || !fresh && data.asString == cell.after, "platform-edge-world-changed", p)
                val target = Bukkit.createBlockData(cell.after)
                edgeRequire(CivsTerrainPolicy.naturalTerraform(block) ||
                    (receipt.window.apron || receipt.window.finishStreet && !fresh) &&
                        data.asString == CivsRetiredApron.PATH, "platform-edge-obstructed", p)
                edgeRequire(world.canModify(city.owner, block, target.material), "lands-denied", p)
                for (near in CivsPlatformEdge.neighbors(p)) {
                    val neighbor = read(near)
                    edgeRequire(!neighbor.isLiquid && (neighbor.blockData as? Waterlogged)?.isWaterlogged != true,
                        "platform-edge-liquid", near)
                }
            }
            for (profile in receipt.profiles) for ((index, floor) in profile.withIndex()) {
                if (floor !in changes) {
                    val block = read(floor)
                    // A dry retained tread may describe the read-only street edge. The native
                    // base of each filled column is checked separately and must be solid soil.
                    edgeRequire((receipt.window.hallVerge || receipt.window.roadBank) && index == 0 &&
                        CivsTerrainPolicy.routeTerraformSupport(block) ||
                        receipt.window.apron && index == 0 && block.blockData.asString == CivsRetiredApron.PATH ||
                        CivsTerrainPolicy.fullTerraformSupport(block) && !block.type.hasGravity(),
                        "platform-edge-support", floor)
                }
                for (dy in 1..CivsPlatformEdge.clearance(profile, index)) {
                    val p = floor.copy(y = floor.y + dy)
                    val block = read(p)
                    edgeRequire(p in changes || block.type.isAir ||
                        !receipt.window.finishStreet && block.type in CivsTerrainPolicy.AUTONOMOUS_PLANTS &&
                            CivsTerrainPolicy.passableTerraform(block),
                        "platform-edge-clearance", p)
                }
            }
            for (column in columns.values) {
                val low = column.minOf { it.position.y }
                val high = column.maxOf { it.position.y }
                val p = column.first().position
                if (receipt.cut) {
                    // Inspect the first untouched cell, also on replay with a partially removed cover.
                    val above = p.copy(y = high + 1)
                    val block = read(above)
                    val data = block.blockData
                    val safe = if (receipt.window.apron) CivsPlatformEdge.safeRoot(data.asString)
                        else CivsPlatformEdge.safeCeiling(data.asString)
                    edgeRequire(safe && !block.isLiquid && (data as? Waterlogged)?.isWaterlogged != true, "platform-edge-tree", above)
                } else {
                    val depth = if (receipt.window.hallVerge) 2 else 1
                    for (dy in 1..depth) {
                        val basePoint = p.copy(y = low - dy)
                        val base = read(basePoint)
                        edgeRequire(base.type in CivsTerrainPolicy.TERRAFORM_GROUND && !base.type.hasGravity() &&
                            CivsTerrainPolicy.fullTerraformSupport(base), "platform-edge-support", basePoint)
                    }
                }
                val pending = column.any { read(it.position).blockData.asString != it.after }
                if (!pending) continue
                edgeRequire((low..high + 2).none { occupied(city.worldId, p.copy(y = it)) } &&
                    native.getNearbyEntities(BoundingBox(p.x.toDouble(), low.toDouble(), p.z.toDouble(),
                        p.x + 1.0, high + 3.0, p.z + 1.0)).isEmpty(), "platform-edge-occupied", p)
            }
        }.exceptionOrNull() ?: return null
        val refusal = CivsDiagnostics.rejection(error) ?: throw error
        val details = refusal.values + ("reason" to refusal.reason)
        return if (refusal.reason in setOf("chunks-unloaded", "platform-edge-occupied", "platform-edge-busy"))
            CivInventoryApplyResult.Retry(details) else CivInventoryApplyResult.Conflict(details)
    }

    private fun checkLand(city: Settlement, building: CivBuilding, columns: List<CivPosition>, changes: Set<CivPosition>) {
        val changedByColumn = changes.groupBy { civsTerrainKey(it.x, it.z) }
        fun intersects(box: CivBox) = columns.any { CivsAutonomousGeometry.horizontalContains(box, it) }
        fun fieldRim(box: CivBox) = columns.any {
            it.x.toLong() in box.min.x.toLong() - 1..box.max.x.toLong() + 1 &&
                it.z.toLong() in box.min.z.toLong() - 1..box.max.z.toLong() + 1
        }
        fun contains(p: CivPosition) = columns.any { it.x == p.x && it.z == p.z }
        edgeRequire(columns.all { city.contains(it.x, it.z) } && !intersects(building.bounds), "outside-city")
        for (other in world.scanCities()) {
            if (city.worldId != other.worldId) continue
            edgeRequire(other.id == city.id || columns.none { other.contains(it.x, it.z) }, "city-overlap")
            edgeRequire(other.inventory?.containers.orEmpty().none(::contains) &&
                other.pendingControls.orEmpty().none {
                    contains(it.position) || it.retire?.position?.let(::contains) == true ||
                        it.approach.orEmpty().any { cell -> contains(cell.position) }
                }, "platform-edge-reserved")
            for (protected in civsProtectedBuildings(other)) {
                edgeRequire(protected.control?.let(::contains) != true &&
                    !intersects(CivsAutonomousGeometry.futureBounds(other, protected)) &&
                    (protected.type != BuildingType.FARM || listOfNotNull(CivsWorksiteLayouts.fieldBounds(protected),
                        CivsFarmFields.bounds(protected)).none(::fieldRim)), "platform-edge-reserved")
            }
            val mines = other.buildings.filter { it.type == BuildingType.QUARRY } +
                other.minePlans.orEmpty().values.flatMap { it.levels.orEmpty().map { level -> level.building } }
            for (mine in mines) if (CivsMinePlan.forBuilding(mine) != null) {
                edgeRequire(CivsAutonomousWorksites.protectionBounds(mine).none { box ->
                    changedByColumn[civsTerrainKey(box.min.x, box.min.z)].orEmpty().any { box.contains(it.x, it.y, it.z) }
                }, "platform-edge-mine")
                val state = other.minePlans?.get(mine.id.toString())
                val versions = setOfNotNull(state?.version, 2.takeIf { state?.v2Step != null }, 3.takeIf { state?.v3Step != null })
                edgeRequire(versions.none { version -> CivsMinePlan.forBuilding(mine, version)?.shaftColumns.orEmpty().any { (x, z) ->
                    contains(CivsWorksiteLayouts.point(mine, CivPosition(x, 0, z)))
                } }, "platform-edge-mine")
            }
            val adopted = other.autonomy?.plan
            if (adopted != null) {
                edgeRequire(adopted.plots.none { intersects(it.envelope) } && adopted.walls.none(::intersects) &&
                    adopted.gates.none(::intersects), "platform-edge-reserved")
            }
            edgeRequire(other.forestryJobs.orEmpty().values.none { job ->
                contains(job.root) || job.roots.any(::contains) || job.cells.any { contains(job.position(it)) }
            }, "platform-edge-forestry")
        }
    }
}

internal fun requirePlatformEdgeNative(result: CivInventoryApplyResult?) {
    when (result) {
        is CivInventoryApplyResult.Retry -> throw CivsRejection(result.values.getValue("reason"), result.values)
        is CivInventoryApplyResult.Conflict -> throw CivsRejection(result.values.getValue("reason"), result.values)
        else -> Unit
    }
}
