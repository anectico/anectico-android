@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

internal class ReplayStructureLimit(
    val reason: String,
    val rotateRecording: Boolean = false,
) : IllegalArgumentException(reason)

internal fun replayLimit(
    allowed: Boolean,
    reason: String,
    rotateRecording: Boolean = false,
) {
    if (!allowed) throw ReplayStructureLimit(reason, rotateRecording)
}

internal data class ReplayNode(
    val primitive: ReplayPrimitive,
    val privacy: ReplayPrivacy,
    val depth: Int,
)

internal data class ReplayStream(
    var ordinal: Int = 0,
    var timestamp: Long = 0,
    var frames: Int = 0,
    var width: Int = 0,
    var height: Int = 0,
    var screen: String = "",
    var frame: String? = null,
    var lastFrame: String = "",
    var nodes: Map<String, ReplayNode> = emptyMap(),
    val handles: MutableSet<String> = HashSet(),
    val eventTimes: MutableList<Long> = ArrayList(),
    val frameTimes: MutableList<Long> = ArrayList(),
) {
    fun snapshot() =
        copy(handles = HashSet(handles), eventTimes = ArrayList(eventTimes), frameTimes = ArrayList(frameTimes))
}

internal object NativeReplayFormat {
    private val nodeToken = Regex("n[0-9a-f]{16}")
    private val frameToken = Regex("f[0-9a-f]{16}")
    val gapReasons = ReplayGapReason.entries.map { it.wire }.toSet()

    fun validate(
        bytes: ByteArray,
        previous: ReplayStream = ReplayStream(),
        limits: NativeReplayLimits = NativeReplayLimits(),
        cancelled: () -> Boolean = {
            false
        },
    ): ReplayStream =
        try {
            validate(NativeReplayCodec.decode(bytes, limits), previous, limits, cancelled = cancelled)
        } catch (failure: IllegalArgumentException) {
            throw failure
        } catch (_: Exception) {
            throw IllegalArgumentException("invalid native structure")
        }

    fun validate(
        events: List<ReplayEventRecord>,
        previous: ReplayStream,
        limits: NativeReplayLimits,
        rate: Boolean = true,
        cancelled: () -> Boolean = {
            false
        },
    ): ReplayStream {
        require(events.size in 1..64) { "event count" }
        val next = previous.snapshot()
        val framesBefore = next.frames
        for (event in events) {
            require(!cancelled()) { "cancelled" }
            require(event.ordinal in 1..10_000 && event.ordinal == next.ordinal + 1) { "noncontiguous ordinal" }
            require(event.time in next.timestamp..600_000) { "backwards time" }
            require(next.ordinal != 0 || event is ReplayEventRecord.Screen) { "screen must be first" }
            if (rate) consumeRate(next.eventTimes, event.time, limits.eventsPerSecond)
            when (event) {
                is ReplayEventRecord.Screen -> {
                    require(REPLAY_STATIC_TOKEN.matches(event.screen)) { "invalid screen declaration" }
                    viewport(event.viewport, next)
                    next.screen = event.screen
                    next.frame = null
                }
                is ReplayEventRecord.Viewport -> {
                    viewport(event.viewport, next)
                    next.frame = null
                }
                is ReplayEventRecord.Frame -> frame(event, next, limits, rate, cancelled)
                is ReplayEventRecord.Action -> action(event, next)
                is ReplayEventRecord.Gap -> gap(event, next)
            }
            next.ordinal++
            next.timestamp = event.time
        }
        require(next.frames - framesBefore <= 8 && next.frames <= 1200) { "frame lifetime limit" }
        return next
    }

    fun validateUnchanged(
        event: ReplayEventRecord.Frame,
        previous: ReplayStream,
        limits: NativeReplayLimits,
    ) {
        require(event.ordinal in 1..10_000 && event.ordinal == previous.ordinal + 1) { "noncontiguous ordinal" }
        require(event.time in previous.timestamp..600_000) { "backwards time" }
        require(
            frameToken.matches(event.id) && event.id > previous.lastFrame && previous.frame != null,
        ) { "frame order" }
        replayLimit(event.nodes.size in 1..limits.nodesPerFrame, "node_limit")
    }

    private fun viewport(
        value: ReplayViewport,
        stream: ReplayStream,
    ) {
        require(value.width in 1..32768 && value.height in 1..32768) { "invalid viewport" }
        require(
            (value.orientation == "portrait" && value.width <= value.height) ||
                (value.orientation == "landscape" && value.height <= value.width),
        ) { "invalid orientation" }
        stream.width = value.width
        stream.height = value.height
    }

    private fun frame(
        event: ReplayEventRecord.Frame,
        stream: ReplayStream,
        limits: NativeReplayLimits,
        rate: Boolean,
        cancelled: () -> Boolean,
    ) {
        require(
            frameToken.matches(event.id) && event.id > stream.lastFrame && stream.screen.isNotEmpty(),
        ) { "frame order" }
        replayLimit(event.nodes.size in 1..limits.nodesPerFrame, "node_limit")
        val nodes = LinkedHashMap<String, ReplayNode>()
        for ((index, node) in event.nodes.withIndex()) {
            require(!cancelled()) { "cancelled" }
            require(nodeToken.matches(node.id) && node.id !in nodes) { "invalid node" }
            val depth =
                if (index == 0) {
                    require(
                        node.parent == null && node.primitive == ReplayPrimitive.CONTAINER && !node.privacy.omitted,
                    ) { "invalid root" }
                    1
                } else {
                    val parent = nodes[node.parent] ?: throw IllegalArgumentException("missing parent")
                    require(!parent.privacy.omitted) { "omitted subtree has children" }
                    require(
                        parent.privacy != ReplayPrivacy.MASKED || node.privacy != ReplayPrivacy.STRUCTURAL,
                    ) { "masked ancestor" }
                    parent.depth + 1
                }
            replayLimit(depth <= limits.nodeDepth, "depth_limit")
            require(!node.privacy.omitted || node.primitive == ReplayPrimitive.PLACEHOLDER) { "omission primitive" }
            rect(node.rect, stream, index == 0)
            if (node.id !in stream.handles) {
                replayLimit(stream.handles.size < 10_000, "node_limit", rotateRecording = true)
                stream.handles.add(node.id)
            }
            nodes[node.id] = ReplayNode(node.primitive, node.privacy, depth)
        }
        if (rate) consumeRate(stream.frameTimes, event.time, limits.framesPerSecond)
        stream.frame = event.id
        stream.lastFrame = event.id
        stream.nodes = nodes
        stream.frames++
    }

    private fun rect(
        rect: ReplayRect,
        stream: ReplayStream,
        root: Boolean,
    ) {
        require(rect.x in 0..32768 && rect.y in 0..32768 && rect.width in 1..32768 && rect.height in 1..32768) {
            "invalid rectangle"
        }
        require(
            rect.x + rect.width <= stream.width && rect.y + rect.height <= stream.height,
        ) { "rectangle outside viewport" }
        if (root) {
            require(rect.x == 0 && rect.y == 0 && rect.width == stream.width && rect.height == stream.height) {
                "root must cover viewport"
            }
        }
    }

    private fun action(
        event: ReplayEventRecord.Action,
        stream: ReplayStream,
    ) {
        require(event.frame == stream.frame) { "stale action frame" }
        val target = stream.nodes[event.node] ?: throw IllegalArgumentException("missing action node")
        require(!target.privacy.omitted) { "omitted action target" }
        when (event.action) {
            ReplayActionKind.INPUT ->
                require(
                    target.primitive == ReplayPrimitive.INPUT || target.primitive == ReplayPrimitive.TOGGLE,
                ) { "input placeholder only" }
            ReplayActionKind.SCROLL -> {
                require(target.primitive == ReplayPrimitive.SCROLL) { "scroll target" }
                require(event.x in 0..131072 && event.y in 0..131072) { "invalid scroll" }
            }
            ReplayActionKind.TAP ->
                event.label?.let { label ->
                    require(target.privacy == ReplayPrivacy.STRUCTURAL) { "masked label" }
                    require(
                        REPLAY_STATIC_TOKEN.matches(label.key) && REPLAY_LABEL_TEXT.matches(label.text),
                    ) { "invalid declaration" }
                }
        }
    }

    private fun gap(
        event: ReplayEventRecord.Gap,
        stream: ReplayStream,
    ) {
        require(event.from in 0..event.time && event.events in 0..10_000 && event.frames in 0..1200) { "gap interval" }
        require(event.known || (event.events == 0 && event.frames == 0)) { "unknown loss cannot invent counts" }
        stream.frame = null
    }

    private fun consumeRate(
        times: MutableList<Long>,
        timestamp: Long,
        limit: Int,
    ) {
        times.removeAll { it <= timestamp - 1000 }
        replayLimit(times.size < limit, "rate_limit")
        times.add(timestamp)
    }
}
