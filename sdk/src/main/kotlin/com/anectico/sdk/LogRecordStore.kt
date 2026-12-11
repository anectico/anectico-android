package com.anectico.sdk

import java.io.File
import java.io.RandomAccessFile

internal class LogRecordStore(
    private val file: File,
    private val move: (File, File) -> Boolean = { source, target -> source.renameTo(target) },
    private val delete: (File) -> Boolean = { it.delete() },
    private val writeAppend: (RandomAccessFile, ByteArray) -> Unit = { output, bytes -> output.write(bytes) },
) {
    private var claimed = emptySet<String>()
    private var claimUnreadable = false
    private var appendReady = false
    private var backupIsRecoverySource = false

    fun load(): List<QueuedLogRecord> {
        val receipt = readClaim()
        claimUnreadable = claimFile().exists() && receipt == null
        claimed = receipt.orEmpty().mapTo(mutableSetOf()) { it.id }
        if (claimUnreadable) return emptyList()
        val primary = read(file, recoverTail = true)
        appendReady = if (file.exists()) primary != null && endsWithNewline() else !backupFile().exists()
        backupIsRecoverySource = primary == null && backupFile().exists()
        return (primary ?: read(backupFile(), recoverTail = true)).orEmpty().filterNot { it.id in claimed }
    }

    fun append(
        record: QueuedLogRecord,
        snapshot: () -> List<QueuedLogRecord>,
    ): Boolean {
        if (claimUnreadable) return false
        if (!appendReady) return save(snapshot())
        return runCatching {
            val parent = file.parentFile ?: return@runCatching false
            if (!parent.exists() && !parent.mkdirs()) return@runCatching false
            RandomAccessFile(file, "rw").use { output ->
                val length = output.length()
                try {
                    output.seek(length)
                    writeAppend(output, record.persistedBytes)
                } catch (failure: Exception) {
                    appendReady = runCatching { output.setLength(length) }.isSuccess
                    throw failure
                }
            }
            true
        }.onFailure { AnecticoLog.w("failed to append to log queue") }.getOrDefault(false)
    }

    private fun endsWithNewline(): Boolean =
        runCatching {
            RandomAccessFile(file, "r").use {
                if (it.length() == 0L) return@use true
                it.seek(it.length() - 1)
                it.read() == '\n'.code
            }
        }.getOrDefault(false)

    fun claim(
        records: List<QueuedLogRecord>,
        remaining: List<QueuedLogRecord>,
    ): Boolean =
        runCatching {
            if (claimFile().exists()) return@runCatching false
            val parent = file.parentFile ?: return@runCatching false
            if (!parent.exists() && !parent.mkdirs()) return@runCatching false
            val tmp = File(claimFile().path + ".tmp")
            tmp.outputStream().use { output -> records.forEach { output.write(it.persistedBytes) } }
            if (!move(tmp, claimFile())) return@runCatching false
            claimed = records.mapTo(mutableSetOf()) { it.id }
            if (save(remaining)) {
                true
            } else {
                clearClaim()
                false
            }
        }.getOrDefault(false)

    fun clearClaim(): Boolean =
        runCatching {
            if (claimFile().exists() && !delete(claimFile())) return@runCatching false
            claimed = emptySet()
            true
        }.getOrDefault(false)

    fun recoverClaim(outcomes: OtlpDeliveryOutcomes) {
        val queueExists = file.exists() || backupFile().exists()
        if (queueExists && read(file, recoverTail = true) == null && read(backupFile(), recoverTail = true) == null) {
            outcomes.uncertain("log_queue_unreadable")
        }
        if (!claimFile().exists()) return
        val records = readClaim()
        if (records == null) {
            outcomes.unavailable("log_queue_interrupted_send")
            return
        }
        outcomes.record(TransportResult.Unknown("log_queue_interrupted_send"), records.size)
        if (!save(load()) || !clearClaim()) outcomes.unavailable("log_queue_cleanup_failed")
    }

    private fun readClaim(): List<QueuedLogRecord>? = read(claimFile())

    private fun claimFile(): File = File(file.parentFile, "${file.name}.sending")

    fun save(records: List<QueuedLogRecord>): Boolean =
        runCatching {
            appendReady = false
            if (claimUnreadable) return@runCatching false
            val parent = file.parentFile ?: return@runCatching false
            if (!parent.exists() && !parent.mkdirs()) return@runCatching false

            val tmp = tmpFile()
            tmp.outputStream().use { output -> records.forEach { output.write(it.persistedBytes) } }
            val backup = backupFile()
            if (backupIsRecoverySource) {
                if (file.exists() && !delete(file)) return@runCatching false
            } else if (file.exists()) {
                if (backup.exists() && !delete(backup)) return@runCatching false
                if (!move(file, backup)) {
                    delete(tmp)
                    return@runCatching false
                }
            }
            if (move(tmp, file)) {
                if (!backup.exists() || delete(backup)) {
                    appendReady = true
                    backupIsRecoverySource = false
                    true
                } else {
                    if (delete(file)) restoreBackup()
                    false
                }
            } else {
                restoreBackup()
                delete(tmp)
                false
            }
        }.onFailure { AnecticoLog.w("failed to persist log queue") }.getOrDefault(false)

    private fun restoreBackup() {
        if (move(backupFile(), file)) backupIsRecoverySource = false
    }

    private fun read(
        source: File,
        recoverTail: Boolean = false,
    ): List<QueuedLogRecord>? {
        if (!source.isFile) return null
        return runCatching {
            val text = source.readText(Charsets.UTF_8)
            val complete = if (recoverTail) text.substring(0, text.lastIndexOf('\n') + 1) else text
            complete
                .lineSequence()
                .filter(String::isNotBlank)
                .map { QueuedLogRecord.fromJson(org.json.JSONObject(it)) }
                .toList()
        }.onFailure { AnecticoLog.w("discarding unreadable persisted log queue") }.getOrNull()
    }

    private fun tmpFile(): File = File(file.parentFile, "${file.name}.tmp")

    private fun backupFile(): File = File(file.parentFile, "${file.name}.bak")
}
