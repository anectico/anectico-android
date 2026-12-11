package com.anectico.sdk

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest

internal class AnalyticsEventStore(
    private val file: File,
    endpoint: String,
    captureApiKey: String?,
) : AutoCloseable {
    private val endpointHash = hash(endpoint.trimEnd('/'))
    private val recipientHash = captureApiKey?.let { hash("${endpoint.trimEnd('/')}\u0000$it") }

    private val header =
        JSONObject()
            .put("version", VERSION)
            .put("endpoint_hash", endpointHash)
            .put("recipient_hash", recipientHash)

    private val withdrawalFile get() = File(file.parentFile, "${file.name}.disabled")

    private var disabled = inspectDisabled()
    private var bindingLoaded = false
    private var matchingRecipient = false
    private var appendStream: FileOutputStream? = null
    private var acknowledged = 0L
    private var attempted = 0L
    private var acknowledgedBytes = 0L
    private var fileBytes = 0L
    var needsSnapshot = true
        private set
    var recoveredRetryPrefixCount = 0
        private set

    fun isDisabled(): Boolean = disabled

    private fun inspectDisabled(): Boolean = entries()?.any { it.name == withdrawalFile.name } ?: true

    fun disable(): Boolean {
        disabled = true
        close()
        val marked =
            runCatching {
                check(entries() != null)
                FileOutputStream(withdrawalFile).use {
                    it.write("disabled\n".toByteArray(Charsets.UTF_8))
                    it.fd.sync()
                }
                true
            }.getOrDefault(false)
        val purged = purge()
        return marked && purged
    }

    fun prepareForRenewedConsent(): Boolean {
        disabled = true
        if (!purge() || !removeChecked(listOf(withdrawalFile))) return false
        disabled = false
        return true
    }

    private fun entries(): Array<File>? =
        runCatching {
            val parent = file.parentFile ?: return null
            if (!parent.isDirectory && !parent.mkdirs()) return null
            parent.listFiles()
        }.getOrNull()

    private fun purge(): Boolean {
        needsSnapshot = true
        close()
        bindingLoaded = true
        matchingRecipient = false
        return removeChecked(listOf(file, tmpFile(), backupFile()))
    }

    private fun removeChecked(files: List<File>): Boolean {
        val before = entries() ?: return false
        val present = before.map { it.name }.toSet()
        var removed = true
        for (candidate in files) {
            if (candidate.name in present && !runCatching { candidate.delete() }.getOrDefault(false)) removed = false
        }
        val after = entries() ?: return false
        return removed && after.none { entry -> files.any { it.name == entry.name } }
    }

    fun load(maxEvents: Int): List<JSONObject> =
        runCatching {
            needsSnapshot = true
            close()
            disabled = disabled || inspectDisabled()
            bindingLoaded = true
            matchingRecipient = false
            recoveredRetryPrefixCount = 0
            if (disabled) return emptyList()
            val source = if (file.isFile) file else backupFile().takeIf { it.isFile } ?: return emptyList()
            source
                .bufferedReader(Charsets.UTF_8)
                .use { reader ->
                    val header = reader.readLine()
                    if (!matchesRecipient(header)) {
                        discardIncompatible()
                        return emptyList()
                    }
                    matchingRecipient = source == file
                    val events = ArrayList<JSONObject>()
                    var prefix = 0L
                    var retryPrefix = checkNotNull(JSONObject(header).counter(RETRY_PREFIX_COUNT))
                    reader.forEachLine { line ->
                        val record = runCatching { JSONObject(line) }.getOrNull()
                        if (record != null && record.has(ACKNOWLEDGED)) {
                            record.checkpoint(ACKNOWLEDGED, prefix, events.size.toLong())?.let { prefix = it }
                        } else if (record != null && record.has(RETRY_PREFIX_COUNT)) {
                            record.checkpoint(RETRY_PREFIX_COUNT, retryPrefix, events.size.toLong())?.let {
                                retryPrefix = it
                            }
                        } else if (record != null) {
                            events.add(record)
                        }
                    }
                    check(retryPrefix in 0..events.size.toLong())
                    val retainedFrom = maxOf(prefix.toInt(), events.size - maxEvents)
                    recoveredRetryPrefixCount = (retryPrefix.toInt() - retainedFrom).coerceAtLeast(0)
                    events.drop(retainedFrom)
                }
        }.onFailure { AnecticoLog.w("discarding unreadable persisted capture queue") }.getOrDefault(emptyList())

    fun save(events: List<Any>) {
        needsSnapshot = true
        if (recipientHash == null || disabled) return
        close()
        disabled = inspectDisabled()
        if (disabled) return
        bindingLoaded = false
        matchingRecipient = false
        runCatching {
            val parent = file.parentFile ?: return
            if (!parent.exists()) parent.mkdirs()
            if (events.isEmpty()) {
                if (removeChecked(listOf(file, backupFile(), tmpFile()))) {
                    needsSnapshot = false
                    acknowledged = 0
                    attempted = 0
                    acknowledgedBytes = 0
                    fileBytes = 0
                }
                return
            }

            val tmp = tmpFile()
            val retryPrefix = events.takeWhile { it is EncodedAnalyticsEvent && it.retryPending }.size
            FileOutputStream(tmp).use { stream ->
                val output = stream.buffered()
                val metadata = header.put(RETRY_PREFIX_COUNT, retryPrefix).toString() + "\n"
                output.write(metadata.toByteArray(Charsets.UTF_8))
                for (event in events) output.writeRecord(event)
                output.flush()
                stream.fd.sync()
            }
            val backup = backupFile()
            if (file.exists()) {
                backup.delete()
                if (!file.renameTo(backup)) {
                    tmp.delete()
                    return
                }
            }
            if (tmp.renameTo(file)) {
                bindingLoaded = true
                matchingRecipient = true
                needsSnapshot = false
                acknowledged = 0
                attempted = retryPrefix.toLong()
                acknowledgedBytes = 0
                fileBytes = file.length()
                backup.delete()
            } else {
                backup.renameTo(file)
                tmp.delete()
            }
        }.onFailure { AnecticoLog.w("failed to persist capture queue") }
    }

    fun append(event: Any) {
        if (recipientHash == null || disabled) return
        runCatching {
            if (!bindingLoaded) {
                matchingRecipient = file.isFile &&
                    file.bufferedReader(Charsets.UTF_8).use {
                        matchesRecipient(it.readLine())
                    }
                bindingLoaded = true
            }
            if (!matchingRecipient) {
                val hasOldSources = file.exists() || backupFile().exists() || tmpFile().exists()
                if (!hasOldSources || discardIncompatible()) save(listOf(event))
                return
            }
            val stream = appendStream ?: FileOutputStream(file, true).also { appendStream = it }
            val written = stream.writeRecord(event)
            stream.flush()
            fileBytes += written
        }.onFailure {
            needsSnapshot = true
            close()
            AnecticoLog.w("failed to append to persisted capture queue")
        }
    }

    fun acknowledge(
        events: List<EncodedAnalyticsEvent>,
        remaining: () -> List<EncodedAnalyticsEvent>,
    ) {
        if (disabled || recipientHash == null) return
        if (needsSnapshot || !matchingRecipient) {
            save(remaining())
            return
        }
        runCatching {
            val count = acknowledged + events.size
            appendCheckpoint(ACKNOWLEDGED, count)
            acknowledged = count
            acknowledgedBytes += events.sumOf { it.byteSize.toLong() + 1 }
            if (acknowledgedBytes > fileBytes / 2 || acknowledgedBytes > 256 * 1024) save(remaining())
        }.onFailure {
            needsSnapshot = true
            close()
            AnecticoLog.w("failed to checkpoint persisted capture queue")
        }
    }

    fun recordAttempt(
        count: Int,
        pending: () -> List<EncodedAnalyticsEvent>,
    ): Boolean {
        if (disabled || recipientHash == null) return false
        if (needsSnapshot || !matchingRecipient) {
            save(pending())
            return !needsSnapshot
        }
        val prefix = acknowledged + count
        if (prefix <= attempted) return true
        return runCatching {
            appendCheckpoint(RETRY_PREFIX_COUNT, prefix)
            attempted = prefix
            true
        }.getOrElse {
            needsSnapshot = true
            close()
            AnecticoLog.w("failed to persist capture attempt")
            false
        }
    }

    private fun appendCheckpoint(
        name: String,
        count: Long,
    ) {
        val checkpoint = "{\"$name\":$count}\n".toByteArray(Charsets.UTF_8)
        val stream = appendStream ?: FileOutputStream(file, true).also { appendStream = it }
        stream.write(checkpoint)
        stream.flush()
        stream.fd.sync()
        fileBytes += checkpoint.size
    }

    override fun close() {
        val previous = appendStream
        appendStream = null
        runCatching { previous?.close() }
    }

    private fun matchesRecipient(line: String?): Boolean =
        runCatching {
            val header = JSONObject(line ?: return false)
            val storedRecipient = header.optString("recipient_hash")
            header.optInt("version") == VERSION &&
                header.optString("endpoint_hash") == endpointHash &&
                HASH_PATTERN.matches(storedRecipient) &&
                (recipientHash == null || storedRecipient == recipientHash)
        }.getOrDefault(false)

    private fun discardIncompatible(): Boolean {
        AnecticoLog.w("discarding persisted capture queue with an unsupported format or recipient binding")
        val purged = purge()
        if (!purged) AnecticoLog.w("failed to purge incompatible persisted capture queue")
        return purged
    }

    private fun tmpFile(): File = File(file.parentFile, "${file.name}.tmp")

    private fun backupFile(): File = File(file.parentFile, "${file.name}.bak")

    private fun OutputStream.writeRecord(event: Any): Int =
        if (event is EncodedAnalyticsEvent) {
            event.writeRecord(this)
            event.byteSize + 1
        } else {
            val record = "$event\n".toByteArray(Charsets.UTF_8)
            write(record)
            record.size
        }

    private companion object {
        const val VERSION = 2
        const val ACKNOWLEDGED = "acknowledged"
        const val RETRY_PREFIX_COUNT = "retry_prefix_count"
        val HASH_PATTERN = Regex("[0-9a-f]{64}")

        fun hash(value: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

private fun JSONObject.counter(name: String): Long? {
    val number = opt(name) as? Number ?: return null
    return number.toLong().takeIf { number.toString() == it.toString() }
}

private fun JSONObject.checkpoint(
    name: String,
    minimum: Long,
    maximum: Long,
): Long? = counter(name)?.takeIf { length() == 1 && it in minimum..maximum }
