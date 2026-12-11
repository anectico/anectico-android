@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.os.Looper
import android.view.View
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal fun NativeReplayRuntime.recordReplayTap(view: View): ReplaySubmission = recordViewAction(view, "tap")

internal fun NativeReplayRuntime.recordReplayInputChange(view: View): ReplaySubmission =
    recordViewAction(view, "input_change")

internal fun NativeReplayRuntime.recordReplayScroll(view: View): ReplaySubmission = recordViewAction(view, "scroll")

internal fun NativeReplayRuntime.replayInputFocusLost(view: View) =
    synchronized(fence) {
        viewExtractor.targets[view]?.let { inputEpisodes.remove(it.node) }
        Unit
    }

private data class ReplayViewActionWork(
    val current: ReplayRecording,
    val generation: ReplayGenerations,
    val event: ReplayEventRecord.Action,
)

internal fun NativeReplayRuntime.recordViewAction(
    view: View,
    kind: String,
): ReplaySubmission {
    val work =
        synchronized(fence) {
            gate()?.let { return ReplaySubmission.Refused(it) }
            if (source != ReplaySource.NATIVE_HIERARCHY) return ReplaySubmission.Refused(ReplayRefusal.WRONG_SOURCE)
            val current = recording
            val target = viewExtractor.targets[view]
            if (current == null || target == null) {
                return ReplaySubmission.Refused(ReplayRefusal.INVALID_STRUCTURE)
            }
            if (target.frame != current.stream.frame || pendingLoss.isNotEmpty()) {
                return ReplaySubmission.Refused(ReplayRefusal.INVALID_STRUCTURE)
            }
            if (kind == "input_change" &&
                target.node in inputEpisodes
            ) {
                return ReplaySubmission.Refused(ReplayRefusal.LIMIT)
            }
            ReplayViewActionWork(current, generations.copy(), viewActionEvent(view, kind, target, current))
        }
    return runCatching {
        async(action = { expected ->
            synchronized(fence) {
                if (expected != work.generation || generations != work.generation || recording !== work.current) {
                    ReplaySubmission.Cancelled
                } else if (kind == "input_change" && work.event.node in inputEpisodes) {
                    ReplaySubmission.Refused(ReplayRefusal.LIMIT)
                } else {
                    val result = admit(listOf(work.event), work.current, work.current.sequence + 1)
                    if (result is ReplaySubmission.Admitted &&
                        kind == "input_change"
                    ) {
                        inputEpisodes.add(work.event.node)
                    }
                    result
                }
            }
        }, busy = { ReplaySubmission.Refused(ReplayRefusal.LIMIT) }).get(5, TimeUnit.SECONDS)
    }.getOrDefault(ReplaySubmission.Cancelled)
}

private fun NativeReplayRuntime.viewActionEvent(
    view: View,
    kind: String,
    target: ReplayViewTarget,
    current: ReplayRecording,
): ReplayEventRecord.Action {
    val label =
        if (kind ==
            "tap"
        ) {
            target.labelKey?.let { ReplayLabelRecord(it, options.declaredLabels.getValue(it)) }
        } else {
            null
        }
    if (kind ==
        "scroll"
    ) {
        require(Looper.myLooper() == Looper.getMainLooper()) { "View scroll hook requires the main thread" }
    }
    val density = if (kind == "scroll") view.resources.displayMetrics.density else 1f
    return ReplayEventRecord.Action(
        elapsed(current),
        ReplayActionKind.entries.first { it.wire == kind },
        target.frame,
        target.node,
        label,
        if (kind == "scroll") (view.scrollX / density * 4).roundToInt() else 0,
        if (kind == "scroll") (view.scrollY / density * 4).roundToInt() else 0,
    )
}
