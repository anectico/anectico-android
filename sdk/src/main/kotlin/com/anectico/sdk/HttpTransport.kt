package com.anectico.sdk

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPOutputStream

internal class HttpTransport(
    private val endpoint: String,
    private val apiKey: String,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val captureApiKey: String? = null,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) : Transport {
    override fun sendCapture(bodyJson: String): CaptureTransportResult {
        val captureKey = captureApiKey ?: return CaptureTransportResult.Response(401, byteArrayOf())
        var conn: HttpURLConnection? = null
        return try {
            conn =
                openConnection(URL("$endpoint/api/v1/capture")).apply {
                    requestMethod = "POST"
                    instanceFollowRedirects = false
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("X-API-Key", captureKey)
                }
            writeBody(conn, bodyJson.toByteArray(Charsets.UTF_8), false)
            val status = conn.responseCode
            val body = responseBody(conn, status, CaptureAcknowledgement.MAX_BYTES)
            CaptureTransportResult.Response(status, body, retryAfterMs(conn))
        } catch (error: Throwable) {
            AnecticoLog.d("capture transport failed: ${error.message}")
            CaptureTransportResult.Retryable(failure = error.message ?: error.javaClass.simpleName)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun responseBody(
        conn: HttpURLConnection,
        status: Int,
        maxBytes: Int,
    ): ByteArray {
        val stream = if (status in 200..399) conn.inputStream else conn.errorStream
        val body = java.io.ByteArrayOutputStream()
        val started = System.nanoTime()
        val budgetNanos = readTimeoutMs.coerceAtLeast(1).toLong() * 1_000_000

        stream?.use { input ->
            val buffer = ByteArray(4096)
            var complete = false
            while (!complete && body.size() <= maxBytes) {
                require(System.nanoTime() - started < budgetNanos) { "capture body read deadline" }
                val remaining = maxBytes + 1 - body.size()
                val count = input.read(buffer, 0, minOf(buffer.size, remaining))
                require(count != 0) { "capture read made no progress" }
                if (count < 0) complete = true else body.write(buffer, 0, count)
            }
        }
        require(System.nanoTime() - started < budgetNanos) { "capture body read deadline" }
        require(body.size() <= maxBytes) { "oversized receipt" }
        if (conn.getHeaderField("Transfer-Encoding") == null && conn.getHeaderField("Content-Encoding") == null) {
            conn.getHeaderField("Content-Length")?.let { require(it.toLongOrNull() == body.size().toLong()) }
        }
        return body.toByteArray()
    }

    override fun sendOtlp(bodyJson: String): TransportResult = sendOtlp(bodyJson, "/v1/traces")

    override fun sendOtlpLogs(bodyJson: String): TransportResult = sendOtlp(bodyJson, "/v1/logs")

    private fun sendOtlp(
        bodyJson: String,
        path: String,
    ): TransportResult =
        post(
            url = "$endpoint$path",
            body = bodyJson.toByteArray(Charsets.UTF_8),
            contentType = "application/json",
            gzip = true,
            authHeader = "x-anectico-api-key",
        )

    @Suppress("ReturnCount")
    private fun post(
        url: String,
        body: ByteArray,
        contentType: String,
        gzip: Boolean,
        authHeader: String,
    ): TransportResult {
        var conn: HttpURLConnection? = null
        var status: Int? = null
        return try {
            conn =
                openConnection(URL(url)).apply {
                    requestMethod = "POST"
                    instanceFollowRedirects = false
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    doOutput = true
                    setRequestProperty("Content-Type", contentType)
                    setRequestProperty(authHeader, apiKey)
                    if (gzip) setRequestProperty("Content-Encoding", "gzip")
                }
            writeBody(conn, body, gzip)
            val responseStatus = conn.responseCode
            status = responseStatus
            if (responseStatus in 200..299) {
                OtlpAcknowledgement.parse(
                    responseBody(conn, responseStatus, OtlpAcknowledgement.MAX_BYTES),
                    url.endsWith("/v1/logs"),
                )
            } else {
                drain(conn, responseStatus)
                classify(responseStatus, conn)
            }
        } catch (e: IOException) {
            AnecticoLog.d("transport IO error for $url: ${e.message}")
            if (status in 200..299) {
                TransportResult.Unknown("incomplete_otlp_receipt")
            } else {
                TransportResult.Retryable(retryAfterMs = null)
            }
        } catch (e: Throwable) {
            AnecticoLog.e("transport error for $url", e)
            if (status in 200..299) {
                TransportResult.Unknown("invalid_otlp_receipt")
            } else {
                TransportResult.Retryable(retryAfterMs = null)
            }
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun writeBody(
        conn: HttpURLConnection,
        body: ByteArray,
        gzip: Boolean,
    ) {
        conn.outputStream.use { raw ->
            if (gzip) {
                GZIPOutputStream(raw).use { it.write(body) }
            } else {
                raw.write(body)
            }
        }
    }

    private fun classify(
        status: Int,
        conn: HttpURLConnection,
    ): TransportResult =
        when {
            status == HTTP_TOO_MANY_REQUESTS -> TransportResult.Retryable(retryAfterMs(conn))
            status >= 500 -> TransportResult.Retryable(retryAfterMs = null)
            else -> TransportResult.Dropped(status)
        }

    private fun retryAfterMs(conn: HttpURLConnection): Long? {
        val header = conn.getHeaderField("Retry-After") ?: return null
        val seconds = header.trim().toLongOrNull() ?: return null
        return seconds.coerceIn(0L, MAX_RETRY_AFTER_SECONDS) * 1000L
    }

    private fun drain(
        conn: HttpURLConnection,
        status: Int,
    ) {
        runCatching {
            val stream = if (status in 200..399) conn.inputStream else conn.errorStream
            stream?.use { input ->
                val buffer = ByteArray(4096)
                var remaining = 64 * 1024
                while (remaining > 0) {
                    val count = input.read(buffer, 0, minOf(buffer.size, remaining))
                    if (count < 0) break
                    remaining -= count
                }
            }
        }
    }

    companion object {
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        private const val DEFAULT_READ_TIMEOUT_MS = 15_000
        private const val HTTP_TOO_MANY_REQUESTS = 429

        const val MAX_RETRY_AFTER_SECONDS = 3_600L
    }
}
