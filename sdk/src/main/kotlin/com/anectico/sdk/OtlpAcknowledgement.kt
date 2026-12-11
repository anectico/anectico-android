package com.anectico.sdk

import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal object OtlpAcknowledgement {
    const val MAX_BYTES = 64 * 1024

    fun parse(
        body: ByteArray,
        logs: Boolean,
    ): TransportResult =
        runCatching {
            require(body.size <= MAX_BYTES)
            val text =
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(body))
                    .toString()
            val tokener = JSONTokener(text)
            val root = tokener.nextValue() as? JSONObject ?: error("OTLP receipt must be an object")
            require(tokener.nextClean() == '\u0000')
            require(root.keys().asSequence().all { it == "partialSuccess" })
            if (!root.has("partialSuccess")) {
                TransportResult.Success
            } else {
                val partial = root.getJSONObject("partialSuccess")
                val field = if (logs) "rejectedLogRecords" else "rejectedSpans"
                require(partial.keys().asSequence().all { it == field || it == "errorMessage" })
                val count = if (partial.has(field)) count(partial.get(field)) else 0L
                val warning = if (partial.has("errorMessage")) partial.get("errorMessage") as String else ""
                TransportResult.PartialSuccess(count, warning)
            }
        }.getOrElse { TransportResult.Unknown("invalid_otlp_receipt") }

    private fun count(value: Any): Long {
        require(value is String || value is Number)
        val text = value.toString()
        require(text.matches(Regex("[0-9]+")))
        return text.toLong().also { require(it >= 0) }
    }
}
