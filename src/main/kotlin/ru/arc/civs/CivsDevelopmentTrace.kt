package ru.arc.civs

import java.util.UUID

/** Main-thread history of the latest attempt. Never retain a Throwable, a plan or player data. */
internal class CivsDevelopmentTrace {
    private data class Attempt(
        val target: BuildingType,
        val level: Int,
        val stage: String,
        val reason: String,
        val exception: String?,
        val source: String?,
        val first: Long,
        val last: Long,
        val count: Int,
        val resolved: Long? = null,
    )

    private val last = mutableMapOf<UUID, Attempt>()

    fun failed(city: UUID, target: BuildingType, level: Int, stage: String, reason: String,
               unexpected: Throwable?, at: Long) {
        val cause = CivsDiagnostics.cause(unexpected)
        val frame = cause?.stackTrace?.firstOrNull {
            it.className.startsWith("ru.arc.civs.") && it.fileName?.matches(SOURCE) == true && it.lineNumber > 0
        }
        val site = frame?.let { "${it.fileName}:${it.lineNumber}" }
        val kind = cause?.javaClass?.simpleName?.takeIf { it.matches(TYPE) }
        val previous = last[city]?.takeIf {
            it.resolved == null && it.target == target && it.level == level && it.stage == stage &&
                it.reason == reason && it.source == site && it.exception == kind
        }
        last[city] = Attempt(target, level, stage, reason, kind, site, previous?.first ?: at, at,
            (previous?.count ?: 0) + 1)
    }

    fun progress(city: UUID, target: BuildingType, level: Int, at: Long) {
        val prior = last[city] ?: return
        if (prior.target == target && prior.level == level && prior.resolved == null)
            last[city] = prior.copy(resolved = at)
    }

    fun snapshot(city: UUID, now: Long): Map<String, Any?>? = last[city]?.let { attempt ->
        mapOf("target" to attempt.target, "level" to attempt.level, "stage" to attempt.stage,
            "reason" to civsDebugCode(attempt.reason), "exception" to attempt.exception, "source" to attempt.source,
            "attempts" to attempt.count, "first_ms" to attempt.first, "last_ms" to attempt.last,
            "age_ms" to (now - attempt.last).coerceAtLeast(0), "recovered_ms" to attempt.resolved)
    }

    fun remove(city: UUID) { last.remove(city) }
    fun retain(cities: Set<UUID>) { last.keys.retainAll(cities) }
    fun clear() { last.clear() }

    private companion object {
        val SOURCE = Regex("Civs?[A-Za-z0-9_]{1,80}[.]kt")
        val TYPE = Regex("[A-Za-z_][A-Za-z0-9_]{0,80}")
    }
}

private val diagnosticCode = Regex("[a-z][a-z0-9_-]{0,71}")
internal fun civsDebugCode(reason: String?): String? =
    reason?.let { if (it.matches(diagnosticCode)) it else "other" }
