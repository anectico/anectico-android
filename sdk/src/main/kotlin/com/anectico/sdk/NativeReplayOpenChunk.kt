@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

internal data class ReplayChunkIdentity(
    val project: String,
    val recording: String,
    val owner: String,
    val origin: Long,
    val adapter: String,
    val source: ReplaySource,
    val revision: String,
)

internal data class ReplayChunkMetadata(
    val identity: ReplayChunkIdentity,
    val index: Int,
    val start: Long,
    val end: Long,
)

internal class ReplayOpenChunk(
    var metadata: ReplayChunkMetadata,
    val admittedAt: Long,
    val limits: NativeReplayLimits,
) {
    private val arrays = ArrayList<ByteArray>()
    var encodedBytes = 2
        private set
    var events = 0
        private set
    var frames = 0
        private set
    val reserveBytes: Int get() = encodedBytes + 2048
    val deadline: Long get() = admittedAt + 2000

    fun canAppend(
        bytes: Int,
        events: Int,
        frames: Int,
    ): Boolean = this.events + events <= 64 && this.frames + frames <= 8 && combinedBytes(bytes) <= limits.chunkBytes

    fun append(
        encoded: ByteArray,
        events: Int,
        frames: Int,
        end: Long,
    ) {
        encodedBytes = combinedBytes(encoded.size)
        arrays.add(encoded)
        this.events += events
        this.frames += frames
        metadata = metadata.copy(end = end)
    }

    fun reserveAfter(bytes: Int): Int = combinedBytes(bytes) + 2048

    fun freeze(): ByteArray {
        val result = ByteArray(encodedBytes)
        result[0] = '['.code.toByte()
        var position = 1
        arrays.forEachIndexed { index, array ->
            if (index > 0) result[position++] = ','.code.toByte()
            array.copyInto(result, position, 1, array.lastIndex)
            position += array.size - 2
        }
        result[position] = ']'.code.toByte()
        return result
    }

    fun clear() {
        arrays.forEach { it.fill(0) }
        arrays.clear()
    }

    private fun combinedBytes(bytes: Int): Int = encodedBytes + bytes - 2 + if (arrays.isEmpty()) 0 else 1
}

internal fun replayChunkMetadata(
    current: ReplayRecording,
    events: List<ReplayEventRecord>,
    options: NativeReplayOptions,
    source: ReplaySource,
    revision: String,
): ReplayChunkMetadata =
    ReplayChunkMetadata(
        ReplayChunkIdentity(
            options.projectId,
            current.id,
            current.owner,
            current.origin,
            options.adapterId,
            source,
            revision,
        ),
        current.index,
        events.first().time,
        events.last().time,
    )
