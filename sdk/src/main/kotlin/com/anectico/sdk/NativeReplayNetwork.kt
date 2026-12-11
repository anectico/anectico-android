@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

internal fun NativeReplayRuntime.tick() {
    val fetch =
        synchronized(fence) {
            gate()
            publishPolicyReadiness()
            sealReplayChunkIfDue()
            canFetchPolicy() && clock.monotonicMs() >= nextPolicyRead
        }
    if (fetch) fetchPolicy()
    val due =
        synchronized(fence) {
            val first = spool.first()
            first != null && clock.monotonicMs() - first.admittedAt >= 1750
        }
    if (due) flushReplayNow()
}

internal fun NativeReplayRuntime.fetchPolicy(expected: ReplayGenerations? = null): Boolean {
    val work =
        synchronized(fence) {
            if (!matchesGeneration(expected) || !canFetchPolicy()) return false
            nextPolicyRead = clock.monotonicMs() + 4750
            val cancellation = ApplicationCancellation()
            active = cancellation
            Triple(
                ReplayRequest(captureEndpoint, requireNotNull(captureApiKey), "/api/v1/capture/config"),
                cancellation,
                generations.copy(),
            )
        }
    val response = runCatching { transport.execute(work.first, work.second) }.getOrDefault(ApplicationResponse(null))
    return synchronized(fence) {
        if (closed || generations != work.third || work.second.cancelled.get()) return@synchronized false
        active = null
        installPolicy(if (response.status == 200 && response.complete) response.body else byteArrayOf())
    }
}

internal fun NativeReplayRuntime.flushReplayNow(expected: ReplayGenerations? = null): ReplayUploadOutcome {
    val dispatch =
        synchronized(fence) {
            val unavailable = uploadRefusal(expected)
            if (unavailable != null) return unavailable
            if (!spool.sealOpen()) {
                invalidate()
                return ReplayUploadOutcome(ReplayUploadStatus.REFUSED, "spool_unavailable")
            }
            recording?.index = spool.nextIndex
            armOpenReplayChunk()
            val item = spool.first() ?: return ReplayUploadOutcome(ReplayUploadStatus.ACCEPTED, "empty")
            if (active != null || clock.monotonicMs() < retryAt) {
                return ReplayUploadOutcome(
                    ReplayUploadStatus.RETRY,
                    "backoff",
                    retryAfterMs =
                        retryAt - clock.monotonicMs(),
                )
            }
            val body =
                runCatching { item.body() }.getOrElse {
                    loss("spool_limit", 0, 0, false)
                    invalidate(clearLoss = false)
                    return ReplayUploadOutcome(ReplayUploadStatus.REFUSED, "spool_unavailable")
                }
            val cancellation = ApplicationCancellation()
            active = cancellation
            ReplayDispatch(
                item,
                ReplayRequest(
                    replayOrigin(options.endpoint),
                    options.replayApiKey,
                    "/api/v1/replay/chunks?project_id=${options.projectId}",
                    body,
                    remainingLifetimeMs = requireNotNull(policy).remaining(clock),
                ),
                cancellation,
                generations.copy(),
            )
        }
    val response =
        runCatching {
            replayTrace(
                "anectico.replay.upload",
            ) { transport.execute(dispatch.request, dispatch.cancellation) }
        }.getOrDefault(ApplicationResponse(null, complete = false))
    val outcome =
        synchronized(fence) {
            gate()
            if (generations != dispatch.generations ||
                dispatch.cancellation.cancelled.get() ||
                spool.first() !== dispatch.item
            ) {
                return@synchronized ReplayUploadOutcome(ReplayUploadStatus.CANCELLED, "cancelled")
            }
            active = null
            val result = settle(dispatch.item, response)
            lastUpload = result
            result
        }
    announceDeliveryNotice()
    return outcome
}

private fun NativeReplayRuntime.announceDeliveryNotice() {
    val notice = synchronized(fence) { deliveryNotice.also { deliveryNotice = null } } ?: return
    val handler = deliveryErrors ?: return
    runCatching { handler(notice) }.onFailure { AnecticoLog.w("onDeliveryError handler threw; ignoring", it) }
}

private fun NativeReplayRuntime.unanswered() {
    if (transportFailures > UNREACHABLE_REPLAY_FAILURES) return
    transportFailures += 1
    if (transportFailures != UNREACHABLE_REPLAY_FAILURES) return
    AnecticoLog.w(
        "replay upload endpoint unreachable after $transportFailures consecutive attempts with no HTTP response; " +
            "chunks stay spooled and keep retrying",
    )
    deliveryNotice = DeliveryError(0, 0, DeliveryErrorReason.UNREACHABLE)
}

private const val UNREACHABLE_REPLAY_FAILURES = 5

internal fun NativeReplayRuntime.settle(
    item: ReplaySpoolItem,
    response: ApplicationResponse,
): ReplayUploadOutcome {
    if (response.status == null) {
        unanswered()
    } else {
        transportFailures = 0
    }
    if (response.status == 200 && response.complete && item.receipt.matches(response.body)) {
        if (!spool.remove(item)) {
            invalidate()
            return ReplayUploadOutcome(ReplayUploadStatus.REFUSED, "spool_unavailable")
        }
        retryAttempt = 0
        retryAt = 0
        return ReplayUploadOutcome(ReplayUploadStatus.ACCEPTED, "accepted_or_discarded", 200)
    }
    val status = response.status
    if (status != null && permanentReplayRefusal(status)) {
        val reason = DeliveryErrorReason.forStatus(status)
        AnecticoLog.w(
            "replay chunk refused with HTTP $status ($reason); " +
                "the recording stopped and its unsent chunks were discarded",
        )
        deliveryNotice = DeliveryError(status, 1, reason)
        loss("dropped_frames", 0, 0, false)
        invalidate(clearLoss = false)
        return ReplayUploadOutcome(ReplayUploadStatus.REFUSED, "upload_refused", status)
    }
    retryAttempt = (retryAttempt + 1).coerceAtMost(6)
    val delay =
        RetryBackoff.withJitter(
            maxOf(response.retryAfterMs?.coerceIn(0, 60_000) ?: 0, minOf(30_000L, 500L shl (retryAttempt - 1))),
            clock::jitter,
        )
    retryAt = clock.monotonicMs() + delay
    return ReplayUploadOutcome(
        ReplayUploadStatus.RETRY,
        if (status ==
            200
        ) {
            "uncertain_receipt"
        } else {
            "transport"
        },
        status,
        delay,
    )
}

internal fun NativeReplayRuntime.canFetchPolicy(): Boolean {
    val activeApplication = !closed && foreground && options.enabled
    val authorized = consent && owner != null && captureApiKey != null
    return activeApplication && authorized && active == null
}

private fun permanentReplayRefusal(status: Int?): Boolean {
    if (status == null) return false
    val redirect = status in 300..399
    val refused = status in 400..499 && status !in setOf(408, 429)
    return redirect || refused
}

private fun NativeReplayRuntime.matchesGeneration(expected: ReplayGenerations?): Boolean =
    expected == null || generations == expected

private fun NativeReplayRuntime.uploadRefusal(expected: ReplayGenerations?): ReplayUploadOutcome? {
    val refusal = if (matchesGeneration(expected)) gate() else ReplayRefusal.STALE_CONTEXT
    return when {
        !matchesGeneration(expected) -> ReplayUploadOutcome(ReplayUploadStatus.CANCELLED, "stale_generation")
        refusal != null -> ReplayUploadOutcome(ReplayUploadStatus.REFUSED, refusal.name.lowercase())
        else -> null
    }
}
