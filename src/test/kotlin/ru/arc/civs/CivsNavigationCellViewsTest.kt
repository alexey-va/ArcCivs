package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.util.concurrent.CancellationException

class CivsNavigationCellViewsTest : FunSpec({
    fun probe(y: Int, x: Int = -16, z: Int = 15) = CitizenSearchNode(x, y.toDouble(), z).let {
        CitizenSearchProbe(it, it.point())
    }
    fun points(probe: CitizenSearchProbe) = buildList {
        val node = probe.node
        for (x in node.x - 1..node.x + 1) for (z in node.z - 1..node.z + 1)
            for (y in node.y.toInt() - 3..node.y.toInt() + 3) add(CivPosition(x, y, z))
    }
    val policy = CitizenSnapshotPolicy({ _, _ -> error("Unexpected policy read") }, { _, _ -> true })
    fun capture(terrain: CitizenSnapshotTerrain, probes: List<CitizenSearchProbe>, limit: Int = 32768) =
        CitizenSnapshotCapture(probes, terrain, policy, -64, 320, limit, probes.size, false)
    fun offline(probes: List<CitizenSearchProbe>): CitizenSnapshotTerrain = CitizenSnapshotTerrain().apply {
        unavailable(probes.flatMap(::points).mapTo(hashSetOf()) { CitizenSnapshotKey(it.x shr 4, it.z shr 4) })
    }

    test("overlapping and distant heights publish only their own rows and freeze each price revision") {
        val probes = listOf(64, 65, 60, 68, 59, 69, -48, 299).map { probe(it) }
        val terrain = offline(probes)
        val center = CivPosition(-16, 64, 15)
        val low = center.copy(y = 56)
        val high = center.copy(y = 72)
        val early = mapOf(center to 2.25, low to 3.5, high to Double.POSITIVE_INFINITY)
        val first = capture(terrain, probes)
        val captures = checkNotNull(first.advance(CitizenSnapshotInput(costs = early)).captures)
        val before = captures.map { it.blocks.toMap() }
        val changed = mapOf(center to 1.0, low to Double.POSITIVE_INFINITY, high to 4.25)
        val later = checkNotNull(first.following(probes).advance(CitizenSnapshotInput(costs = changed)).captures)
        for ((i, probe) in probes.withIndex()) {
            val expected = points(probe)
            val old = captures[i].blocks
            val new = later[i].blocks
            old shouldBe before[i]
            old.keys.toList() shouldBe expected
            new.keys.toList() shouldBe expected
            for (p in expected) {
                old.getValue(p).cost shouldBe (early[p] ?: 1.0)
                new[p.x, p.y, p.z]?.cost shouldBe (changed[p] ?: 1.0)
                if (p !in changed) new[p] shouldBeSameInstanceAs old[p]
            }
            for (p in listOf(expected.first().copy(y = expected.first().y - 1), expected.last().copy(y = expected.last().y + 1))) {
                old[p] shouldBe null
                new[p.x, p.y, p.z] shouldBe null
            }
        }
        val newTerrain = offline(probes)
        val replacement = CitizenTerrainBlock.UNAVAILABLE.copy(cost = 1.0, hot = true)
        newTerrain.recordBlock(center, replacement)
        val fresh = capture(newTerrain, probes.take(1)).advance(CitizenSnapshotInput())
        checkNotNull(fresh.captures).single().blocks[center] shouldBeSameInstanceAs replacement
        captures.first().blocks.getValue(center).hot shouldBe false
    }

    test("a two-storey route with only one distant column keeps prices and order across adjacent views") {
        val probes = listOf(probe(64), probe(64, x = -15), probe(65), probe(72), probe(64))
        val terrain = offline(probes)
        val corner = CivPosition(-17, 64, 14)
        terrain.recordBlock(corner.copy(y = -32), CitizenTerrainBlock.UNAVAILABLE)
        val shared = corner.copy(x = -16)
        val cursor = capture(terrain, probes)
        val before = checkNotNull(cursor.advance(CitizenSnapshotInput(costs = mapOf(shared to 2.0))).captures)
        val later = checkNotNull(cursor.following(probes).advance(
            CitizenSnapshotInput(costs = mapOf(shared to Double.POSITIVE_INFINITY))).captures)
        for ((i, probe) in probes.withIndex()) {
            val expected = points(probe)
            before[i].blocks.keys.toList() shouldBe expected
            later[i].blocks.keys.toList() shouldBe expected
            before[i].blocks[shared]?.cost shouldBe if (shared in expected) 2.0 else null
            later[i].blocks[shared]?.cost shouldBe if (shared in expected) Double.POSITIVE_INFINITY else null
        }
        checkNotNull(before.first().blocks[corner]) shouldBeSameInstanceAs checkNotNull(later.last().blocks[corner])
    }

    test("a hole in a partially captured column consumes the exact remaining budget before handoff") {
        val first = probe(-12)
        val second = probe(48)
        val terrain = offline(listOf(first, second))
        val hole = CivPosition(-17, -12, 14)
        val block = CitizenTerrainBlock.UNAVAILABLE.copy(cost = 1.0)
        points(first).filterNot { it == hole }.forEach { terrain.recordBlock(it, block) }
        val cursor = capture(terrain, listOf(first, second), 66)
        shouldThrow<CitizenNavigationCaptureLimit> { cursor.advance(CitizenSnapshotInput()) }
        terrain.blocks.size shouldBe 66
        terrain.blocks.keys shouldBe (points(first) + points(second).take(3)).toSet()
        val cancelled = cursor.following(listOf(second))
        cursor.cancel()
        shouldThrow<CancellationException> { cancelled.advance(CitizenSnapshotInput()) }
        terrain.blocks.size shouldBe 66
        val retry = capture(terrain, listOf(second), 126).advance(CitizenSnapshotInput())
        checkNotNull(retry.captures).single().blocks.keys.toList() shouldBe points(second)
        retry.capturedBlocks shouldBe 126
    }
})
