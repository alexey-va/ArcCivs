package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID
import kotlin.random.Random

class CivsVillageNewsTest : FunSpec({
    fun id(index: Long) = UUID(0, index)
    val pos = CivPosition(0, 64, 0)
    val site = CivBuilding(id(4), BuildingType.TAVERN, 1, pos, 0, "test",
        CivBox(pos, pos), pos, BuildingPhase.CONSTRUCTING)
    val order = CivConstruction(id(5), site.id, 1, 12, 12, ConstructionPhase.PLACING,
        Stock(), plannedBuilding = site)
    val city = Settlement(id(1), id(2), "Village", id(3), pos, 128, "test", Stock(), listOf(site),
        listOf(CivWorker(id(6), "Alex", null)), construction = order)
    val finished = city.copy(buildings = listOf(site.copy(phase = BuildingPhase.ACTIVE)), construction = null)

    test("only a finished project makes the news once and only in its own village") {
        val news = CivsVillageNews { 20 }
        news.publish(null, finished)
        news.publish(city, city.copy(construction = null))
        news.publish(city.copy(construction = order.copy(targetLevel = 2)), finished)
        news.conversation(finished, 20) shouldBe null
        news.publish(city, finished)
        news.conversation(city.copy(id = id(7)), 21) shouldBe null
        news.conversation(finished, 21) shouldBe listOf("workers.village.inn.first", "workers.village.inn.reply")
        news.conversation(finished, 22) shouldBe null
        news.publish(city, finished)
        news.conversation(finished, 6020) shouldBe null
        news.publish(city, finished)
        news.publish(finished, null)
        news.conversation(finished, 25) shouldBe null
    }

    test("a newborn is distinct from a new hire or a revived child") {
        val news = CivsVillageNews { 100 }
        val child = CivWorker(id(8), "Sam", null, childMinutes = 0, parentIds = setOf(id(6), id(9)))
        val family = city.copy(workers = city.workers + child)
        news.publish(city, city.copy(workers = city.workers + child.copy(childMinutes = null)))
        news.publish(city.copy(corpses = listOf(CivCorpse(child, pos, 0, 99, null, null, "test"))), family)
        news.conversation(family, 101) shouldBe null
        news.publish(city, family)
        news.conversation(family, 101)?.first() shouldBe "workers.village.birth.first"
    }

    test("needs are checked at meeting time and do not replace the ordinary deck on every meeting") {
        val news = CivsVillageNews { error("ordinary publications need no clock read") }
        val short = city.copy(construction = order.copy(phase = ConstructionPhase.WAITING_MATERIALS))
        news.publish(city, short)
        news.conversation(city, 1) shouldBe null
        news.conversation(short, 2)?.last() shouldBe "workers.village.materials.reply"
        news.conversation(short, 100) shouldBe null
        news.conversation(finished, 2600) shouldBe null
        news.conversation(short, 2600)?.first() shouldBe "workers.village.materials.first"
    }

    test("recognition is private to the helper and expires even across a tick wrap") {
        var tick = Int.MAX_VALUE - 100
        val news = CivsVillageNews { tick }
        news.helped(city.id, id(6), id(9), false)
        news.greeting(city.id, id(6), id(8)) shouldBe null
        news.greeting(id(10), id(6), id(9)) shouldBe null
        news.greeting(city.id, id(6), id(9)) shouldBe "workers.village.supplies"
        tick += 1_200
        news.greeting(city.id, id(6), id(9)) shouldBe "workers.village.welcome"
        tick += 22_800
        news.greeting(city.id, id(6), id(9)) shouldBe null
    }

    test("each resident keeps a voice without repeating the previous line") {
        fun remarks(id: UUID): Set<String> {
            val random = Random(21)
            var last: String? = null
            return List(48) {
                val key = residentIdleRemark(id, last, random)
                (last == key) shouldBe false
                last = key
                key
            }.toSet()
        }
        val voices = (0L..2L).map { remarks(id(it)) }
        voices.first() shouldBe remarks(id(0))
        voices.map { it.size } shouldBe listOf(4, 4, 4)
        voices.flatten().distinct().size shouldBe 12
    }
})
