@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.os.Looper
import android.view.View
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal fun NativeReplayRuntime.configureReplayView(
    view: View,
    nodeKey: String? = null,
    treatment: ReplayViewTreatment = ReplayViewTreatment.DEFAULT,
    actionLabelKey: String? = null,
) = synchronized(fence) {
    if (closed) return@synchronized false
    if (!viewExtractor.declare(view, nodeKey, treatment, actionLabelKey)) return@synchronized true
    generations.config++
    invalidate()
}

internal class ReplayViewWork(
    val generation: ReplayGenerations,
    val current: ReplayRecording,
    val policy: NativeReplayPolicy,
    val options: NativeReplayOptions,
    val time: Long,
) {
    var snapshot: ReplayViewSnapshot? = null
    val result = CompletableFuture<ReplaySubmission>()

    fun cancel() {
        snapshot?.clear()
        snapshot = null
        result.complete(ReplaySubmission.Cancelled)
    }
}

internal fun NativeReplayRuntime.captureReplayView(
    root: View,
    declaredScreen: String,
    coalesce: Boolean = true,
    changes: ReplayViewChanges? = null,
): ReplaySubmission {
    val work =
        synchronized(fence) {
            viewCaptureRefusal()?.let { return ReplaySubmission.Refused(it) }
            if (pendingLoss.isEmpty() && changes?.unchanged(recording, generations, declaredScreen) == true) {
                return ReplaySubmission.Unchanged
            }
            val effective = requireNotNull(policy)
            val current = ensureRecording()
            ReplayViewWork(generations.copy(), current, effective, options, elapsed(current)).also { pendingView = it }
        }
    return try {
        val plan = CompletableFuture<ReplayViewPlan?>()
        worker.execute {
            runCatching {
                synchronized(fence) {
                    plan.complete(
                        if (viewWorkCurrent(
                                work,
                            )
                        ) {
                            viewExtractor.plan(declaredScreen, work.options, work.policy)
                        } else {
                            null
                        },
                    )
                }
            }.onFailure(plan::completeExceptionally)
        }
        val pruning = plan.get(5, TimeUnit.SECONDS) ?: return ReplaySubmission.Cancelled
        val version =
            synchronized(fence) {
                if (!viewWorkCurrent(work)) return ReplaySubmission.Cancelled
                val readVersion = changes?.beforeRead()
                work.snapshot =
                    replayTrace(
                        "anectico.replay.snapshot",
                    ) { viewExtractor.snapshot(root, pruning, work.policy.limits) }
                readVersion
            }
        worker.execute { finishViewWork(work, declaredScreen, coalesce) }
        work.result.get(5, TimeUnit.SECONDS).also { result ->
            synchronized(fence) {
                val completed = result is ReplaySubmission.Admitted || result == ReplaySubmission.Unchanged
                if (version != null &&
                    viewWorkCurrent(work) &&
                    completed
                ) {
                    changes?.remember(version, work.current, work.generation, declaredScreen)
                }
            }
        }
    } catch (_: Exception) {
        synchronized(fence) {
            if (!viewWorkCurrent(work)) {
                ReplaySubmission.Cancelled
            } else {
                loss("dropped_frames", 0, 1, true)
                ReplaySubmission.Refused(ReplayRefusal.INVALID_STRUCTURE)
            }
        }
    } finally {
        synchronized(fence) {
            work.snapshot?.clear()
            work.snapshot = null
            if (pendingView === work) pendingView = null
        }
    }
}

private fun NativeReplayRuntime.matchesViewWork(work: ReplayViewWork): Boolean =
    !closed && generations == work.generation && recording === work.current && pendingView === work

private fun NativeReplayRuntime.viewWorkCurrent(work: ReplayViewWork): Boolean =
    matchesViewWork(work) && gate() == null && matchesViewWork(work)

private fun NativeReplayRuntime.finishViewWork(
    work: ReplayViewWork,
    screen: String,
    coalesce: Boolean,
) {
    synchronized(fence) {
        if (!viewWorkCurrent(work)) {
            work.cancel()
            return
        }
        val result =
            runCatching {
                val extracted =
                    replayTrace("anectico.replay.extract") {
                        viewExtractor.extract(
                            requireNotNull(work.snapshot),
                            screen,
                            work.time,
                            work.current.stream,
                            work.options,
                            work.policy,
                        )
                    }
                if (!viewWorkCurrent(work)) {
                    ReplaySubmission.Cancelled
                } else {
                    val outcome =
                        admit(
                            extracted.events,
                            work.current,
                            work.current.sequence + 1,
                            coalesce = coalesce,
                            durable = true,
                            nativeFacts = true,
                        )
                    if (outcome is ReplaySubmission.Admitted) viewExtractor.commit(extracted)
                    outcome
                }
            }.getOrElse {
                if (!viewWorkCurrent(work)) {
                    ReplaySubmission.Cancelled
                } else {
                    loss("dropped_frames", 0, 1, true)
                    ReplaySubmission.Refused(ReplayRefusal.INVALID_STRUCTURE)
                }
            }
        work.result.complete(result)
    }
}

internal fun NativeReplayRuntime.observeReplayView(
    root: View,
    declaredScreen: String,
): ReplayViewObservation? =
    synchronized(fence) {
        require(Looper.myLooper() == Looper.getMainLooper()) { "View observation requires the main thread" }
        require(REPLAY_STATIC_TOKEN.matches(declaredScreen)) { "invalid static screen" }
        if (gate() != null || source != ReplaySource.NATIVE_HIERARCHY) return@synchronized null
        viewObservation?.close()
        ReplayViewObservation(root, this, declaredScreen).also { viewObservation = it }
    }

private fun NativeReplayRuntime.viewCaptureRefusal(): ReplayRefusal? {
    gate()?.let { return it }
    if (source != ReplaySource.NATIVE_HIERARCHY) return ReplayRefusal.WRONG_SOURCE
    if (Looper.myLooper() != Looper.getMainLooper()) return ReplayRefusal.INVALID_STRUCTURE
    if (pendingView != null) return ReplayRefusal.LIMIT
    val effective = requireNotNull(policy)
    if (!spool.hasRoom(effective.limits, effective.limits.eventBytes + 2048)) {
        loss("spool_limit", 0, 0, false)
        return ReplayRefusal.SPOOL_UNAVAILABLE
    }
    return null
}
