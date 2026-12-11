package com.anectico.sdk

import org.json.JSONObject
import java.util.concurrent.Executor
import kotlin.random.Random

internal data class ReleaseTags(
    val release: String = "",
    val appVersion: String = "",
    val environment: String = "",
) {
    fun properties(): Map<String, String> =
        buildMap {
            release.trim().let { if (it.isNotEmpty()) put("\$release", it) }
            appVersion.trim().let { if (it.isNotEmpty()) put("\$app_version", it) }
            environment.trim().let { if (it.isNotEmpty()) put("\$environment", it) }
        }
}

@Suppress("TooManyFunctions")
internal class AnalyticsClient(
    private val transport: Transport,
    private val identity: IdentityManager,
    private val session: SessionManager,
    private val executor: Executor,
    private val flushAt: Int = 20,
    private val maxQueueSize: Int = 10_000,
    private val now: () -> Long = System::currentTimeMillis,
    private val eventStore: AnalyticsEventStore? = null,
    releaseTags: ReleaseTags = ReleaseTags(),
    private val credentialAvailable: Boolean = true,
    private val newMessageId: () -> String = Ids::uuid,
    private val eventTimestamp: (Long) -> String = TimeFmt::rfc3339,
    private val random: () -> Double = { Random.nextDouble() },
    onEventOutcome: ((EventOutcome) -> Unit)? = null,
) {
    private val releaseProperties: Map<String, String> = releaseTags.properties()
    private val outcomes = DeliveryOutcomes()
    internal val applicationLock = Any()
    private val lock get() = applicationLock
    private val applicationState = TelemetryApplicationState()
    internal var onApplicationBoundary: (() -> Unit)?
        get() = applicationState.onBoundary
        set(value) {
            applicationState.onBoundary = value
        }

    internal val application: AnalyticsApplicationAccess =
        AnalyticsApplicationAccess(
            snapshot = {
                synchronized(lock) {
                    TelemetryApplicationSnapshot(
                        identity.getDistinctId(),
                        identity.getGroups(),
                        applicationState.properties,
                        applicationState.generation,
                        !disabled && !admissionsClosed,
                        credentialAvailable,
                    )
                }
            },
            available = { synchronized(lock) { !disabled && !admissionsClosed && credentialAvailable } },
            admitExposure = admission@{ binding, properties ->
                synchronized(lock) {
                    val unavailable = disabled || admissionsClosed || !credentialAvailable
                    if (unavailable) return@admission AnalyticsAdmission(false) {}
                    if (identity.getDistinctId() != binding.distinctId) {
                        return@admission AnalyticsAdmission(false) {}
                    }
                    val admission =
                        admit("\$feature_flag_called", deferNotifications = true) {
                            baseEvent(
                                "\$feature_flag_called",
                                binding.distinctId,
                                session.getSessionId(),
                                now(),
                                eventTimestamp,
                            ).apply {
                                put("properties", withGroups(properties, identity.getGroups(), releaseProperties))
                            }
                        }
                    if (queueSize() >= flushAt) flushAsync()
                    admission
                }
            },
        )

    private val flushLock = Any()
    private var disabled = eventStore?.isDisabled() ?: false
    private var consentEpoch = 0L
    private var inFlightEpoch = 0L
    private var admissionsClosed = false
    private var finished = false

    private val eventOutcomes = EventOutcomeReporter(executor, onEventOutcome)

    var onEventOutcome: ((EventOutcome) -> Unit)?
        get() = eventOutcomes.handler
        set(value) {
            eventOutcomes.handler = value
        }

    private val queue = ArrayDeque<EncodedAnalyticsEvent>()
    private var inFlight: List<EncodedAnalyticsEvent> = emptyList()
    private val queueActivity = QueueActivity()
    internal var onQueueChanged: ((Boolean) -> Unit)? = null
        set(value) {
            synchronized(lock) {
                field = value
                queueActivity.observe(value, queue.isNotEmpty())
            }
        }

    private var storedBytes = 0
    private var retryNotBeforeMs = 0L
    private var retryDelayMs = 0L
    private var transportFailures = 0

    var onDeliveryError: ((DeliveryError) -> Unit)?
        get() = outcomes.onDeliveryError
        set(value) {
            outcomes.onDeliveryError = value
        }

    init {
        eventStore?.let { store ->
            store.load(maxQueueSize).forEachIndexed { index, event ->
                val restored = EncodedAnalyticsEvent.from(event)
                restored.retryPending = index < store.recoveredRetryPrefixCount
                queue.addLast(restored)
            }
        }
        storedBytes = queue.sumOf(::persistedSize)
        outcomes.recorded(queue.size)
        val evicted = capLocked()
        persistLocked()
        if (evicted.isNotEmpty()) {
            eventOutcomes.discarded(evicted, DeliveryErrorReason.QUEUE_OVERFLOW)
            outcomes.drop(0, evicted.size, DeliveryErrorReason.QUEUE_OVERFLOW)
        }
    }

    fun stats(): AnalyticsStats = outcomes.snapshot()

    fun capture(
        event: String,
        properties: Map<String, Any?>? = null,
        ownedProperties: Map<String, String> = emptyMap(),
        messageId: String? = null,
    ): String {
        val id = messageId ?: newMessageId()
        if (event.isEmpty()) return refuseInvalid(event, id)
        admit(event, id) {
            val obj = baseEvent(event, identity.getDistinctId(), session.getSessionId(), now(), eventTimestamp)
            val inputProperties =
                if (ownedProperties.isEmpty()) {
                    properties
                } else {
                    LinkedHashMap<String, Any?>().apply {
                        properties?.let(::putAll)
                        putAll(ownedProperties)
                    }
                }
            val merged = withGroups(inputProperties, identity.getGroups(), releaseProperties)
            if (merged != null) obj.put("properties", merged)
            obj
        }
        if (queueSize() >= flushAt) flushAsync()
        return id
    }

    fun identify(
        distinctId: String,
        personProps: Map<String, Any?>? = null,
        messageId: String? = null,
    ): String {
        val id = messageId ?: newMessageId()
        if (distinctId.isEmpty()) return refuseInvalid("identify", id)
        var nextProperties: Map<String, Any?>? = null
        admit("identify", id, onAdmitted = {
            val changed = identity.getDistinctId() != distinctId
            identity.identify(distinctId)
            if (changed) applicationState.properties = emptyMap()
            nextProperties?.let { applicationState.properties = it }
            applicationState.changed()
        }) {
            val obj = JSONObject()
            obj.put("event", "identify")
            obj.put("distinct_id", distinctId)
            obj.put("anon_distinct_id", identity.getAnonId())
            obj.put("session_id", session.getSessionId())
            obj.put("timestamp", TimeFmt.rfc3339(now()))
            if (personProps != null) {
                val serialized = JsonSanitize.obj(personProps, canonicalNumbers = true)
                obj.put("set", serialized)
                @Suppress("UNCHECKED_CAST")
                val frozen = ApplicationProtocol.value(serialized) as Map<String, Any?>
                nextProperties = frozen
            }
            obj
        }
        flushAsync()
        return id
    }

    fun group(
        groupType: String,
        groupKey: String,
        properties: Map<String, Any?>? = null,
        messageId: String? = null,
    ): String {
        val id = messageId ?: newMessageId()
        if (groupType.isEmpty() || groupKey.isEmpty()) return refuseInvalid("\$groupidentify", id)
        admit("\$groupidentify", id, onAdmitted = {
            identity.group(groupType, groupKey)
            applicationState.changed()
        }) {
            val obj =
                baseEvent("\$groupidentify", identity.getDistinctId(), session.getSessionId(), now(), eventTimestamp)
            obj.put("group_type", groupType)
            obj.put("group_key", groupKey)
            if (!properties.isNullOrEmpty()) obj.put("set", JsonSanitize.obj(properties, canonicalNumbers = true))
            obj
        }
        flushAsync()
        return id
    }

    fun reset() {
        synchronized(lock) {
            if (disabled || admissionsClosed || !credentialAvailable) return
            identity.reset()
            session.reset()
            applicationState.properties = emptyMap()
            applicationState.changed()
        }
    }

    fun closeAdmission(finalizeOutcomes: Boolean = false) {
        val pending =
            synchronized(lock) {
                if (finished) return
                admissionsClosed = true
                eventStore?.close()
                applicationState.properties = emptyMap()
                applicationState.invalidated()
                if (!finalizeOutcomes) return
                finished = true
                (inFlight + queue).toList()
            }
        pending.forEach { event ->
            eventOutcomes.report(
                event.messageId,
                event.eventName,
                "unknown",
                if (event.retryPending) "retry_pending" else "uncertain",
            )
        }
    }

    fun disable(): Boolean {
        val result = beginDisable()
        result.notify()
        return result.persisted
    }

    fun beginDisable(): AnalyticsWithdrawal =
        synchronized(lock) {
            disabled = true
            consentEpoch += 1
            applicationState.properties = emptyMap()
            applicationState.invalidated()
            val persisted = eventStore?.disable() ?: true
            val discarded = queue.toList()
            val dropped = discarded.size
            storedBytes -= queue.sumOf(::persistedSize)
            queue.clear()
            queueActivity.changed(queue.isNotEmpty())
            AnalyticsWithdrawal(persisted) {
                eventOutcomes.discarded(discarded, DeliveryErrorReason.COLLECTION_DISABLED)
                outcomes.drop(0, dropped, DeliveryErrorReason.COLLECTION_DISABLED)
            }
        }

    fun enable(): Boolean =
        synchronized(lock) {
            if (!disabled) return true
            if (eventStore?.prepareForRenewedConsent() == false) return false
            disabled = false
            applicationState.invalidated()
            true
        }

    fun flushAsync(completion: ((Boolean) -> Unit)? = null) {
        runCatching {
            executor.execute {
                val accepted =
                    runCatching { flush() }
                        .onFailure { AnecticoLog.e("capture flush failed", it) }
                        .getOrDefault(false)
                runCatching { completion?.invoke(accepted) }
            }
        }.onFailure { runCatching { completion?.invoke(false) } }
    }

    private enum class ChunkOutcome { DELIVERED, DROPPED, REQUEUED, WITHDRAWN }

    fun flush(): Boolean {
        synchronized(flushLock) {
            if (synchronized(lock) { finished } || !credentialAvailable) return queueSize() == 0
            if (now() < retryNotBeforeMs) return queueSize() == 0
            var accepted = true
            while (true) {
                val batch = takeBatch() ?: return accepted
                for ((events, body, refusal) in splitBatch(batch)) {
                    val outcome = sendChunk(events, body, refusal)
                    if (outcome == ChunkOutcome.REQUEUED || outcome == ChunkOutcome.WITHDRAWN) return false
                    if (outcome == ChunkOutcome.DROPPED) accepted = false
                }
            }
        }
    }

    private fun sendChunk(
        events: List<EncodedAnalyticsEvent>,
        body: String?,
        refusal: DeliveryErrorReason?,
    ): ChunkOutcome {
        val withdrawn = synchronized(lock) { inFlightWithdrawnLocked() }
        if (withdrawn || body == null) {
            synchronized(lock) {
                storedBytes -= inFlight.take(events.size).sumOf(::persistedSize)
                inFlight = inFlight.drop(events.size)
                persistLocked()
            }
            eventOutcomes.discarded(
                events,
                if (withdrawn) {
                    DeliveryErrorReason.COLLECTION_DISABLED
                } else {
                    refusal
                        ?: DeliveryErrorReason.NOT_SERIALIZABLE
                },
            )
            outcomes.drop(
                0,
                events.size,
                if (withdrawn) {
                    DeliveryErrorReason.COLLECTION_DISABLED
                } else {
                    refusal ?: DeliveryErrorReason.NOT_SERIALIZABLE
                },
            )
            return ChunkOutcome.DROPPED
        }
        val admitted =
            synchronized(lock) {
                if (inFlightWithdrawnLocked()) return@synchronized false
                val previous = events.map { it.retryPending }
                events.forEach { it.retryPending = true }
                if (eventStore?.recordAttempt(events.size) { inFlight + queue } != false) return@synchronized true
                events.forEachIndexed { index, event -> event.retryPending = previous[index] }
                false
            }
        if (!admitted) return requeue(null)
        val result =
            runCatching { transport.sendCapture(body) }
                .getOrElse { CaptureTransportResult.Retryable(failure = it.message ?: it.javaClass.simpleName) }
        return when (result) {
            is CaptureTransportResult.Retryable -> {
                transportFailed(result.failure)
                requeue(result.retryAfterMs, events)
            }
            is CaptureTransportResult.Response -> {
                transportFailures = 0
                settle(result, events)
            }
        }
    }

    private fun transportFailed(failure: String?) {
        if (transportFailures > UNREACHABLE_AFTER_FAILURES) return
        transportFailures += 1
        if (transportFailures == UNREACHABLE_AFTER_FAILURES) outcomes.unreachable(transportFailures, failure)
    }

    private fun settle(
        result: CaptureTransportResult.Response,
        events: List<EncodedAnalyticsEvent>,
    ): ChunkOutcome {
        val receipt =
            CaptureAcknowledgement.decode(
                result.body,
                result.status,
                object : AbstractList<JSONObject>() {
                    override val size: Int get() = events.size

                    override fun get(index: Int): JSONObject = events[index].receiptMetadata()
                },
            )
                ?: return requeue(result.retryAfterMs, events)
        synchronized(lock) {
            val retained =
                inFlight.take(events.size).filterIndexed { index, event ->
                    if (index in receipt.retryIndices) {
                        event.retryPending = true
                        true
                    } else {
                        storedBytes -= persistedSize(event)
                        false
                    }
                }
            inFlight = retained + inFlight.drop(events.size)
            if (receipt.retryIndices.isEmpty() && !inFlightWithdrawnLocked()) {
                eventStore?.acknowledge(events) { inFlight + queue }
            } else {
                persistLocked()
            }
        }
        events.forEachIndexed { index, event ->
            if (index !in receipt.retryIndices) {
                val reason = receipt.rejectionReasons[index]
                eventOutcomes.report(
                    event.messageId,
                    event.eventName,
                    if (reason == null) "queued" else "rejected",
                    reason?.code ?: "",
                    result.status,
                    receipt.refusals[index],
                )
            }
        }
        outcomes.delivered(receipt.delivered)
        receipt.rejected.firstOrNull()?.let { first ->
            val reason = if (receipt.rejected.all { it == first }) first else DeliveryErrorReason.MIXED_REJECTION
            outcomes.drop(result.status, receipt.rejected.size, reason)
        }
        if (receipt.retryIndices.isNotEmpty()) return requeue(result.retryAfterMs)
        retryNotBeforeMs = 0
        retryDelayMs = 0
        return if (receipt.rejected.isEmpty()) ChunkOutcome.DELIVERED else ChunkOutcome.DROPPED
    }

    private fun requeue(
        hint: Long?,
        uncertainEvents: List<EncodedAnalyticsEvent> = emptyList(),
    ): ChunkOutcome {
        synchronized(lock) { uncertainEvents.forEach { it.retryPending = true } }
        retryDelayMs = (retryDelayMs * 2).coerceIn(1000, 60000)
        val base = maxOf(retryDelayMs, hint ?: 0L).coerceAtMost(60000)
        val delay = RetryBackoff.withJitter(base, random)
        val instant = now()
        retryNotBeforeMs = if (instant > Long.MAX_VALUE - delay) Long.MAX_VALUE else instant + delay
        val (count, withdrawn) = retryInFlight()
        val reason = if (withdrawn) DeliveryErrorReason.COLLECTION_DISABLED else DeliveryErrorReason.QUEUE_OVERFLOW
        eventOutcomes.discarded(count, reason)
        outcomes.drop(0, count.size, reason)
        return if (withdrawn) ChunkOutcome.WITHDRAWN else ChunkOutcome.REQUEUED
    }

    private fun refuseInvalid(
        eventName: String,
        messageId: String,
    ): String {
        synchronized(lock) {
            if (!credentialAvailable || disabled || admissionsClosed) return messageId
            outcomes.recorded(1)
        }
        eventOutcomes.report(messageId, eventName, "dropped", DeliveryErrorReason.INVALID_EVENT.code)
        outcomes.drop(0, 1, DeliveryErrorReason.INVALID_EVENT)
        return messageId
    }

    private fun admit(
        eventName: String,
        messageId: String = newMessageId(),
        onAdmitted: () -> Unit = {},
        deferNotifications: Boolean = false,
        build: () -> JSONObject,
    ): AnalyticsAdmission {
        var admitted = false
        val refusal: DeliveryErrorReason?
        val evicted: List<EncodedAnalyticsEvent>
        synchronized(lock) {
            if (!credentialAvailable || disabled || admissionsClosed) return AnalyticsAdmission(false) {}
            outcomes.recorded(1)
            val obj =
                runCatching {
                    val built =
                        build().apply {
                            if (!has("message_id")) {
                                put(
                                    "message_id",
                                    messageId,
                                )
                            }
                        }
                    EncodedAnalyticsEvent.from(built)
                }.getOrNull()
            refusal =
                when {
                    obj == null -> DeliveryErrorReason.NOT_SERIALIZABLE
                    obj.byteSize + ENVELOPE_OVERHEAD_BYTES > SINGLE_EVENT_MAX_BYTES ->
                        DeliveryErrorReason.PAYLOAD_TOO_LARGE
                    else -> null
                }
            if (refusal == null && obj != null) {
                queue.addLast(obj)
                storedBytes += persistedSize(obj)
                evicted = capLocked()
                if (evicted.isNotEmpty() || eventStore?.needsSnapshot == true) {
                    persistLocked()
                } else {
                    eventStore?.append(obj)
                }
                onAdmitted()
                queueActivity.changed(queue.isNotEmpty())
                admitted = true
            } else {
                evicted = emptyList()
            }
        }
        val admission =
            AnalyticsAdmission(admitted) {
                if (refusal != null) {
                    eventOutcomes.report(messageId, eventName, "dropped", refusal.code)
                    outcomes.drop(0, 1, refusal)
                }
                eventOutcomes.discarded(evicted, DeliveryErrorReason.QUEUE_OVERFLOW)
                outcomes.drop(0, evicted.size, DeliveryErrorReason.QUEUE_OVERFLOW)
            }
        if (!deferNotifications) admission.notify()
        return admission
    }

    private fun takeBatch(): List<EncodedAnalyticsEvent>? =
        synchronized(lock) {
            if (disabled || queue.isEmpty()) return null
            val n = minOf(MAX_EVENTS_PER_BATCH, queue.size)
            val batch = ArrayList<EncodedAnalyticsEvent>(n)
            repeat(n) { batch.add(queue.removeFirst()) }
            inFlight = batch
            inFlightEpoch = consentEpoch
            if (eventStore?.needsSnapshot == true) persistLocked() else queueActivity.changed(queue.isNotEmpty())
            batch
        }

    private fun retryInFlight(): Pair<List<EncodedAnalyticsEvent>, Boolean> =
        synchronized(lock) {
            if (inFlightWithdrawnLocked()) {
                val dropped = inFlight.toList()
                storedBytes -= inFlight.sumOf(::persistedSize)
                inFlight = emptyList()
                return dropped to true
            }
            for (i in inFlight.indices.reversed()) {
                queue.addFirst(inFlight[i])
            }
            inFlight = emptyList()
            val evicted = capLocked()
            if (evicted.isNotEmpty() || eventStore?.needsSnapshot != false) {
                persistLocked()
            } else {
                queueActivity.changed(queue.isNotEmpty())
            }
            evicted to false
        }

    private fun capLocked(): List<EncodedAnalyticsEvent> {
        val evicted = mutableListOf<EncodedAnalyticsEvent>()
        while (queue.isNotEmpty() && (queue.size > maxQueueSize || storedBytes > MAX_QUEUE_BYTES)) {
            val event = queue.removeFirst()
            storedBytes -= persistedSize(event)
            evicted.add(event)
        }
        return evicted
    }

    private fun inFlightWithdrawnLocked(): Boolean = disabled || inFlightEpoch != consentEpoch

    private fun persistLocked() {
        queueActivity.changed(queue.isNotEmpty())
        if (disabled) return
        eventStore?.save(if (inFlightEpoch == consentEpoch) inFlight + queue else queue.toList())
    }

    fun queueSize(): Int = synchronized(lock) { queue.size }

    companion object {
        const val MAX_EVENTS_PER_BATCH = 100

        const val SPLIT_THRESHOLD_BYTES = 900 * 1024

        const val SINGLE_EVENT_MAX_BYTES = 1024 * 1024

        const val MAX_QUEUE_BYTES = 10 * 1024 * 1024
    }
}

internal class EncodedAnalyticsEvent private constructor(
    val json: String,
    private val record: ByteArray,
    val eventName: String,
    val messageId: String,
) {
    var retryPending: Boolean = false

    val byteSize: Int get() = record.size - 1

    fun writeRecord(output: java.io.OutputStream) = output.write(record)

    fun receiptMetadata(): JSONObject = JSONObject().put("event", eventName).put("message_id", messageId)

    companion object {
        fun from(event: JSONObject): EncodedAnalyticsEvent {
            val json = requireNotNull(event.toString()) { "capture event is not serializable" }
            return EncodedAnalyticsEvent(
                json,
                (json + "\n").toByteArray(Charsets.UTF_8),
                event.optString("event"),
                event.optString("message_id"),
            )
        }
    }
}

private const val ENVELOPE_OVERHEAD_BYTES = 13

private const val UNREACHABLE_AFTER_FAILURES = 5

private fun envelope(batch: List<EncodedAnalyticsEvent>): String =
    buildString(ENVELOPE_OVERHEAD_BYTES + batch.sumOf { it.json.length } + (batch.size - 1).coerceAtLeast(0)) {
        append("{\"events\":[")
        batch.forEachIndexed { index, event ->
            if (index > 0) append(',')
            append(event.json)
        }
        append("]}")
    }

private fun persistedSize(event: EncodedAnalyticsEvent): Int = event.byteSize + 1

private typealias EncodedChunk = Triple<List<EncodedAnalyticsEvent>, String?, DeliveryErrorReason?>

private fun splitBatch(batch: List<EncodedAnalyticsEvent>): List<EncodedChunk> {
    val bytes = ENVELOPE_OVERHEAD_BYTES + batch.sumOf { it.byteSize } + (batch.size - 1).coerceAtLeast(0)
    if (bytes <= AnalyticsClient.SPLIT_THRESHOLD_BYTES) return listOf(Triple(batch, envelope(batch), null))
    if (batch.size == 1) {
        if (bytes > AnalyticsClient.SINGLE_EVENT_MAX_BYTES) {
            AnecticoLog.w("capture event serialized size $bytes exceeds the server's 1 MiB cap")
            return listOf(Triple(batch, null, DeliveryErrorReason.PAYLOAD_TOO_LARGE))
        }
        return listOf(Triple(batch, envelope(batch), null))
    }
    val mid = batch.size / 2
    return splitBatch(batch.subList(0, mid)) + splitBatch(batch.subList(mid, batch.size))
}

private fun baseEvent(
    event: String,
    distinctId: String,
    sessionId: String,
    instant: Long,
    timestamp: (Long) -> String = TimeFmt::rfc3339,
): JSONObject =
    JSONObject().apply {
        put("event", event)
        put("distinct_id", distinctId)
        put("session_id", sessionId)
        put("timestamp", timestamp(instant))
    }

private fun withGroups(
    properties: Map<String, Any?>?,
    groups: Map<String, String>,
    releaseProperties: Map<String, String> = emptyMap(),
): JSONObject? {
    val merged =
        when {
            properties.isNullOrEmpty() && groups.isEmpty() && releaseProperties.isEmpty() -> null
            properties.isNullOrEmpty() -> JSONObject()
            else -> JsonSanitize.obj(properties, canonicalNumbers = true)
        } ?: return null
    for ((key, value) in releaseProperties) if (!merged.has(key)) merged.put(key, value)
    if (groups.isNotEmpty() && !merged.has("\$groups")) merged.put("\$groups", JSONObject(groups))
    return merged
}

internal class AnalyticsWithdrawal(
    val persisted: Boolean,
    val notify: () -> Unit,
)

internal data class TelemetryApplicationSnapshot(
    val distinctId: String,
    val groups: Map<String, String>,
    val personProperties: Map<String, Any?>,
    val generation: Long,
    val consent: Boolean,
    val captureConfigured: Boolean,
)

internal class AnalyticsApplicationAccess(
    val snapshot: () -> TelemetryApplicationSnapshot,
    val available: () -> Boolean,
    val admitExposure: (EvaluationBinding, Map<String, Any?>) -> AnalyticsAdmission,
)

private class TelemetryApplicationState {
    var generation = 0L
    var properties: Map<String, Any?> = emptyMap()
    var onBoundary: (() -> Unit)? = null

    fun changed() {
        generation++
        invalidated()
    }

    fun invalidated() {
        onBoundary?.invoke()
    }
}

internal class AnalyticsAdmission(
    val admitted: Boolean,
    val notify: () -> Unit,
)
