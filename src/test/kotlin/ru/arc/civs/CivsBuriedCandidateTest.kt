package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.math.floor

class CivsBuriedCandidateTest : FunSpec({
    val cube = CitizenTerrainBox(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)
    val ground = CitizenTerrainBlock(true, false, false, false, false, true, 1.0, listOf(cube))
    val air = ground.copy(boxes = emptyList())
    val x = -12_345
    val z = 9_013
    val from = CitizenPoint(x + .5, 64.0, z + .5)
    fun cells(node: CitizenSearchNode, terrain: (Int, Int, Int) -> CitizenTerrainBlock) = buildMap {
        val base = floor(node.y).toInt()
        for (i in node.x - 1..node.x + 1) for (j in node.z - 1..node.z + 1) for (y in base - 3..base + 3)
            put(CivPosition(i, y, j), terrain(i, y, j))
    }

    test("buried steps retain directed obstacle evidence without expanding below a continuous street") {
        for (incoming in listOf(false, true)) for (initial in listOf(false, true)) {
            val node = CitizenSearchNode(x, 64.0, z, initial = initial)
            val probe = CitizenSearchProbe(node, from, incoming = incoming, specialTraversal = true)
            val blocks = cells(node) { _, y, _ -> if (y < 64) ground else air }
            val checked = mutableListOf<CitizenPoint>()
            val edges = citizenSearchCandidates(probe, blocks, -64, 320) { a, b ->
                (if (incoming) b else a) shouldBe from
                checked += if (incoming) a else b
                b.x > a.x
            }
            val expected = buildList {
                if (initial) add(from)
                for (dx in -1..1) for (dz in -1..1) if (dx != 0 || dz != 0)
                    add(from.copy(x = from.x + dx, z = from.z + dz))
            }
            checked shouldBe expected.flatMap { listOf(it.copy(y = 63.0), it) }
            edges.map { it.node.point() } shouldBe checked
            edges.map { it.permitted } shouldBe checked.map { if (incoming) it.x < from.x else it.x > from.x }
            edges.filterNot { it.node.buriedIn(blocks) }.map { it.node.point() } shouldBe expected
        }
    }

    test("a buried support cannot hide a legal drop, step, slab, path or ladder") {
        val node = CitizenSearchNode(x, 64.0, z)
        val blocks = cells(node) { i, y, j ->
            when {
                y <= 62 -> ground
                i == x - 1 && j == z -> air
                i == x + 1 && j == z && y == 64 -> ground
                i == x && j == z - 1 && y == 63 -> ground.copy(boxes = listOf(cube.copy(maxY = .5)))
                i == x && j == z + 1 && y == 63 -> ground.copy(boxes = listOf(cube.copy(maxY = .9375)))
                i == x + 1 && j == z + 1 && y == 64 -> air.copy(climbable = true)
                y == 63 -> ground
                else -> air
            }
        }
        val candidates = citizenSearchCandidates(CitizenSearchProbe(node, from), blocks, -64, 320)
        fun heights(dx: Int, dz: Int) = candidates.filter { it.node.x == x + dx && it.node.z == z + dz &&
            !it.node.buriedIn(blocks) }.map { it.node.y }
        heights(-1, 0) shouldBe listOf(63.0)
        heights(1, 0) shouldBe listOf(65.0)
        heights(0, -1) shouldBe listOf(63.0, 63.5)
        heights(0, 1) shouldBe listOf(63.0, 63.9375)
        candidates.any { it.action == CitizenRouteAction.LADDER_ENTER && it.node.climbing } shouldBe true
    }

    test("a sealed start or dead end still exposes a silently removed wall to bounded refresh") {
        for (wall in listOf(1, 4)) {
            val changed = setOf(CivPosition(x + wall, 64, z), CivPosition(x + wall, 65, z))
            val dest = from.copy(x = from.x + 7)
            fun run(refreshed: Set<CivPosition>): CitizenSearchResult {
                val search = CitizenNavigationSearch(from, dest, -64, 320, emptyList(),
                    CivsNavigationSettings(closeRouteDistance = 1.0))
                var result = search.advance(emptyList())
                var calls = 0
                while (result.probes.isNotEmpty()) {
                    check(++calls < 24)
                    result = search.advance(result.probes.map { probe ->
                        val blocks = cells(probe.node) { i, y, j ->
                            if (y < 64 || (j != z || i !in x..x + 7 || i == x + wall) &&
                                CivPosition(i, y, j) !in refreshed) ground else air
                        }
                        CitizenSearchCapture(probe, blocks, citizenSearchCandidates(probe, blocks, -64, 320))
                    })
                }
                return result
            }
            val closed = run(emptySet())
            (closed.failure ?: closed.continuationReason) shouldBe "no-path"
            (closed.blockedPositions.size <= 64) shouldBe true
            val refreshed = closed.blockedPositions.intersect(changed)
            refreshed shouldBe changed
            val opened = run(refreshed)
            opened.failure shouldBe null
            opened.continuation shouldBe false
            opened.path?.last()?.point shouldBe dest
        }
    }
})
