package com.anectico.sdk

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.random.Random

@Suppress("TooManyFunctions")
public class FlagsClient internal constructor(
    private val delivery: DeliveryConfiguration,
    private val analytics: AnalyticsClient,
    private val transport: ApplicationTransport,
    private val nowSubMillisecondNs: () -> Int = { 0 },
    private val exposureEnabled: Boolean = true,
    private val now: () -> Long = System::currentTimeMillis,
    initialGeneration: Long = Random.nextLong(1, Int.MAX_VALUE.toLong()) shl 24,
    private val random: () -> Double = { Random.nextDouble() },
) {
    private class Inputs(
        val personProperties: Map<String, Any?>,
        val groups: Map<String, String>,
    )

    private val lock = analytics.applicationLock
    private val worker = applicationWorker("anectico-flags")
    private var bindingGeneration = initialGeneration
    private var reloadEpoch = 0L
    private var inputs: Inputs? = null
    private var lastKeys: List<String>? = null
    private var document: FlagDecisionDocument? = null
    private var installedBinding: EvaluationBinding? = null
    private var failure: ApplicationFailure? = null
    private var retryNotBeforeMs = Long.MIN_VALUE
    private var retryFailures = 0
    private var closed = false
    private var draining = false
    private var boundaryReloadPending = false
    private val work = LinkedHashSet<FlagWork>()
    private val exposures = LinkedHashSet<String>()

    private val exposureKeys = HashMap<String, String>()
    private var exposureKeysDocument: Any? = null
    private var exposureKeysBinding: Any? = null
    internal var cacheInstalls = 0
        private set

    public val generation: Long get() = synchronized(lock) { bindingGeneration }

    @JvmOverloads
    public fun setProperties(
        personProperties: Map<String, Any?>,
        groups: Map<String, String> = emptyMap(),
    ) {
        val validated = ApplicationProtocol.binding("validation", personProperties, groups, 0)
        synchronized(lock) {
            if (closed || !analytics.application.snapshot().consent) return
            invalidateLocked()
            inputs = Inputs(validated.personProperties, validated.groups)
        }
    }

    internal fun clearProperties() =
        synchronized(lock) {
            invalidateLocked()
            inputs = null
        }

    internal fun evaluationBinding(): EvaluationBinding? = synchronized(lock) { bindingLocked() }

    private fun bindingLocked(): EvaluationBinding? {
        if (closed) return null
        val telemetry = analytics.application.snapshot()
        if (!telemetry.consent) return null
        inputs?.let {
            return EvaluationBinding(telemetry.distinctId, it.personProperties, it.groups, bindingGeneration)
        }
        if (!telemetry.captureConfigured) return null
        return EvaluationBinding(
            telemetry.distinctId,
            telemetry.personProperties,
            telemetry.groups,
            bindingGeneration,
        )
    }

    public suspend fun reload(keys: List<String>? = null): FlagReloadResult = reloadAsync(keys).await()

    internal fun reloadAsync(keys: List<String>? = null): CompletableFuture<FlagReloadResult> {
        val requested =
            keys?.toList() ?: synchronized(lock) { lastKeys }
                ?: throw IllegalArgumentException("reload needs flag keys the first time")
        ApplicationProtocol.flagKeys(requested)
        synchronized(lock) {
            if (closed) return completedFlag(DeliveryStatus.CLOSED)
            val binding =
                runCatching { bindingLocked() }.getOrNull()
                    ?: return completedFlag(DeliveryStatus.IDENTITY_UNAVAILABLE)
            lastKeys = requested
            val body =
                runCatching { FlagProtocol.request(binding, requested) }.getOrNull()
                    ?: return completedFlag(DeliveryStatus.INVALID_REQUEST)
            reloadGate(body)?.let { return it }
            work.forEach { it.cancellation.cancel() }
            reloadEpoch++
            document = null
            installedBinding = null
            failure = null
            val task = FlagWork(body, binding, requested, reloadEpoch)
            work.add(task)
            if (!draining) {
                draining = true
                try {
                    worker.execute { drain() }
                } catch (_: RejectedExecutionException) {
                    draining = false
                    work.remove(task)
                    task.future.complete(FlagReloadResult.of(DeliveryStatus.BUSY))
                }
            }
            task.future.whenComplete { _, _ -> if (task.future.isCancelled) task.cancellation.cancel() }
            return task.future
        }
    }

    private fun reloadGate(body: String): CompletableFuture<FlagReloadResult>? {
        work.lastOrNull()?.let { if (!it.cancellation.cancelled.get() && it.body == body) return it.future }
        if (work.size >= 2) return completedFlag(DeliveryStatus.BUSY)
        if (now() < retryNotBeforeMs) {
            val failure =
                ApplicationFailure(
                    DeliveryStatus.THROTTLED,
                    "FLAG_BACKOFF",
                    retryable = true,
                    retryAfterMs = retryNotBeforeMs - now(),
                )
            return CompletableFuture.completedFuture(FlagReloadResult.of(failure))
        }
        return null
    }

    private fun drain() {
        while (true) {
            val task =
                synchronized(lock) {
                    if (boundaryReloadPending && work.size < 2) {
                        boundaryReloadPending = false
                        reloadAsync(lastKeys)
                    }
                    work.firstOrNull().also { if (it == null) draining = false }
                } ?: return
            execute(task)
        }
    }

    private fun execute(task: FlagWork) {
        val allowed = synchronized(lock) { current(task) }
        val response =
            if (allowed) {
                runCatching {
                    transport.post(
                        ApplicationRequest(
                            delivery.endpoint,
                            delivery.projectId,
                            delivery.deliveryApiKey,
                            "/api/v1/flags/evaluate",
                            task.body,
                        ),
                        task.cancellation,
                    )
                }.getOrElse { ApplicationResponse(null) }
            } else {
                ApplicationResponse(null)
            }
        val decoded =
            if (response.status == 200 && response.complete) {
                runCatching {
                    FlagProtocol.decode(response.body, delivery.projectId, task.keys, now(), nowSubMillisecondNs())
                }.getOrNull()
            } else {
                null
            }
        val result =
            synchronized(lock) {
                work.remove(task)
                when {
                    closed -> FlagReloadResult.of(DeliveryStatus.CLOSED)
                    !current(task) -> FlagReloadResult.of(DeliveryStatus.CANCELLED)
                    decoded != null && currentTime() >= decoded.expiry -> {
                        val expired = ApplicationFailure(DeliveryStatus.EXPIRED, "expired")
                        failure = expired
                        FlagReloadResult.of(expired)
                    }
                    decoded != null -> {
                        retryNotBeforeMs = Long.MIN_VALUE
                        retryFailures = 0
                        document = decoded
                        installedBinding = task.binding
                        cacheInstalls++
                        FlagReloadResult(DeliveryStatus.ACCEPTED, document = decoded)
                    }
                    else -> {
                        val refused = applicationFailure(response, "flags")
                        failure = refused
                        if (refused.retryable) {
                            retryFailures = (retryFailures + 1).coerceAtMost(RetryBackoff.MAX_COUNTED_FAILURES)
                            retryNotBeforeMs =
                                now() + RetryBackoff.applicationDelayMs(retryFailures, refused.retryAfterMs, random)
                        }
                        FlagReloadResult.of(refused)
                    }
                }
            }
        task.future.complete(result)
    }

    private fun current(task: FlagWork): Boolean =
        !closed &&
            !task.cancellation.cancelled.get() &&
            task.epoch == reloadEpoch &&
            bindingLocked() == task.binding

    public fun bootstrap(bootstrap: FlagBootstrap): FlagReloadResult = installBootstrap(bootstrap)

    @Suppress("ReturnCount")
    internal fun installBootstrap(bootstrap: FlagBootstrap): FlagReloadResult {
        ApplicationProtocol.flagKeys(bootstrap.keys)
        synchronized(lock) {
            if (closed) return FlagReloadResult.of(DeliveryStatus.CLOSED)
            val binding = bindingLocked() ?: return FlagReloadResult.of(DeliveryStatus.IDENTITY_UNAVAILABLE)
            if (bootstrap.generation != bindingGeneration) {
                return FlagReloadResult.of(
                    ApplicationFailure(DeliveryStatus.INVALID_REQUEST, "bootstrap_generation_mismatch"),
                )
            }
            val parsed =
                runCatching {
                    FlagProtocol.request(binding, bootstrap.keys)
                    FlagProtocol.decode(
                        bootstrap.decisionJson.toByteArray(),
                        delivery.projectId,
                        bootstrap.keys,
                        now(),
                        nowSubMillisecondNs(),
                    )
                }.getOrNull()
                    ?: return FlagReloadResult.of(
                        ApplicationFailure(DeliveryStatus.INVALID_RESPONSE, "invalid_response"),
                    )
            if (currentTime() >= parsed.expiry) {
                return FlagReloadResult.of(ApplicationFailure(DeliveryStatus.EXPIRED, "expired"))
            }
            if (work.isNotEmpty() || document?.let { it.expiry > parsed.expiry } == true) {
                return FlagReloadResult.of(DeliveryStatus.BUSY)
            }
            document = parsed
            installedBinding = binding
            failure = null
            lastKeys = bootstrap.keys
            cacheInstalls++
            return FlagReloadResult(DeliveryStatus.ACCEPTED, document = parsed)
        }
    }

    @JvmOverloads
    public fun read(
        key: String,
        testCaseId: String? = null,
    ): FlagRead = servedRead(key, testCaseId, booleanOnly = false)

    internal fun peek(key: String): FlagRead = synchronized(lock) { readLocked(key) }

    @JvmOverloads
    @JvmName("readBoolean")
    public fun boolean(
        key: String,
        fallback: Boolean,
        testCaseId: String? = null,
    ): FlagBooleanRead {
        val read = servedRead(key, testCaseId, booleanOnly = true)
        val value = (read.value as? FlagValue.BooleanValue)?.value
        return when {
            value != null -> FlagBooleanRead(value, false, read.status, read)
            read.value == null -> FlagBooleanRead(fallback, true, read.status, read)
            else -> FlagBooleanRead(fallback, true, DeliveryStatus.TYPE_MISMATCH, read)
        }
    }

    private fun servedRead(
        key: String,
        testCaseId: String?,
        booleanOnly: Boolean,
    ): FlagRead {
        var notify: (() -> Unit)? = null
        val result =
            synchronized(lock) {
                val read = readLocked(key)
                val decision = read.decision.takeIf { read.status == DeliveryStatus.ACCEPTED }
                val value = decision?.value?.takeIf { !booleanOnly || it is FlagValue.BooleanValue }
                if (decision != null && value != null) {
                    val binding = requireNotNull(installedBinding)
                    if (exposureKeysDocument !== document || exposureKeysBinding !== binding) {
                        exposureKeys.clear()
                        exposureKeysDocument = document
                        exposureKeysBinding = binding
                    }
                    val dedup =
                        exposureKeys.getOrPut(key) {
                            exposureKey(listOf(binding.distinctId, key, value.value, decision.definitionVersion))
                        }
                    if (exposureEnabled && exposures.size < 10_000 && dedup !in exposures) {
                        val admission =
                            analytics.application.admitExposure(
                                binding,
                                exposureProperties(key, decision, testCaseId),
                            )
                        if (admission.admitted) exposures.add(dedup)
                        notify = admission.notify
                    }
                }
                read
            }
        notify?.invoke()
        return result
    }

    private fun readLocked(key: String): FlagRead {
        val reported = failure?.public()
        if (closed) return FlagRead(key, DeliveryStatus.CLOSED, failure = reported)
        if (bindingLocked() == null) return FlagRead(key, DeliveryStatus.IDENTITY_UNAVAILABLE, failure = reported)
        val current = document ?: return FlagRead(key, failure?.status ?: DeliveryStatus.UNKNOWN, failure = reported)
        if (currentTime() >= current.expiry) {
            return FlagRead(key, DeliveryStatus.EXPIRED, expiry = current.expiry, failure = reported)
        }
        val decision =
            current.decisions[key] ?: return FlagRead(key, DeliveryStatus.UNKNOWN, expiry = current.expiry)
        return FlagRead(key, DeliveryStatus.ACCEPTED, decision, current.expiry)
    }

    private fun currentTime() = TimeFmt.Timestamp(now(), nowSubMillisecondNs())

    internal fun boundaryChanged() =
        synchronized(lock) {
            invalidateLocked()
            if (!analytics.application.snapshot().consent) {
                inputs = null
                lastKeys = null
            } else if (!closed && bindingLocked() != null && lastKeys != null) {
                if (work.size >= 2) {
                    boundaryReloadPending = true
                } else {
                    reloadAsync(lastKeys)
                }
            }
        }

    internal fun invalidate() = synchronized(lock) { invalidateLocked() }

    private fun invalidateLocked() {
        boundaryReloadPending = false
        bindingGeneration++
        reloadEpoch++
        work.forEach { it.cancellation.cancel() }
        document = null
        installedBinding = null
        failure = null
        retryNotBeforeMs = Long.MIN_VALUE
        retryFailures = 0
        exposures.clear()
    }

    internal fun close() {
        synchronized(lock) {
            closed = true
            invalidateLocked()
            inputs = null
            lastKeys = null
        }
        worker.shutdown()
    }

    private class FlagWork(
        val body: String,
        val binding: EvaluationBinding,
        val keys: List<String>,
        val epoch: Long,
        val cancellation: ApplicationCancellation = ApplicationCancellation(),
        val future: CompletableFuture<FlagReloadResult> = CompletableFuture(),
    )
}

internal fun applicationWorker(name: String) =
    ThreadPoolExecutor(
        1,
        1,
        1,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(1),
        { task -> Thread(task, name).apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }

private fun completedFlag(status: DeliveryStatus): CompletableFuture<FlagReloadResult> =
    CompletableFuture.completedFuture(FlagReloadResult.of(status))

internal fun exposureProperties(
    key: String,
    decision: FlagDecision,
    testCaseId: String?,
): Map<String, Any?> =
    buildMap {
        put("\$feature_flag", key)
        put("\$feature_flag_response", requireNotNull(decision.value).value)
        put("\$feature_flag_evaluation", "remote")
        put("\$feature_flag_evaluation_status", decision.state.value)
        put("\$feature_flag_is_fallback", decision.isFallback)
        decision.definitionVersion?.let { put("\$feature_flag_version", it) }
        testCaseId?.let { put("\$feature_flag_test_case_id", it) }
        put(
            "\$feature_flag_input_context",
            buildMap {
                put("basis", decision.inputContext.basis)
                decision.inputContext.requiredInputsPresent?.let { put("required_inputs_present", it) }
                decision.inputContext.inputBinding?.let { put("input_binding", it) }
            },
        )
    }

internal fun applicationFailure(
    response: ApplicationResponse,
    kind: String,
): ApplicationFailure {
    val status = response.status
    val retryable = status == null || status == 408 || status == 429 || status >= 500
    val parsedCode =
        runCatching {
            val obj = ApplicationProtocol.objectBody(response.body)
            obj
                .optString("reason")
                .ifEmpty { obj.optString("message").substringBefore(':') }
                .takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{0,99}")) }
        }.getOrNull() ?: if (kind == "surveys") {
            if (retryable) "SURVEY_NETWORK" else "SURVEY_REJECTED"
        } else {
            "FLAG_REQUEST_FAILED"
        }
    val code =
        if (kind == "surveys") {
            when {
                retryable -> "SURVEY_NETWORK"
                status == 200 -> "SURVEY_INVALID_RESPONSE"
                status == 400 &&
                    parsedCode in
                    setOf(
                        "SURVEY_NOT_ACTIVE",
                        "SURVEY_REVISION_MISMATCH",
                        "SURVEY_ALREADY_ANSWERED",
                        "SURVEY_RESPONSE_CAP_REACHED",
                        "SURVEY_NOT_OFFERED",
                        "SURVEY_ANSWER_INVALID",
                        "SURVEY_IDENTITY_COVERAGE_UNSUPPORTED",
                    )
                -> parsedCode
                else -> "SURVEY_REJECTED"
            }
        } else {
            parsedCode
        }
    return ApplicationFailure(
        when {
            status == null -> DeliveryStatus.TRANSPORT_ERROR
            status == 200 -> DeliveryStatus.INVALID_RESPONSE
            else -> DeliveryStatus.REFUSED
        },
        code,
        status,
        retryable || status == 200,
        response.retryAfterMs,
    )
}

private fun exposureKey(parts: List<Any?>): String {
    val bytes =
        org.json
            .JSONArray(parts)
            .toString()
            .toByteArray(Charsets.UTF_8)
    val digest =
        java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
    val hex = CharArray(digest.size * 2)
    digest.forEachIndexed { i, byte ->
        val v = byte.toInt() and 0xff
        hex[i * 2] = HEX_DIGITS[v ushr 4]
        hex[i * 2 + 1] = HEX_DIGITS[v and 0x0f]
    }
    return String(hex)
}

private val HEX_DIGITS = "0123456789abcdef".toCharArray()
