package ru.arc.civs

import com.google.gson.JsonParser
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class CivsDebugTest : FunSpec({
    test("malformed filters extra arguments and unknown systems return structured errors without reading state") {
        val city = UUID.randomUUID().toString()
        val worker = UUID.randomUUID().toString()
        val cases = listOf(
            listOf("citizens", "not-a-city") to "invalid-city-id",
            listOf("citizens", city, "not-a-worker") to "invalid-worker-id",
            listOf("all", "not-a-city", worker) to "invalid-city-id",
            listOf("all", city, "not-a-worker") to "invalid-worker-id",
            listOf("overview", city, worker, "extra") to "too-many-arguments",
            listOf("unknown") to "unknown-system",
            listOf("") to "unknown-system",
            listOf("roads") to "roads-requires-city",
            listOf("stalls", city, worker) to "stalls-accepts-city-only",
            listOf("counts", city) to "counts-accepts-no-filters",
            listOf("terrain") to "terrain-requires-city-and-worker",
        )
        var requests = 0
        for ((args, reason) in cases) {
            val lines = CivsDebug.lines(args) { _, _, _ -> requests++; emptyMap() }
            lines.single().startsWith("ARCCIVS_DEBUG ") shouldBe true
            val payload = JsonParser.parseString(lines.single().removePrefix("ARCCIVS_DEBUG ")).asJsonObject
            payload["schema"].asInt shouldBe 1
            payload["error"].asString shouldBe reason
            payload["usage"].asString shouldBe "civs debug [all|system] [city UUID] [worker UUID]"
            payload.getAsJsonArray("systems").map { it.asString } shouldBe CivsDebug.systems
            payload.has("state") shouldBe false
            requests shouldBe 0
        }
    }

    test("stall summaries need no worker and a city is enough to see the owners of its roads") {
        val city = UUID.randomUUID()
        val requests = mutableListOf<Triple<String, UUID?, UUID?>>()
        for (args in listOf(listOf("stalls"), listOf("stalls", city.toString()), listOf("roads", city.toString()))) {
            CivsDebug.lines(args) { system, cityId, worker ->
                requests += Triple(system, cityId, worker)
                emptyMap()
            }.size shouldBe 1
        }
        requests shouldBe listOf(Triple("stalls", null, null), Triple("stalls", city, null), Triple("roads", city, null))
    }

    test("unexpected placement failures retain the plugin frame without exception text and recover by target") {
        val city = UUID.randomUUID()
        val trace = CivsDevelopmentTrace()
        val error = IllegalStateException("private $city").apply {
            stackTrace = arrayOf(StackTraceElement("java.util.Objects", "check", "Objects.java", 10),
                StackTraceElement("ru.arc.civs.CivsCityPlans", "prepare", "CivsCityPlans.kt", 153))
        }
        for (at in listOf(10L, 15L)) trace.failed(city, BuildingType.FARM, 1, "plan", "placement-failed",
            java.util.concurrent.CompletionException(error), at)
        val report = requireNotNull(trace.snapshot(city, 20L))
        report["attempts"] shouldBe 2
        report["exception"] shouldBe "IllegalStateException"
        report["source"] shouldBe "CivsCityPlans.kt:153"
        report["age_ms"] shouldBe 5L
        report["first_ms"] shouldBe 10L
        report.toString().contains("private") shouldBe false
        report.toString().contains(city.toString()) shouldBe false
        trace.progress(city, BuildingType.HOUSE, 1, 21L)
        trace.snapshot(city, 20L) shouldBe report
        trace.progress(city, BuildingType.FARM, 1, 30L)
        trace.snapshot(city, 31L)?.get("recovered_ms") shouldBe 30L
        trace.failed(city, BuildingType.FARM, 1, "site-admission", "city-busy", null, 41L)
        trace.snapshot(city, 43L)?.get("attempts") shouldBe 1
        trace.snapshot(city, 43L)?.get("source") shouldBe null
        trace.retain(emptySet())
        trace.snapshot(city, 45L) shouldBe null
    }

    test("road owner diagnostics honor exact filters and are excluded from broad snapshots") {
        val city = UUID.randomUUID()
        val worker = UUID.randomUUID()
        val requests = mutableListOf<Triple<String, UUID?, UUID?>>()
        val lines = CivsDebug.lines(listOf("roads", city.toString(), worker.toString())) { system, selectedCity, selectedWorker ->
            requests += Triple(system, selectedCity, selectedWorker)
            mapOf("owner" to "road-maintenance", "selected" to 1)
        }
        requests shouldBe listOf(Triple("roads", city, worker))
        val payload = JsonParser.parseString(lines.single().removePrefix("ARCCIVS_DEBUG ")).asJsonObject
        payload["city"].asString shouldBe city.toString()
        payload["worker"].asString shouldBe worker.toString()
        payload.getAsJsonObject("state")["owner"].asString shouldBe "road-maintenance"
        requests.clear()
        CivsDebug.lines(listOf("all", city.toString(), worker.toString())) { system, selectedCity, selectedWorker ->
            requests += Triple(system, selectedCity, selectedWorker)
            emptyMap()
        }
        requests.map { it.first } shouldBe CivsDebug.systems
        requests.any { it.first in CivsDebug.explicitSystems } shouldBe false
    }
})
