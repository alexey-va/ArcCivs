package ru.arc.civs

import org.bukkit.command.ConsoleCommandSender
import java.util.UUID

/** Optional console-only review. All methods run in the command's main-thread scope.
 * The operator supplies a fresh request number. The actual proof stays in this
 * command instance and is passed unchanged to the ordinary admission path. */
internal class CivsStreetReview(private val now: () -> Long = System::currentTimeMillis) {
    data class Page(val city: UUID, val building: UUID, val window: CivPlatformEdgeWindow)
    class Attempt(val console: ConsoleCommandSender, val number: Long, val page: Page, val proof: String?)
    private data class Offer(val request: Attempt, val floors: Int, val covers: Int, val proof: String)

    // At most one outstanding preview. A late capture cannot replace a newer review.
    private var latest: Attempt? = null
    private var offer: Offer? = null
    // The operator uses the UTC millisecond when issuing the request. Older
    // numbers cannot be rebound after a timeout or across a server restart.
    private var lastNumber = now() - 1
    private fun fresh(number: Long) = number > 0 && now() - number in 0L until 180_000L

    fun begin(console: ConsoleCommandSender, number: Long, page: Page, confirm: Pair<Int, Int>?): Attempt {
        require(fresh(number) && page.window.streetPage)
        if (confirm == null) {
            require(number > lastNumber)
            lastNumber = number
            offer = null
            return Attempt(console, number, page, null).also { latest = it }
        }
        val held = requireNotNull(offer)
        require(held.request.console === console && held.request.number == number &&
            held.request.page == page && held.floors == confirm.first && held.covers == confirm.second)
        // Consume before any asynchronous dispatch, including one that fails or times out.
        offer = null
        latest = null
        return Attempt(console, number, page, held.proof)
    }

    /** Project only bounded counts. Never forward a source id, transaction, position or failure details. */
    fun finish(attempt: Attempt, result: Map<String, Any?>): Map<String, Int> {
        val window = attempt.page.window
        val state = result["state"]
        val idle = state == "current" || state == "skipped"
        val preview = attempt.proof == null
        if (preview) {
            require(attempt === latest && fresh(attempt.number))
            latest = null
        }
        require(if (preview) idle || state == "preview" else state == "committed")
        require(result["city"] == attempt.page.city && result["building"] == attempt.page.building &&
            result["window"] == window)
        fun count(field: String) = (result[field] as Int).also { require(it in 0..65536) }
        val size = count("page_size")
        val total = count("eligible_lanes")
        val done = count("already_finished")
        val skipped = count("skipped")
        val edits = count("changed_cells")
        val floors = size - done - skipped
        val covers = edits - floors
        require(size == (total - window.first).coerceIn(0, window.last - window.first + 1))
        require(floors >= 0 && (floors == 0) == idle && covers in when {
            window.curb -> floors..2 * floors
            window.snow == true -> 0..floors
            else -> 0..0
        })
        val counts = linkedMapOf("total" to total, "size" to size, "done" to done, "skipped" to skipped,
            "floors" to floors, "covers" to covers)
        val reasons = result["skipped_by_reason"] as Map<*, *>
        for (key in listOf("wet", "support", "reserved", "obstructed", "incomplete-stairs", "incomplete-entry",
            "other-floor", "curb", "changed-rim", "snow")) {
            val n = reasons[key] ?: continue
            require(n is Int && n in 1..size)
            counts[key] = n
        }
        require(counts.size == 6 + reasons.size && reasons.values.sumOf { it as Int } == skipped)
        if (idle) {
            require((state == "current") == (skipped == 0))
            val status = if (skipped == 0) "current" else "blocked"
            return counts + (status to 1)
        }
        val material = if (window.curb) CivsRoadCurb.STONE else CivsStreetStairs.PATH
        val expected = buildMap {
            put(material, floors)
            if (covers > 0) put("minecraft:air", covers)
        }
        require(result["after_materials"] == expected && result["join_step"] == 0)
        val proof = result["proof"] as String
        require(CivsPlatformEdge.PROOF.matches(proof))
        if (!preview) {
            require(proof == attempt.proof && result["transaction"] is UUID)
            return counts + ("committed" to 1)
        }
        offer = Offer(attempt, floors, covers, proof)
        return counts + ("ready" to 1)
    }
}
