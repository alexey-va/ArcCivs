package ru.arc.civs

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.entity.Display
import ru.arc.paper.npc.PacketPlayerNpc
import org.bukkit.entity.TextDisplay
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

/** Actual spawned-actor feet and current observed state, captured by the resident simulation. */
data class CivsNpcHologramSnapshot(
    val workerId: UUID,
    val worldId: UUID,
    val x: Double,
    val y: Double,
    val z: Double,
    val name: String,
    val status: String,
    val health: Double,
    val maxHealth: Double,
    val actor: PacketPlayerNpc? = null,
    val profession: String = "",
    val courierCart: Boolean = false,
    val cargo: Map<String, Int> = emptyMap(),
    val yaw: Float = 0f,
    val nativeHeight: Double = 1.8,
    val hunger: Int = 20,
    val child: Boolean = false,
    val statusInputs: List<String> = emptyList(),
    val speech: String? = null,
    val sleep: CivSleepPresentation? = null,
)

/** Nearby public nameplates. No Bukkit entities, block reads, routing or gameplay state changes. */
class CivsHolograms internal constructor(
    private val plugin: Plugin,
    private val tasks: LifecycleTaskScope,
    private val text: CivsText,
    private val snapshots: (List<CitizenViewer>) -> List<CivsNpcHologramSnapshot>,
    private val displays: PaperPacketDisplays,
    private val nativeWork: BudgetedTaskQueue? = null,
    private val workplaces: (List<CitizenViewer>) -> List<CivsWorkplaceSnapshot> = { emptyList() },
) : AutoCloseable {
    constructor(plugin: Plugin, tasks: LifecycleTaskScope, text: CivsText,
                snapshots: () -> List<CivsNpcHologramSnapshot>, nativeWork: BudgetedTaskQueue? = null,
                workplaces: () -> List<CivsWorkplaceSnapshot> = { emptyList() }) :
        this(plugin, tasks, text, { viewers -> snapshots().filter {
            civsResidentDisplayVisible(it.worldId, CitizenPoint(it.x, it.y, it.z), it.nativeHeight, it.sleep, it.actor?.viewRange, viewers)
        } }, nativeWork?.let { PaperPacketDisplays(plugin, "civs-residents", it) }
            ?: PaperPacketDisplays(plugin, "civs-residents"), nativeWork, { viewers -> workplaces().filter {
                citizenHasViewer(it.worldId, it.control.point(), viewers, CIVS_PUBLIC_DISPLAY_RANGE)
            } })

    internal constructor(plugin: Plugin, tasks: LifecycleTaskScope, text: CivsText, citizens: CivsCitizens, work: BudgetedTaskQueue) :
        this(plugin, tasks, text, citizens::visibleHologramSnapshots, PaperPacketDisplays(plugin, "civs-residents", work),
            work, citizens::visibleWorkplaceSnapshots) {
        citizens.traversal.displays = displays
    }

    private data class Desired(val snapshot: CivsNpcHologramSnapshot, val text: Component, val vitals: Component,
        private val textInputs: List<String> = snapshot.statusInputs.toList()) {
        fun vitalsMatch(next: CivsNpcHologramSnapshot): Boolean =
            snapshot.hunger == next.hunger && snapshot.health.toBits() == next.health.toBits() &&
                snapshot.maxHealth.toBits() == next.maxHealth.toBits()

        fun textMatches(next: CivsNpcHologramSnapshot): Boolean =
            snapshot.name == next.name && snapshot.profession == next.profession && snapshot.child == next.child &&
                snapshot.status == next.status && textInputs == next.statusInputs && vitalsMatch(next)
    }
    private data class Rendered(val handle: PacketTextDisplay, var value: Desired?,
        var speech: PacketTextDisplay? = null, var bedroll: AutoCloseable? = null)
    private val work = nativeWork ?: BudgetedTaskQueue(tasks)
    private val epoch = tasks.token()
    private val rendered = linkedMapOf<UUID, Rendered>()
    private val carts = CivsCourierCart(displays)
    internal val idleNap = CivsIdleNapRenderer(displays)
    private val bedroll = CivsSleepBedrollRenderer(displays)
    private val decor = CivsWorkplaceDecor(displays)
    private var desired = emptyMap<UUID, Desired>()
    private var pending = false
    private var closed = false
    private var terminal: CompletableFuture<Void>? = null
    private val pulseTask = tasks.runTimer(epoch, 1, 5, ::pulse)
    private val poseTask = tasks.runTimer(epoch, 1, 1) { carts.updatePoses() }

    internal fun pulse() {
        check(Bukkit.isPrimaryThread()) { "Resident nameplates require the server thread" }
        if (closed || !tasks.isCurrent(epoch)) return
        val viewers = citizenViewers(plugin)
        val previous = desired
        val residents = if (viewers.isEmpty()) emptyList() else snapshots(viewers)
        desired = residents.asSequence().filter { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() &&
            it.health.isFinite() && it.maxHealth.isFinite() && it.health >= 0 && it.maxHealth > 0 &&
            it.health <= it.maxHealth && it.hunger in 0..20 && it.nativeHeight.isFinite() && it.nativeHeight > 0 &&
            Bukkit.getWorld(it.worldId) != null && (it.actor == null || it.actor.isValid) && it.sleep?.valid() != false }
            .associate { npc ->
                // The locale catalog is fixed for this owner; the snapshot still tracks pose and cargo every pulse.
                val last = previous[npc.workerId]
                npc.workerId to if (last?.textMatches(npc) == true) last.copy(snapshot = npc)
                    else {
                        val vitals = if (last?.vitalsMatch(npc) == true) last.vitals
                            else text.residentVitals(null, npc.health, npc.maxHealth, npc.hunger)
                        Desired(npc, civsNpcHologramText(text, npc, vitals), vitals)
                    }
            }
        decor.capture(if (viewers.isEmpty()) emptyList() else workplaces(viewers))
        if (pending || decor.current() && rendered.size == desired.size && rendered.all { (id, shown) -> samePresentation(shown.value, desired[id]) }) return
        pending = true
        work.submit({ !closed && tasks.isCurrent(epoch) }, ::reconcileOne).whenComplete { _, failure ->
            pending = false
            if (failure != null && !closed && failure !is CancellationException) plugin.logger.log(Level.WARNING,
                "ArcCivs resident nameplate rendering failed", failure)
        }
    }

    /** One actor's bounded presentation per shared step; movement belongs to its carrier. */
    private fun reconcileOne(): Boolean {
        rendered.keys.firstOrNull { it !in desired }?.let {
            val expired = rendered.remove(it)!!
            expired.handle.remove()
            expired.speech?.remove()
            expired.bedroll?.close()
            carts.remove(it)
            return false
        }
        // Retire the last speaker before spending a budgeted step on the reply.
        rendered.entries.firstOrNull { (id, shown) -> shown.speech != null && desired[id]?.snapshot?.speech == null }?.let {
            it.value.speech?.remove()
            it.value.speech = null
            return false
        }
        val changed = desired.entries.firstOrNull { !samePresentation(rendered[it.key]?.value, it.value) } ?: return decor.reconcileOne()
        val value = changed.value
        val npc = value.snapshot
        val world = Bukkit.getWorld(npc.worldId) ?: run {
            desired = desired - changed.key
            return false
        }
        val sleeping = npc.sleep
        val location = if (sleeping != null) Location(world, sleeping.centreX, sleeping.topY + CIVS_NPC_TEXT_GAP, sleeping.centreZ)
            else Location(world, npc.x, npc.y + npc.nativeHeight + if (npc.actor == null) CIVS_NPC_TEXT_GAP else 0.0, npc.z)
        val shown = rendered[changed.key] ?: Rendered(displays.spawnText(location, value.text), null).also {
            rendered[changed.key] = it
            it.handle.billboard = Display.Billboard.CENTER
            it.handle.alignment = TextDisplay.TextAlignment.CENTER
            it.handle.lineWidth = CIVS_NPC_TEXT_WIDTH
            it.handle.backgroundColor = CIVS_NPC_TEXT_BACKGROUND
            it.handle.isShadowed = true
            it.handle.isSeeThrough = false
            it.handle.viewRange = 1f
            it.handle.brightness = Display.Brightness(15, 15)
            it.handle.shadowRadius = 0f
            it.handle.shadowStrength = 0f
            it.handle.displayWidth = 4f
            it.handle.displayHeight = 1f
            it.handle.teleportDuration = 0
        }
        val before = shown.value
        if (npc.actor != null && sleeping == null) {
            shown.handle.attachTo(npc.actor)
        } else {
            // Static export/fixture support. Spawned residents always supply the packet carrier.
            shown.handle.detach()
            if (before != null) shown.handle.teleport(location)
        }
        shown.handle.transformation = Transformation(
            Vector3f(0f, if (npc.actor == null || sleeping != null) 0f else CIVS_NPC_TEXT_GAP.toFloat(), 0f),
            Quaternionf(), Vector3f(CIVS_NPC_TEXT_SCALE), Quaternionf())
        if (before != null && before.text != value.text) shown.handle.text(value.text)
        if (before?.snapshot?.sleep != sleeping || before?.snapshot?.worldId != npc.worldId) {
            shown.bedroll?.close()
            shown.bedroll = sleeping?.let {
                bedroll.show(Location(world, it.groundX, it.groundY, it.groundZ), it.yaw, it.scale)
            }
        }
        syncSpeech(shown, npc, location)
        carts.sync(npc)
        shown.value = value
        return false
    }

    private fun syncSpeech(shown: Rendered, npc: CivsNpcHologramSnapshot, location: Location) {
        val speaker = npc.actor
        val key = npc.speech
        if (speaker == null || key == null) {
            shown.speech?.remove()
            shown.speech = null
            return
        }
        val existing = shown.speech
        val bubble = existing ?: displays.spawnText(location, text.render(null, key)).also {
            shown.speech = it
            it.billboard = Display.Billboard.CENTER
            it.alignment = TextDisplay.TextAlignment.CENTER
            it.lineWidth = 175
            it.backgroundColor = Color.fromARGB(215, 45, 34, 23)
            it.isShadowed = true
            it.isSeeThrough = false
            it.viewRange = CITIZEN_CONVERSATION_RANGE / 64f
            it.displayWidth = 4f
            it.displayHeight = 1f
            it.brightness = Display.Brightness(15, 15)
            it.transformation = Transformation(Vector3f(0f, .89f, 0f),
                Quaternionf(), Vector3f(.53f), Quaternionf())
        }
        val before = shown.value?.snapshot
        if (existing == null || before?.actor !== speaker) bubble.attachTo(speaker)
        if (existing != null && before?.speech != key) bubble.text(text.render(null, key))
    }

    override fun close() {
        if (closed) return
        closed = true
        pulseTask?.cancel()
        poseTask?.cancel()
        carts.close()
        decor.close()
        rendered.values.forEach { it.bedroll?.close() }
        desired = emptyMap()
        rendered.clear()
        if (nativeWork == null) work.close()
        terminal = displays.closeAsync()
    }

    fun drained(): CompletableFuture<Void> = terminal?.copy() ?: CompletableFuture.completedFuture(null)

    private fun samePresentation(first: Desired?, second: Desired?): Boolean {
        if (first == null || second == null) return first == second
        val a = first.snapshot
        val b = second.snapshot
        return first.text == second.text && a.actor === b.actor && a.nativeHeight == b.nativeHeight && a.speech == b.speech &&
            a.courierCart == b.courierCart && a.cargo == b.cargo && a.sleep == b.sleep &&
            (a.sleep == null || a.worldId == b.worldId) &&
            (a.actor != null || a.worldId == b.worldId && a.x == b.x && a.y == b.y && a.z == b.z)
    }
}

internal const val CIVS_NPC_TEXT_SCALE = 0.55f
internal const val CIVS_NPC_TEXT_WIDTH = 220
internal val CIVS_NPC_TEXT_BACKGROUND: Color = Color.fromARGB(200, 28, 24, 19)
internal const val CIVS_NPC_TEXT_GAP = .20
// Core packet display viewRange 1f is 64 blocks from its frame, including the carrier's height.
internal const val CIVS_PUBLIC_DISPLAY_RANGE = 64

internal fun civsResidentDisplayVisible(worldId: UUID, feet: CitizenPoint, height: Double, sleep: CivSleepPresentation?,
                                       carrierRange: Double?, viewers: List<CitizenViewer>): Boolean {
    val frame = when {
        sleep != null -> CitizenPoint(sleep.centreX, sleep.topY + CIVS_NPC_TEXT_GAP, sleep.centreZ)
        carrierRange == null -> CitizenPoint(feet.x, feet.y + height + CIVS_NPC_TEXT_GAP, feet.z)
        else -> CitizenPoint(feet.x, feet.y + height, feet.z)
    }
    // Sleeping labels are detached. Mounted labels and cargo also require the same viewer to see the carrier.
    return viewers.any { it.worldId == worldId && it.point.distanceSquared(frame) <= CIVS_PUBLIC_DISPLAY_RANGE * CIVS_PUBLIC_DISPLAY_RANGE &&
        (sleep != null || carrierRange == null || it.point.distanceSquared(feet) <= carrierRange * carrierRange) }
}
internal const val CIVS_NPC_TEXT_OFFSET = 1.8 + CIVS_NPC_TEXT_GAP

internal fun civsNpcHologramText(text: CivsText, npc: CivsNpcHologramSnapshot,
    vitals: Component = text.residentVitals(null, npc.health, npc.maxHealth, npc.hunger)): Component {
    val hasWork = !npc.child && npc.profession !in setOf("", "unassigned", "child")
    val action = if (npc.status.removePrefix("workers.status.") == "waiting-tool") {
        when (npc.profession) {
            "farmer", "forester", "miner" -> text.render("hologram.tool-${npc.profession}")
            else -> text.status(null, npc.status, hasWork = hasWork)
        }
    } else text.status(null, npc.status, npc.statusInputs, hasWork = hasWork)
    val profession = when (val key = if (npc.child) "child" else npc.profession) {
        "" , "unassigned" -> text.render("hologram.resident")
        "courier" -> text.render("hologram.courier")
        else -> text.render("profession.$key")
    }
    return text.render("hologram.npc",
        values = arrayOf(
            "name" to Component.text(npc.name, TextColor.color(0xF3EFE5)),
            "profession" to profession.color(TextColor.color(0xE1C58D)),
            "action" to action.color(TextColor.color(0xCDC7BC)),
            "health" to vitals,
        ))
}
