package com.cancode.gameloader

import android.os.Handler
import android.os.Looper
import java.util.PriorityQueue
import java.util.concurrent.Executors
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
            val remaining = synchronized(queue) { queue.size }
            val status = when {
                remaining == 0 -> "IDLE"
                elapsedMs >= frameBudgetMs -> "THROTTLED"
                else -> "RUNNING"
            }
            val errSnapshot = lastError
            mainHandler.post { onStats(remaining, elapsedMs, status, errSnapshot) }

            if (remaining > 0 && !closed.get() && running.get()) {
                val reschedule: Runnable = object : Runnable {
                    override fun run() {
                        val hasWork = synchronized(queue) { queue.isNotEmpty() }
                        if (!closed.get() && running.get() && hasWork) {
                            worker.execute(tickRunnable)
                        }
                    }
                }
                mainHandler.postDelayed(reschedule, 16L)
            } else {
                running.set(false)
            }
        }
    }

    fun submit(label: String, priority: Priority = Priority.NORMAL, action: () -> Unit) {
        if (closed.get()) return
        synchronized(queue) {
            queue.add(Task(seq.incrementAndGet(), label, priority, action))
        }
        if (running.compareAndSet(false, true)) {
            worker.execute(tickRunnable)
        }
    }

    fun clearAll() {
        synchronized(queue) { queue.clear() }
        running.set(false)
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
