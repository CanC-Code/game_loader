package com.cancode.gameloader

import android.os.Handler
import android.os.Looper
import java.util.PriorityQueue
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

    private val handler = Handler(Looper.getMainLooper())
    private val queue = PriorityQueue<Task>()
    private val seq = AtomicLong(0)
    private val running = AtomicBoolean(false)
    private var lastError: String? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val start = System.nanoTime()
            val budgetNs = frameBudgetMs * 1_000_000L
            var executed = 0

            while (queue.isNotEmpty() && (System.nanoTime() - start) < budgetNs) {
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
            onStats(remaining, elapsedMs, status, lastError)

            if (remaining > 0) {
                handler.postDelayed(this, 16L) // Yield to UI/WebView frame
            } else {
                running.set(false)
            }
        }
    }

    fun submit(label: String, priority: Priority = Priority.NORMAL, action: () -> Unit) {
        synchronized(queue) {
            queue.add(Task(seq.incrementAndGet(), label, priority, action))
        }
        if (running.compareAndSet(false, true)) {
            handler.post(tickRunnable)
        }
    }

    fun clearAll() {
        synchronized(queue) { queue.clear() }
        running.set(false)
        handler.removeCallbacks(tickRunnable)
        lastError = null
        onStats(0, 0, "IDLE", null)
    }

    fun shutdown() {
        clearAll()
    }
}
