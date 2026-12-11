@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

public enum class AnecticoLogLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR,
    OFF,
}

public class AnecticoOptions private constructor(
    builder: Builder,
) {
    public val apiKey: String = builder.apiKey
    public val captureApiKey: String? = builder.captureApiKey
    public val deliveryApiKey: String? = builder.deliveryApiKey
    public val projectId: String? = builder.projectId
    public val endpoint: String? = builder.endpoint
    public val environment: String? = builder.environment
    public val release: String? = builder.release
    public val dist: String? = builder.dist
    public val serviceName: String? = builder.serviceName
    public val flushAt: Int = builder.flushAt
    public val flushInterval: Duration = builder.flushInterval
    public val flushIntervalMillis: Long get() = flushInterval.inWholeMilliseconds
    public val maxQueueSize: Int = builder.maxQueueSize
    public val maxStackTraceFrames: Int = builder.maxStackTraceFrames
    public val breadcrumbCapacity: Int = builder.breadcrumbCapacity
    public val errorsSampleRate: Double = builder.errorsSampleRate
    public val enableCrashReporting: Boolean = builder.enableCrashReporting
    public val logLevel: AnecticoLogLevel = builder.logLevel

    @ExperimentalReplayApi
    public val replayApiKey: String? = builder.replayApiKey

    @ExperimentalReplayApi
    public val nativeReplay: NativeReplayOptions? = builder.nativeReplay

    internal val surveyScreenPaths: Map<String, String> = ApplicationProtocol.immutableMap(builder.surveyScreenPaths)

    internal val distribution: SdkDistribution? = builder.distribution

    @OptIn(ExperimentalReplayApi::class)
    internal fun toBuilder(): Builder =
        Builder(apiKey).also {
            it.captureApiKey = captureApiKey
            it.deliveryApiKey = deliveryApiKey
            it.projectId = projectId
            it.endpoint = endpoint
            it.environment = environment
            it.release = release
            it.dist = dist
            it.serviceName = serviceName
            it.flushAt = flushAt
            it.flushInterval = flushInterval
            it.maxQueueSize = maxQueueSize
            it.maxStackTraceFrames = maxStackTraceFrames
            it.breadcrumbCapacity = breadcrumbCapacity
            it.errorsSampleRate = errorsSampleRate
            it.enableCrashReporting = enableCrashReporting
            it.logLevel = logLevel
            it.replayApiKey = replayApiKey
            it.nativeReplay = nativeReplay
            it.surveyScreenPaths = surveyScreenPaths
            it.distribution = distribution
        }

    internal fun with(block: Builder.() -> Unit): AnecticoOptions = toBuilder().apply(block).build()

    public class Builder(
        public val apiKey: String,
    ) {
        public var captureApiKey: String? = null
        public var deliveryApiKey: String? = null
        public var projectId: String? = null
        public var endpoint: String? = null
        public var environment: String? = null
        public var release: String? = null
        public var dist: String? = null
        public var serviceName: String? = null
        public var flushAt: Int = 20
        public var flushInterval: Duration = 5.seconds
        public var maxQueueSize: Int = 10_000
        public var maxStackTraceFrames: Int = 50
        public var breadcrumbCapacity: Int = 100
        public var errorsSampleRate: Double = 1.0
        public var enableCrashReporting: Boolean = true
        public var logLevel: AnecticoLogLevel = AnecticoLogLevel.WARN

        @ExperimentalReplayApi
        public var replayApiKey: String? = null

        @ExperimentalReplayApi
        public var nativeReplay: NativeReplayOptions? = null

        internal var surveyScreenPaths: Map<String, String> = emptyMap()

        internal var distribution: SdkDistribution? = null

        public fun captureApiKey(value: String?): Builder = apply { captureApiKey = value }

        public fun deliveryApiKey(value: String?): Builder = apply { deliveryApiKey = value }

        public fun projectId(value: String?): Builder = apply { projectId = value }

        public fun endpoint(value: String?): Builder = apply { endpoint = value }

        public fun environment(value: String?): Builder = apply { environment = value }

        public fun release(value: String?): Builder = apply { release = value }

        public fun dist(value: String?): Builder = apply { dist = value }

        public fun serviceName(value: String?): Builder = apply { serviceName = value }

        public fun flushAt(value: Int): Builder = apply { flushAt = value }

        public fun flushIntervalMillis(value: Long): Builder = apply { flushInterval = value.milliseconds }

        public fun maxQueueSize(value: Int): Builder = apply { maxQueueSize = value }

        public fun maxStackTraceFrames(value: Int): Builder = apply { maxStackTraceFrames = value }

        public fun breadcrumbCapacity(value: Int): Builder = apply { breadcrumbCapacity = value }

        public fun errorsSampleRate(value: Double): Builder = apply { errorsSampleRate = value }

        public fun enableCrashReporting(value: Boolean): Builder = apply { enableCrashReporting = value }

        public fun logLevel(value: AnecticoLogLevel): Builder = apply { logLevel = value }

        @ExperimentalReplayApi
        public fun replayApiKey(value: String?): Builder = apply { replayApiKey = value }

        @ExperimentalReplayApi
        public fun nativeReplay(value: NativeReplayOptions?): Builder = apply { nativeReplay = value }

        public fun build(): AnecticoOptions = AnecticoOptions(this)
    }

    @OptIn(ExperimentalReplayApi::class)
    internal fun resolvedEndpoint(): String {
        endpoint?.let { configured ->
            val parsed = runCatching { URI(configured) }.getOrNull()
            require(
                parsed != null &&
                    parsed.isAbsolute &&
                    parsed.host?.isNotBlank() == true &&
                    parsed.scheme.lowercase() in setOf("http", "https") &&
                    parsed.userInfo == null &&
                    parsed.query == null &&
                    parsed.fragment == null,
            ) { "endpoint must be an absolute HTTP(S) URL without userinfo, query, or fragment" }
            return configured.trimEnd('/')
        }
        val regions = listOfNotNull(apiKey, captureApiKey, deliveryApiKey, replayApiKey).mapNotNull(::keyRegion).toSet()
        require(regions.size == 1) {
            if (regions.isEmpty()) {
                "endpoint is required when no key carries a region prefix (an_<region>_)"
            } else {
                "keys name different regions; pass endpoint explicitly"
            }
        }
        return regionEndpoint(regions.single())
    }

    @OptIn(ExperimentalReplayApi::class)
    internal fun validate() {
        require(apiKey.isNotBlank()) { "apiKey is required" }
        val endpoint = resolvedEndpoint()
        captureApiKey?.let {
            require(ApiKey.isValid(it)) { "captureApiKey must be an issued Anectico API key" }
            require(it != apiKey) { "captureApiKey must differ from apiKey" }
        }
        deliveryApiKey?.let {
            require(ApiKey.isValid(it) && it != apiKey && it != captureApiKey) {
                "deliveryApiKey must be a valid, separately issued client delivery key"
            }
            ApplicationProtocol.project(requireNotNull(projectId) { "deliveryApiKey requires projectId" })
        }
        environment?.let { require(it.toByteArray().size <= 200) { "environment must be at most 200 UTF-8 bytes" } }
        ApplicationProtocol.screenPaths(surveyScreenPaths)
        nativeReplay?.let { replay ->
            val replayKey = replayApiKey
            val project = projectId
            require(captureApiKey != null && replayKey != null && project != null) {
                "native replay needs projectId, replayApiKey and a separate captureApiKey"
            }
            require(replayKey != deliveryApiKey) { "replayApiKey must be separately provisioned" }
            replay.validate(endpoint, project, replayKey, captureApiKey, apiKey)
        }
        require(flushAt > 0) { "flushAt must be positive" }
        require(!flushInterval.isNegative()) { "flushInterval must be non-negative" }
        require(maxStackTraceFrames >= 0) { "maxStackTraceFrames must be non-negative" }
        require(breadcrumbCapacity > 0) { "breadcrumbCapacity must be positive" }
        require(maxQueueSize > 0) { "maxQueueSize must be positive" }
        require(errorsSampleRate.isFinite() && errorsSampleRate in 0.0..1.0) {
            "errorsSampleRate must be finite and between 0 and 1"
        }
    }

    internal companion object {
        private val KEY_REGION = Regex("^an_([a-z]{2}[0-9]?)_[A-Za-z0-9]{43}$")

        fun keyRegion(key: String): String? = KEY_REGION.matchEntire(key)?.groupValues?.get(1)

        fun regionEndpoint(region: String): String =
            if (region == "eu") "https://ingest.anectico.com" else "https://ingest.$region.anectico.com"
    }
}

internal class DeliveryConfiguration(
    val endpoint: String,
    val projectId: String,
    val deliveryApiKey: String,
    surveyScreenPaths: Map<String, String> = emptyMap(),
) {
    @Volatile
    var surveyScreenPaths: Map<String, String> = ApplicationProtocol.immutableMap(surveyScreenPaths)
}

@Suppress("LongParameterList")
internal class ResolvedConfig(
    val apiKey: String,
    val captureApiKey: String?,
    val endpoint: String,
    val resource: ResourceAttributes,
    val flushAt: Int,
    val flushIntervalMs: Long,
    val maxStackTraceFrames: Int,
    val breadcrumbCapacity: Int,
    val maxQueueSize: Int,
    val errorSampleRate: Double,
    val enableCrashReporting: Boolean,
    val logLevel: AnecticoLogLevel,
    val delivery: DeliveryConfiguration? = null,
    val nativeReplay: NativeReplayOptions? = null,
    val projectId: String? = null,
    val replayApiKey: String? = null,
) {
    internal companion object {
        @OptIn(ExperimentalReplayApi::class)
        fun resolve(
            options: AnecticoOptions,
            applicationId: String,
            appVersionName: String?,
            runtime: AndroidRuntimeContext = AndroidRuntimeContext(),
        ): ResolvedConfig {
            options.validate()
            val endpoint = options.resolvedEndpoint()
            val serviceName = options.serviceName?.takeIf { it.isNotBlank() } ?: applicationId
            val release = options.release?.takeIf { it.isNotBlank() }.orEmpty()
            val delivery =
                options.deliveryApiKey?.let {
                    DeliveryConfiguration(endpoint, requireNotNull(options.projectId), it, options.surveyScreenPaths)
                }
            return ResolvedConfig(
                apiKey = options.apiKey,
                captureApiKey = options.captureApiKey,
                endpoint = endpoint,
                resource =
                    ResourceAttributes(
                        serviceName = serviceName,
                        serviceVersion = release,
                        environment = options.environment?.takeIf { it.isNotBlank() }.orEmpty(),
                        release = release,
                        dist = options.dist.orEmpty(),
                        appBuild = runtime.appBuild,
                        deviceManufacturer = runtime.deviceManufacturer,
                        deviceModel = runtime.deviceModel,
                        osName = runtime.osName,
                        osVersion = runtime.osVersion,
                        appVersion = appVersionName.orEmpty(),
                        distroName = options.distribution?.name.orEmpty(),
                        distroVersion = options.distribution?.version.orEmpty(),
                    ),
                flushAt = options.flushAt,
                flushIntervalMs = options.flushInterval.inWholeMilliseconds,
                maxStackTraceFrames = options.maxStackTraceFrames,
                breadcrumbCapacity = options.breadcrumbCapacity,
                maxQueueSize = options.maxQueueSize,
                errorSampleRate = options.errorsSampleRate,
                enableCrashReporting = options.enableCrashReporting,
                logLevel = options.logLevel,
                delivery = delivery,
                nativeReplay =
                    options.nativeReplay?.bound(
                        endpoint,
                        requireNotNull(options.projectId),
                        requireNotNull(options.replayApiKey),
                    ),
                projectId = options.projectId,
                replayApiKey = options.replayApiKey,
            )
        }
    }
}

internal data class AndroidRuntimeContext(
    val appBuild: String = "",
    val deviceManufacturer: String = "",
    val deviceModel: String = "",
    val osName: String = "Android",
    val osVersion: String = "",
)

internal data class SdkDistribution(
    val name: String,
    val version: String,
)

internal data class ResourceAttributes(
    val serviceName: String,
    val serviceVersion: String,
    val environment: String,
    val release: String,
    val dist: String,
    val appBuild: String = "",
    val deviceManufacturer: String = "",
    val deviceModel: String = "",
    val osName: String = "Android",
    val osVersion: String = "",
    val appVersion: String = serviceVersion,
    val distroName: String = "",
    val distroVersion: String = "",
) {
    val sdkName: String = SDK_NAME
    val sdkVersion: String = SDK_VERSION
    val sdkLanguage: String = "kotlin"
    val osType: String = "android"

    fun lifecycleContext(): LifecycleContext =
        LifecycleContext(
            release = release,
            appVersion = appVersion,
            appBuild = appBuild.ifBlank { dist },
            platform = osType,
            osName = osName,
            osVersion = osVersion,
            deviceFamily = deviceModel.ifBlank { deviceManufacturer },
        )

    internal companion object {
        const val SDK_NAME = ANECTICO_SDK_NAME
        const val SDK_VERSION = ANECTICO_SDK_VERSION
    }
}
