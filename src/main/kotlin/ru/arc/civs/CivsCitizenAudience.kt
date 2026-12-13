package ru.arc.civs

import org.bukkit.plugin.Plugin
import java.util.UUID
import kotlin.math.floor

internal fun citizenViewers(plugin: Plugin, excluding: UUID? = null): List<CitizenViewer> {
    val players = plugin.server.onlinePlayers
    if (players.isEmpty()) return emptyList()
    return players.mapNotNull {
        if (it.isOnline && it.uniqueId != excluding && !it.hasMetadata("NPC")) CitizenViewer(it.world.uid, it.location.point())
        else null
    }
}

/** Resident viewer eligibility and retirement when an audience leaves. */
internal class CivsCitizenAudience(
    private val runtime: CitizenRuntime,
    private val viewerRange: Int,
    private val backgroundActive: (UUID) -> Boolean,
    private val backgroundHydrating: (UUID) -> Boolean,
    private val remove: (CitizenActor, String) -> Unit,
) {

    fun viewers(excluding: UUID? = null): List<CitizenViewer> = citizenViewers(runtime.plugin, excluding)

    fun pruneViewers(excluding: UUID? = null): List<CitizenViewer> {
        val viewers = viewers(excluding)
        runtime.actors.values.toList().filter { !it.npc.isValid ||
            !hydrating(it.cityId) && !activeAt(it, viewers) }
            .forEach { remove(it, "sleeping") }
        return viewers
    }

    /** Conservative horizontal gate. The actual spawn (including a requested resurrection site) still needs a viewer in 3D. */
    fun nearCity(city: Settlement, viewers: List<CitizenViewer>): Boolean {
        val x = city.center.x + .5
        val z = city.center.z + .5
        return viewers.any { viewer ->
            if (viewer.worldId != city.worldId) false else {
                val dx = (kotlin.math.abs(viewer.point.x - x) - city.radius).coerceAtLeast(0.0)
                val dz = (kotlin.math.abs(viewer.point.z - z) - city.radius).coerceAtLeast(0.0)
                dx * dx + dz * dz <= viewerRange.toDouble() * viewerRange
            }
        }
    }

    fun activeAt(cityId: UUID, worldId: UUID, point: CitizenPoint, viewers: List<CitizenViewer>): Boolean =
        activeAt(cityId, worldId, viewers) { point }

    fun activeAt(actor: CitizenActor, viewers: List<CitizenViewer>): Boolean =
        activeAt(actor.cityId, actor.worldId, viewers) { actor.npc.location.point() }

    private inline fun activeAt(cityId: UUID, worldId: UUID, viewers: List<CitizenViewer>, point: () -> CitizenPoint): Boolean =
        !hydrating(cityId) && (backgroundActive(cityId) ||
            viewers.isNotEmpty() && citizenHasViewer(worldId, point(), viewers, viewerRange))

    /** A viewer can follow an already moving street walk while the town acquires other chunks. */
    fun canContinueWatchedWalk(actor: CitizenActor, route: CitizenRoute, viewers: List<CitizenViewer>): Boolean {
        val walk = route.wanderWalk ?: return false
        if (!walk.continuous || walk.legs == 0 && route.motion.forwardProgress == 0.0) return false
        val at = actor.npc.location
        if (!citizenHasViewer(actor.worldId, at.point(), viewers, viewerRange)) return false
        val sweep = citizenResidentSweep(actor.npc, at, route.motion.destination ?: at)
        val minX = floor(sweep.minX).toInt() shr 4
        val maxX = floor(sweep.maxX).toInt() shr 4
        val minZ = floor(sweep.minZ).toInt() shr 4
        val maxZ = floor(sweep.maxZ).toInt() shr 4
        if (maxX - minX > 1 || maxZ - minZ > 1) return false
        return (minX..maxX).all { x -> (minZ..maxZ).all { z -> citizenChunkReady(actor.npc.world, x, z) } }
    }

    fun hydrating(cityId: UUID): Boolean = backgroundHydrating(cityId)

}
