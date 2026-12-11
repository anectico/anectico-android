package com.anectico.sdk

public class DeliveryErrorReason(
    public val value: String,
) {
    override fun equals(other: Any?): Boolean = other is DeliveryErrorReason && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    internal val code: String get() = value

    public companion object {
        @JvmField
        public val INVALID_EVENT: DeliveryErrorReason = DeliveryErrorReason("invalid_event")

        @JvmField
        public val QUOTA_EXCEEDED: DeliveryErrorReason = DeliveryErrorReason("quota_exceeded")

        @JvmField
        public val MIXED_REJECTION: DeliveryErrorReason = DeliveryErrorReason("mixed_rejection")

        @JvmField
        public val BAD_REQUEST: DeliveryErrorReason = DeliveryErrorReason("bad_request")

        @JvmField
        public val UNAUTHORIZED: DeliveryErrorReason = DeliveryErrorReason("unauthorized")

        @JvmField
        public val FORBIDDEN: DeliveryErrorReason = DeliveryErrorReason("forbidden")

        @JvmField
        public val NOT_FOUND: DeliveryErrorReason = DeliveryErrorReason("not_found")

        @JvmField
        public val PAYLOAD_TOO_LARGE: DeliveryErrorReason = DeliveryErrorReason("payload_too_large")

        @JvmField
        public val UNPROCESSABLE: DeliveryErrorReason = DeliveryErrorReason("unprocessable")

        @JvmField
        public val REJECTED: DeliveryErrorReason = DeliveryErrorReason("rejected")

        @JvmField
        public val QUEUE_OVERFLOW: DeliveryErrorReason = DeliveryErrorReason("queue_overflow")

        @JvmField
        public val NOT_SERIALIZABLE: DeliveryErrorReason = DeliveryErrorReason("not_serializable")

        @JvmField
        public val COLLECTION_DISABLED: DeliveryErrorReason = DeliveryErrorReason("collection_disabled")

        @JvmField
        public val RETRY_PENDING: DeliveryErrorReason = DeliveryErrorReason("retry_pending")

        @JvmField
        public val UNCERTAIN: DeliveryErrorReason = DeliveryErrorReason("uncertain")

        @JvmField
        public val UNREACHABLE: DeliveryErrorReason = DeliveryErrorReason("unreachable")

        internal fun forStatus(status: Int): DeliveryErrorReason =
            when (status) {
                HTTP_BAD_REQUEST -> BAD_REQUEST
                HTTP_UNAUTHORIZED -> UNAUTHORIZED
                HTTP_FORBIDDEN -> FORBIDDEN
                HTTP_NOT_FOUND -> NOT_FOUND
                HTTP_PAYLOAD_TOO_LARGE -> PAYLOAD_TOO_LARGE
                HTTP_UNPROCESSABLE -> UNPROCESSABLE
                else -> REJECTED
            }

        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_PAYLOAD_TOO_LARGE = 413
        private const val HTTP_UNPROCESSABLE = 422
    }
}

public class DeliveryError internal constructor(
    public val status: Int,
    public val dropped: Int,
    public val reason: DeliveryErrorReason,
) {
    override fun equals(other: Any?): Boolean =
        other is DeliveryError && other.status == status && other.dropped == dropped && other.reason == reason

    override fun hashCode(): Int = listOf(status, dropped, reason).hashCode()

    override fun toString(): String = "DeliveryError(status=$status, dropped=$dropped, reason=$reason)"
}

public class AnalyticsStats internal constructor(
    public val recorded: Long,
    public val delivered: Long,
    public val dropped: Long,
    public val queued: Long,
) {
    override fun equals(other: Any?): Boolean =
        other is AnalyticsStats &&
            other.recorded == recorded &&
            other.delivered == delivered &&
            other.dropped == dropped &&
            other.queued == queued

    override fun hashCode(): Int = listOf(recorded, delivered, dropped, queued).hashCode()

    override fun toString(): String =
        "AnalyticsStats(recorded=$recorded, delivered=$delivered, dropped=$dropped, queued=$queued)"
}

public fun interface DeliveryErrorListener {
    public fun onDeliveryError(error: DeliveryError)
}

public fun interface EventOutcomeListener {
    public fun onEventOutcome(outcome: EventOutcome)
}

internal class DeliveryOutcomes {
    @Volatile
    var onDeliveryError: ((DeliveryError) -> Unit)? = null

    private val lock = Any()
    private var recorded = 0L
    private var delivered = 0L
    private var dropped = 0L

    fun recorded(count: Int) {
        if (count > 0) synchronized(lock) { recorded += count }
    }

    fun delivered(count: Int) {
        if (count > 0) synchronized(lock) { delivered += count }
    }

    fun snapshot(): AnalyticsStats =
        synchronized(lock) {
            AnalyticsStats(
                recorded = recorded,
                delivered = delivered,
                dropped = dropped,
                queued = recorded - delivered - dropped,
            )
        }

    fun drop(
        status: Int,
        count: Int,
        reason: DeliveryErrorReason = DeliveryErrorReason.forStatus(status),
    ) {
        if (count <= 0) return
        synchronized(lock) { dropped += count }
        val events = if (count == 1) "1 event" else "$count events"
        AnecticoLog.w(
            if (status == 0) {
                "capture dropped $events permanently ($reason)"
            } else {
                "capture returned HTTP $status ($reason); dropped $events permanently"
            },
        )
        val handler = onDeliveryError ?: return
        runCatching { handler(DeliveryError(status, count, reason)) }
            .onFailure { AnecticoLog.w("onDeliveryError handler threw; ignoring", it) }
    }

    fun unreachable(
        failures: Int,
        failure: String?,
    ) {
        AnecticoLog.w(
            "capture endpoint unreachable after $failures consecutive attempts with no HTTP response " +
                "(last error: ${failure ?: "unknown"}); events stay queued and keep retrying",
        )
        val handler = onDeliveryError ?: return
        runCatching { handler(DeliveryError(0, 0, DeliveryErrorReason.UNREACHABLE)) }
            .onFailure { AnecticoLog.w("onDeliveryError handler threw; ignoring", it) }
    }
}
