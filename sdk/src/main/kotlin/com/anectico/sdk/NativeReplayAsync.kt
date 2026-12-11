@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import java.util.concurrent.CompletableFuture

internal fun <T> NativeReplayRuntime.async(
    action: (ReplayGenerations) -> T,
    busy: () -> T,
): CompletableFuture<T> {
    val future = CompletableFuture<T>()
    val bound =
        synchronized(fence) {
            if (closed) {
                future.cancel(false)
                return future
            }
            if (futures.size >= 2) {
                future.complete(busy())
                return future
            }
            futures.add(future)
            generations.copy()
        }
    runCatching {
        worker.execute {
            try {
                val stale = synchronized(fence) { generations != bound }
                if (stale) future.cancel(false)
                if (!future.isDone) runCatching { action(bound) }.fold(future::complete, future::completeExceptionally)
            } finally {
                synchronized(fence) { futures.remove(future) }
            }
        }
    }.onFailure {
        synchronized(fence) { futures.remove(future) }
        future.completeExceptionally(it)
    }
    return future
}

internal class ReplayPendingSource(
    var bytes: ByteArray?,
    val future: CompletableFuture<ReplaySubmission>,
) {
    var nodeKeys: Map<String, String> = emptyMap()

    fun finish(result: ReplaySubmission) {
        nodeKeys = emptyMap()
        bytes?.fill(0)
        bytes = null
        future.complete(result)
    }
}

internal fun NativeReplayRuntime.submitReplayStructureAsync(
    token: String,
    sequence: Long,
    events: ByteArray,
    nodeKeys: Map<String, String> = emptyMap(),
): CompletableFuture<ReplaySubmission> {
    val future = CompletableFuture<ReplaySubmission>()
    synchronized(fence) {
        val invalidBounds = events.size !in 1..65536 || nodeKeys.size > 256
        if (closed || pendingSource != null || invalidBounds) {
            future.complete(ReplaySubmission.Refused(ReplayRefusal.LIMIT))
            return future
        }
        if (nodeKeys.any { (id, key) -> id.length != 17 || key.length > 64 || !REPLAY_STATIC_TOKEN.matches(key) }) {
            future.complete(ReplaySubmission.Refused(ReplayRefusal.LIMIT))
            return future
        }
        val pending = ReplayPendingSource(events.copyOf(), future)
        pending.nodeKeys = nodeKeys.toMap()
        pendingSource = pending
        runCatching {
            worker.execute {
                val outcome =
                    synchronized(fence) {
                        if (pendingSource !== pending) return@synchronized null
                        pendingSource = null
                        val bytes = pending.bytes ?: return@synchronized null
                        submitReplayStructure(token, sequence, bytes, pending.nodeKeys, coalesce = true)
                    }
                if (outcome != null) pending.finish(outcome)
            }
        }.onFailure {
            pendingSource = null
            pending.finish(ReplaySubmission.Cancelled)
        }
    }
    return future
}
