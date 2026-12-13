package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor

class CivsStorePositionJsonTest : FunSpec({
    val gson = Gson()
    val direct = Executor(Runnable::run)
    val center = CivPosition(-12_458, 0, 9_635)
    val entrance = center.copy(y = -7, z = center.z - 2)
    val hall = CivBuilding(UUID(2, 1), BuildingType.TOWN_HALL, 1, center, 0, "hall",
        CivBox(entrance.copy(x = center.x - 2), center.copy(x = center.x + 2, z = center.z + 2)),
        entrance, BuildingPhase.ACTIVE, control = center)
    val key = hall.id.toString()
    val route = List(96) { entrance.copy(x = entrance.x - it) }.asReversed()
    fun city(cut: Int): Settlement {
        val original = route.mapIndexed { i, point -> if (i == cut) point.copy(y = point.y + 1) else point }
        val gate = CivBox(route.first(), route.first().copy(y = -3))
        val plan = CivSettlementPlan(1, 0, 48, listOf(CivSettlementPlot(hall, hall.bounds)),
            mapOf(key to original), emptyList(), listOf(gate), listOf(0))
        return Settlement(UUID(1, 1), UUID(1, 2), "Лес & <дом> 🌳", UUID(1, 3), center, 100, "nordic",
            Stock(), listOf(hall), emptyList(), inventory = CivInventory(CivStorageMode.PHYSICAL),
            autonomy = CivAutonomy(layoutHalfWidth = 48, plan = plan),
            roadRouteOverrides = mapOf(key to CivRoadRouteOverride(original, route)))
    }
    fun json(city: Settlement) = gson.toJson(mapOf("schemaVersion" to CivsStore.SCHEMA_VERSION, "city" to city))

    test("adopted routes and corrected grades keep default Gson bytes through save and reload") {
        val root = Files.createTempDirectory("civs-position-")
        try {
            val first = city(11)
            val second = city(67).copy(revision = 1)
            val file = root.resolve("cities/" + first.id + ".json")
            CivsStore(root, direct).use { store ->
                for (value in listOf(first, second)) {
                    store.save(value).join() shouldBe value
                    Files.readAllBytes(file).contentEquals(json(value).toByteArray()) shouldBe true
                }
            }
            CivsStore(root, direct).use { it.load().join() shouldBe listOf(second) }
        } finally { root.toFile().deleteRecursively() }
    }

    test("legacy coordinates use Gson defaults and a changed file with the same revision is revalidated") {
        val root = Files.createTempDirectory("civs-position-legacy-")
        try {
            val first = city(11)
            val changed = city(67)
            val file = root.resolve("cities/" + first.id + ".json")
            val original = gson.toJson(center)
            val legacy = """{"unknown":{"x":1},"z":"9635","x":-12458,"y":null}"""
            val invalid = """{"x":2147483648,"z":9635}"""
            CivsStore(root, direct).use { store ->
                store.save(first).join()
                Files.writeString(file, json(changed).replaceFirst(original, legacy))
                store.load().join() shouldBe listOf(changed)
                val corrupt = json(changed).replaceFirst(original, invalid)
                Files.writeString(file, corrupt)
                shouldThrow<CompletionException> { store.load().join() }
                Files.readString(file) shouldBe corrupt
            }
        } finally { root.toFile().deleteRecursively() }
    }
})
