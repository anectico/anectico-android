package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.random.Random

public class SurveyOffer internal constructor(
    internal val survey: SurveyDefinition,
    private val owner: SurveysClient,
    internal val generation: Long,
    internal val distinctId: String,
) {
    internal val deliveries = LinkedHashMap<String, SurveyEnvelope>()
    internal var retired = false

    public val surveyId: String get() = survey.id
    public val revision: Long get() = survey.revision
    public val questions: List<SurveyQuestion> get() = survey.questions

    internal val closed: Boolean get() = owner.isClosed(this)

    public suspend fun shown(): SurveyDeliveryResult = shownAsync().await()

    public suspend fun submit(answers: List<SurveyAnswer>): SurveyDeliveryResult {
        owner.validateAnswers(this, answers)
        return submitAsync(answers).await()
    }

    public suspend fun dismiss(): SurveyDeliveryResult = dismissAsync().await()

    internal fun shownAsync(
        id: String? =
            null,
    ): CompletableFuture<SurveyDeliveryResult> = owner.deliver(this, "shown", null, id)

    internal fun submitAsync(
        answers: List<SurveyAnswer>,
        responseId: String? = null,
    ): CompletableFuture<SurveyDeliveryResult> =
        owner.deliver(this, "responses", SurveyProtocol.wireAnswers(answers), responseId)

    internal fun dismissAsync(
        id: String? =
            null,
    ): CompletableFuture<SurveyDeliveryResult> = owner.deliver(this, "dismissals", null, id)

    override fun toString(): String = "SurveyOffer(surveyId=$surveyId, revision=$revision)"
}

internal class SurveyEnvelope(
    var request: ApplicationRequest,
    val cancellation: ApplicationCancellation = ApplicationCancellation(),
) {
    var receipt: SurveyReceipt? = null
    var nextAttemptMs: Long = Long.MIN_VALUE
    var failures: Int = 0
    var attempt: CompletableFuture<SurveyDeliveryResult>? = null
}

@Suppress("TooManyFunctions")
public class SurveysClient internal constructor(
    private val delivery: DeliveryConfiguration,
    private val analytics: AnalyticsClient,
    private val transport: ApplicationTransport,
    private val session: () -> String?,
    private val environment: () -> String?,
    private val now: () -> Long = System::currentTimeMillis,
    private val minimumGapMs: Long = 5000,
    private val random: () -> Double = { Random.nextDouble() },
) {
    private val lock = analytics.applicationLock
    private val worker = applicationWorker("anectico-surveys")
    private val scheduler =
        ScheduledThreadPoolExecutor(1) { task -> Thread(task, "anectico-survey-refresh").apply { isDaemon = true } }
            .apply {
                removeOnCancelPolicy = true
                setKeepAliveTime(1, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }
    private var generation = 0L
    private var retired = false
    private var desiredPath: String? = null
    private var nextEligibilityMs = Long.MIN_VALUE
    private var eligibility: Eligibility? = null
    private var activeDeliveries = 0
    private val offers = LinkedHashSet<SurveyOffer>()

    public fun setScreenPaths(paths: Map<String, String>) {
        ApplicationProtocol.screenPaths(paths)
        val frozen = ApplicationProtocol.immutableMap(paths)
        invalidate()
        synchronized(lock) {
            delivery.surveyScreenPaths = frozen
            desiredPath = null
        }
    }

    public fun eligible(screen: String): Boolean =
        synchronized(lock) {
            val path = delivery.surveyScreenPaths[screen] ?: return false
            available() && desiredPath == path && offers.any { !isClosed(it) }
        }

    public suspend fun offers(screen: String): SurveyOffersResult {
        require(delivery.surveyScreenPaths.containsKey(screen)) { "no path is set for screen $screen" }
        return refresh(screen).await()
    }

    internal fun refresh(screen: String): CompletableFuture<SurveyOffersResult> =
        synchronized(lock) {
            if (retired) return CompletableFuture.completedFuture(SurveyOffersResult(DeliveryStatus.CLOSED))
            if (!available()) {
                return CompletableFuture.completedFuture(SurveyOffersResult(DeliveryStatus.UNCONFIGURED))
            }
            val path =
                delivery.surveyScreenPaths[screen]
                    ?: return CompletableFuture.completedFuture(SurveyOffersResult(DeliveryStatus.INVALID_REQUEST))
            if (desiredPath != path) {
                offers.forEach(::retireOffer)
                offers.clear()
                desiredPath = path
                eligibility?.cancellation?.cancel()
            }
            eligibility?.let {
                if (it.future.isCancelled) {
                    return CompletableFuture.completedFuture(SurveyOffersResult(DeliveryStatus.BUSY))
                }
                return it.future
            }
            val pending = Eligibility(generation)
            eligibility = pending
            schedule(pending)
            pending.future.whenComplete { _, _ -> if (pending.future.isCancelled) pending.cancellation.cancel() }
            pending.future
        }

    private fun schedule(pending: Eligibility) {
        val currentMs = now()
        val delay = if (currentMs < nextEligibilityMs) nextEligibilityMs - currentMs else 0
        pending.scheduled =
            scheduler.schedule({
                val failure =
                    synchronized(lock) {
                        when {
                            !current(pending) -> {
                                if (eligibility === pending) eligibility = null
                                DeliveryStatus.CANCELLED
                            }
                            activeDeliveries >= 2 -> {
                                eligibility = null
                                DeliveryStatus.BUSY
                            }
                            else -> {
                                worker.execute { readEligibility(pending) }
                                null
                            }
                        }
                    }
                failure?.let { pending.future.complete(SurveyOffersResult(it)) }
            }, delay, TimeUnit.MILLISECONDS)
    }

    private fun eligibilityRequest(pending: Eligibility): ApplicationRequest? =
        synchronized(lock) {
            if (!current(pending)) return null
            val telemetry = analytics.application.snapshot()
            val binding =
                runCatching {
                    ApplicationProtocol.binding(
                        telemetry.distinctId,
                        telemetry.personProperties,
                        telemetry.groups,
                        generation,
                    )
                }.getOrNull() ?: return null
            pending.cancellation = ApplicationCancellation()
            pending.path = requireNotNull(desiredPath)
            nextEligibilityMs = now() + minimumGapMs
            ApplicationRequest(
                delivery.endpoint,
                delivery.projectId,
                delivery.deliveryApiKey,
                "/api/v1/surveys/eligible",
                ApplicationProtocol.targeting(binding).put("pathname", pending.path).toString(),
            )
        }

    private fun readEligibility(pending: Eligibility) {
        val request = eligibilityRequest(pending)
        if (request == null) {
            val failure =
                synchronized(lock) {
                    val active = current(pending)
                    val status = if (active) DeliveryStatus.INVALID_REQUEST else DeliveryStatus.CANCELLED
                    if (eligibility === pending) eligibility = null
                    status
                }
            pending.future.complete(SurveyOffersResult(failure))
            return
        }
        val response =
            runCatching {
                transport.post(
                    request,
                    pending.cancellation,
                )
            }.getOrElse { ApplicationResponse(null) }
        val definitions =
            if (response.status == 200 &&
                response.complete
            ) {
                runCatching { SurveyProtocol.eligible(response.body) }.getOrNull()
            } else {
                null
            }
        val result =
            synchronized(lock) {
                when {
                    !current(pending) -> {
                        if (eligibility === pending) eligibility = null
                        SurveyOffersResult(if (retired) DeliveryStatus.CLOSED else DeliveryStatus.CANCELLED)
                    }
                    pending.path != desiredPath || pending.cancellation.cancelled.get() -> {
                        schedule(pending)
                        return
                    }
                    else -> {
                        eligibility = null
                        if (definitions == null) {
                            eligibilityFailure(response)
                        } else {
                            offered(definitions)
                        }
                    }
                }
            }
        pending.future.complete(result)
    }

    private fun eligibilityFailure(response: ApplicationResponse): SurveyOffersResult {
        val failure = applicationFailure(response, "surveys")
        if (failure.retryable) {
            nextEligibilityMs =
                maxOf(
                    nextEligibilityMs,
                    now() + RetryBackoff.withJitter((failure.retryAfterMs ?: 1000).coerceIn(1000, 3_600_000), random),
                )
        }
        val status =
            if (failure.retryable &&
                response.status != 200
            ) {
                DeliveryStatus.TRANSPORT_ERROR
            } else {
                failure.status
            }
        return SurveyOffersResult(status, failure = failure.copy(status = status).public())
    }

    private fun offered(definitions: List<SurveyDefinition>): SurveyOffersResult {
        offers.forEach(::retireOffer)
        offers.clear()
        val distinctId = analytics.application.snapshot().distinctId
        definitions.mapTo(offers) { SurveyOffer(it, this, generation, distinctId) }
        return SurveyOffersResult(DeliveryStatus.ACCEPTED, offers.toList())
    }

    internal fun validateAnswers(
        offer: SurveyOffer,
        answers: List<SurveyAnswer>,
    ) {
        runCatching { SurveyProtocol.answers(offer.survey, SurveyProtocol.wireAnswers(answers)) }
            .getOrElse { throw IllegalArgumentException("survey answers do not match the offered questions", it) }
    }

    internal fun deliver(
        offer: SurveyOffer,
        operation: String,
        answers: JSONArray?,
        id: String?,
    ): CompletableFuture<SurveyDeliveryResult> {
        synchronized(lock) {
            if (isClosed(offer)) return completedDelivery(DeliveryStatus.CLOSED)
            if (operation != "shown" && offer.deliveries.keys.any { it != "shown" && it != operation }) {
                return completedDelivery(DeliveryStatus.CLOSED)
            }
            val envelope =
                envelope(offer, operation, answers, id) ?: return completedDelivery(DeliveryStatus.INVALID_REQUEST)
            existingResult(envelope)?.let { return it }
            if (activeDeliveries >= 2 ||
                (eligibility != null && activeDeliveries >= 1)
            ) {
                return completedDelivery(DeliveryStatus.BUSY)
            }
            offer.deliveries[operation] = envelope
            val future = CompletableFuture<SurveyDeliveryResult>()
            envelope.attempt = future
            activeDeliveries++
            worker.execute { sendDelivery(offer, operation, envelope, future) }
            future.whenComplete { _, _ -> if (future.isCancelled) envelope.cancellation.cancel() }
            return future
        }
    }

    private fun current(pending: Eligibility): Boolean {
        if (eligibility !== pending || pending.generation != generation) return false
        return available() && !pending.future.isCancelled
    }

    private fun envelope(
        offer: SurveyOffer,
        operation: String,
        answers: JSONArray?,
        id: String?,
    ): SurveyEnvelope? =
        offer.deliveries[operation] ?: runCatching {
            val body =
                JSONObject()
                    .put(
                        "revision",
                        offer.survey.revision.toString(),
                    ).put("distinct_id", offer.distinctId)
            val idField =
                when (operation) {
                    "shown" -> "shown_id"
                    "responses" -> "response_id"
                    "dismissals" -> "dismissal_id"
                    else -> error("unknown operation")
                }
            body.put(idField, id ?: Ids.uuid())
            environment()?.takeIf { it.isNotEmpty() }?.let { body.put("environment", it) }
            session()?.let { body.put("session_id", it) }
            if (operation ==
                "responses"
            ) {
                body.put("answers", SurveyProtocol.answers(offer.survey, requireNotNull(answers)))
            }
            SurveyProtocol.context(body)
            SurveyEnvelope(
                ApplicationRequest(
                    delivery.endpoint,
                    delivery.projectId,
                    delivery.deliveryApiKey,
                    "/api/v1/surveys/${java.net.URLEncoder.encode(offer.survey.id, "UTF-8")}/$operation",
                    body.toString(),
                ),
            )
        }.getOrNull()

    private fun existingResult(envelope: SurveyEnvelope): CompletableFuture<SurveyDeliveryResult>? {
        envelope.receipt?.let {
            return CompletableFuture.completedFuture(
                SurveyDeliveryResult(DeliveryStatus.ACCEPTED, it),
            )
        }
        envelope.attempt?.let { return it }
        if (now() < envelope.nextAttemptMs) {
            return CompletableFuture.completedFuture(
                SurveyDeliveryResult.of(
                    ApplicationFailure(
                        DeliveryStatus.THROTTLED,
                        "SURVEY_NETWORK",
                        retryable = true,
                        retryAfterMs = envelope.nextAttemptMs - now(),
                    ),
                ),
            )
        }
        return null
    }

    private fun sendDelivery(
        offer: SurveyOffer,
        operation: String,
        envelope: SurveyEnvelope,
        future: CompletableFuture<SurveyDeliveryResult>,
    ) {
        val allowed = synchronized(lock) { !isClosed(offer) && !envelope.cancellation.cancelled.get() }
        val response =
            if (allowed) {
                runCatching { transport.post(envelope.request, envelope.cancellation) }
                    .getOrElse { ApplicationResponse(null) }
            } else {
                ApplicationResponse(null)
            }
        val receipt =
            if (response.status == 200 &&
                response.complete
            ) {
                runCatching { SurveyProtocol.receipt(response.body, operation) }.getOrNull()
            } else {
                null
            }
        val result =
            synchronized(lock) {
                activeDeliveries--
                envelope.attempt = null
                when {
                    isClosed(
                        offer,
                    ) ||
                        envelope.cancellation.cancelled.get() -> SurveyDeliveryResult(DeliveryStatus.CANCELLED)
                    receipt != null -> {
                        envelope.receipt = receipt
                        offer.deliveries.remove(operation)
                        if (operation != "shown") {
                            retireOffer(offer)
                            offers.remove(offer)
                        } else {
                            offer.deliveries[operation] =
                                SurveyEnvelope(envelope.request.copy(body = "")).also { it.receipt = receipt }
                        }
                        SurveyDeliveryResult(DeliveryStatus.ACCEPTED, receipt)
                    }
                    else -> {
                        val failure = applicationFailure(response, "surveys")
                        if (!failure.retryable) {
                            retireOffer(offer)
                            offers.remove(offer)
                        } else {
                            envelope.failures =
                                (envelope.failures + 1).coerceAtMost(RetryBackoff.MAX_COUNTED_FAILURES)
                            envelope.nextAttemptMs =
                                now() + RetryBackoff.applicationDelayMs(envelope.failures, failure.retryAfterMs, random)
                        }
                        SurveyDeliveryResult.of(failure)
                    }
                }
            }
        future.complete(result)
    }

    internal fun isClosed(offer: SurveyOffer): Boolean =
        synchronized(lock) {
            offer.retired ||
                offer.generation != generation ||
                !available() ||
                offer.distinctId != analytics.application.snapshot().distinctId
        }

    private fun available() = !retired && analytics.application.available()

    private fun retireOffer(offer: SurveyOffer) {
        offer.retired = true
        offer.deliveries.values.forEach {
            it.cancellation.cancel()
            it.request = it.request.copy(body = "")
        }
        offer.deliveries.clear()
    }

    internal fun invalidate() {
        val pending =
            synchronized(lock) {
                generation++
                offers.forEach(::retireOffer)
                offers.clear()
                eligibility
                    ?.also {
                        it.cancellation.cancel()
                        it.scheduled?.cancel(false)
                    }.also { eligibility = null }
            }
        if (pending !=
            null
        ) {
            scheduler.execute {
                pending.future.complete(
                    SurveyOffersResult(if (retired) DeliveryStatus.CLOSED else DeliveryStatus.CANCELLED),
                )
            }
        }
    }

    internal fun close() {
        synchronized(lock) {
            retired = true
            invalidate()
        }
        scheduler.shutdown()
        worker.shutdown()
    }

    internal fun pendingAnswerCount(): Int =
        synchronized(lock) { offers.sumOf { offer -> offer.deliveries.count { it.key == "responses" } } }

    private class Eligibility(
        val generation: Long,
    ) {
        val future = CompletableFuture<SurveyOffersResult>()
        var cancellation = ApplicationCancellation()
        var scheduled: ScheduledFuture<*>? = null
        var path: String? = null
    }
}

private fun completedDelivery(status: DeliveryStatus): CompletableFuture<SurveyDeliveryResult> =
    CompletableFuture.completedFuture(SurveyDeliveryResult(status))
