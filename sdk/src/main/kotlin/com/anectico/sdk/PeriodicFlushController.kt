package com.anectico.sdk

import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal fun interface RecurringTask {
    fun cancel()
}

internal interface RecurringTaskScheduler {
    fun scheduleWithFixedDelay(
        intervalMs: Long,
        task: () -> Unit,
    ): RecurringTask
}

internal class ExecutorRecurringTaskScheduler(
    private val executor: ScheduledExecutorService,
) : RecurringTaskScheduler {
    override fun scheduleWithFixedDelay(
        intervalMs: Long,
        task: () -> Unit,
    ): RecurringTask {
        val future =
            executor.scheduleWithFixedDelay(
                task,
                intervalMs,
                intervalMs,
                TimeUnit.MILLISECONDS,
            )
        return RecurringTask { future.cancel(false) }
    }
}

internal class PeriodicFlushController(
    private val intervalMs: Long,
    private val scheduler: RecurringTaskScheduler?,
    initiallyForeground: Boolean = true,
    private val flush: () -> Unit,
) {
    private val lock = Any()
    private var task: RecurringTask? = null
    private var started = false
    private var foreground = initiallyForeground
    private var shutdown = false
    private var generation = 0L
    private var analyticsPending = true
    private var logsPending = false

    fun analyticsQueueChanged(pending: Boolean) {
        synchronized(lock) {
            analyticsPending = pending
            updatePendingLocked()
        }
    }

    fun logsQueueChanged(pending: Boolean) {
        synchronized(lock) {
            logsPending = pending
            updatePendingLocked()
        }
    }

    private fun updatePendingLocked() {
        if (analyticsPending || logsPending) scheduleLocked() else cancelLocked()
    }

    private fun cancelLocked() {
        generation += 1
        task?.cancel()
        task = null
    }

    fun start() {
        synchronized(lock) {
            if (shutdown || started) return
            started = true
            scheduleLocked()
        }
    }

    fun enteredForeground() {
        synchronized(lock) {
            if (shutdown) return
            foreground = true
            scheduleLocked()
        }
    }

    fun enteredBackground() {
        synchronized(lock) {
            foreground = false
            cancelLocked()
        }
    }

    fun shutdown() {
        synchronized(lock) {
            if (shutdown) return
            shutdown = true
            foreground = false
            cancelLocked()
        }
    }

    private fun scheduleLocked() {
        if (shutdown) return
        if (!started || !foreground || task != null) return
        if (!analyticsPending && !logsPending) return
        if (intervalMs <= 0) return
        val taskGeneration = generation
        task =
            runCatching {
                scheduler?.scheduleWithFixedDelay(intervalMs) {
                    val canFlush =
                        synchronized(lock) {
                            if (!started || !foreground || shutdown) return@synchronized false
                            if (!analyticsPending && !logsPending) return@synchronized false
                            generation == taskGeneration
                        }
                    if (canFlush) {
                        runCatching(flush).onFailure {
                            AnecticoLog.e("periodic flush failed", it)
                        }
                    }
                }
            }.onFailure {
                AnecticoLog.e("periodic flush scheduling failed", it)
            }.getOrNull()
    }
}
