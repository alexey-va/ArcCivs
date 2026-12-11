package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime

class CivsMaintenanceTest : FunSpec({
    test("a crowded tick coalesces passes, yields to other work and drops pre-reload jobs") {
        MockBukkitTestRuntime.open().use { paper ->
            LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("CivsMaintenance"))).use { tasks ->
                BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0L }).use { queue ->
                    val calls = mutableListOf<Int>()
                    val pass = CivsMaintenance(queue, { true }, { throw it }, { calls += 1 }, { calls += 2 })
                    queue.submit({ true }) { calls += 0; true }
                    repeat(3) { pass.run() }
                    calls shouldBe listOf(0)
                    paper.performTicks(1)
                    pass.run()
                    calls shouldBe listOf(0, 1)
                    pass.cancel()
                    paper.performTicks(2)
                    calls shouldBe listOf(0, 1)
                    pass.run()
                    paper.performTicks(1)
                    calls shouldBe listOf(0, 1, 1, 2)
                }
            }
        }
    }
})
