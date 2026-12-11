@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

internal fun NativeReplayRuntime.admit(
    bytes: ByteArray,
    current: ReplayRecording,
    sequence: Long,
    nodeKeys: Map<String, String> = emptyMap(),
    coalesce: Boolean = false,
): ReplaySubmission =
    try {
        admit(
            NativeReplayCodec.decode(bytes, requireNotNull(policy).limits, candidate = true),
            current,
            sequence,
            nodeKeys,
            coalesce,
        )
    } catch (limit: ReplayStructureLimit) {
        refusedLimit(limit)
    } catch (_: Exception) {
        ReplaySubmission.Refused(ReplayRefusal.INVALID_STRUCTURE)
    }

internal fun NativeReplayRuntime.admit(
    input: List<ReplayEventRecord>,
    current: ReplayRecording,
    sequence: Long,
    nodeKeys: Map<String, String> = emptyMap(),
    coalesce: Boolean = false,
    durable: Boolean = !coalesce,
    nativeFacts: Boolean = false,
): ReplaySubmission {
    val effective = requireNotNull(policy)
    val admittedGeneration = generations.copy()
    return try {
        replayLimit(input.size in 1..16 && input.count { it is ReplayEventRecord.Frame } <= 1, "rate_limit")
        val nodes = input.filterIsInstance<ReplayEventRecord.Frame>().lastOrNull()?.nodes
        val reused = current.reusesFingerprint(nodes, nativeFacts)
        if (!reused) validateSourcePrivacy(input, effective, current.stream.screen, nodeKeys)
        for (event in input) {
            require(event.ordinal == 0) { "source may not assign ordinal" }
            require(event.time in 0..elapsed(current)) { "future source time" }
            validateLabel(event, effective)
        }
        if (generations != admittedGeneration || recording !== current) return ReplaySubmission.Cancelled
        val events =
            includeLoss(input, current).mapIndexed { index, event ->
                event.atOrdinal(
                    current.stream.ordinal + index + 1,
                )
            }
        val fingerprint =
            replayTrace("anectico.replay.fingerprint") {
                if (reused) current.fingerprint else replayFrameFingerprint(events, nodeKeys)
            }
        val unchanged = coalesce && unchangedFrame(events, current, fingerprint)
        if (unchanged) {
            validateDuplicate(events, current.stream, effective.limits, nativeFacts)
            if (sourceFrameAttempts.isNotEmpty()) sourceFrameAttempts.removeAt(sourceFrameAttempts.lastIndex)
            token?.frameOffer = null
            return ReplaySubmission.Unchanged
        }
        val next =
            replayTrace("anectico.replay.validate") {
                NativeReplayFormat.validate(events, current.stream, effective.limits)
            }
        if (generations != admittedGeneration || recording !== current) return ReplaySubmission.Cancelled
        val now = clock.monotonicMs()
        val candidateFrames = events.count { it is ReplayEventRecord.Frame }
        replayLimit(
            current.admissionTimes.count { it > now - 1000 } + events.size <= effective.limits.eventsPerSecond &&
                current.frameAdmissions.count { it > now - 1000 } + candidateFrames <= effective.limits.framesPerSecond,
            "rate_limit",
        )
        val encoded = replayTrace("anectico.replay.encode") { encoder.encode(events, effective.limits).bytes }
        if (rotateForCapacity(current, events.size, encoded.size)) return ReplaySubmission.Refused(ReplayRefusal.LIMIT)
        val firstOrdinal = current.stream.ordinal + 1
        val frameCount = next.frames - current.stream.frames
        val metadata = replayChunkMetadata(current, events, options, source, effective.revision)
        val appended =
            spool.append(
                metadata,
                encoded,
                events.size,
                frameCount,
                now,
                effective.limits,
                coalesce = !durable,
            )
        current.index = spool.nextIndex
        if (!appended) {
            loss("spool_limit", events.size, frameCount, true)
            return ReplaySubmission.Refused(ReplayRefusal.SPOOL_UNAVAILABLE)
        }
        commitReplayBatch(current, next, events.size, candidateFrames, now, encoded.size, sequence)
        current.rememberFingerprint(next, fingerprint, nodes.takeIf { nativeFacts })
        if (candidateFrames > 0) token?.frameOffer = null
        pendingLoss.clear()
        recoveryGap = false
        armOpenReplayChunk()
        ReplaySubmission.Admitted(firstOrdinal, next.ordinal, events.size, frameCount)
    } catch (limit: ReplayStructureLimit) {
        refusedLimit(limit)
    } catch (_: Exception) {
        ReplaySubmission.Refused(ReplayRefusal.INVALID_STRUCTURE)
    }
}

private fun NativeReplayRuntime.refusedLimit(limit: ReplayStructureLimit): ReplaySubmission {
    loss(limit.reason, 0, 0, false)
    if (limit.rotateRecording) {
        generations.session++
        invalidate(clearLoss = false)
    }
    return ReplaySubmission.Refused(ReplayRefusal.LIMIT)
}

private fun NativeReplayRuntime.validateLabel(
    event: ReplayEventRecord,
    effective: NativeReplayPolicy,
) {
    val label = (event as? ReplayEventRecord.Action)?.label ?: return
    require(
        label.key in effective.labelKeys &&
            options.declaredLabels[label.key] == label.text &&
            options.redactLabel.redact(label.text) == label.text,
    ) { "ineligible source declaration" }
}

private fun NativeReplayRuntime.includeLoss(
    input: List<ReplayEventRecord>,
    current: ReplayRecording,
): List<ReplayEventRecord> {
    if (pendingLoss.isEmpty()) return input
    val result = ArrayList<ReplayEventRecord>()
    val start =
        if (current.stream.ordinal == 0 && input[0] is ReplayEventRecord.Screen) {
            result.add(input[0])
            1
        } else {
            0
        }
    val time = input[start.coerceAtMost(input.lastIndex)].time
    pendingLoss.entries.sortedBy { it.value.from }.forEach { (reason, value) ->
        result.add(replayTypedGap(reason, minOf(value.from, time), time, value.events, value.frames, value.known))
    }
    result.addAll(input.subList(start, input.size))
    return result
}

internal fun NativeReplayRuntime.loss(
    reason: String,
    events: Int,
    frames: Int,
    known: Boolean,
) {
    recording?.fingerprint = null
    publishReplayInvalidation()
    val time = recording?.let(::elapsed)?.coerceAtMost(600_000) ?: 0
    lostEvents = (lostEvents + events).coerceAtMost(10_000)
    lostFrames = (lostFrames + frames).coerceAtMost(1200)
    saturated = saturated || lostEvents == 10_000 || lostFrames == 1200
    val loss = pendingLoss.getOrPut(reason) { ReplayLoss(time, time) }
    loss.to = time
    loss.events = (loss.events + events).coerceAtMost(10_000)
    loss.frames = (loss.frames + frames).coerceAtMost(1200)
    loss.known = loss.known && known
}

private fun NativeReplayRuntime.validateSourcePrivacy(
    input: List<ReplayEventRecord>,
    effective: NativeReplayPolicy,
    previousScreen: String,
    nodeKeys: Map<String, String>,
) {
    var screen = previousScreen
    for (event in input) {
        if (event is ReplayEventRecord.Screen) screen = event.screen
        if (event !is ReplayEventRecord.Frame) continue
        for (node in event.nodes) {
            val key = nodeKeys[node.id] ?: node.key
            val blocked = (options.blockRules + effective.blocks).any { it.matches(options.adapterId, screen, key) }
            require(!blocked || node.privacy.omitted) { "source must apply blocking" }
            val masked = (options.maskRules + effective.masks).any { it.matches(options.adapterId, screen, key) }
            require(!masked || node.privacy != ReplayPrivacy.STRUCTURAL) { "source must apply masking" }
        }
    }
}

private fun NativeReplayRuntime.commitReplayBatch(
    current: ReplayRecording,
    next: ReplayStream,
    eventCount: Int,
    candidateFrames: Int,
    now: Long,
    encodedBytes: Int,
    sequence: Long,
) {
    if (current.stream.screen != next.screen) inputEpisodes.clear()
    current.admissionTimes.removeAll { it <= now - 1000 }
    current.frameAdmissions.removeAll { it <= now - 1000 }
    repeat(eventCount) { current.admissionTimes.add(now) }
    repeat(candidateFrames) { current.frameAdmissions.add(now) }
    current.decodedBytes += encodedBytes
    current.stream = next
    current.sequence = sequence
    current.index = spool.nextIndex
}

private fun NativeReplayRuntime.rotateForCapacity(
    current: ReplayRecording,
    eventCount: Int,
    bytes: Int,
): Boolean {
    if (current.stream.ordinal + eventCount <= 10_000 && current.decodedBytes + bytes <= 32L * 1024 * 1024) return false
    generations.session++
    invalidate()
    return true
}

private fun NativeReplayRuntime.unchangedFrame(
    events: List<ReplayEventRecord>,
    current: ReplayRecording,
    fingerprint: Long?,
): Boolean =
    events.count { it is ReplayEventRecord.Frame } == 1 &&
        events.all { it is ReplayEventRecord.Frame || it.isReplayRegionMarker() } &&
        pendingLoss.isEmpty() &&
        current.stream.frame != null &&
        fingerprint == current.fingerprint
