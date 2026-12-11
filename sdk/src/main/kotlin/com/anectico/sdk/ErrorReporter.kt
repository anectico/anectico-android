package com.anectico.sdk

import java.util.concurrent.Executor

private const val NANOS_PER_MILLI = 1_000_000L

internal class ErrorReporter(
    private val config: ResolvedConfig,
    private val identity: IdentityManager,
    private val session: SessionManager,
    private val breadcrumbs: BreadcrumbBuffer,
    private val transport: Transport,
    private val executor: Executor,
    private val pending: PendingErrorStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val errorIdGen: () -> String = Ids::errorId,
    private val traceIdGen: () -> String = Ids::traceId,
    private val spanIdGen: () -> String = Ids::spanId,
    private val rng: () -> Double = Math::random,
    private val outcomes: OtlpDeliveryOutcomes = OtlpDeliveryOutcomes(),
) {
    @Volatile
    private var globalUser: AnecticoUser? = null

    fun setUser(user: AnecticoUser) {
        globalUser = user
    }

    fun clearUser() {
        globalUser = null
    }

    fun captureError(
        throwable: Throwable,
        options: ErrorCaptureOptions? = null,
    ): ErrorCaptureResult {
        val errorId = errorIdGen()
        if (isSampledOut()) return sampled(errorId)
        val frames = throwableToFrames(throwable, config.maxStackTraceFrames)
        val report =
            buildReport(
                errorId = errorId,
                errorType = throwable.javaClass.name,
                message = throwable.message ?: "",
                frames = frames,
                options = options,
                context = ReportContext(semantics = ErrorSemantics.CAUGHT_JAVA),
            )
        breadcrumbs.clear()
        return sendAsync(report)
    }

    fun captureMessage(
        message: String,
        level: String = "info",
        options: ErrorCaptureOptions? = null,
    ): ErrorCaptureResult {
        val errorId = errorIdGen()
        if (message.isEmpty()) {
            outcomes.reject("empty_message")
            return ErrorCaptureResult(errorId, ErrorCaptureOutcome.REJECTED, "empty_message")
        }
        if (isSampledOut()) return sampled(errorId)
        val resolvedLevel = options?.level ?: level
        val report =
            buildReport(
                errorId = errorId,
                errorType = "Message",
                message = message,
                frames = emptyList(),
                options = options,
                context =
                    ReportContext(
                        shape = SpanShape.forMessageLevel(resolvedLevel),
                        semantics = ErrorSemantics.message(resolvedLevel),
                    ),
            )
        breadcrumbs.clear()
        return sendAsync(report)
    }

    fun captureRawError(
        type: String,
        message: String,
        framesJson: String,
        fatal: Boolean,
        mechanism: String? = null,
        tags: Map<String, String>? = null,
        options: ErrorCaptureOptions? = null,
    ): ErrorCaptureResult {
        val errorId = errorIdGen()
        if (!fatal && isSampledOut()) return sampled(errorId)
        val report =
            buildRawReport(
                errorId = errorId,
                errorType = type,
                message = message,
                rawFrames = parseRawFrames(framesJson),
                options = options,
                context =
                    ReportContext(
                        extraTags = tags.orEmpty(),
                        semantics = ErrorSemantics.bridge(fatal, mechanism),
                    ),
            )
        breadcrumbs.clear()
        return sendAsync(report)
    }

    fun captureFatalReactNativeErrorSynchronously(
        type: String,
        message: String,
        framesJson: String,
        tags: Map<String, String>? = null,
    ): ErrorCaptureResult {
        ReactNativeFatalErrorMarker.reset()
        val errorId = errorIdGen()
        val report =
            buildRawReport(
                errorId = errorId,
                errorType = type,
                message = message,
                rawFrames = parseRawFrames(framesJson),
                options = null,
                context =
                    ReportContext(
                        extraTags = tags.orEmpty(),
                        semantics = ErrorSemantics.bridge(fatal = true, mechanism = "rn.globalHandler"),
                    ),
            )
        if (!pending.save(serialize(report))) {
            outcomes.reject("spool_write_failed")
            return ErrorCaptureResult(errorId, ErrorCaptureOutcome.REJECTED, "spool_write_failed")
        }
        breadcrumbs.clear()
        ReactNativeFatalErrorMarker.arm()
        return ErrorCaptureResult(errorId, ErrorCaptureOutcome.QUEUED, "durable_spool")
    }

    fun buildCrashReport(throwable: Throwable): ErrorReport {
        val frames = throwableToFrames(throwable, config.maxStackTraceFrames)
        return buildReport(
            errorId = errorIdGen(),
            errorType = throwable.javaClass.name,
            message = throwable.message ?: "",
            frames = frames,
            options = null,
            context = ReportContext(semantics = ErrorSemantics.UNCAUGHT_JAVA),
        )
    }

    fun serialize(report: ErrorReport): String = OtlpErrorSerializer.serialize(report).toString()

    private fun buildReport(
        errorId: String,
        errorType: String,
        message: String,
        frames: List<ErrorFrame>,
        options: ErrorCaptureOptions?,
        context: ReportContext,
    ): ErrorReport =
        buildRawReport(
            errorId = errorId,
            errorType = errorType,
            message = message,
            rawFrames = toRawFrames(frames),
            options = options,
            context = context,
        )

    private fun buildRawReport(
        errorId: String,
        errorType: String,
        message: String,
        rawFrames: RawFrames?,
        options: ErrorCaptureOptions?,
        context: ReportContext,
    ): ErrorReport {
        val nowMs = now()
        val nanos = nowMs * NANOS_PER_MILLI
        val user = options?.user ?: globalUser
        val tags =
            ErrorOccurrenceContext.merge(
                userTags = options?.tags.orEmpty(),
                internalTags = context.extraTags,
                resource = config.resource,
                release = config.resource.release.ifEmpty { null },
                dist = config.resource.dist.ifEmpty { null },
                semantics = context.semantics,
            )
        val extra = options?.extra.orEmpty().mapValues { (_, v) -> v.toString() }
        return ErrorReport(
            traceId = traceIdGen(),
            spanId = spanIdGen(),
            errorId = errorId,
            startNanos = nanos,
            endNanos = nanos,
            exceptionNanos = nanos,
            errorType = errorType,
            message = message,
            stackTrace = rawFrames?.stackTrace ?: "",
            framesJson = rawFrames?.framesJson,
            distinctId = identity.getDistinctId(),
            sessionId = session.peekSessionId(),
            release = config.resource.release.ifEmpty { null },
            dist = config.resource.dist.ifEmpty { null },
            fingerprint = resolveFingerprint(options),
            userId = user?.id,
            userEmail = user?.email,
            username = user?.username,
            userIpAddress = user?.ipAddress,
            userSegment = user?.segment,
            tags = tags,
            extra = extra,
            breadcrumbsJson = if (breadcrumbs.isEmpty()) null else breadcrumbs.serialize(),
            resource = config.resource,
            spanName = context.shape.name,
            statusCode = context.shape.statusCode,
            messageEventLevel = context.shape.messageEventLevel,
        )
    }

    private data class ReportContext(
        val extraTags: Map<String, String> = emptyMap(),
        val shape: SpanShape = SpanShape.ERROR,
        val semantics: ErrorSemantics? = null,
    )

    private data class SpanShape(
        val name: String,
        val statusCode: Int,
        val messageEventLevel: String?,
    ) {
        companion object {
            val ERROR = SpanShape(OtlpErrorSerializer.SPAN_NAME, OtlpErrorSerializer.STATUS_CODE_ERROR, null)

            fun forMessageLevel(level: String): SpanShape =
                if (level == "error" || level == "fatal") {
                    SpanShape(OtlpErrorSerializer.MESSAGE_SPAN_NAME, OtlpErrorSerializer.STATUS_CODE_ERROR, null)
                } else {
                    SpanShape(OtlpErrorSerializer.MESSAGE_SPAN_NAME, OtlpErrorSerializer.STATUS_CODE_UNSET, level)
                }
        }
    }

    private fun resolveFingerprint(options: ErrorCaptureOptions?): String? {
        val parts = options?.fingerprint ?: return null
        val joined = parts.joinToString(",")
        return joined.ifEmpty { null }
    }

    private fun isSampledOut(): Boolean = config.errorSampleRate < 1.0 && rng() >= config.errorSampleRate

    private fun sampled(errorId: String): ErrorCaptureResult {
        outcomes.sampled()
        return ErrorCaptureResult(errorId, ErrorCaptureOutcome.SAMPLED, "client_sampling")
    }

    private fun sendAsync(report: ErrorReport): ErrorCaptureResult {
        val json = runCatching { serialize(report) }.getOrNull()
        if (json == null || json.toByteArray(Charsets.UTF_8).size > PendingErrorStore.MAX_PAYLOAD_BYTES) {
            outcomes.reject("invalid_error_payload")
            return ErrorCaptureResult(report.errorId, ErrorCaptureOutcome.REJECTED, "invalid_error_payload")
        }
        outcomes.enqueue()
        val submission =
            runCatching {
                executor.execute {
                    try {
                        val result =
                            runCatching { transport.sendOtlp(json) }.getOrElse {
                                AnecticoLog.e("error export threw; spooling for retry", it)
                                TransportResult.Retryable(retryAfterMs = null)
                            }
                        if (result is TransportResult.Retryable) {
                            if (!pending.save(json)) outcomes.record(TransportResult.Unknown("spool_write_failed"), 1)
                        }
                    } finally {
                        outcomes.completed()
                    }
                }
            }
        if (submission.isFailure) {
            outcomes.completed()
            if (!pending.save(json)) {
                outcomes.reject("queue_admission_failed")
                return ErrorCaptureResult(report.errorId, ErrorCaptureOutcome.REJECTED, "queue_admission_failed")
            }
        }
        return ErrorCaptureResult(report.errorId, ErrorCaptureOutcome.QUEUED)
    }
}
