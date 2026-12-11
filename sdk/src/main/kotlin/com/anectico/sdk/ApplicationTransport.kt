package com.anectico.sdk

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class ApplicationRequest(
    val endpoint: String,
    val projectID: String,
    val apiKey: String,
    val path: String,
    val body: String,
)

internal data class ApplicationResponse(
    val status: Int?,
    val body: ByteArray = byteArrayOf(),
    val retryAfterMs: Long? = null,
    val complete: Boolean = true,
)

internal class ApplicationCancellation {
    val cancelled = AtomicBoolean(false)
    private val disconnect = AtomicReference<(() -> Unit)?>()

    fun attach(onCancel: () -> Unit) {
        disconnect.set(onCancel)
        if (cancelled.get()) onCancel()
    }

    fun cancel() {
        if (cancelled.compareAndSet(false, true)) disconnect.get()?.invoke()
    }
}

internal fun interface ApplicationTransport {
    fun post(
        request: ApplicationRequest,
        cancellation: ApplicationCancellation,
    ): ApplicationResponse
}

internal class HttpApplicationTransport(
    private val timeoutMs: Long = 15_000,
) : ApplicationTransport,
    AutoCloseable {
    private val deadlines =
        ScheduledThreadPoolExecutor(
            1,
        ) { work -> Thread(work, "anectico-application-deadline").apply { isDaemon = true } }
            .apply {
                removeOnCancelPolicy = true
                setKeepAliveTime(1, TimeUnit.SECONDS)
                allowCoreThreadTimeOut(true)
            }

    override fun post(
        request: ApplicationRequest,
        cancellation: ApplicationCancellation,
    ): ApplicationResponse {
        if (cancellation.cancelled.get()) return ApplicationResponse(null)
        val conn = URL(request.endpoint.trimEnd('/') + request.path).openConnection() as HttpURLConnection
        cancellation.attach { deadlines.execute { conn.disconnect() } }
        val expired = AtomicBoolean(false)
        val started = System.nanoTime()
        val deadline =
            deadlines.schedule({
                expired.set(true)
                conn.disconnect()
            }, timeoutMs, TimeUnit.MILLISECONDS)
        var observedStatus: Int? = null
        var hint: Long? = null
        return try {
            conn.apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                connectTimeout = timeoutMs.toInt()
                readTimeout = timeoutMs.toInt()
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("X-API-Key", request.apiKey)
                setRequestProperty("X-Project-ID", request.projectID)
            }
            val bytes = request.body.toByteArray()
            require(bytes.size <= 131_072) { "request exceeds bound" }
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val status = conn.responseCode
            observedStatus = status
            hint =
                conn
                    .getHeaderField("Retry-After")
                    ?.toLongOrNull()
                    ?.coerceIn(0, 3600)
                    ?.times(1000)
            if (status in 300..399) return ApplicationResponse(status, retryAfterMs = hint)
            require(conn.contentEncoding == null || conn.contentEncoding == "identity") { "unexpected encoding" }
            val body = readBody(conn, status, cancellation, expired, started)
            ApplicationResponse(status, body, hint)
        } catch (_: Exception) {
            ApplicationResponse(observedStatus, retryAfterMs = hint, complete = false)
        } finally {
            deadline.cancel(false)
            conn.disconnect()
        }
    }

    private fun readBody(
        conn: HttpURLConnection,
        status: Int,
        cancellation: ApplicationCancellation,
        expired: AtomicBoolean,
        started: Long,
    ): ByteArray {
        val body = ByteArrayOutputStream()
        (if (status >= 400) conn.errorStream else conn.inputStream)?.use { input ->
            val buffer = ByteArray(4096)
            while (true) {
                check(
                    !expired.get() &&
                        !cancellation.cancelled.get() &&
                        System.nanoTime() - started < timeoutMs * 1_000_000,
                ) { "cancelled" }
                val count = input.read(buffer, 0, minOf(buffer.size, ApplicationProtocol.MAX_BYTES + 1 - body.size()))
                if (count < 0) break
                check(count > 0) { "no progress" }
                body.write(buffer, 0, count)
                require(body.size() <= ApplicationProtocol.MAX_BYTES) { "body exceeds bound" }
            }
        }
        if (conn.getHeaderField("Transfer-Encoding") == null) {
            conn
                .getHeaderField(
                    "Content-Length",
                )?.let { require(it.toLong() == body.size().toLong()) { "truncated body" } }
        }
        check(
            !expired.get() && !cancellation.cancelled.get() && System.nanoTime() - started < timeoutMs * 1_000_000,
        ) { "deadline or cancellation" }
        return body.toByteArray()
    }

    override fun close() {
        deadlines.shutdownNow()
    }
}
