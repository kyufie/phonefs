package com.kyufie.phonefs.vfs

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal object VfsWatchStreamer {
    fun stream(
        once: Boolean,
        idleTimeoutMillis: Long?,
        durationMillis: Long?,
        deduplicate: Boolean = false,
        onValue: (String) -> Unit,
        registerCancel: (() -> Unit) -> Unit,
        subscribe: (emit: (String) -> Unit) -> () -> Unit
    ): WatchStopReason {
        val lock = ReentrantLock()
        val signal = lock.newCondition()
        val queue = ArrayDeque<String>()
        val cleanedUp = AtomicBoolean(false)
        var unsubscribe: (() -> Unit)? = null
        var cancelled = false
        var stopped = false
        var lastQueued: String? = null

        val startNanos = System.nanoTime()
        val idleNanos = idleTimeoutMillis?.let { TimeUnit.MILLISECONDS.toNanos(it) }
        val durationDeadlineNanos = durationMillis?.let { startNanos + TimeUnit.MILLISECONDS.toNanos(it) }
        var idleDeadlineNanos = idleNanos?.let { startNanos + it }

        val cleanup = {
            val unsub = lock.withLock {
                stopped = true
                unsubscribe
            }
            if (cleanedUp.compareAndSet(false, true)) {
                unsub?.invoke()
            }
        }

        registerCancel {
            lock.withLock {
                cancelled = true
                stopped = true
                signal.signalAll()
            }
            cleanup()
        }

        val emit: (String) -> Unit = { value ->
            lock.withLock {
                if (!stopped && (!deduplicate || value != lastQueued)) {
                    lastQueued = value
                    queue.addLast(value)
                    if (idleNanos != null) {
                        idleDeadlineNanos = System.nanoTime() + idleNanos
                    }
                    if (once) {
                        stopped = true
                    }
                    signal.signalAll()
                }
            }
        }

        val subCleanup = subscribe(emit)
        val alreadyCleaned = lock.withLock {
            unsubscribe = subCleanup
            cleanedUp.get()
        }
        if (alreadyCleaned) {
            subCleanup.invoke()
        }

        var deliveredCount = 0
        try {
            while (true) {
                val batch = mutableListOf<String>()
                var isCancelled: Boolean
                lock.withLock {
                    isCancelled = cancelled
                    while (!isCancelled && queue.isNotEmpty()) {
                        batch.add(queue.removeFirst())
                    }
                }
                if (isCancelled) {
                    return WatchStopReason.CANCELLED
                }
                for (value in batch) {
                    onValue(value)
                    deliveredCount++
                }
                if (once && deliveredCount > 0) {
                    return WatchStopReason.COMPLETED
                }

                val waitResult = lock.withLock {
                    if (cancelled) {
                        return@withLock WatchStopReason.CANCELLED
                    }
                    if (queue.isNotEmpty()) {
                        return@withLock null
                    }
                    val now = System.nanoTime()
                    val idleDeadline = idleDeadlineNanos

                    val earliest = when {
                        durationDeadlineNanos != null && idleDeadline != null -> minOf(
                            durationDeadlineNanos, idleDeadline)
                        durationDeadlineNanos != null -> durationDeadlineNanos
                        else -> idleDeadline
                    }

                    if (earliest != null && now >= earliest) {
                        return@withLock if (idleDeadline != null && (durationDeadlineNanos == null || idleDeadline <= durationDeadlineNanos)) {
                            WatchStopReason.IDLE_TIMEOUT
                        } else {
                            WatchStopReason.DURATION_ELAPSED
                        }
                    }

                    if (earliest == null) {
                        signal.await()
                    } else {
                        signal.awaitNanos(earliest - now)
                    }
                    null
                }
                if (waitResult != null) {
                    return waitResult
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return WatchStopReason.CANCELLED
        } finally {
            cleanup()
        }
    }
}
