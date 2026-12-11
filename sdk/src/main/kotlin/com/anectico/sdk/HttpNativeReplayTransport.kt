@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

internal class HttpNativeReplayTransport(
    private val timeoutMs: Long = 5000,
    private val socketFactory: SSLSocketFactory? = null,
) : ReplayTransport,
    AutoCloseable {
    private val deadlines =
        ScheduledThreadPoolExecutor(1) { work ->
            Thread(work, "anectico-replay-deadline").apply { isDaemon = true }
        }.apply {
            removeOnCancelPolicy = true
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        }

    override fun execute(
        request: ReplayRequest,
        cancellation: ApplicationCancellation,
    ): ApplicationResponse {
        if (cancellation.cancelled.get()) return ApplicationResponse(null, complete = false)
        replayOrigin(request.endpoint)
        val durationMs = minOf(timeoutMs, request.remainingLifetimeMs)
        if (durationMs <= 0) return ApplicationResponse(null, complete = false)
        val conn = URL(request.endpoint + request.path).openConnection() as HttpsURLConnection
        socketFactory?.let { conn.sslSocketFactory = it }
        cancellation.attach { runCatching { deadlines.execute { conn.disconnect() } } }
        val expired = AtomicBoolean(false)
        val started = System.nanoTime()
        val deadline =
            deadlines.schedule({
                expired.set(true)
                conn.disconnect()
            }, durationMs, TimeUnit.MILLISECONDS)
        var status: Int? = null
        var hint: Long? = null
        return try {
            conn.apply {
                instanceFollowRedirects = false
                connectTimeout = durationMs.toInt()
                readTimeout = durationMs.toInt()
                requestMethod = if (request.body == null) "GET" else "POST"
                setRequestProperty("X-API-Key", request.apiKey)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Cache-Control", "no-store")
            }
            request.body?.let { bytes ->
                require(bytes.size <= 264_192) { "replay request limit" }
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            status = conn.responseCode
            hint =
                conn
                    .getHeaderField("Retry-After")
                    ?.toLongOrNull()
                    ?.coerceIn(0, 60)
                    ?.times(1000)
            if (status in 300..399) return ApplicationResponse(status, retryAfterMs = hint)
            require(conn.contentEncoding == null || conn.contentEncoding == "identity") { "unexpected encoding" }
            val max = if (request.body == null) 65_536 else 8192
            val body = read(conn, max, cancellation, expired, started, durationMs)
            ApplicationResponse(status, body, hint)
        } catch (_: Exception) {
            ApplicationResponse(status, retryAfterMs = hint, complete = false)
        } finally {
            deadline.cancel(false)
            conn.disconnect()
        }
    }

    private fun read(
        conn: HttpURLConnection,
        max: Int,
        cancellation: ApplicationCancellation,
        expired: AtomicBoolean,
        started: Long,
        durationMs: Long,
    ): ByteArray {
        val length = conn.getHeaderField("Content-Length")?.toLongOrNull()
        require(length == null || length in 0..max) { "response byte limit" }
        val body = ByteArrayOutputStream()
        (if (conn.responseCode >= 400) conn.errorStream else conn.inputStream)?.use { input ->
            val buffer = ByteArray(1024)
            while (true) {
                check(
                    !expired.get() &&
                        !cancellation.cancelled.get() &&
                        System.nanoTime() - started < durationMs * 1_000_000,
                ) { "cancelled" }
                val read = input.read(buffer, 0, minOf(buffer.size, max + 1 - body.size()))
                if (read < 0) break
                require(read > 0) { "no progress" }
                body.write(buffer, 0, read)
                require(body.size() <= max) { "response byte limit" }
            }
        }
        require(length == null || conn.getHeaderField("Transfer-Encoding") != null || length == body.size().toLong()) {
            "truncated response"
        }
        check(!expired.get() && !cancellation.cancelled.get()) { "cancelled" }
        return body.toByteArray()
    }

    override fun close() {
        deadlines.shutdown()
    }
}
