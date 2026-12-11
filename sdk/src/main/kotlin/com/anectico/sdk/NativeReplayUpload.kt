@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

@ExperimentalReplayApi
public enum class ReplayUploadStatus { ACCEPTED, RETRY, REFUSED, CANCELLED }

@ExperimentalReplayApi
@ConsistentCopyVisibility
public data class ReplayUploadOutcome internal constructor(
    public val status: ReplayUploadStatus,
    public val reason: String,
    public val httpStatus: Int? = null,
    public val retryAfterMs: Long? = null,
)

internal data class ReplayRequest(
    val endpoint: String,
    val apiKey: String,
    val path: String,
    val body: ByteArray? = null,
    val remainingLifetimeMs: Long = 5000,
)

internal fun interface ReplayTransport {
    fun execute(
        request: ReplayRequest,
        cancellation: ApplicationCancellation,
    ): ApplicationResponse
}
