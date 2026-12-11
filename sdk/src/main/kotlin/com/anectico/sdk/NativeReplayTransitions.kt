@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

internal fun NativeReplayRuntime.localRefusal(): ReplayRefusal? =
    when {
        closed || !options.enabled -> ReplayRefusal.DISABLED
        owner == null -> ReplayRefusal.NO_OWNER
        !consent -> ReplayRefusal.NO_CONSENT
        !foreground -> ReplayRefusal.DISABLED
        captureApiKey == null -> ReplayRefusal.POLICY_UNAVAILABLE
        else -> null
    }

internal fun NativeReplayRuntime.expirePolicy() {
    val now = clock.wallMs()
    val expired = policy?.let { now < lastWall || it.remaining(clock) <= 0 } ?: false
    if (expired) {
        generations.policy++
        invalidate()
        policy = null
        policyRefusal = ReplayRefusal.POLICY_EXPIRED
    }
    lastWall = now
}

internal fun NativeReplayRuntime.settleSession(
    currentSession: String,
    effective: NativeReplayPolicy,
) {
    if (sharedSession != currentSession) {
        generations.session++
        invalidate()
        sharedSession = currentSession
    }
    val first = spool.first()
    if (first != null && clock.monotonicMs() - first.admittedAt >= effective.limits.spoolAgeMs) {
        loss("spool_limit", 0, 0, false)
        generations.session++
        invalidate(clearLoss = false)
    }
    if (viewExtractor.handlesExhausted || recording?.reachedLimit(clock.monotonicMs()) == true) {
        generations.session++
        invalidate()
    }
}

private fun ReplayRecording.reachedLimit(now: Long): Boolean =
    now - monotonicOrigin >= 600_000 ||
        stream.ordinal >= 10_000 ||
        stream.frames >= 1200 ||
        stream.handles.size >= 10_000 ||
        index >= 1000 ||
        decodedBytes >= 32L * 1024 * 1024
