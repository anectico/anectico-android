@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor

internal data class ReplayGenerations(
    var owner: Long = 0,
    var consent: Long = 0,
    var session: Long = 0,
    var config: Long = 0,
    var policy: Long = 0,
    var source: Long = 0,
    var lifecycle: Long = 0,
)

internal data class ReplayToken(
    val value: String,
    val generations: ReplayGenerations,
    val expires: Long,
    var frameOffer: Long? = null,
) {
    fun isCurrent(
        value: String,
        current: ReplayGenerations,
        now: Long,
    ): Boolean = this.value == value && generations == current && now < expires
}

internal data class ReplayRecording(
    val id: String,
    val owner: String,
    val origin: Long,
    val monotonicOrigin: Long,
    var stream: ReplayStream = ReplayStream(),
    var sequence: Long = 0,
    var index: Int = 0,
    var decodedBytes: Long = 0,
    val admissionTimes: MutableList<Long> = ArrayList(),
    val frameAdmissions: MutableList<Long> = ArrayList(),
    var fingerprint: Long? = null,
    var fingerprintNodes: List<ReplayNodeRecord>? = null,
)

internal data class ReplayLoss(
    var from: Long,
    var to: Long,
    var events: Int = 0,
    var frames: Int = 0,
    var known: Boolean = true,
)

internal class NativeReplayRuntime(
    internal var options: NativeReplayOptions,
    directory: File,
    internal val captureEndpoint: String,
    internal val captureApiKey: String?,
    internal val sessionProvider: () -> String?,
    internal val transport: ReplayTransport = HttpNativeReplayTransport(),
    internal val clock: ReplayClock = SystemReplayClock(),
    startWorker: Boolean = true,
) : AutoCloseable {
    internal val fence = Any()
    internal val generations = ReplayGenerations()
    internal val spool = NativeReplaySpool(directory)
    internal val encoder = ReplayCanonicalWriter()
    internal var recoveryGap = spool.recovered
    internal val automaticWork = startWorker
    internal val durability =
        ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "anectico-replay-durability").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    internal var openTimer: ScheduledFuture<*>? = null
    internal var openDeadline: Long? = null
    internal val worker =
        ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "anectico-replay").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    internal val gateTick =
        PeriodicFlushController(250, ExecutorRecurringTaskScheduler(worker), initiallyForeground = false) {
            runCatching { tick() }
        }
    internal var owner: String? = null
    internal var consent = false
    internal var closed = false
    internal var foreground = true
    internal var source = options.source
    internal var sharedSession: String? = null
    internal var policy: NativeReplayPolicy? = null
    internal var policyRefusal = ReplayRefusal.POLICY_UNAVAILABLE
    internal var recording: ReplayRecording? = null
    internal var captureEpoch = 0L
    internal var token: ReplayToken? = null
    internal var active: ApplicationCancellation? = null
    internal var lastWall = clock.wallMs()
    internal var nextPolicyRead = 0L
    internal var retryAt = 0L
    internal var retryAttempt = 0
    internal var transportFailures = 0
    internal var deliveryNotice: DeliveryError? = null

    @Volatile
    internal var deliveryErrors: ((DeliveryError) -> Unit)? = null

    internal var lastUpload: ReplayUploadOutcome? = null
    internal val pendingLoss = LinkedHashMap<String, ReplayLoss>()
    internal var lostEvents = 0
    internal var lostFrames = 0
    internal var saturated = false
    internal val viewExtractor = NativeReplayViewExtractor()
    internal var viewObservation: ReplayViewObservation? = null
    internal var pendingView: ReplayViewWork? = null
    internal val inputEpisodes = HashSet<String>()
    internal val sourceFrameAttempts = ArrayList<Long>()
    internal var pendingSource: ReplayPendingSource? = null
    internal val futures = HashSet<CompletableFuture<*>>()

    init {
        options.validate(captureApiKey)
        if (captureApiKey != null) replayOrigin(captureEndpoint)
        if (startWorker) gateTick.start()
    }

    internal var sourceInvalidationObserver: (() -> Unit)? = null
    internal var policyReadyObserver: ((Boolean) -> Unit)? = null
    internal var reportedPolicyReady: Boolean? = null

    fun bindReplayOwner(ownerID: String) {
        ApplicationProtocol.captureIdentifier(ownerID)
        synchronized(fence) {
            if (closed || owner == ownerID) return
            generations.owner++
            if (owner != null) {
                consent = false
                generations.consent++
            }
            invalidate()
            owner = ownerID
            updateGateTick()
        }
    }

    fun grantReplayConsent() =
        synchronized(fence) {
            if (!closed) {
                generations.consent++
                invalidate()
                consent = true
                nextPolicyRead = 0
                updateGateTick()
            }
        }

    fun withdrawReplayConsent(): Boolean =
        synchronized(fence) {
            if (closed) return@synchronized false
            consent = false
            generations.consent++
            invalidate().also { updateGateTick() }
        }

    fun resetReplay() =
        synchronized(fence) {
            if (closed) return@synchronized false
            generations.owner++
            generations.consent++
            generations.session++
            owner = null
            consent = false
            invalidate().also { updateGateTick() }
        }

    internal fun identityWillChange(
        currentID: String,
        nextID: String,
    ) {
        if (nextID.isNotEmpty() && nextID != currentID) resetReplay()
    }

    fun selectReplaySource(mode: ReplaySource) =
        synchronized(fence) {
            if (closed || source == mode) return@synchronized
            generations.source++
            invalidate()
            source = mode
        }

    fun configure(replacement: NativeReplayOptions) {
        replacement.validate(captureApiKey)
        synchronized(fence) {
            if (closed) return
            generations.config++
            generations.consent++
            generations.policy++
            consent = false
            invalidate()
            policy = null
            policyRefusal = ReplayRefusal.POLICY_UNAVAILABLE
            options = replacement
            source = replacement.source
            nextPolicyRead = 0
            updateGateTick()
        }
    }

    fun enteredBackground() =
        synchronized(fence) {
            if (!foreground || closed) return@synchronized
            persistReplayBoundary()
            generations.lifecycle++
            loss("paused", 0, 0, false)
            invalidate(clearLoss = false)
            foreground = false
            updateGateTick()
        }

    fun enteredForeground() =
        synchronized(fence) {
            if (foreground || closed) return@synchronized
            generations.lifecycle++
            invalidate(clearLoss = false)
            foreground = true
            nextPolicyRead = 0
            updateGateTick()
        }

    fun acquireReplayCaptureContext(
        forFrame: Boolean = false,
        reusingToken: String? = null,
    ): ReplayCaptureContext =
        synchronized(fence) {
            val refusal = gate()
            if (refusal != null) return@synchronized ReplayCaptureContext.Refused(refusal)
            if (forFrame &&
                !spool.hasRoom(requireNotNull(policy).limits, requireNotNull(policy).limits.eventBytes + 2048)
            ) {
                return@synchronized ReplayCaptureContext.Refused(ReplayRefusal.SPOOL_UNAVAILABLE)
            }
            if (forFrame) {
                val now = clock.monotonicMs()
                sourceFrameAttempts.removeAll { it <= now - 1000 || it > now }
                if (sourceFrameAttempts.size >= requireNotNull(policy).limits.framesPerSecond) {
                    return@synchronized ReplayCaptureContext.Refused(ReplayRefusal.LIMIT)
                }
                sourceFrameAttempts.add(now)
            }
            val current = ensureRecording()
            val remaining = minOf(5000L, requireNotNull(policy).remaining(clock), 600_000 - elapsed(current))
            if (remaining <= 0) return@synchronized ReplayCaptureContext.Refused(ReplayRefusal.POLICY_EXPIRED)
            val old =
                token?.takeIf {
                    it.value == reusingToken &&
                        it.isCurrent(it.value, generations, clock.monotonicMs())
                }
            val next =
                ReplayToken(
                    old?.value ?: Ids.uuid(),
                    generations.copy(),
                    old?.expires ?: (clock.monotonicMs() + remaining),
                    if (forFrame) clock.monotonicMs() else null,
                )
            token = next
            ReplayCaptureContext.Ready(
                next.value,
                next.expires - clock.monotonicMs(),
                current.id,
                elapsed(current),
                current.sequence + 1,
                clock.monotonicMs(),
                nextReplayAdmissionAt(),
                captureEpoch,
            )
        }

    fun submitReplayStructure(
        contextToken: String,
        sourceSequence: Long,
        events: ByteArray,
        nodeKeys: Map<String, String> = emptyMap(),
        coalesce: Boolean = false,
    ): ReplaySubmission =
        synchronized(fence) {
            gate()?.let { return@synchronized ReplaySubmission.Refused(it) }
            if (source !=
                ReplaySource.EXTERNAL_STRUCTURAL
            ) {
                return@synchronized ReplaySubmission.Refused(ReplayRefusal.WRONG_SOURCE)
            }
            val context = token
            if (context == null || !context.isCurrent(contextToken, generations, clock.monotonicMs())) {
                return@synchronized ReplaySubmission.Refused(ReplayRefusal.STALE_CONTEXT)
            }
            val current = ensureRecording()
            if (sourceSequence !in 1..0xffffffffL || sourceSequence != current.sequence + 1) {
                return@synchronized ReplaySubmission.Refused(ReplayRefusal.OUT_OF_ORDER)
            }
            if (events.size !in 1..65_536) return@synchronized ReplaySubmission.Refused(ReplayRefusal.LIMIT)
            if (!spool.hasRoom(requireNotNull(policy).limits, events.size + 2048)) {
                loss("spool_limit", 0, 0, false)
                return@synchronized ReplaySubmission.Refused(ReplayRefusal.SPOOL_UNAVAILABLE)
            }
            if (nodeKeys.size > 256 ||
                nodeKeys.any { (id, key) ->
                    !Regex("n[0-9a-f]{16}").matches(id) || !REPLAY_STATIC_TOKEN.matches(key)
                }
            ) {
                return@synchronized ReplaySubmission.Refused(ReplayRefusal.INVALID_STRUCTURE)
            }
            admit(events.copyOf(), current, sourceSequence, nodeKeys, coalesce)
        }

    fun rotateReplaySource() =
        synchronized(fence) {
            generations.session++
            invalidate()
        }

    fun diagnostics(): ReplayDiagnostics =
        synchronized(fence) {
            val refusal = gate()
            val state =
                when {
                    closed || !options.enabled -> ReplayRecordingState.DISABLED
                    !foreground -> ReplayRecordingState.PAUSED
                    refusal != null -> ReplayRecordingState.REFUSED
                    else -> ReplayRecordingState.RECORDING
                }
            ReplayDiagnostics(
                state,
                refusal,
                spool.count,
                spool.bytes,
                lostEvents,
                lostFrames,
                saturated,
                lastUpload,
                settingsRevision = policy?.revision,
            )
        }

    internal fun installPolicy(bytes: ByteArray): Boolean =
        synchronized(fence) {
            if (closed) return@synchronized false
            expirePolicy()
            val parsed = runCatching { NativeReplayPolicy.parse(bytes, options, clock) }.getOrNull()
            val sameContent = parsed != null && parsed.contentDigest == policy?.contentDigest
            generations.policy++
            if (sameContent) {
                retireCaptureWork(keepObservation = true, retainingAuthority = true)
                openTimer?.cancel(false)
                openTimer = null
                openDeadline = null
            } else {
                invalidate(keepObservation = true)
            }
            policy = parsed
            policyRefusal = ReplayRefusal.POLICY_UNAVAILABLE
            lastWall = clock.wallMs()
            nextPolicyRead = clock.monotonicMs() + 4750
            armOpenReplayChunk()
            if (parsed != null) {
                viewObservation?.resumeForPolicy(generations.copy())
            } else {
                viewObservation?.close()
                viewObservation = null
            }
            publishPolicyReadiness()
            parsed != null
        }

    internal fun gate(): ReplayRefusal? {
        val local = localRefusal()
        if (local != null) return local
        expirePolicy()
        val effective = policy ?: return policyRefusal
        val unsupportedHierarchy = source == ReplaySource.NATIVE_HIERARCHY && options.adapterId != "android_view"
        if (options.adapterId !in effective.adapters || unsupportedHierarchy) return ReplayRefusal.WRONG_SOURCE
        if (!spool.healthy) return ReplayRefusal.SPOOL_UNAVAILABLE
        val currentSession = sessionProvider() ?: return ReplayRefusal.DISABLED
        settleSession(currentSession, effective)
        return null
    }

    internal fun ensureRecording(): ReplayRecording =
        recording ?: ReplayRecording(
            Ids.uuid(),
            requireNotNull(owner),
            clock.wallMs(),
            clock.monotonicMs(),
        ).also {
            recording = it
            if (recoveryGap) loss("dropped_frames", 0, 0, false)
        }

    internal fun elapsed(current: ReplayRecording): Long =
        (clock.monotonicMs() - current.monotonicOrigin).coerceAtLeast(0)

    internal fun invalidate(
        clearLoss: Boolean = true,
        keepObservation: Boolean = false,
    ): Boolean {
        openTimer?.cancel(false)
        openTimer = null
        openDeadline = null
        if (recording != null) generations.session++
        retireCaptureWork(keepObservation)
        recording = null
        retryAt = 0
        retryAttempt = 0
        if (clearLoss) pendingLoss.clear()
        viewExtractor.reset()
        inputEpisodes.clear()
        val discarded = spool.lossCounts()
        lostEvents = (lostEvents + discarded.first).coerceAtMost(10_000)
        lostFrames = (lostFrames + discarded.second).coerceAtMost(1200)
        saturated = saturated || lostEvents == 10_000 || lostFrames == 1200
        return spool.purge()
    }

    override fun close() {
        synchronized(fence) {
            if (closed) return
            persistReplayBoundary()
            closed = true
            gateTick.shutdown()
            generations.config++
            consent = false
            owner = null
            policy = null
            invalidate()
            viewExtractor.release()
            futures.forEach { it.cancel(false) }
            futures.clear()
        }
        durability.shutdownNow()
        worker.shutdownNow()
        (transport as? AutoCloseable)?.close()
    }
}

private fun NativeReplayRuntime.retireCaptureWork(
    keepObservation: Boolean,
    retainingAuthority: Boolean = false,
) {
    publishReplayInvalidation()
    if (!retainingAuthority) captureEpoch++
    pendingView?.cancel()
    pendingView = null
    pendingSource?.finish(ReplaySubmission.Cancelled)
    pendingSource = null
    token = null
    active?.cancel()
    active = null
    if (keepObservation) {
        viewObservation?.pauseForPolicy()
    } else {
        viewObservation?.close()
        viewObservation = null
    }
}

internal data class ReplayDispatch(
    val item: ReplaySpoolItem,
    val request: ReplayRequest,
    val cancellation: ApplicationCancellation,
    val generations: ReplayGenerations,
)

internal fun replayEvent(
    kind: String,
    time: Long,
): JSONObject =
    JSONObject().apply {
        put("format", "native_structural")
        put("format_version", 1)
        put("kind", kind)
        put("timestamp_ms", time)
    }

internal fun replayGap(
    reason: String,
    from: Long,
    to: Long,
    events: Int = 0,
    frames: Int = 0,
    known: Boolean = false,
): JSONObject =
    replayEvent("gap", to).apply {
        put("reason", reason)
        put("from_ms", from)
        put("to_ms", to)
        put("lost_events", if (known) events else 0)
        put("lost_frames", if (known) frames else 0)
        put("counts_known", known)
        put("counts_saturated", events == 10_000 || frames == 1200)
    }

private fun NativeReplayRuntime.updateGateTick() {
    publishPolicyReadiness()
    val active = !closed && options.enabled && foreground
    val authorized = consent && owner != null && captureApiKey != null
    if (active && authorized) {
        gateTick.enteredForeground()
    } else {
        gateTick.enteredBackground()
    }
}
