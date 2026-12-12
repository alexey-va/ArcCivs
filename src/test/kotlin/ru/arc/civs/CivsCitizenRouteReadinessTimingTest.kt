package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CivsCitizenRouteReadinessTimingTest : FunSpec({
    test("a moving field worker can resume after hydration longer than its remaining walking allowance") {
        residentRuntime { h ->
            val farm = h.assignFarm()
            val focus = CivPosition(23, 63, 0)
            h.work = CivWorldWork(h.workerId, 0, farm.id, CivPosition(24, 64, 0),
                listOf(CivPlanBlock(focus, "minecraft:stone", "minecraft:air")),
                durationMillis = 1_500, status = "working-field", focus = focus)
            h.navigationNow = 2_000
            h.owner.pulse(2_000)
            val actor = h.actor()
            val route = requireNotNull(actor.route)
            fun outcome(now: Long) = citizenNavigationOutcome(route.completion, false, route.timing.elapsed(now),
                route.timeoutMillis, route.motion.navigating, route.motion.searching)
            for (tick in 1..256) {
                h.navigate()
                if (!route.motion.searching && route.motion.forwardProgress > 1.0) break
            }
            val progress = route.motion.forwardProgress
            (progress > 1.0) shouldBe true
            h.backgroundHydrating = true
            h.navigate()
            val spent = route.timing.elapsed(requireNotNull(h.navigationNow))
            (spent in 1 until route.timeoutMillis) shouldBe true
            h.navigate(route.timeoutMillis + 1)
            repeat(45) { h.navigate() }
            route.awaitingReadiness shouldBe true
            route.motion.forwardProgress shouldBe progress

            // Resume on the navigation frame before the coarse work pulse observes this route.
            h.backgroundHydrating = false
            h.navigate()
            val resumed = requireNotNull(h.navigationNow)
            val result = outcome(resumed)
            h.owner.pulseFieldWork(resumed)
            withClue("allowance=${route.timeoutMillis} spent=$spent elapsed=${route.timing.elapsed(resumed)}") {
                result shouldBe CitizenNavigationOutcome.PENDING
                actor.route shouldBe route
                route.awaitingReadiness shouldBe false
                route.timedOut(resumed) shouldBe false
                route.timing.elapsed(resumed) shouldBe spent
                (route.motion.forwardProgress > progress) shouldBe true
                h.deliveries shouldBe 0
            }
            val deadline = resumed + route.timeoutMillis - spent
            outcome(deadline) shouldBe CitizenNavigationOutcome.PENDING
            outcome(deadline + 1) shouldBe CitizenNavigationOutcome.TIMED_OUT
            route.timedOut(deadline + 1) shouldBe true
        }
    }

    test("a readiness hold cannot end a pending search or forgive time already walked") {
        val clock = CitizenRouteTiming(1_000, 1_000)
        clock.holdWalking(1_100)
        clock.resumeWalking(2_500)
        clock.preparationElapsed(3_000) shouldBe 2_000L
        clock.elapsed(3_000) shouldBe 0L

        clock.ready(3_000)
        clock.holdWalking(3_400)
        clock.holdWalking(8_000)
        clock.elapsed(9_000) shouldBe 400L
        clock.preparationElapsed(9_000) shouldBe 0L
        clock.prepare(9_000)
        clock.resumeWalking(10_000)
        clock.preparationElapsed(11_000) shouldBe 2_000L
        clock.ready(11_000)
        clock.timedOut(11_600, searching = false) shouldBe false
        clock.timedOut(11_601, searching = false) shouldBe true
        clock.holdWalking(11_601)
        clock.resumeWalking(14_000)
        clock.timedOut(14_000, searching = false) shouldBe true
    }
})
