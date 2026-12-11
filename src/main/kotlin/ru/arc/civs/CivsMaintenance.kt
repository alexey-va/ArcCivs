package ru.arc.civs

import org.bukkit.Bukkit
import ru.arc.core.BudgetedTaskQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture

/** One outstanding pass per timer. Core owns ordering and the shared native tick allowance. */
internal class CivsMaintenance(
    private val queue: BudgetedTaskQueue?,
    private val current: () -> Boolean,
    private val failed: (Throwable) -> Unit,
    private vararg val jobs: () -> Unit,
) {
    private var pending: CompletableFuture<Unit>? = null

    fun run() {
        if (pending?.isDone == false) return
        if (queue == null) {
            jobs.forEach { if (current()) it() }
            return
        }
        var index = 0
        pending = queue.submit(current) {
            jobs[index++]()
            index == jobs.size
        }
        pending?.whenComplete { _, failure ->
            if (failure != null && failure !is CancellationException) failed(failure)
        }
        queue.drainAvailable { Bukkit.getCurrentTick().toLong() }
    }

    fun cancel() { pending?.cancel(false) }
}
