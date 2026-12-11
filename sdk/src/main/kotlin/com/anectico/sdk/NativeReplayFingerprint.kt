@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

internal fun replayFrameFingerprint(
    events: List<ReplayEventRecord>,
    keys: Map<String, String>,
): Long? {
    val frame = events.filterIsInstance<ReplayEventRecord.Frame>().lastOrNull() ?: return null
    val hash = ReplayFrameFingerprint(frame.nodes.size)
    for (node in frame.nodes) {
        hash.node(
            node.id,
            node.parent,
            node.primitive.wire,
            node.privacy.wire,
            intArrayOf(node.rect.x, node.rect.y, node.rect.width, node.rect.height),
            keys[node.id] ?: node.key,
        )
    }
    return hash.value(events.any { it.isReplayRegionMarker() })
}

internal class ReplayFrameFingerprint(
    nodeCount: Int,
) {
    private var hash = 0xcbf29ce484222325UL.toLong()

    init {
        integer(nodeCount.toLong())
    }

    private fun byte(value: Int) {
        hash = (hash xor (value.toLong() and 255)) * 0x100000001b3L
    }

    private fun integer(value: Long) {
        for (shift in 0..56 step 8) byte((value ushr shift).toInt())
    }

    private fun text(value: String?) {
        if (value == null) {
            byte(0)
            return
        }
        val bytes = value.toByteArray(Charsets.UTF_8)
        byte(1)
        integer(bytes.size.toLong())
        for (b in bytes) byte(b.toInt())
    }

    fun node(
        id: String,
        parent: String?,
        primitive: String,
        privacy: String,
        rect: IntArray,
        key: String?,
    ) {
        require(rect.size == 4)
        text(id)
        text(parent)
        text(primitive)
        text(privacy)
        for (v in rect) integer(v.toLong())
        text(key)
    }

    fun value(unsupported: Boolean): Long = (hash xor if (unsupported) 1L else 0L) * 0x100000001b3L

    fun hex(unsupported: Boolean): String =
        java.lang.Long
            .toUnsignedString(value(unsupported), 16)
            .padStart(16, '0')
}

internal fun validateDuplicate(
    events: List<ReplayEventRecord>,
    stream: ReplayStream,
    limits: NativeReplayLimits,
    nativeFacts: Boolean,
) {
    if (nativeFacts && events.size == 1) {
        NativeReplayFormat.validateUnchanged(events.single() as ReplayEventRecord.Frame, stream, limits)
    } else {
        NativeReplayFormat.validate(events, stream, limits, rate = false)
    }
}

internal fun ReplayRecording.rememberFingerprint(
    next: ReplayStream,
    value: Long?,
    nodes: List<ReplayNodeRecord>?,
) {
    if (next.frame == null) {
        fingerprint = null
        fingerprintNodes = null
    } else if (value != null) {
        fingerprint = value
        fingerprintNodes = nodes
    }
}

internal fun ReplayRecording.reusesFingerprint(
    nodes: List<ReplayNodeRecord>?,
    nativeFacts: Boolean,
): Boolean = nativeFacts && nodes != null && nodes === fingerprintNodes && fingerprint != null

internal fun ReplayEventRecord.isReplayRegionMarker(): Boolean =
    this is ReplayEventRecord.Gap &&
        reason == ReplayGapReason.UNSUPPORTED_UI &&
        events == 0 &&
        frames == 0 &&
        !known &&
        !saturated
