package com.anectico.sdk

import org.json.JSONObject

public class FlushStatus(
    public val value: String,
) {
    override fun equals(other: Any?): Boolean = other is FlushStatus && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    public companion object {
        @JvmField
        public val ACCEPTED: FlushStatus = FlushStatus("accepted")

        @JvmField
        public val PENDING: FlushStatus = FlushStatus("pending")

        @JvmField
        public val REJECTED: FlushStatus = FlushStatus("rejected")

        @JvmField
        public val UNKNOWN: FlushStatus = FlushStatus("unknown")
    }
}

public class SignalFlushResult private constructor(
    public val accepted: Long,
    public val rejected: Long,
    public val pending: Long,
    public val unknown: Long,
    public val sampled: Long,
    warnings: List<String>,
    public val unavailableReason: String?,
) {
    public val warnings: List<String> = java.util.Collections.unmodifiableList(ArrayList(warnings))

    public val status: FlushStatus
        get() =
            when {
                unavailableReason != null -> FlushStatus.UNKNOWN
                pending > 0 -> FlushStatus.PENDING
                unknown > 0 -> FlushStatus.UNKNOWN
                rejected > 0 -> FlushStatus.REJECTED
                else -> FlushStatus.ACCEPTED
            }

    internal fun unavailable(reason: String): SignalFlushResult =
        SignalFlushResult(accepted, rejected, pending, unknown, sampled, warnings, reason)

    internal fun toMap(): Map<String, Any?> =
        mapOf(
            "status" to status.value,
            "accepted" to accepted,
            "rejected" to rejected,
            "pending" to pending,
            "unknown" to unknown,
            "sampled" to sampled,
            "warnings" to warnings,
            "unavailableReason" to unavailableReason,
        )

    private fun fields(): List<Any?> =
        listOf(accepted, rejected, pending, unknown, sampled, warnings, unavailableReason)

    override fun equals(other: Any?): Boolean = other is SignalFlushResult && other.fields() == fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String =
        "SignalFlushResult(status=$status, accepted=$accepted, rejected=$rejected, pending=$pending, " +
            "unknown=$unknown, sampled=$sampled, unavailableReason=$unavailableReason)"

    internal companion object {
        operator fun invoke(
            accepted: Long = 0,
            rejected: Long = 0,
            pending: Long = 0,
            unknown: Long = 0,
            sampled: Long = 0,
            warnings: List<String> = emptyList(),
            unavailableReason: String? = null,
        ): SignalFlushResult =
            SignalFlushResult(accepted, rejected, pending, unknown, sampled, warnings, unavailableReason)
    }
}

public class FlushResult internal constructor(
    public val productEvents: SignalFlushResult,
    public val logs: SignalFlushResult,
    public val traces: SignalFlushResult,
) {
    public val accepted: Long get() = productEvents.accepted + logs.accepted + traces.accepted
    public val dropped: Long get() = productEvents.rejected + logs.rejected + traces.rejected
    public val pending: Long get() = productEvents.pending + logs.pending + traces.pending

    internal fun toMap(): Map<String, Any?> =
        mapOf(
            "productEvents" to productEvents.toMap(),
            "logs" to logs.toMap(),
            "traces" to traces.toMap(),
        )

    override fun equals(other: Any?): Boolean =
        other is FlushResult && other.productEvents == productEvents && other.logs == logs && other.traces == traces

    override fun hashCode(): Int = listOf(productEvents, logs, traces).hashCode()

    override fun toString(): String = "FlushResult(productEvents=$productEvents, logs=$logs, traces=$traces)"

    internal companion object {
        fun unavailable(): FlushResult {
            val unavailable = SignalFlushResult(unavailableReason = "not_configured")
            return FlushResult(unavailable, unavailable, unavailable)
        }
    }
}

public class ErrorCaptureOutcome(
    public val value: String,
) {
    override fun equals(other: Any?): Boolean = other is ErrorCaptureOutcome && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    public companion object {
        @JvmField
        public val SAMPLED: ErrorCaptureOutcome = ErrorCaptureOutcome("sampled")

        @JvmField
        public val QUEUED: ErrorCaptureOutcome = ErrorCaptureOutcome("queued")

        @JvmField
        public val REJECTED: ErrorCaptureOutcome = ErrorCaptureOutcome("rejected")

        @JvmField
        public val UNKNOWN: ErrorCaptureOutcome = ErrorCaptureOutcome("unknown")
    }
}

public class ErrorCaptureReason(
    public val value: String,
) {
    override fun equals(other: Any?): Boolean = other is ErrorCaptureReason && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    public companion object {
        @JvmField
        public val NOT_CONFIGURED: ErrorCaptureReason = ErrorCaptureReason("not_configured")

        @JvmField
        public val CLIENT_SAMPLING: ErrorCaptureReason = ErrorCaptureReason("client_sampling")

        @JvmField
        public val DURABLE_SPOOL: ErrorCaptureReason = ErrorCaptureReason("durable_spool")

        @JvmField
        public val EMPTY_MESSAGE: ErrorCaptureReason = ErrorCaptureReason("empty_message")

        @JvmField
        public val INVALID_ERROR_PAYLOAD: ErrorCaptureReason = ErrorCaptureReason("invalid_error_payload")

        @JvmField
        public val SPOOL_WRITE_FAILED: ErrorCaptureReason = ErrorCaptureReason("spool_write_failed")

        @JvmField
        public val QUEUE_ADMISSION_FAILED: ErrorCaptureReason = ErrorCaptureReason("queue_admission_failed")
    }
}

public class ErrorCaptureResult internal constructor(
    public val errorId: String?,
    public val outcome: ErrorCaptureOutcome,
    reason: String? = null,
) {
    public val reason: ErrorCaptureReason? = reason?.let(::ErrorCaptureReason)

    internal fun toMap(): Map<String, Any?> =
        mapOf("errorId" to errorId, "outcome" to outcome.value, "reason" to reason?.value)

    override fun equals(other: Any?): Boolean =
        other is ErrorCaptureResult && other.errorId == errorId && other.outcome == outcome && other.reason == reason

    override fun hashCode(): Int = listOf(errorId, outcome, reason).hashCode()

    override fun toString(): String = "ErrorCaptureResult(errorId=$errorId, outcome=$outcome, reason=$reason)"

    internal companion object {
        fun unavailable(): ErrorCaptureResult = ErrorCaptureResult(null, ErrorCaptureOutcome.REJECTED, "not_configured")
    }
}

internal class OtlpDeliveryOutcomes {
    private val lock = Any()
    private var accepted = 0L
    private var rejected = 0L
    private var unknown = 0L
    private var sampled = 0L
    private var queuedWork = 0
    private var unavailableReason: String? = null
    private var uncertainReason: String? = null
    private val warnings = ArrayDeque<String>()

    fun enqueue() = synchronized(lock) { queuedWork++ }

    fun completed() = synchronized(lock) { queuedWork-- }

    fun sampled() = synchronized(lock) { sampled++ }

    fun unavailable(reason: String?) =
        synchronized(lock) {
            unavailableReason = reason
            if (reason != null) warn(reason)
        }

    fun reject(
        reason: String,
        count: Int = 1,
    ) = synchronized(lock) {
        if (count == 0) return@synchronized
        rejected += count
        warn(reason)
    }

    fun uncertain(reason: String) =
        synchronized(lock) {
            uncertainReason = reason
            warn(reason)
        }

    fun record(
        result: TransportResult,
        count: Int,
    ) = synchronized(lock) {
        when (result) {
            TransportResult.Success -> accepted += count
            is TransportResult.PartialSuccess -> {
                if (result.rejected in 0..count.toLong()) {
                    accepted += count - result.rejected
                    rejected += result.rejected
                    warn(result.warning)
                } else {
                    unknown += count
                    warn("invalid_otlp_rejected_count")
                }
            }
            is TransportResult.Unknown -> {
                unknown += count
                warn(result.reason)
            }
            is TransportResult.Dropped -> {
                rejected += count
                warn("http_${result.status}")
            }
            is TransportResult.Retryable -> Unit
        }
    }

    fun checkpoint(pending: Int): SignalFlushResult =
        synchronized(lock) {
            val result =
                SignalFlushResult(
                    accepted,
                    rejected,
                    (pending + queuedWork).toLong(),
                    unknown,
                    sampled,
                    warnings.toList(),
                    unavailableReason ?: uncertainReason,
                )
            accepted = 0
            rejected = 0
            unknown = 0
            sampled = 0
            warnings.clear()
            uncertainReason = null
            result
        }

    private fun warn(value: String) {
        if (value.isEmpty()) return
        if (warnings.size == MAX_WARNINGS) warnings.removeFirst()
        warnings.addLast(value)
    }

    companion object {
        private const val MAX_WARNINGS = 8
    }
}

internal class ObservedOtlpTransport(
    private val delegate: Transport,
    val traces: OtlpDeliveryOutcomes,
    val logs: OtlpDeliveryOutcomes,
) : Transport {
    override fun sendCapture(bodyJson: String) = delegate.sendCapture(bodyJson)

    override fun sendOtlp(bodyJson: String): TransportResult =
        delegate.sendOtlp(bodyJson).also {
            traces.record(it, otlpRecordCount(bodyJson, "resourceSpans", "scopeSpans", "spans") ?: 0)
        }

    override fun canSendOtlpLogs(): Boolean = delegate.canSendOtlpLogs()

    override fun sendOtlpLogs(bodyJson: String): TransportResult = delegate.sendOtlpLogs(bodyJson)
}

internal fun otlpRecordCount(
    body: String,
    resource: String,
    scope: String,
    records: String,
): Int? =
    runCatching {
        val resources = JSONObject(body).getJSONArray(resource)
        var count = 0
        for (i in 0 until resources.length()) {
            val scopes = resources.getJSONObject(i).getJSONArray(scope)
            for (j in 0 until scopes.length()) {
                count = Math.addExact(count, scopes.getJSONObject(j).getJSONArray(records).length())
            }
        }
        count
    }.getOrNull()
