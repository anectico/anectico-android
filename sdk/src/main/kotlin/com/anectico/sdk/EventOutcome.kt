package com.anectico.sdk

public class EventOutcome internal constructor(
    public val messageId: String,
    public val event: String,
    outcome: String,
    reason: String,
    public val status: Int,
    public val field: String = "",
    public val rule: String = "",
) {
    public class Outcome(
        public val value: String,
    ) {
        override fun equals(other: Any?): Boolean = other is Outcome && other.value == value

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = value

        public companion object {
            @JvmField
            public val QUEUED: Outcome = Outcome("queued")

            @JvmField
            public val REJECTED: Outcome = Outcome("rejected")

            @JvmField
            public val DROPPED: Outcome = Outcome("dropped")

            @JvmField
            public val UNKNOWN: Outcome = Outcome("unknown")
        }
    }

    public val outcome: Outcome = Outcome(outcome)
    public val reason: DeliveryErrorReason? = reason.takeIf { it.isNotEmpty() }?.let(::DeliveryErrorReason)

    override fun equals(other: Any?): Boolean =
        other is EventOutcome &&
            other.messageId == messageId &&
            other.event == event &&
            other.outcome == outcome &&
            other.reason == reason &&
            other.status == status &&
            other.field == field &&
            other.rule == rule

    override fun hashCode(): Int = listOf(messageId, event, outcome, reason, status, field, rule).hashCode()

    override fun toString(): String =
        "EventOutcome(messageId=$messageId, event=$event, outcome=$outcome, reason=$reason, status=$status, " +
            "field=$field, rule=$rule)"
}

internal class EventOutcomeReporter(
    private val executor: java.util.concurrent.Executor,
    @Volatile var handler: ((EventOutcome) -> Unit)?,
) {
    fun report(
        id: String,
        event: String,
        outcome: String,
        reason: String,
        status: Int = 0,
        refusal: Pair<String, String>? = null,
    ) {
        val callback = handler ?: return
        val value = EventOutcome(id, event, outcome, reason, status, refusal?.first ?: "", refusal?.second ?: "")
        runCatching { executor.execute { runCatching { callback(value) } } }
    }

    fun discarded(
        events: List<EncodedAnalyticsEvent>,
        reason: DeliveryErrorReason,
    ) {
        events.forEach { event ->
            val uncertain = reason == DeliveryErrorReason.COLLECTION_DISABLED && event.retryPending
            report(
                event.messageId,
                event.eventName,
                if (uncertain) "unknown" else "dropped",
                if (uncertain) "retry_pending" else reason.code,
            )
        }
    }
}
