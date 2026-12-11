package com.anectico.sdk

import kotlin.random.Random

internal object RetryBackoff {
    const val JITTER_SPAN_CAP_MS = 60_000L
    const val MAX_COUNTED_FAILURES = 64
    private const val MAX_SHIFT = 20

    fun exponentialMs(
        failures: Int,
        baseMs: Long,
        maxMs: Long,
    ): Long = minOf(maxMs, baseMs shl (failures - 1).coerceIn(0, MAX_SHIFT))

    fun withJitter(
        delayMs: Long,
        random: () -> Double,
    ): Long {
        val base = delayMs.coerceAtLeast(0L)
        val jitter = (random().coerceIn(0.0, 1.0) * minOf(base, JITTER_SPAN_CAP_MS) / 2).toLong()
        return if (base > Long.MAX_VALUE - jitter) Long.MAX_VALUE else base + jitter
    }

    fun delayMs(
        failures: Int,
        hintMs: Long?,
        baseMs: Long,
        maxMs: Long,
        random: () -> Double,
    ): Long = withJitter(maxOf(exponentialMs(failures, baseMs, maxMs), hintMs ?: 0L), random)

    fun applicationDelayMs(
        failures: Int,
        hintMs: Long?,
        random: () -> Double,
    ): Long =
        delayMs(
            failures,
            hintMs?.coerceAtMost(BackoffGate.MAX_DELAY_MS),
            BackoffGate.BASE_DELAY_MS,
            BackoffGate.MAX_DELAY_MS,
            random,
        )
}

internal class BackoffGate(
    private val random: () -> Double = { Random.nextDouble() },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var consecutiveFailures = 0
    private var notBeforeMs = 0L

    @Synchronized
    fun shouldAttempt(): Boolean = now() >= notBeforeMs

    @Synchronized
    fun recordFailure(retryAfterMs: Long?) {
        consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(RetryBackoff.MAX_COUNTED_FAILURES)
        val delay = RetryBackoff.delayMs(consecutiveFailures, retryAfterMs, BASE_DELAY_MS, MAX_DELAY_MS, random)
        val instant = now()
        notBeforeMs = if (instant > Long.MAX_VALUE - delay) Long.MAX_VALUE else instant + delay
    }

    @Synchronized
    fun recordSuccess() {
        consecutiveFailures = 0
        notBeforeMs = 0L
    }

    companion object {
        const val BASE_DELAY_MS = 1_000L
        const val MAX_DELAY_MS = 60_000L
    }
}

internal class GatedTransport(
    private val inner: Transport,
    private val captureGate: BackoffGate = BackoffGate(random = { 0.0 }),
    private val otlpGate: BackoffGate = BackoffGate(),
    private val logsGate: BackoffGate = BackoffGate(),
) : Transport {
    override fun sendCapture(bodyJson: String): CaptureTransportResult {
        if (!captureGate.shouldAttempt()) return CaptureTransportResult.Retryable()
        val result =
            runCatching { inner.sendCapture(bodyJson) }
                .getOrElse { CaptureTransportResult.Retryable(failure = it.message ?: it.javaClass.simpleName) }
        when (result) {
            is CaptureTransportResult.Response -> if (result.status in 200..299) captureGate.recordSuccess()
            is CaptureTransportResult.Retryable ->
                captureGate.recordFailure(result.retryAfterMs?.coerceIn(1000, 60000))
        }
        return result
    }

    override fun sendOtlp(bodyJson: String): TransportResult = gated(otlpGate) { inner.sendOtlp(bodyJson) }

    override fun canSendOtlpLogs(): Boolean = logsGate.shouldAttempt() && inner.canSendOtlpLogs()

    override fun sendOtlpLogs(bodyJson: String): TransportResult = gated(logsGate) { inner.sendOtlpLogs(bodyJson) }

    private fun gated(
        gate: BackoffGate,
        send: () -> TransportResult,
    ): TransportResult {
        if (!gate.shouldAttempt()) {
            return TransportResult.Retryable(retryAfterMs = null)
        }
        val result =
            runCatching(send).getOrElse {
                AnecticoLog.e("transport threw; treating as retryable", it)
                TransportResult.Retryable(retryAfterMs = null)
            }
        when (result) {
            TransportResult.Success,
            is TransportResult.PartialSuccess,
            is TransportResult.Unknown,
            ->
                gate
                    .recordSuccess()
            is TransportResult.Dropped -> Unit
            is TransportResult.Retryable -> gate.recordFailure(result.retryAfterMs)
        }
        return result
    }
}
