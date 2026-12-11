@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

internal fun NativeReplayRuntime.observeReplayPolicyReady(observer: ((Boolean) -> Unit)?) =
    synchronized(fence) {
        policyReadyObserver = observer
        reportedPolicyReady = null
        publishPolicyReadiness()
    }

internal fun NativeReplayRuntime.publishPolicyReadiness() {
    val observer = policyReadyObserver ?: return
    val ready = localRefusal() == null && policy?.let { options.adapterId in it.adapters } == true
    if (reportedPolicyReady != ready) {
        reportedPolicyReady = ready
        runCatching { worker.execute { observer(ready) } }
    }
}

internal fun NativeReplayRuntime.nextReplayAdmissionAt(): Long =
    synchronized(fence) {
        val now = clock.monotonicMs()
        val limits = policy?.limits ?: options.limits
        val interval = (1000L + limits.framesPerSecond - 1) / limits.framesPerSecond

        fun deadline(
            times: List<Long>,
            limit: Int,
            evenly: Boolean,
        ): Long {
            val recent = times.filter { it > now - 1000 && it <= now }
            var value = now
            if (evenly && recent.isNotEmpty()) value = maxOf(value, recent.last() + interval)
            if (recent.size >= limit) value = maxOf(value, recent[recent.size - limit] + 1000)
            return value
        }
        maxOf(
            now,
            deadline(sourceFrameAttempts, limits.framesPerSecond, true),
            deadline(recording?.frameAdmissions ?: emptyList(), limits.framesPerSecond, true),
            deadline(recording?.admissionTimes ?: emptyList(), limits.eventsPerSecond, false),
        )
    }

internal fun NativeReplayRuntime.replayUnchanged(
    contextToken: String,
    fingerprint: String,
): String =
    synchronized(fence) {
        if (token?.isCurrent(contextToken, generations, clock.monotonicMs()) !=
            true
        ) {
            return@synchronized "stale_context"
        }
        gate()?.let { return@synchronized it.name.lowercase(java.util.Locale.ROOT) }
        if (!fingerprint.matches(Regex("[0-9a-f]{16}"))) return@synchronized "invalid_structure"
        val value = java.lang.Long.parseUnsignedLong(fingerprint, 16)
        val current = recording
        if (current == null || pendingLoss.isNotEmpty()) return@synchronized "resend"
        if (current.stream.frame == null || current.fingerprint != value) return@synchronized "resend"
        if (token?.isCurrent(contextToken, generations, clock.monotonicMs()) !=
            true
        ) {
            return@synchronized "stale_context"
        }
        val offered = token?.frameOffer
        if (offered != null &&
            sourceFrameAttempts.lastOrNull() == offered
        ) {
            sourceFrameAttempts.removeAt(sourceFrameAttempts.lastIndex)
        }
        token?.frameOffer = null
        "unchanged"
    }

internal fun NativeReplayRuntime.observeReplayInvalidation(observer: (() -> Unit)?) =
    synchronized(fence) {
        sourceInvalidationObserver = observer
    }

internal fun NativeReplayRuntime.publishReplayInvalidation() {
    val observer = sourceInvalidationObserver ?: return
    runCatching { worker.execute(observer) }
}
