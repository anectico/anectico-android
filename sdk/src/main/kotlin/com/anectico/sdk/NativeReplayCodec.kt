@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject

internal object NativeReplayCodec {
    private val shared = setOf("format", "format_version", "kind", "ordinal", "timestamp_ms")

    fun decode(
        bytes: ByteArray,
        limits: NativeReplayLimits = NativeReplayLimits(),
        candidate: Boolean = false,
    ): List<ReplayEventRecord> {
        val text =
            NativeReplayJson.scan(
                bytes,
                if (candidate) 65_536 else limits.chunkBytes,
                eventBytes = limits.eventBytes,
                rootItems = if (candidate) 16 else 64,
                maxFrames = if (candidate) 1 else 8,
            )
        val input = JSONArray(text)
        require(input.length() in 1..if (candidate) 16 else 64) { "event count" }
        return (0 until input.length()).map { event(input.getJSONObject(it), candidate) }
    }

    private fun event(
        value: JSONObject,
        candidate: Boolean,
    ): ReplayEventRecord {
        require(value.string("format") == "native_structural" && value.replayInt("format_version") == 1L) {
            "unsupported format"
        }
        val ordinal =
            if (candidate) {
                require(!value.has("ordinal")) { "source may not assign ordinal" }
                value.put("ordinal", 0)
                0
            } else {
                value.replayInt("ordinal", 1, 10_000).toInt()
            }
        val time = value.replayInt("timestamp_ms", 0, 600_000)
        val layout = value.keys().asSequence().toList()
        return when (value.string("kind")) {
            "screen" -> {
                value.replayKeys(shared + setOf("declared_screen", "viewport"))
                ReplayEventRecord.Screen(
                    time,
                    value.string("declared_screen"),
                    viewport(value.getJSONObject("viewport")),
                    ordinal,
                    layout,
                )
            }
            "viewport" -> {
                value.replayKeys(shared + "viewport")
                ReplayEventRecord.Viewport(time, viewport(value.getJSONObject("viewport")), ordinal, layout)
            }
            "frame" -> {
                value.replayKeys(shared + setOf("frame_id", "nodes"))
                val nodes = value.getJSONArray("nodes")
                ReplayEventRecord.Frame(
                    time,
                    value.string("frame_id"),
                    (0 until nodes.length()).map {
                        node(nodes.getJSONObject(it))
                    },
                    ordinal,
                    layout,
                )
            }
            "tap", "input_change", "scroll" -> action(value, time, ordinal, layout)
            "gap" -> gap(value, time, ordinal, layout)
            else -> throw IllegalArgumentException("unknown event kind")
        }
    }

    private fun viewport(value: JSONObject): ReplayViewport {
        value.replayKeys(setOf("width", "height", "orientation"))
        return ReplayViewport(
            value.replayInt("width", 1, 32768).toInt(),
            value.replayInt("height", 1, 32768).toInt(),
            value.string("orientation"),
            value.keys().asSequence().toList(),
        )
    }

    private fun node(value: JSONObject): ReplayNodeRecord {
        value.replayKeys(setOf("id", "parent_id", "primitive", "privacy", "rect"))
        return ReplayNodeRecord(
            value.string("id"),
            if (value.get("parent_id") === JSONObject.NULL) null else value.string("parent_id"),
            ReplayPrimitive.entries.first { it.wire == value.string("primitive") },
            ReplayPrivacy.entries.first { it.wire == value.string("privacy") },
            rect(value.getJSONObject("rect")),
            layout = value.keys().asSequence().toList(),
        )
    }

    private fun rect(value: JSONObject): ReplayRect {
        value.replayKeys(setOf("x", "y", "width", "height"))
        return ReplayRect(
            value.replayInt("x", 0, 32768).toInt(),
            value.replayInt("y", 0, 32768).toInt(),
            value.replayInt("width", 1, 32768).toInt(),
            value.replayInt("height", 1, 32768).toInt(),
            value.keys().asSequence().toList(),
        )
    }

    private fun action(
        value: JSONObject,
        time: Long,
        ordinal: Int,
        layout: List<String>,
    ): ReplayEventRecord.Action {
        val kind = ReplayActionKind.entries.first { it.wire == value.string("kind") }
        val additional =
            when (kind) {
                ReplayActionKind.INPUT -> setOf("state")
                ReplayActionKind.SCROLL -> setOf("x", "y")
                else -> emptySet()
            }
        value.replayKeys(
            shared + setOf("frame_id", "node_id") + additional,
            if (kind ==
                ReplayActionKind.TAP
            ) {
                setOf("declared_label")
            } else {
                emptySet()
            },
        )
        if (kind ==
            ReplayActionKind.INPUT
        ) {
            require(value.string("state") == "changed_masked") { "input placeholder only" }
        }
        val label =
            if (value.has("declared_label")) {
                val raw = value.getJSONObject("declared_label")
                raw.replayKeys(setOf("key", "text"))
                ReplayLabelRecord(raw.string("key"), raw.string("text"), raw.keys().asSequence().toList())
            } else {
                null
            }
        return ReplayEventRecord.Action(
            time,
            kind,
            value.string("frame_id"),
            value.string("node_id"),
            label,
            if (kind == ReplayActionKind.SCROLL) value.replayInt("x", 0, 131072).toInt() else 0,
            if (kind == ReplayActionKind.SCROLL) value.replayInt("y", 0, 131072).toInt() else 0,
            ordinal,
            layout,
        )
    }

    private fun gap(
        value: JSONObject,
        time: Long,
        ordinal: Int,
        layout: List<String>,
    ): ReplayEventRecord.Gap {
        value.replayKeys(
            shared +
                setOf("reason", "from_ms", "to_ms", "lost_events", "lost_frames", "counts_known", "counts_saturated"),
        )
        val from = value.replayInt("from_ms", 0, 600_000)
        require(value.replayInt("to_ms", from, 600_000) == time) { "gap interval" }
        return ReplayEventRecord.Gap(
            time,
            ReplayGapReason.entries.first { it.wire == value.string("reason") },
            from,
            value.replayInt("lost_events", 0, 10_000).toInt(),
            value.replayInt("lost_frames", 0, 1200).toInt(),
            value.replayBoolean("counts_known"),
            value.replayBoolean("counts_saturated"),
            ordinal,
            layout,
        )
    }
}

internal object ReplayEncodingLayout {
    private fun legacy(vararg fields: String): List<String> =
        JSONObject()
            .apply { fields.forEach { put(it, 0) } }
            .keys()
            .asSequence()
            .toList()

    private fun event(vararg fields: String): List<String> =
        legacy("format", "format_version", "kind", "timestamp_ms", *fields, "ordinal")

    val rect = legacy("x", "y", "width", "height")
    val viewport = legacy("width", "height", "orientation")
    val node = legacy("id", "parent_id", "primitive", "rect", "privacy")
    val label = legacy("key", "text")
    val screen = event("declared_screen", "viewport")
    val viewportEvent = event("viewport")
    val frame = event("frame_id", "nodes")
    val gap = event("reason", "from_ms", "to_ms", "lost_events", "lost_frames", "counts_known", "counts_saturated")
    private val tap = event("frame_id", "node_id")
    private val labeledTap = event("frame_id", "node_id", "declared_label")
    private val input = event("frame_id", "node_id", "state")
    private val scroll = event("frame_id", "node_id", "x", "y")

    fun action(
        kind: ReplayActionKind,
        label: Boolean,
    ): List<String> =
        when (kind) {
            ReplayActionKind.TAP -> if (label) labeledTap else tap
            ReplayActionKind.INPUT -> input
            ReplayActionKind.SCROLL -> scroll
        }
}

internal fun replayEnvelope(
    metadata: ReplayChunkMetadata,
    encoded: ByteArray,
): ByteArray {
    val identity = metadata.identity
    val prefix =
        JSONObject()
            .apply {
                put("session_id", identity.recording)
                put("distinct_id", identity.owner)
                put("chunk_index", metadata.index)
                put("origin_ms", identity.origin)
                put("start_ms", identity.origin + metadata.start)
                put("end_ms", identity.origin + metadata.end)
                put("format", "native_structural")
                put("format_version", 1)
                put("adapter_id", identity.adapter)
                put("source_mode", identity.source.wire)
                put("settings_revision", identity.revision)
            }.toString()
            .dropLast(1)
    return (prefix + ",\"events\":" + String(encoded, Charsets.UTF_8) + "}").toByteArray()
}

internal fun replayTypedGap(
    reason: String,
    from: Long,
    to: Long,
    events: Int = 0,
    frames: Int = 0,
    known: Boolean = false,
): ReplayEventRecord.Gap =
    ReplayEventRecord.Gap(
        to,
        ReplayGapReason.entries.first {
            it.wire == reason
        },
        from,
        if (known) events else 0,
        if (known) frames else 0,
        known,
        events == 10_000 || frames == 1200,
    )
