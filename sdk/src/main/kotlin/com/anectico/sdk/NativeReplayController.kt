@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.view.View
import java.io.File
import java.util.concurrent.CompletableFuture

@ExperimentalReplayApi
@Suppress("TooManyFunctions")
public class NativeReplayController internal constructor(
    options: NativeReplayOptions,
    directory: File,
    captureEndpoint: String,
    captureApiKey: String?,
    sessionProvider: () -> String?,
    transport: ReplayTransport = HttpNativeReplayTransport(),
    clock: ReplayClock = SystemReplayClock(),
    startWorker: Boolean = true,
) {
    internal val runtime =
        NativeReplayRuntime(
            options,
            directory,
            captureEndpoint,
            captureApiKey,
            sessionProvider,
            transport,
            clock,
            startWorker,
        )

    public fun bindReplayOwner(ownerId: String): Unit = runtime.bindReplayOwner(ownerId)

    public fun grantReplayConsent(): Unit = runtime.grantReplayConsent()

    public fun withdrawReplayConsent(): Boolean = runtime.withdrawReplayConsent()

    internal fun selectReplaySource(mode: ReplaySource) = runtime.selectReplaySource(mode)

    internal fun observeReplayPolicyReady(observer: ((Boolean) -> Unit)?) = runtime.observeReplayPolicyReady(observer)

    internal fun observeReplayInvalidation(observer: (() -> Unit)?) = runtime.observeReplayInvalidation(observer)

    internal fun nextReplayAdmissionAt(): Long = runtime.nextReplayAdmissionAt()

    internal fun replayUnchanged(
        token: String,
        fingerprint: String,
    ): String = runtime.replayUnchanged(token, fingerprint)

    internal fun acquireReplayCaptureContext(
        forFrame: Boolean = false,
        reusingToken: String? = null,
    ): ReplayCaptureContext = runtime.acquireReplayCaptureContext(forFrame, reusingToken)

    internal fun isReplayCaptureContextCurrent(contextToken: String): Boolean =
        synchronized(runtime.fence) {
            runtime.gate() == null &&
                runtime.token?.isCurrent(contextToken, runtime.generations, runtime.clock.monotonicMs()) == true
        }

    internal fun submitReplayStructure(
        contextToken: String,
        sourceSequence: Long,
        events: ByteArray,
        nodeKeys: Map<String, String> = emptyMap(),
    ): ReplaySubmission = runtime.submitReplayStructure(contextToken, sourceSequence, events, nodeKeys)

    internal fun submitReplayStructureAsync(
        contextToken: String,
        sourceSequence: Long,
        events: ByteArray,
        nodeKeys: Map<String, String> = emptyMap(),
    ): CompletableFuture<ReplaySubmission> =
        runtime.submitReplayStructureAsync(contextToken, sourceSequence, events, nodeKeys)

    @JvmOverloads
    public fun configureReplayView(
        view: View,
        nodeKey: String? = null,
        treatment: ReplayViewTreatment = ReplayViewTreatment.DEFAULT,
        actionLabelKey: String? = null,
    ): Boolean = runtime.configureReplayView(view, nodeKey, treatment, actionLabelKey)

    public fun captureReplayView(
        root: View,
        declaredScreen: String,
    ): ReplaySubmission = runtime.captureReplayView(root, declaredScreen)

    public fun observeReplayView(
        root: View,
        declaredScreen: String,
    ): ReplayViewObservation? = runtime.observeReplayView(root, declaredScreen)

    public fun recordReplayTap(view: View): ReplaySubmission = runtime.recordReplayTap(view)

    public fun recordReplayInputChange(view: View): ReplaySubmission = runtime.recordReplayInputChange(view)

    public fun recordReplayScroll(view: View): ReplaySubmission = runtime.recordReplayScroll(view)

    public fun replayInputFocusLost(view: View): Unit = runtime.replayInputFocusLost(view)

    public suspend fun flushReplay(): ReplayUploadOutcome = flushReplayAsync().await()

    public suspend fun refreshReplayPolicy(): Boolean = refreshReplayPolicyAsync().await()

    internal fun flushReplayAsync(): CompletableFuture<ReplayUploadOutcome> =
        runtime.async(
            action = { runtime.flushReplayNow(it) },
            busy = { ReplayUploadOutcome(ReplayUploadStatus.RETRY, "busy", retryAfterMs = 250) },
        )

    internal fun refreshReplayPolicyAsync(): CompletableFuture<Boolean> =
        runtime.async(
            action = { runtime.fetchPolicy(it) },
            busy = { false },
        )

    internal fun sourcePrivacy(contextToken: String? = null): ReplaySourcePrivacy? =
        synchronized(runtime.fence) {
            if (runtime.gate() != null || runtime.source != ReplaySource.EXTERNAL_STRUCTURAL) return@synchronized null
            if (contextToken != null &&
                runtime.token?.isCurrent(contextToken, runtime.generations, runtime.clock.monotonicMs()) != true
            ) {
                return@synchronized null
            }
            val policy = requireNotNull(runtime.policy)
            ReplaySourcePrivacy(
                runtime.options.adapterId,
                policy.revision,
                runtime.options.maskRules + policy.masks,
                runtime.options.blockRules + policy.blocks,
                runtime.options.declaredLabels.keys
                    .intersect(policy.labelKeys),
                policy.limits,
            )
        }

    public fun diagnostics(): ReplayDiagnostics = runtime.diagnostics()

    internal fun close() = runtime.close()
}
