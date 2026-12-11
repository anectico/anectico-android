@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

internal data class ReplayEncoded(
    val bytes: ByteArray,
    val eventBytes: List<Int>,
)

internal class ReplayCanonicalWriter {
    private val buffer = StringBuilder(65_536)

    fun encode(
        events: List<ReplayEventRecord>,
        limits: NativeReplayLimits,
    ): ReplayEncoded {
        buffer.setLength(0)
        buffer.append('[')
        val sizes = ArrayList<Int>(events.size)
        for ((index, event) in events.withIndex()) {
            if (index > 0) buffer.append(',')
            val start = buffer.length
            event(event)
            val bytes = buffer.length - start
            replayLimit(bytes <= limits.eventBytes, "byte_limit")
            sizes.add(bytes)
            replayLimit(buffer.length + 1 <= limits.chunkBytes, "byte_limit")
        }
        buffer.append(']')
        return ReplayEncoded(buffer.toString().toByteArray(Charsets.UTF_8), sizes)
    }

    private inline fun obj(
        layout: List<String>,
        field: (String) -> Unit,
    ) {
        buffer.append('{')
        layout.forEachIndexed { index, key ->
            if (index != 0) buffer.append(',')
            quoted(key)
            buffer.append(':')
            field(key)
        }
        buffer.append('}')
    }

    private fun event(value: ReplayEventRecord) =
        obj(value.layout) { key ->
            when (key) {
                "format" -> quoted("native_structural")
                "format_version" -> buffer.append(1)
                "kind" -> quoted(value.kind)
                "ordinal" -> buffer.append(value.ordinal)
                "timestamp_ms" -> buffer.append(value.time)
                else -> details(value, key)
            }
            Unit
        }

    private fun details(
        value: ReplayEventRecord,
        key: String,
    ) {
        when (value) {
            is ReplayEventRecord.Screen ->
                if (key ==
                    "declared_screen"
                ) {
                    quoted(value.screen)
                } else {
                    viewport(value.viewport)
                }
            is ReplayEventRecord.Viewport -> viewport(value.viewport)
            is ReplayEventRecord.Frame ->
                if (key == "frame_id") {
                    quoted(value.id)
                } else {
                    buffer.append('[')
                    value.nodes.forEachIndexed { index, node ->
                        if (index > 0) buffer.append(',')
                        node(node)
                    }
                    buffer.append(']')
                }
            is ReplayEventRecord.Action -> action(value, key)
            is ReplayEventRecord.Gap -> gap(value, key)
        }
    }

    private fun viewport(value: ReplayViewport) =
        obj(value.layout) { key ->
            when (key) {
                "width" -> buffer.append(value.width)
                "height" -> buffer.append(value.height)
                "orientation" -> quoted(value.orientation)
            }
            Unit
        }

    private fun node(value: ReplayNodeRecord) =
        obj(value.layout) { key ->
            when (key) {
                "id" -> quoted(value.id)
                "parent_id" -> if (value.parent == null) buffer.append("null") else quoted(value.parent)
                "primitive" -> quoted(value.primitive.wire)
                "privacy" -> quoted(value.privacy.wire)
                "rect" -> rect(value.rect)
            }
            Unit
        }

    private fun rect(value: ReplayRect) =
        obj(value.layout) { key ->
            buffer.append(
                when (key) {
                    "x" -> value.x
                    "y" -> value.y
                    "width" -> value.width
                    "height" -> value.height
                    else -> error("invalid rectangle layout")
                },
            )
        }

    private fun action(
        value: ReplayEventRecord.Action,
        key: String,
    ) {
        when (key) {
            "frame_id" -> quoted(value.frame)
            "node_id" -> quoted(value.node)
            "state" -> quoted("changed_masked")
            "x" -> buffer.append(value.x)
            "y" -> buffer.append(value.y)
            "declared_label" -> {
                val label = requireNotNull(value.label)
                obj(label.layout) { field -> quoted(if (field == "key") label.key else label.text) }
            }
        }
    }

    private fun gap(
        value: ReplayEventRecord.Gap,
        key: String,
    ) {
        when (key) {
            "reason" -> quoted(value.reason.wire)
            "from_ms" -> buffer.append(value.from)
            "to_ms" -> buffer.append(value.time)
            "lost_events" -> buffer.append(value.events)
            "lost_frames" -> buffer.append(value.frames)
            "counts_known" -> buffer.append(value.known)
            "counts_saturated" -> buffer.append(value.saturated)
        }
    }

    private fun quoted(value: String) {
        buffer.append('"').append(value).append('"')
    }
}
