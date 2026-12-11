@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import java.net.URI
import java.security.MessageDigest
import kotlin.random.Random

@ExperimentalReplayApi
public data class NativeReplayLimits(
    public val framesPerSecond: Int = 2,
    public val eventsPerSecond: Int = 20,
    public val nodesPerFrame: Int = 256,
    public val nodeDepth: Int = 32,
    public val eventBytes: Int = 65_536,
    public val chunkBytes: Int = 262_144,
    public val spoolBytes: Int = 2_097_152,
    public val spoolChunks: Int = 8,
    public val spoolAgeMs: Int = 60_000,
) {
    internal fun values() =
        listOf(
            framesPerSecond,
            eventsPerSecond,
            nodesPerFrame,
            nodeDepth,
            eventBytes,
            chunkBytes,
            spoolBytes,
            spoolChunks,
            spoolAgeMs,
        )

    internal fun validate(allowZero: Boolean = false) {
        val maxima = listOf(2, 20, 256, 32, 65_536, 262_144, 2_097_152, 8, 60_000)
        require(values().zip(maxima).all { (value, maximum) -> value in (if (allowZero) 0 else 1)..maximum }) {
            "native replay limits exceed the supported maximum"
        }
    }

    internal fun intersect(other: NativeReplayLimits): NativeReplayLimits {
        val v = values().zip(other.values()).map { (a, b) -> minOf(a, b) }
        return NativeReplayLimits(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8])
    }
}

internal enum class ReplaySource(
    val wire: String,
) {
    NATIVE_HIERARCHY("native_hierarchy"),
    EXTERNAL_STRUCTURAL("external_structural"),
}

@ExperimentalReplayApi
public enum class ReplayRefusal {
    DISABLED,
    NO_OWNER,
    NO_CONSENT,
    POLICY_UNAVAILABLE,
    POLICY_EXPIRED,
    WRONG_SOURCE,
    STALE_CONTEXT,
    OUT_OF_ORDER,
    INVALID_STRUCTURE,
    LIMIT,
    SPOOL_UNAVAILABLE,
}

@ExperimentalReplayApi
public sealed class ReplaySubmission {
    @ConsistentCopyVisibility
    public data class Admitted internal constructor(
        public val firstOrdinal: Int,
        public val lastOrdinal: Int,
        public val eventCount: Int,
        public val frameCount: Int,
    ) : ReplaySubmission()

    @ConsistentCopyVisibility
    public data class Refused internal constructor(
        public val reason: ReplayRefusal,
    ) : ReplaySubmission()

    public data object Cancelled : ReplaySubmission()

    public data object Unchanged : ReplaySubmission()
}

internal sealed class ReplayCaptureContext {
    data class Ready(
        val token: String,
        val remainingLifetimeMs: Long,
        val recordingId: String,
        val elapsedMs: Long,
        val nextSourceSequence: Long,
        val monotonicNow: Long = 0,
        val nextAdmissionAt: Long = 0,
        val authorityEpoch: Long = 0,
    ) : ReplayCaptureContext()

    data class Refused(
        val reason: ReplayRefusal,
    ) : ReplayCaptureContext()
}

@ExperimentalReplayApi
public enum class ReplayRecordingState { DISABLED, RECORDING, PAUSED, REFUSED }

@ExperimentalReplayApi
@ConsistentCopyVisibility
public data class ReplayDiagnostics internal constructor(
    public val state: ReplayRecordingState,
    public val reason: ReplayRefusal?,
    public val queuedChunks: Int,
    public val queuedBytes: Int,
    public val lostEvents: Int,
    public val lostFrames: Int,
    public val countsSaturated: Boolean,
    public val lastUpload: ReplayUploadOutcome?,
    public val format: String = "native_structural",
    public val formatVersion: Int = 1,
    public val settingsRevision: String? = null,
)

@ExperimentalReplayApi
public class ReplayPrivacyRule(
    public val adapter: String,
    public val screen: String,
    public val nodeKey: String,
) {
    internal fun validate() {
        require(adapter == "*" || adapter in REPLAY_ADAPTERS) { "invalid replay adapter" }
        require(listOf(screen, nodeKey).all { it == "*" || REPLAY_STATIC_TOKEN.matches(it) }) { "invalid replay rule" }
    }

    internal fun matches(
        adapterId: String,
        screenId: String,
        key: String?,
    ): Boolean =
        (adapter == "*" || adapter == adapterId) &&
            (screen == "*" || screen == screenId) &&
            (nodeKey == "*" || nodeKey == key)

    override fun equals(other: Any?): Boolean =
        other is ReplayPrivacyRule && other.adapter == adapter && other.screen == screen && other.nodeKey == nodeKey

    override fun hashCode(): Int = listOf(adapter, screen, nodeKey).hashCode()

    override fun toString(): String = "ReplayPrivacyRule(adapter=$adapter, screen=$screen, nodeKey=$nodeKey)"
}

@ExperimentalReplayApi
public fun interface ReplayLabelRedactor {
    public fun redact(label: String): String
}

@ExperimentalReplayApi
public class NativeReplayOptions private constructor(
    public val enabled: Boolean,
    public val adapterId: String,
    public val limits: NativeReplayLimits,
    maskRules: List<ReplayPrivacyRule>,
    blockRules: List<ReplayPrivacyRule>,
    declaredLabels: Map<String, String>,
    public val redactLabel: ReplayLabelRedactor,
    internal val source: ReplaySource,
    internal val endpoint: String,
    internal val projectId: String,
    internal val replayApiKey: String,
) {
    public val maskRules: List<ReplayPrivacyRule> = java.util.Collections.unmodifiableList(ArrayList(maskRules))
    public val blockRules: List<ReplayPrivacyRule> = java.util.Collections.unmodifiableList(ArrayList(blockRules))
    public val declaredLabels: Map<String, String> = ApplicationProtocol.immutableMap(declaredLabels)

    public class Builder {
        public var enabled: Boolean = false
        public var adapterId: String = "android_view"
        public var limits: NativeReplayLimits = NativeReplayLimits()
        public var maskRules: List<ReplayPrivacyRule> = emptyList()
        public var blockRules: List<ReplayPrivacyRule> = emptyList()
        public var declaredLabels: Map<String, String> = emptyMap()
        public var redactLabel: ReplayLabelRedactor = ReplayLabelRedactor { it }
        internal var source: ReplaySource = ReplaySource.NATIVE_HIERARCHY

        public fun build(): NativeReplayOptions =
            NativeReplayOptions(
                enabled,
                adapterId,
                limits,
                maskRules,
                blockRules,
                declaredLabels,
                redactLabel,
                source,
                "",
                "",
                "",
            )
    }

    internal fun bound(
        endpoint: String,
        projectId: String,
        replayApiKey: String,
    ): NativeReplayOptions =
        NativeReplayOptions(
            enabled,
            adapterId,
            limits,
            maskRules,
            blockRules,
            declaredLabels,
            redactLabel,
            source,
            endpoint,
            projectId,
            replayApiKey,
        )

    internal fun with(
        enabled: Boolean = this.enabled,
        source: ReplaySource = this.source,
        limits: NativeReplayLimits = this.limits,
    ): NativeReplayOptions =
        NativeReplayOptions(
            enabled,
            adapterId,
            limits,
            maskRules,
            blockRules,
            declaredLabels,
            redactLabel,
            source,
            endpoint,
            projectId,
            replayApiKey,
        )

    internal fun validate(
        endpoint: String,
        projectId: String,
        replayApiKey: String,
        captureKey: String?,
        ingestKey: String? = null,
    ) {
        replayOrigin(endpoint)
        ApplicationProtocol.project(projectId)
        require(projectId != "00000000-0000-0000-0000-000000000000") { "zero replay project" }
        require(ApiKey.isValid(replayApiKey)) { "invalid replayApiKey" }
        require(replayApiKey != captureKey && replayApiKey != ingestKey) { "replay requires a separate replayApiKey" }
        require(adapterId in REPLAY_ADAPTERS) { "unsupported replay adapter" }
        require(
            source != ReplaySource.NATIVE_HIERARCHY || adapterId == "android_view",
        ) { "unsupported hierarchy adapter" }
        limits.validate()
        require(this.maskRules.size <= 50 && this.blockRules.size <= 50 && this.declaredLabels.size <= 50) {
            "too many replay declarations"
        }
        (this.maskRules + this.blockRules).forEach { it.validate() }
        this.declaredLabels.forEach { (key, text) ->
            require(REPLAY_STATIC_TOKEN.matches(key) && REPLAY_LABEL_TEXT.matches(text)) { "invalid replay label" }
        }
    }

    internal fun validate(captureKey: String?) = validate(endpoint, projectId, replayApiKey, captureKey)
}

internal val REPLAY_STATIC_TOKEN = Regex("[a-z][a-z0-9_.-]{0,63}")
internal val REPLAY_LABEL_TEXT = Regex("[A-Za-z][A-Za-z ._-]{0,47}")
internal val REPLAY_ADAPTERS = setOf("android_view", "uikit", "swiftui", "compose", "react_native", "flutter")

internal fun replayOrigin(endpoint: String): String {
    val uri = runCatching { URI(endpoint) }.getOrNull()
    requireNotNull(uri) { "invalid replay origin" }
    require(
        uri.scheme == "https" &&
            !uri.host.isNullOrBlank() &&
            uri.userInfo == null &&
            uri.rawPath.isNullOrEmpty() &&
            uri.query == null &&
            uri.fragment == null &&
            (uri.port == -1 || uri.port in 1..65535),
    ) {
        "replay endpoint must be an HTTPS origin"
    }
    return URI(
        "https",
        null,
        uri.host.lowercase(),
        if (uri.port == 443) -1 else uri.port,
        null,
        null,
        null,
    ).toASCIIString()
}

internal fun replaySha256(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val digits = "0123456789abcdef"
    val result = CharArray(digest.size * 2)
    digest.forEachIndexed { index, byte ->
        val value = byte.toInt() and 255
        result[index * 2] = digits[value ushr 4]
        result[index * 2 + 1] = digits[value and 15]
    }
    return String(result)
}

internal interface ReplayClock {
    fun wallMs(): Long

    fun monotonicMs(): Long

    fun jitter(): Double = Random.nextDouble()
}

internal class SystemReplayClock : ReplayClock {
    override fun wallMs() = System.currentTimeMillis()

    override fun monotonicMs() = System.nanoTime() / 1_000_000
}

internal class ReplaySourcePrivacy internal constructor(
    val adapterId: String,
    val settingsRevision: String,
    masks: List<ReplayPrivacyRule>,
    blocks: List<ReplayPrivacyRule>,
    labelKeys: Set<String>,
    val limits: NativeReplayLimits,
) {
    val maskRules: List<ReplayPrivacyRule> = java.util.Collections.unmodifiableList(ArrayList(masks))
    val blockRules: List<ReplayPrivacyRule> = java.util.Collections.unmodifiableList(ArrayList(blocks))
    val declaredLabelKeys: Set<String> = java.util.Collections.unmodifiableSet(HashSet(labelKeys))
}

@Suppress("LongParameterList")
internal fun bridgeReplayOptions(
    endpoint: String,
    projectId: String,
    replayApiKey: String,
    enabled: Boolean,
    source: ReplaySource,
    adapterId: String,
    maskRules: List<ReplayPrivacyRule> = emptyList(),
    blockRules: List<ReplayPrivacyRule> = emptyList(),
    declaredLabels: Map<String, String> = emptyMap(),
): NativeReplayOptions =
    NativeReplayOptions
        .Builder()
        .also {
            it.enabled = enabled
            it.source = source
            it.adapterId = adapterId
            it.maskRules = maskRules
            it.blockRules = blockRules
            it.declaredLabels = declaredLabels
        }.build()
        .bound(endpoint, projectId, replayApiKey)

internal fun bridgeDeliveryKey(
    flagKey: String?,
    surveyKey: String?,
): String? {
    require(flagKey == null || surveyKey == null || flagKey == surveyKey) {
        "flags and surveys share one deliveryApiKey"
    }
    return flagKey ?: surveyKey
}
