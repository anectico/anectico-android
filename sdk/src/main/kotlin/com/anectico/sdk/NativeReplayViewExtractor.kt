@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.view.View
import java.util.WeakHashMap
import kotlin.math.roundToInt

@ExperimentalReplayApi
public enum class ReplayViewTreatment { DEFAULT, MASK, BLOCK }

internal data class ReplayViewTarget(
    val node: String,
    val frame: String,
    val primitive: String,
    val labelKey: String?,
)

internal data class ReplayExtraction(
    val events: List<ReplayEventRecord>,
    val targets: Map<View, ReplayViewTarget>,
    val signature: NativeReplayFactSignature? = null,
)

private class ReplayTraversalLimit(
    val reason: String,
) : IllegalArgumentException(reason)

internal class NativeReplayViewExtractor {
    private val declarations = WeakHashMap<View, ReplayViewDeclaration>()
    private val handles = WeakHashMap<View, String>()
    private var nextHandle = 0L
    private var nextFrame = 0L
    private var factSignature: NativeReplayFactSignature? = null
    private var cachedFrame: ReplayEventRecord.Frame? = null
    private var plan: ReplayViewPlan? = null
    private var planScreen: String? = null
    private var planPolicy: NativeReplayPolicy? = null
    val handlesExhausted: Boolean get() = nextHandle >= 10_000
    var targets: Map<View, ReplayViewTarget> = emptyMap()
        private set

    fun declare(
        view: View,
        key: String?,
        treatment: ReplayViewTreatment,
        labelKey: String?,
    ): Boolean {
        require(key == null || REPLAY_STATIC_TOKEN.matches(key)) { "invalid static node declaration" }
        require(labelKey == null || REPLAY_STATIC_TOKEN.matches(labelKey)) { "invalid static label key" }
        val next = ReplayViewDeclaration(key, treatment, labelKey)
        if (declarations[view] == next) return false
        declarations[view] = next
        return true
    }

    fun reset() {
        handles.clear()
        targets = emptyMap()
        nextHandle = 0
        nextFrame = 0
        factSignature = null
        cachedFrame = null
        plan = null
        planPolicy = null
        planScreen = null
    }

    fun release() {
        reset()
        declarations.clear()
    }

    fun commit(extraction: ReplayExtraction) {
        val frame = extraction.events.filterIsInstance<ReplayEventRecord.Frame>().lastOrNull()
        targets =
            if (frame != null && frame.nodes === cachedFrame?.nodes) {
                extraction.targets.mapValues { (_, target) -> target.copy(frame = frame.id) }
            } else {
                extraction.targets
            }
        factSignature = extraction.signature
        cachedFrame = frame
    }

    fun plan(
        screen: String,
        options: NativeReplayOptions,
        policy: NativeReplayPolicy,
    ): ReplayViewPlan {
        if (planScreen == screen && planPolicy === policy) return requireNotNull(plan)
        val rules = options.blockRules + policy.blocks
        val blocked =
            declarations.values
                .filter { declaration ->
                    declaration.treatment == ReplayViewTreatment.BLOCK ||
                        rules.any { it.matches(options.adapterId, screen, declaration.key) }
                }.toSet()
        return ReplayViewPlan(blocked, rules.any { it.matches(options.adapterId, screen, null) }).also {
            plan = it
            planScreen = screen
            planPolicy = policy
        }
    }

    fun snapshot(
        root: View,
        plan: ReplayViewPlan,
        limits: NativeReplayLimits,
    ): ReplayViewSnapshot = ReplayViewReader { declarations[it] }.read(root, plan, limits)

    fun extract(
        snapshot: ReplayViewSnapshot,
        screen: String,
        time: Long,
        stream: ReplayStream,
        options: NativeReplayOptions,
        policy: NativeReplayPolicy,
    ): ReplayExtraction {
        require(REPLAY_STATIC_TOKEN.matches(screen)) { "screen must be an application static template" }
        val viewport =
            snapshot.viewport
                ?: return ReplayExtraction(listOf(replayTypedGap("unsupported_ui", time, time)), emptyMap())
        val width = quantize(viewport.width(), snapshot.density)
        val height = quantize(viewport.height(), snapshot.density)
        require(width in 1..32768 && height in 1..32768) { "viewport limit" }
        val events = ArrayList<ReplayEventRecord>()
        if (stream.screen != screen ||
            stream.ordinal == 0
        ) {
            events.add(ReplayEventRecord.Screen(time, screen, ReplayViewport(width, height)))
        } else if (stream.width != width ||
            stream.height != height
        ) {
            events.add(ReplayEventRecord.Viewport(time, ReplayViewport(width, height)))
        }
        snapshot.limit?.let { reason ->
            events.add(replayTypedGap(reason, time, time, frames = 1, known = true))
            return ReplayExtraction(events, emptyMap())
        }
        val frame = "f${(++nextFrame).toString(16).padStart(16, '0')}"
        val cached = cachedFrame?.takeIf { it.id == stream.frame }
        if (options.declaredLabels.isEmpty() &&
            cached != null &&
            factSignature?.matches(snapshot, screen) == true
        ) {
            return replayTrace("anectico.replay.reuse") {
                ReplayExtraction(listOf(cached.copy(time = time, id = frame)), targets, factSignature)
            }
        }
        val traversal = ViewTraversal(snapshot, screen, frame, width, height, options, policy)
        try {
            traversal.build()
            if (traversal.unsupported) events.add(replayTypedGap("unsupported_ui", time, time))
            events.add(ReplayEventRecord.Frame(time, frame, traversal.nodes))
        } catch (limit: ReplayTraversalLimit) {
            events.add(replayTypedGap(limit.reason, time, time, frames = 1, known = limit.reason != "unsupported_ui"))
            return ReplayExtraction(events, emptyMap())
        }
        return ReplayExtraction(
            events,
            traversal.targets,
            if (options.declaredLabels.isEmpty()) NativeReplayFactSignature(snapshot, screen) else null,
        )
    }

    private inner class ViewTraversal(
        val snapshot: ReplayViewSnapshot,
        val screen: String,
        val frame: String,
        val width: Int,
        val height: Int,
        val options: NativeReplayOptions,
        val policy: NativeReplayPolicy,
    ) {
        val nodes = ArrayList<ReplayNodeRecord>()
        val targets = LinkedHashMap<View, ReplayViewTarget>()
        var unsupported = false
        private var nodeBytes = 0

        fun build() {
            val rects = NativeReplayGeometry(snapshot).rectangles()
            val ids = arrayOfNulls<String>(snapshot.count)
            val masked = BooleanArray(snapshot.count)
            var index = 0
            while (index < snapshot.count) {
                val raw = requireNotNull(snapshot.rows[index])
                val protection = protection(raw, raw.parent >= 0 && masked[raw.parent])
                val parent = if (raw.parent < 0) null else ids[raw.parent]
                traversalBound(
                    parent != null ||
                        (!protection.privacy.omitted && protection.primitive == ReplayPrimitive.CONTAINER),
                    "unsupported_ui",
                )
                val rect = if (raw.parent < 0) ReplayRect(0, 0, width, height) else rectangle(rects[index])
                if (!raw.visible || rect == null) {
                    index = raw.end
                    continue
                }
                val id = handle(raw.view)
                val node =
                    ReplayNodeRecord(
                        id,
                        parent,
                        if (protection.privacy.omitted) {
                            ReplayPrimitive.PLACEHOLDER
                        } else {
                            requireNotNull(
                                protection.primitive,
                            )
                        },
                        protection.privacy,
                        rect,
                        raw.declaration?.key,
                    )
                val bytes = node.encodedBytes() + 1
                traversalBound(nodeBytes + bytes + 256 <= policy.limits.eventBytes, "byte_limit")
                nodeBytes += bytes
                nodes.add(node)
                ids[index] = id
                masked[index] = protection.privacy == ReplayPrivacy.MASKED
                if (protection.privacy.omitted) {
                    if (protection.privacy == ReplayPrivacy.UNSUPPORTED) unsupported = true
                    index = raw.end
                } else {
                    targets[raw.view] =
                        ReplayViewTarget(id, frame, requireNotNull(protection.primitive).wire, protection.label)
                    index++
                }
            }
        }

        private fun protection(
            raw: ReplayRawView,
            ancestorMasked: Boolean,
        ): ReplayViewProtection {
            val declaration = raw.declaration
            val key = declaration?.key
            val blocked =
                declaration?.treatment == ReplayViewTreatment.BLOCK ||
                    (options.blockRules + policy.blocks).any { it.matches(options.adapterId, screen, key) }
            val masked =
                ancestorMasked ||
                    declaration?.treatment == ReplayViewTreatment.MASK ||
                    (options.maskRules + policy.masks).any { it.matches(options.adapterId, screen, key) }
            val type = raw.kind
            val label = if (masked || blocked || type == null) null else eligibleLabel(declaration?.labelKey)
            val contentBearing =
                type != ReplayPrimitive.CONTAINER &&
                    type != ReplayPrimitive.BUTTON &&
                    type != ReplayPrimitive.PLACEHOLDER
            val privacy =
                when {
                    blocked -> ReplayPrivacy.BLOCKED
                    type == null -> ReplayPrivacy.UNSUPPORTED
                    masked || contentBearing -> ReplayPrivacy.MASKED
                    type == ReplayPrimitive.BUTTON && label == null -> ReplayPrivacy.MASKED
                    else -> ReplayPrivacy.STRUCTURAL
                }
            return ReplayViewProtection(type, privacy, label.takeIf { privacy == ReplayPrivacy.STRUCTURAL })
        }

        private fun eligibleLabel(key: String?): String? {
            if (key == null || key !in policy.labelKeys) return null
            val text = options.declaredLabels[key] ?: return null
            return key.takeIf { REPLAY_LABEL_TEXT.matches(text) && options.redactLabel.redact(text) == text }
        }

        private fun rectangle(raw: android.graphics.Rect?): ReplayRect? {
            if (raw == null) return null
            val viewport = requireNotNull(snapshot.viewport)
            val x = quantize(raw.left - viewport.left, snapshot.density).coerceIn(0, width)
            val y = quantize(raw.top - viewport.top, snapshot.density).coerceIn(0, height)
            val right = quantize(raw.right - viewport.left, snapshot.density).coerceIn(0, width)
            val bottom = quantize(raw.bottom - viewport.top, snapshot.density).coerceIn(0, height)
            if (right <= x || bottom <= y) return null
            return ReplayRect(x, y, right - x, bottom - y)
        }
    }

    private fun handle(view: View): String =
        handles.getOrPut(view) {
            traversalBound(nextHandle < 10_000, "node_limit")
            "n${(++nextHandle).toString(16).padStart(16, '0')}"
        }
}

private fun quantize(
    pixels: Int,
    density: Double,
): Int {
    require(density.isFinite() && density > 0) { "invalid logical coordinates" }
    return (pixels / density * 4).roundToInt()
}

private data class ReplayViewProtection(
    val primitive: ReplayPrimitive?,
    val privacy: ReplayPrivacy,
    val label: String?,
)

private fun traversalBound(
    allowed: Boolean,
    reason: String,
) {
    if (!allowed) throw ReplayTraversalLimit(reason)
}
