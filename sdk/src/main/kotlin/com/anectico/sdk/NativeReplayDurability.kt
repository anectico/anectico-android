@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import java.util.concurrent.TimeUnit

internal fun NativeReplayRuntime.armOpenReplayChunk() {
    val deadline = spool.deadline
    if (deadline == openDeadline) return
    openTimer?.cancel(false)
    openTimer = null
    openDeadline = deadline
    if (!automaticWork || deadline == null || closed) return
    val stamp = generations.copy()
    openTimer =
        durability.schedule({
            synchronized(fence) {
                if (closed || generations != stamp) return@synchronized
                gate()
                if (generations == stamp) sealReplayChunkIfDue()
                openTimer = null
                openDeadline = null
                if (!closed && generations == stamp) armOpenReplayChunk()
            }
        }, (deadline - clock.monotonicMs()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
}

internal fun NativeReplayRuntime.sealReplayChunkIfDue(): Boolean {
    val success = spool.sealIfDue(clock.monotonicMs())
    recording?.index = spool.nextIndex
    if (!success) {
        loss("spool_limit", 0, 0, false)
        invalidate(clearLoss = false)
    }
    return success
}

internal fun NativeReplayRuntime.persistReplayBoundary() {
    val authorized = owner != null && consent && policy?.remaining(clock)?.let { it > 0 } == true
    if (authorized) spool.sealOpen()
    recording?.index = spool.nextIndex
}
