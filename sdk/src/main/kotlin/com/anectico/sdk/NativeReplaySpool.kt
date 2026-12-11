@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque

internal data class ReplayReceiptBinding(
    val projectID: String,
    val sessionID: String,
    val index: Int,
    val digest: String,
    val decodedBytes: Int,
    val events: Int,
    val frames: Int,
) {
    fun matches(bytes: ByteArray): Boolean =
        runCatching {
            val obj = JSONObject(NativeReplayJson.scan(bytes, maxBytes = 8192)).getJSONObject("acknowledgement")
            obj.string("project_id") == projectID &&
                obj.string("session_id") == sessionID &&
                obj.replayInt("chunk_index", 0, 999) == index.toLong() &&
                obj.string("format") == "native_structural" &&
                obj.replayInt("format_version") == 1L &&
                obj.string("events_sha256") == digest &&
                obj.replayInt("decoded_bytes") == decodedBytes.toLong() &&
                obj.replayInt("event_count") == events.toLong() &&
                obj.replayInt("frame_count") == frames.toLong()
        }.getOrDefault(false)
}

internal data class ReplaySpoolItem(
    val file: File,
    val bytes: Int,
    val bodyDigest: String,
    val admittedAt: Long,
    val receipt: ReplayReceiptBinding,
) {
    fun body(): ByteArray {
        require(file.length() == bytes.toLong() && bytes <= 264_192) { "replay spool changed" }
        return file.readBytes().also { require(replaySha256(it) == bodyDigest) { "replay spool corruption" } }
    }
}

internal class NativeReplaySpool(
    private val directory: File,
) {
    private val items = ArrayDeque<ReplaySpoolItem>()
    private val marker = File(directory.parentFile, "${directory.name}.open")
    private var storedBytes = 0
    private var open: ReplayOpenChunk? = null
    var nextIndex = 0
        private set
    var healthy = true
        private set
    var recovered = false
        private set
    val bytes: Int get() = storedBytes + (open?.reserveBytes ?: 0)
    val count: Int get() = items.size + if (open == null) 0 else 1
    val deadline: Long? get() = open?.deadline

    init {
        healthy =
            runCatching {
                recovered = marker.exists() || directory.listFiles().orEmpty().isNotEmpty()
                check(directory.isDirectory || directory.mkdirs())
                check(directory.setReadable(false, false) && directory.setReadable(true, true))
                check(directory.setWritable(false, false) && directory.setWritable(true, true))
                check(directory.setExecutable(false, false) && directory.setExecutable(true, true))
                directory.listFiles()?.forEach { check(it.delete()) }
                check(!marker.exists() || marker.delete())
            }.isSuccess
    }

    fun first(): ReplaySpoolItem? = items.peekFirst()

    fun lossCounts(): Pair<Int, Int> =
        items.sumOf { it.receipt.events } + (open?.events ?: 0) to
            items.sumOf { it.receipt.frames } + (open?.frames ?: 0)

    fun hasRoom(
        limits: NativeReplayLimits,
        reserveBytes: Int,
    ): Boolean = healthy && (open != null || count < limits.spoolChunks) && reserveBytes <= limits.spoolBytes - bytes

    fun append(
        metadata: ReplayChunkMetadata,
        encoded: ByteArray,
        events: Int,
        frames: Int,
        admittedAt: Long,
        limits: NativeReplayLimits,
        coalesce: Boolean,
    ): Boolean {
        if (!healthy || encoded.size > limits.chunkBytes) return false
        if (open?.metadata?.identity?.let { it != metadata.identity } == true) return false
        val active = open
        val shouldSeal =
            active?.let {
                admittedAt >= it.deadline || !coalesce || !it.canAppend(encoded.size, events, frames)
            } ?: false
        if (shouldSeal && !sealOpen()) return false
        if (open == null && !begin(metadata, admittedAt, encoded.size, limits)) return false
        val chunk = requireNotNull(open)
        if (!chunk.canAppend(encoded.size, events, frames) ||
            storedBytes + chunk.reserveAfter(encoded.size) > limits.spoolBytes
        ) {
            return false
        }
        chunk.append(encoded, events, frames, metadata.end)
        return if (!coalesce || chunk.frames >= 8 || chunk.events >= 64) sealOpen() else true
    }

    private fun begin(
        metadata: ReplayChunkMetadata,
        admittedAt: Long,
        bytes: Int,
        limits: NativeReplayLimits,
    ): Boolean {
        if (!hasRoom(limits, bytes + 2048) || nextIndex >= 1000 || !markOpen()) return false
        open = ReplayOpenChunk(metadata.copy(index = nextIndex), admittedAt, limits)
        return true
    }

    fun sealIfDue(now: Long): Boolean = open?.let { if (now >= it.deadline) sealOpen() else true } ?: true

    fun sealOpen(): Boolean {
        val chunk = open ?: return healthy
        if (!healthy) return false
        val encoded = chunk.freeze()
        val body = replayEnvelope(chunk.metadata, encoded)
        val identity = chunk.metadata.identity
        val receipt =
            ReplayReceiptBinding(
                identity.project,
                identity.recording,
                chunk.metadata.index,
                replayTrace("anectico.replay.digest") { replaySha256(encoded) },
                encoded.size,
                chunk.events,
                chunk.frames,
            )
        val success = replayTrace("anectico.replay.spool") { persist(body, chunk.admittedAt, receipt) }
        encoded.fill(0)
        chunk.clear()
        open = null
        if (success) {
            nextIndex++
        } else {
            healthy = false
            purge()
        }
        return success
    }

    private fun persist(
        body: ByteArray,
        admittedAt: Long,
        receipt: ReplayReceiptBinding,
    ): Boolean {
        val final = File(directory, "${receipt.sessionID}-${receipt.index.toString().padStart(4, '0')}.json")
        val temporary = File(directory, "pending.tmp")
        return runCatching {
            check(!final.exists())
            FileOutputStream(temporary).use { output ->
                output.write(body)
                output.fd.sync()
            }
            check(temporary.setReadable(false, false) && temporary.setReadable(true, true))
            check(temporary.setWritable(false, false) && temporary.setWritable(true, true))
            check(temporary.renameTo(final))
            items.addLast(ReplaySpoolItem(final, body.size, replaySha256(body), admittedAt, receipt))
            storedBytes += body.size
        }.isSuccess
    }

    private fun markOpen(): Boolean {
        val result =
            runCatching {
                check(marker.exists() || marker.createNewFile())
                check(marker.setReadable(false, false) && marker.setReadable(true, true))
                check(marker.setWritable(false, false) && marker.setWritable(true, true))
            }.isSuccess
        if (!result) healthy = false
        return result
    }

    fun remove(item: ReplaySpoolItem): Boolean {
        if (items.peekFirst() !== item) return false
        if (!item.file.delete()) {
            healthy = false
            return false
        }
        items.removeFirst()
        storedBytes -= item.bytes
        if (items.isEmpty() && open == null) {
            if (marker.exists() && !marker.delete()) {
                healthy = false
                return false
            }
        }
        return true
    }

    fun purge(): Boolean {
        open?.clear()
        open = null
        nextIndex = 0
        val success =
            runCatching {
                directory.listFiles()?.forEach { check(it.delete()) }
                check(!marker.exists() || marker.delete())
            }.isSuccess
        if (success) {
            items.clear()
            storedBytes = 0
        }
        if (!success) healthy = false
        return success
    }
}
