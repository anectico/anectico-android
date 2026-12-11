package com.anectico.sdk

import java.net.HttpURLConnection

public object AnecticoPropagation {
    public const val BAGGAGE_DISTINCT_ID_KEY: String = "anectico.distinct_id"
    private const val TRACEPARENT_HEADER = "traceparent"
    private const val BAGGAGE_HEADER = "baggage"

    internal fun newTraceparent(): String = "00-${Ids.traceId()}-${Ids.spanId()}-01"

    internal fun headers(distinctId: String?): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers[TRACEPARENT_HEADER] = newTraceparent()
        if (!distinctId.isNullOrBlank()) {
            headers[BAGGAGE_HEADER] = baggageWithDistinctId(distinctId)
        }
        return headers
    }

    internal fun baggageWithDistinctId(
        distinctId: String,
        existing: String? = null,
    ): String {
        if (distinctId.isBlank()) return existing.orEmpty()
        val member = "$BAGGAGE_DISTINCT_ID_KEY=${percentEncode(distinctId)}"
        val preserved =
            existing
                .orEmpty()
                .split(',')
                .map(String::trim)
                .filter { it.isNotEmpty() && it.substringBefore('=').trim() != BAGGAGE_DISTINCT_ID_KEY }
        return (preserved + member).joinToString(",")
    }

    @JvmStatic
    public fun apply(connection: HttpURLConnection) {
        if (connection.getRequestProperty(TRACEPARENT_HEADER).isNullOrBlank()) {
            connection.setRequestProperty(TRACEPARENT_HEADER, newTraceparent())
        }
        val distinctId = Anectico.distinctId.orEmpty()
        if (distinctId.isBlank()) return
        val existing = connection.getRequestProperty(BAGGAGE_HEADER)
        connection.setRequestProperty(BAGGAGE_HEADER, baggageWithDistinctId(distinctId, existing))
    }

    internal fun percentEncode(value: String): String {
        val sb = StringBuilder(value.length)
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xFF
            if (c.toChar() in UNRESERVED) {
                sb.append(c.toChar())
            } else {
                sb.append('%')
                sb.append(HEX[c ushr 4])
                sb.append(HEX[c and 0xF])
            }
        }
        return sb.toString()
    }

    private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()"
    private val HEX = "0123456789ABCDEF".toCharArray()
}
