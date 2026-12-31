package com.cancode.gameloader

import android.os.Handler
import android.os.Looper
import java.util.PriorityQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class TaskScheduler(
    private val frameBudgetMs: Long = 8L,
    private val onStats: (queueSize: Int, lastTickMs: Long, status: String, lastError: String?) -> Unit
) {
    enum class Priority(val level: Int) {
        HIGH(0),
        NORMAL(1),
        LOW(2)
    }

    data class Task(
        val id: Long,
        val label: String,
        val priority: Priority,
        val action: () -> Unit
    ) : Comparable<Task> {
        override fun compareTo(other: Task): Int {
            val p = priority.level.compareTo(other.priority.level)
            return if (p != 0) p else id.compareTo(other.id)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val queue = PriorityQueue<Task>()
    private val seq = AtomicLong(0)
    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    @Volatile private var lastError: String? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val start = System.nanoTime()
            val budgetNs = frameBudgetMs * 1_000_000L
            var executed = 0

            while (running.get() && (System.nanoTime() - start) < budgetNs) {
                val task = synchronized(queue) { queue.poll() } ?: break
                try {
                    task.action()
                } catch (t: Throwable) {
                    lastError = "[${task.label}] ${t.message ?: t.javaClass.simpleName}"
                }
                executed++
            }

            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            // Decide whether to keep running under the queue lock, so a
            // submit() racing this tick either sees running=true with a
            // reschedule already coming, or starts a tick itself. Without
            // this, a task submitted between the size check and
            // running.set(false) could be stranded until the next submit.
            var remaining = 0
            val shouldReschedule = synchronized(queue) {
                remaining = queue.size
                val reschedule = remaining > 0 && !closed.get() && running.get()
                if (!reschedule) running.set(false)
                reschedule
            }
            val status = when {
                remaining == 0 -> "IDLE"
                elapsedMs >= frameBudgetMs -> "THROTTLED"
                else -> "RUNNING"
            }
            val errSnapshot = lastError
            mainHandler.post { onStats(remaining, elapsedMs, status, errSnapshot) }

            if (shouldReschedule) {
                scheduleNextTick()
            }
        }
    }


    private fun scheduleNextTick() {
        mainHandler.postDelayed({
            val shouldRun = synchronized(queue) {
                val run = !closed.get() && running.get() && queue.isNotEmpty()
                if (!run) running.set(false)
                run
            }
            if (shouldRun) executeTick()
        }, 16L)
    }

    private fun executeTick() {
        try {
            worker.execute(tickRunnable)
        } catch (_: RejectedExecutionException) {
            // Worker was shut down concurrently; don't leave running stuck on.
            synchronized(queue) { running.set(false) }
        }
    }

    fun submit(label: String, priority: Priority = Priority.NORMAL, action: () -> Unit) {
        val shouldStart = synchronized(queue) {
            if (closed.get()) {
                false
            } else {
                queue.add(Task(seq.incrementAndGet(), label, priority, action))
                if (running.get()) {
                    false
                } else {
                    running.set(true)
                    true
                }
            }
        }
        if (shouldStart) executeTick()
    }

    fun clearAll() {
        synchronized(queue) {
            queue.clear()
            running.set(false)
        }
        mainHandler.removeCallbacksAndMessages(null)
        lastError = null
        mainHandler.post { onStats(0, 0, "IDLE", null) }
    }

    fun shutdown() {
        closed.set(true)
        clearAll()
        worker.shutdownNow()
    }
}
