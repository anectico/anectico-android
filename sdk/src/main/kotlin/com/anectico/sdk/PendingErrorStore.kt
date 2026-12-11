package com.anectico.sdk

import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock

internal class PendingErrorStore(
    private val dir: File,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    private val maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    private val outcomes: OtlpDeliveryOutcomes = OtlpDeliveryOutcomes(),
    private val listFiles: (File) -> Array<File>? = { it.listFiles() },
    private val move: (File, File) -> Boolean = { source, target -> source.renameTo(target) },
    private val delete: (File) -> Boolean = { it.delete() },
) {
    private val lock = Any()
    private val reported = mutableSetOf<String>()
    private val active = mutableMapOf<String, Int>()
    private val drainLock = ReentrantLock()

    fun size(): Int =
        synchronized(lock) {
            runCatching {
                val files = files()
                var count = active.values.sum()
                for (file in files.filter { it.name.endsWith(FILE_SUFFIX) }) {
                    val records = read(file)?.let(::spanCount)
                    if (records == null) {
                        outcomes.uncertain("pending_error_unreadable")
                    } else {
                        count = Math.addExact(count, records)
                    }
                }
                count
            }.getOrElse {
                outcomes.unavailable("pending_error_listing_failed")
                0
            }
        }

    fun save(json: String): Boolean =
        synchronized(lock) {
            runCatching {
                if (json.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES || maxFiles < 1) return@runCatching false
                if (!dir.exists() && !dir.mkdirs()) throw IOException("spool directory unavailable")
                prune(files(), reservedSlots = 1)
                val tmp = File(dir, "${UUID.randomUUID()}$TMP_SUFFIX")
                tmp.writeText(json, Charsets.UTF_8)
                val target = File(dir, "${UUID.randomUUID()}$FILE_SUFFIX")
                val saved = move(tmp, target)
                if (!saved) delete(tmp)
                if (!saved) outcomes.unavailable("pending_error_write_failed")
                saved
            }.getOrElse {
                outcomes.unavailable("pending_error_write_failed")
                false
            }
        }

    fun drain(transport: Transport) {
        if (drainLock.isHeldByCurrentThread || !drainLock.tryLock()) return
        try {
            val ready =
                synchronized(lock) {
                    val listed = files()
                    outcomes.unavailable(null)
                    sweep(listed)
                    prune(listed)
                }
            for (file in ready) {
                val claimed = synchronized(lock) { claim(file) } ?: continue
                val result =
                    runCatching { transport.sendOtlp(claimed.json) }.getOrElse {
                        AnecticoLog.e("pending-error send threw; keeping retryable payload", it)
                        TransportResult.Retryable(retryAfterMs = null)
                    }
                synchronized(lock) { settle(claimed, result) }
            }
        } catch (_: IOException) {
            outcomes.unavailable("pending_error_listing_failed")
        } catch (_: SecurityException) {
            outcomes.unavailable("pending_error_listing_failed")
        } finally {
            drainLock.unlock()
        }
    }

    private data class Claim(
        val ready: File,
        val sending: File,
        val json: String,
    )

    private fun claim(file: File): Claim? {
        if (!file.exists()) return null
        val json = read(file)
        val count = json?.let(::spanCount)
        if (json.isNullOrEmpty() || count == null) {
            discard(file, "pending_error_unreadable")
            return null
        }
        val sending = File(dir, file.name.removeSuffix(FILE_SUFFIX) + SENDING_SUFFIX)
        if (!move(file, sending)) {
            outcomes.unavailable("pending_error_claim_failed")
            return null
        }
        active[sending.name] = count
        return Claim(file, sending, json)
    }

    private fun settle(
        claim: Claim,
        result: TransportResult,
    ) {
        try {
            if (result is TransportResult.Retryable) {
                if (!move(claim.sending, claim.ready)) {
                    outcomes.unavailable("pending_error_retry_restore_failed")
                } else {
                    prune(files())
                }
            } else {
                reported.add(claim.sending.name)
                cleanup(claim.sending)
            }
        } finally {
            active.remove(claim.sending.name)
        }
    }

    private fun cleanup(file: File) {
        if (delete(file) || !file.exists()) {
            reported.remove(file.name)
        } else {
            outcomes.unavailable("pending_error_cleanup_failed")
        }
    }

    private fun files(): List<File> {
        if (!dir.exists()) return emptyList()
        return listFiles(dir)?.toList() ?: throw IOException("cannot list pending errors")
    }

    private fun read(file: File): String? =
        runCatching {
            if (file.length() > MAX_PAYLOAD_BYTES) null else file.readText(Charsets.UTF_8)
        }.getOrNull()

    private fun spanCount(json: String): Int? = otlpRecordCount(json, "resourceSpans", "scopeSpans", "spans")

    private fun sweep(files: List<File>) {
        val existing = files.mapTo(mutableSetOf()) { it.name }
        reported.retainAll(existing)
        val cutoff = System.currentTimeMillis() - STALE_TMP_MS
        for (file in files) {
            if (file.name.endsWith(TMP_SUFFIX) && file.lastModified() < cutoff) delete(file)
            if (!file.name.endsWith(SENDING_SUFFIX) || file.name in active) continue
            if (reported.add(file.name)) {
                val count = read(file)?.let(::spanCount)
                if (count != null) outcomes.record(TransportResult.Unknown("pending_error_interrupted_send"), count)
                outcomes.uncertain("pending_error_interrupted_send")
            }
            cleanup(file)
        }
    }

    private fun prune(
        files: List<File>,
        reservedSlots: Int = 0,
    ): List<File> {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        val ready = files.filter { it.name.endsWith(FILE_SUFFIX) }.sortedBy { it.lastModified() }.toMutableList()
        val expired = ready.filter { it.lastModified() < cutoff }
        for (file in expired) {
            if (!discard(file, "pending_error_expired")) throw IOException("cannot retire expired error")
            ready.remove(file)
        }
        val allowed = (maxFiles - reservedSlots).coerceAtLeast(0)
        for (file in ready.take((ready.size - allowed).coerceAtLeast(0))) {
            if (!discard(file, "pending_error_overflow")) throw IOException("cannot retire excess error")
            ready.remove(file)
        }
        return ready
    }

    private fun discard(
        file: File,
        reason: String,
    ): Boolean {
        val json = read(file)
        val count = json?.let(::spanCount)
        val retired = File(dir, file.name.removeSuffix(FILE_SUFFIX) + SENDING_SUFFIX)
        if (!move(file, retired)) {
            outcomes.unavailable("pending_error_claim_failed")
            return false
        }
        reported.add(retired.name)
        if (count == null) {
            outcomes.uncertain("pending_error_unreadable")
        } else {
            outcomes.reject(reason, count)
        }
        cleanup(retired)
        return true
    }

    companion object {
        private const val FILE_SUFFIX = ".json"
        private const val TMP_SUFFIX = ".tmp"
        private const val SENDING_SUFFIX = ".sending"
        const val STALE_TMP_MS = 60_000L
        const val DEFAULT_MAX_FILES = 100
        const val DEFAULT_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1_000
        const val MAX_PAYLOAD_BYTES = 4 * 1024 * 1024
    }
}
