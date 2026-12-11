package com.anectico.sdk

internal sealed interface TransportResult {
    object Success : TransportResult

    data class PartialSuccess(
        val rejected: Long,
        val warning: String,
    ) : TransportResult

    data class Unknown(
        val reason: String,
    ) : TransportResult

    data class Retryable(
        val retryAfterMs: Long?,
    ) : TransportResult

    data class Dropped(
        val status: Int,
    ) : TransportResult
}

internal sealed interface CaptureTransportResult {
    class Response(
        val status: Int,
        val body: ByteArray,
        val retryAfterMs: Long? = null,
    ) : CaptureTransportResult

    data class Retryable(
        val retryAfterMs: Long? = null,
        val failure: String? = null,
    ) : CaptureTransportResult
}

internal interface Transport {
    fun sendCapture(bodyJson: String): CaptureTransportResult

    fun sendOtlp(bodyJson: String): TransportResult

    fun canSendOtlpLogs(): Boolean = true

    fun sendOtlpLogs(bodyJson: String): TransportResult = sendOtlp(bodyJson)
}
