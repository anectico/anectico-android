package com.anectico.sdk

import java.util.concurrent.Executor

internal class LogClient(
    private val transport: Transport,
    private val identity: IdentityManager,
    private val session: SessionManager,
    private val resource: ResourceAttributes,
    private val executor: Executor,
    private val flushAt: Int = 20,
    private val maxQueueSize: Int = 10_000,
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = Ids::errorId,
    private val store: LogRecordStore? = null,
    private val maxQueueBytes: Int = MAX_QUEUE_BYTES,
    private val outcomes: OtlpDeliveryOutcomes = OtlpDeliveryOutcomes(),
) {
    private val lock = Any()
    private val flushLock = Any()
    private val queue = ArrayDeque<QueuedLogRecord>()
    private var inFlight: List<QueuedLogRecord> = emptyList()
    private val queueActivity = QueueActivity()
    internal var onQueueChanged: ((Boolean) -> Unit)? = null
        set(value) {
            synchronized(lock) {
                field = value
                queueActivity.observe(value, queue.isNotEmpty())
            }
        }

    private var pendingFlush: MutableList<() -> Unit>? = null
    private var storedBytes = 0

    init {
        store?.load()?.forEach(queue::addLast)
        store?.recoverClaim(outcomes)
        storedBytes = queue.sumOf(::persistedSize)
        val evicted = capLocked()
        outcomes.reject("log_queue_overflow", evicted)
        if (evicted > 0 && !persistLocked()) outcomes.unavailable("log_queue_write_failed")
    }

    fun capture(
        body: String,
        severity: String = "info",
        attributes: Map<String, Any?>? = null,
    ): String {
        if (body.isBlank()) {
            outcomes.reject("empty_log")
            AnecticoLog.w("dropping log: body is blank")
            return ""
        }
        val normalizedSeverity = normalizeSeverity(severity)
        if (normalizedSeverity == null) {
            outcomes.reject("invalid_log_severity")
            AnecticoLog.w("dropping log: unsupported severity '$severity'")
            return ""
        }
        val id = newId()
        val record =
            QueuedLogRecord(
                id = id,
                timeUnixNano =
                    now()
                        .coerceIn(1L, Long.MAX_VALUE / NANOS_PER_MILLISECOND) *
                        NANOS_PER_MILLISECOND,
                body = body,
                severityText = normalizedSeverity.text,
                severityNumber = normalizedSeverity.number,
                attributes = recordAttributes(id, attributes),
                resource = resource,
            )
        val singleBody = runCatching { OtlpLogSerializer.serialize(listOf(record)).toString() }.getOrNull()
        val bodyBytes = singleBody?.toByteArray(Charsets.UTF_8)?.size ?: Int.MAX_VALUE
        if (bodyBytes > SINGLE_LOG_MAX_BYTES) {
            outcomes.reject("log_payload_too_large")
            AnecticoLog.w("dropping log: serialized size $bodyBytes exceeds the 1 MiB client cap")
            return ""
        }

        val persisted =
            synchronized(lock) {
                val bytes = persistedSize(record)
                if (retainedCountLocked() < maxQueueSize && storedBytes + bytes <= maxQueueBytes) {
                    if (store?.append(record) { queue.toList() + record } == false) {
                        false
                    } else {
                        queue.addLast(record)
                        storedBytes += bytes
                        queueActivity.changed(true)
                        true
                    }
                } else {
                    admitWithEvictionLocked(record)
                }
            }
        if (!persisted) {
            outcomes.reject("log_queue_write_failed")
            AnecticoLog.w("dropping log: durable queue write failed")
            return ""
        }
        if (size() >= flushAt && transport.canSendOtlpLogs()) flushAsync()
        return id
    }

    private fun admitWithEvictionLocked(record: QueuedLogRecord): Boolean {
        val previousQueue = queue.toList()
        val previousBytes = storedBytes
        queue.addLast(record)
        storedBytes += persistedSize(record)
        val evicted = capLocked()
        if (persistLocked()) {
            outcomes.reject("log_queue_overflow", evicted)
            queueActivity.changed(queue.isNotEmpty())
            return true
        }
        queue.clear()
        queue.addAll(previousQueue)
        storedBytes = previousBytes
        return false
    }

    fun flushAsync(completion: (() -> Unit)? = null) {
        val callbacks =
            synchronized(lock) {
                pendingFlush?.let {
                    if (completion != null) it.add(completion)
                    return
                }
                mutableListOf<() -> Unit>().also {
                    if (completion != null) it.add(completion)
                    pendingFlush = it
                }
            }
        runCatching {
            executor.execute {
                synchronized(lock) { pendingFlush = null }
                runCatching { flush() }.onFailure { AnecticoLog.e("log flush failed", it) }
                callbacks.forEach { runCatching(it) }
            }
        }.onFailure {
            synchronized(lock) { pendingFlush = null }
            callbacks.forEach { runCatching(it) }
        }
    }

    fun flush() =
        synchronized(flushLock) {
            while (true) {
                if (!transport.canSendOtlpLogs()) return@synchronized
                val batch = takeBatch() ?: return@synchronized
                for ((records, body) in splitBatch(batch)) {
                    if (body == null) {
                        outcomes.reject("invalid_log_payload", records.size)
                        acknowledge(records.size)
                        continue
                    }
                    val result =
                        runCatching { transport.sendOtlpLogs(body) }.getOrElse {
                            AnecticoLog.e("log send threw; treating as retryable", it)
                            TransportResult.Retryable(retryAfterMs = null)
                        }
                    outcomes.record(result, records.size)
                    when (result) {
                        is TransportResult.Retryable -> {
                            retryInFlight()
                            return@synchronized
                        }
                        TransportResult.Success,
                        is TransportResult.PartialSuccess,
                        is TransportResult.Unknown,
                        is TransportResult.Dropped,
                        ->
                            acknowledge(
                                records.size,
                            )
                    }
                }
            }
        }

    private fun recordAttributes(
        id: String,
        attributes: Map<String, Any?>?,
    ): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        result[LOG_ID_ATTRIBUTE] = id
        result["anectico.distinct_id"] = identity.getDistinctId()
        result["session.id"] = session.peekSessionId()
        if (resource.release.isNotBlank()) result["release"] = resource.release
        if (resource.dist.isNotBlank()) result["dist"] = resource.dist
        for ((type, key) in identity.getGroups()) {
            putValidAttribute(result, "anectico.group.$type", key)
        }
        if (!attributes.isNullOrEmpty()) {
            val sanitized = JsonSanitize.obj(attributes)
            for (key in sanitized.keys()) {
                if (result.size >= MAX_ATTRIBUTES) break
                if (!result.containsKey(key) && !sanitized.isNull(key)) {
                    putValidAttribute(result, key, sanitized.get(key).toString())
                }
            }
        }
        return result
    }

    private fun putValidAttribute(
        target: MutableMap<String, String>,
        key: String,
        value: String,
    ) {
        if (key.isBlank() || key.length > MAX_ATTRIBUTE_KEY_CHARS) {
            AnecticoLog.w("dropping log attribute with blank/oversized key")
            return
        }
        if (value.length > MAX_ATTRIBUTE_VALUE_CHARS) {
            AnecticoLog.w("dropping oversized log attribute '$key'")
            return
        }
        if (target.size < MAX_ATTRIBUTES) target[key] = value
    }

    private fun splitBatch(batch: List<QueuedLogRecord>): List<Pair<List<QueuedLogRecord>, String?>> {
        val body = runCatching { OtlpLogSerializer.serialize(batch).toString() }.getOrNull()
        if (body == null) {
            if (batch.size <= 1) return listOf(batch to null)
            val mid = batch.size / 2
            return splitBatch(batch.subList(0, mid)) + splitBatch(batch.subList(mid, batch.size))
        }
        if (body.toByteArray(Charsets.UTF_8).size <= MAX_BATCH_BYTES) return listOf(batch to body)
        if (batch.size <= 1) return listOf(batch to null)
        val mid = batch.size / 2
        return splitBatch(batch.subList(0, mid)) + splitBatch(batch.subList(mid, batch.size))
    }

    fun size(): Int = synchronized(lock) { queue.size + inFlight.size }

    private fun takeBatch(): List<QueuedLogRecord>? =
        synchronized(lock) {
            if (queue.isEmpty()) return null
            val batch = queue.take(MAX_LOGS_PER_BATCH)
            val remaining = queue.drop(batch.size)
            if (store?.claim(batch, remaining) == false) {
                outcomes.unavailable("log_queue_claim_failed")
                return null
            }
            outcomes.unavailable(null)
            repeat(batch.size) { queue.removeFirst() }
            inFlight = batch
            queueActivity.changed(queue.isNotEmpty())
            batch
        }

    private fun acknowledge(count: Int) {
        synchronized(lock) {
            val acknowledged = inFlight.take(count)
            storedBytes -= acknowledged.sumOf(::persistedSize)
            inFlight = inFlight.drop(acknowledged.size)
            if (inFlight.isEmpty() && store?.clearClaim() == false) outcomes.unavailable("log_queue_cleanup_failed")
        }
    }

    private fun retryInFlight() {
        synchronized(lock) {
            for (index in inFlight.indices.reversed()) queue.addFirst(inFlight[index])
            inFlight = emptyList()
            val evicted = capLocked()
            outcomes.reject("log_queue_overflow", evicted)
            if (!persistLocked()) {
                outcomes.unavailable("log_queue_retry_write_failed")
            } else if (store?.clearClaim() == false) {
                outcomes.unavailable("log_queue_cleanup_failed")
            }
            queueActivity.changed(queue.isNotEmpty())
        }
    }

    private fun capLocked(): Int {
        var evicted = 0
        while (retainedCountLocked() > maxQueueSize || storedBytes > maxQueueBytes) {
            if (queue.isEmpty()) break
            storedBytes -= persistedSize(queue.removeFirst())
            evicted++
        }
        return evicted
    }

    private fun retainedCountLocked(): Int = queue.size + inFlight.size

    private fun persistedSize(record: QueuedLogRecord): Int = record.persistedBytes.size

    private fun persistLocked(): Boolean = store?.save(queue.toList()) ?: true

    fun queueSize(): Int = size()

    private data class Severity(
        val text: String,
        val number: Int,
    )

    private fun normalizeSeverity(value: String): Severity? =
        when (value.lowercase()) {
            "trace" -> Severity("TRACE", 1)
            "debug" -> Severity("DEBUG", 5)
            "info" -> Severity("INFO", 9)
            "warn", "warning" -> Severity("WARN", 13)
            "error" -> Severity("ERROR", 17)
            "fatal" -> Severity("FATAL", 21)
            else -> null
        }

    companion object {
        const val LOG_ID_ATTRIBUTE = "anectico.log.id"
        const val MAX_LOGS_PER_BATCH = 100
        const val SINGLE_LOG_MAX_BYTES = 1024 * 1024
        const val MAX_BATCH_BYTES = 3 * 1024 * 1024
        const val MAX_QUEUE_BYTES = 10 * 1024 * 1024
        const val MAX_ATTRIBUTES = 256
        const val MAX_ATTRIBUTE_KEY_CHARS = 512
        const val MAX_ATTRIBUTE_VALUE_CHARS = 32_768
        private const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
