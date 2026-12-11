package ru.arc.civs

import java.util.UUID
import kotlin.random.Random

/** Owner-thread observations only. No persistent history, polling, or new resident work. */
internal class CivsVillageNews(private val now: () -> Int) {
    private enum class Story(val topic: String) {
        BIRTH("birth"), HOME("home"), INN("inn"), WORKSHOP("workshop"), MATERIALS("materials");

        val lines = listOf("workers.village.$topic.first", "workers.village.$topic.reply")
    }

    private data class News(val story: Story, val tick: Int)
    private data class Help(val city: UUID, val player: UUID, val tick: Int, val tool: Boolean)
    private val headlines = LinkedHashMap<UUID, News>()
    private val helpers = LinkedHashMap<UUID, Help>()

    fun publish(before: Settlement?, after: Settlement?) {
        if (before == null) return
        if (after == null || after.pendingDeletion != null || before.worldId != after.worldId) {
            headlines.remove(before.id)
            helpers.values.removeIf { it.city == before.id }
            return
        }
        val order = after.construction
        val was = before.construction
        val next = when {
            after.workers.size > before.workers.size && after.workers.any { worker ->
                worker.childMinutes == 0 && worker.parentIds.orEmpty().size == 2 &&
                    before.workers.none { it.id == worker.id } && before.corpses.orEmpty().none { it.worker.id == worker.id }
            } -> Story.BIRTH
            was != null && was.id != order?.id -> {
                val built = after.building(was.buildingId)
                if (built?.phase != BuildingPhase.ACTIVE || built.level != was.targetLevel ||
                    before.building(built.id)?.let { it.phase == BuildingPhase.ACTIVE && it.level == built.level } == true) return
                when (built.type) {
                    BuildingType.TAVERN -> Story.INN
                    BuildingType.HOUSE -> Story.HOME
                    BuildingType.BLACKSMITH, BuildingType.SAWMILL, BuildingType.STONEMASON,
                    BuildingType.BAKERY, BuildingType.SMELTERY, BuildingType.CRUSHER -> Story.WORKSHOP
                    else -> return
                }
            }
            else -> return
        }
        headlines.remember(after.id, News(next, now()))
    }

    /** Consume a celebration once per settlement. A shortage must still be true as the pair starts. */
    fun conversation(city: Settlement, tick: Int): List<String>? {
        val news = headlines[city.id]
        if (news != null && news.story != Story.MATERIALS) {
            headlines.remove(city.id)
            if (tick - news.tick in 0 until 6_000) return news.story.lines
        }
        if (city.construction?.phase != ConstructionPhase.WAITING_MATERIALS ||
            news != null && tick - news.tick in 0 until 2_400) return null
        headlines.remember(city.id, News(Story.MATERIALS, tick))
        return Story.MATERIALS.lines
    }

    fun helped(city: UUID, worker: UUID, player: UUID, tool: Boolean) {
        helpers.remember(worker, Help(city, player, now(), tool))
    }

    /** Only the player who filled this person's request sees the reply in their resident dialog. */
    fun greeting(city: UUID, worker: UUID, player: UUID): String? {
        val help = helpers[worker] ?: return null
        if (help.city != city || help.player != player) return null
        val age = now() - help.tick
        if (age !in 0 until 24_000) {
            helpers.remove(worker)
            return null
        }
        return when {
            age >= 1_200 -> "workers.village.welcome"
            help.tool -> "workers.village.tool"
            else -> "workers.village.supplies"
        }
    }

    private fun <T> LinkedHashMap<UUID, T>.remember(id: UUID, entry: T) {
        remove(id)
        put(id, entry)
        if (size > 128) remove(keys.first())
    }
}

private val residentRemarks = listOf(
    listOf(1, 2, 7, 10), // eager to help
    listOf(0, 4, 8, 9), // unhurried
    listOf(3, 5, 6, 11), // playful
).map { group -> group.map { "workers.idle-remark.line-$it" } }

internal fun residentIdleRemark(id: UUID, previous: String?, random: Random = Random.Default): String {
    val lines = residentRemarks[Math.floorMod(id.hashCode(), residentRemarks.size)]
    val last = lines.indexOf(previous)
    if (last == -1) return lines.random(random)
    return lines[(last + random.nextInt(1, lines.size)) % lines.size]
}
