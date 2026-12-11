package com.anectico.sdk

import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

internal data class CaptureAcknowledgement(
    val delivered: Int = 0,
    val rejected: List<DeliveryErrorReason> = emptyList(),
    val retryIndices: Set<Int> = emptySet(),
    val rejectionReasons: Map<Int, DeliveryErrorReason> = emptyMap(),
    val refusals: Map<Int, Pair<String, String>> = emptyMap(),
) {
    companion object {
        const val MAX_BYTES = 64 * 1024

        fun decode(
            raw: ByteArray,
            status: Int,
            events: List<JSONObject>,
        ): CaptureAcknowledgement? =
            runCatching {
                require(raw.size <= MAX_BYTES && events.size in 1..100)
                val text =
                    Charsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(raw))
                        .toString()
                val value = CaptureReceiptJson(text).read() as? Map<*, *> ?: error("receipt object required")
                val failure = value.containsKey("failure")
                val root = obj(value, "version", "request_id", if (failure) "failure" else "batch")
                require(!failure || !root.containsKey("batch"))
                require(root["version"] == 1)
                val id = root["request_id"] as? String ?: error("request ID required")
                require(UUID.fromString(id).toString() == id && id != "00000000-0000-0000-0000-000000000000")
                if (failure) {
                    requestFailure(root["failure"], status, events.size)
                } else {
                    batch(root["batch"], status, events)
                }
            }.getOrNull()

        private fun obj(
            value: Any?,
            vararg keys: String,
        ): Map<*, *> {
            val result = value as? Map<*, *> ?: error("receipt object required")
            require(keys.all { result.containsKey(it) })
            return result
        }

        private fun batch(
            value: Any?,
            status: Int,
            events: List<JSONObject>,
        ): CaptureAcknowledgement {
            val batch = obj(value, "received", "queued", "rejected", "unknown", "items")
            require(status == 200 && batch["received"] == events.size)
            val items = batch["items"] as? List<*> ?: error("items required")
            require(items.size == events.size)
            val rejected = mutableListOf<DeliveryErrorReason>()
            val retry = mutableSetOf<Int>()
            val reasons = mutableMapOf<Int, DeliveryErrorReason>()
            val refusals = mutableMapOf<Int, Pair<String, String>>()
            var queued = 0
            items.forEachIndexed { index, value ->
                val item = obj(value, "index", "delivery", "code", "retry")
                require(item["index"] == index)
                val field = optionalString(item["field"])
                val rule = optionalString(item["rule"])
                when (item["delivery"]) {
                    "CAPTURE_DELIVERY_QUEUED" -> {
                        require(item["code"] == "CAPTURE_FAILURE_CODE_UNSPECIFIED")
                        require(item["retry"] == "CAPTURE_RETRY_NONE")
                        queued++
                    }
                    "CAPTURE_DELIVERY_REJECTED" -> {
                        val reason = refusal(item, events[index])
                        rejected.add(reason)
                        reasons[index] = reason
                        if (reason == DeliveryErrorReason.INVALID_EVENT) refusals[index] = field to refusalRule(rule)
                    }
                    "CAPTURE_DELIVERY_UNKNOWN" -> {
                        require(item["code"] == "CAPTURE_FAILURE_CODE_PUBLISH_UNCERTAIN")
                        require(item["retry"] == "CAPTURE_RETRY_SAME_MESSAGE_ID")
                        require((events[index].opt("message_id") as? String)?.isNotEmpty() == true)
                        retry.add(index)
                    }
                    else -> error("unknown delivery")
                }
            }
            require(batch["queued"] == queued && batch["rejected"] == rejected.size && batch["unknown"] == retry.size)
            return CaptureAcknowledgement(queued, rejected, retry, reasons, refusals)
        }

        private fun optionalString(value: Any?): String =
            when (value) {
                null -> ""
                is String -> value
                else -> error("refusal detail must be a string")
            }

        fun refusalRule(rule: String): String =
            if (rule == "CAPTURE_REFUSAL_RULE_UNSPECIFIED") {
                ""
            } else {
                rule.removePrefix("CAPTURE_REFUSAL_RULE_").lowercase()
            }

        private fun refusal(
            item: Map<*, *>,
            event: JSONObject,
        ): DeliveryErrorReason {
            require(item["retry"] == "CAPTURE_RETRY_AFTER_CHANGE")
            return when (item["code"]) {
                "CAPTURE_FAILURE_CODE_INVALID_EVENT" -> DeliveryErrorReason.INVALID_EVENT
                "CAPTURE_FAILURE_CODE_QUOTA_EXCEEDED" -> {
                    require(event.opt("event") !in listOf("identify", "\$groupidentify"))
                    DeliveryErrorReason.QUOTA_EXCEEDED
                }
                else -> error("unknown refusal")
            }
        }

        private fun requestFailure(
            value: Any?,
            status: Int,
            count: Int,
        ): CaptureAcknowledgement {
            val failure = obj(value, "code", "retry")
            val codes =
                mapOf(
                    "CAPTURE_FAILURE_CODE_INVALID_REQUEST" to 400,
                    "CAPTURE_FAILURE_CODE_UNAUTHENTICATED" to 401,
                    "CAPTURE_FAILURE_CODE_FORBIDDEN" to 403,
                    "CAPTURE_FAILURE_CODE_PROXY_SIGNATURE_INVALID" to 403,
                    "CAPTURE_FAILURE_CODE_PROXY_SIGNATURE_STALE" to 403,
                    "CAPTURE_FAILURE_CODE_TOO_LARGE" to 413,
                    "CAPTURE_FAILURE_CODE_RATE_LIMITED" to 429,
                    "CAPTURE_FAILURE_CODE_DEPENDENCY_UNAVAILABLE" to 503,
                )
            val temporary = status == 429 || status == 503
            require(codes[failure["code"]] == status)
            require(failure["retry"] == if (temporary) "CAPTURE_RETRY_BACKOFF" else "CAPTURE_RETRY_AFTER_CHANGE")
            return if (temporary) {
                CaptureAcknowledgement(retryIndices = (0 until count).toSet())
            } else {
                CaptureAcknowledgement(
                    rejected = List(count) { DeliveryErrorReason.forStatus(status) },
                    rejectionReasons = (0 until count).associateWith { DeliveryErrorReason.forStatus(status) },
                )
            }
        }
    }
}

private object ReceiptOpaqueValue

private class CaptureReceiptJson(
    private val text: String,
) {
    private var position = 0

    fun read(): Any {
        val value = value(0)
        whitespace()
        require(position == text.length)
        return value
    }

    private fun whitespace() {
        while (position < text.length && text[position] in " \r\n\t") position++
    }

    private fun consume(char: Char): Boolean {
        whitespace()
        if (text.getOrNull(position) != char) return false
        position++
        return true
    }

    private fun value(depth: Int): Any {
        require(depth <= 8)
        whitespace()
        return when (text.getOrNull(position)) {
            '{' -> objectValue(depth + 1)
            '[' -> arrayValue(depth + 1)
            '"' -> stringValue()
            't' -> literal("true")
            'f' -> literal("false")
            'n' -> literal("null")
            else -> numberValue()
        }
    }

    private fun literal(word: String): Any {
        require(text.startsWith(word, position)) { "invalid receipt value" }
        position += word.length
        return ReceiptOpaqueValue
    }

    private fun digits() {
        require(text.getOrNull(position) in '0'..'9') { "invalid receipt number" }
        while (text.getOrNull(position) in '0'..'9') position++
    }

    private fun numberValue(): Any {
        val start = position
        val negative = text.getOrNull(position) == '-'
        if (negative) position++
        if (text.getOrNull(position) == '0') {
            position++
        } else {
            require(text.getOrNull(position) in '1'..'9') { "invalid receipt value" }
            digits()
        }
        val integerEnd = position
        var plain = !negative
        if (text.getOrNull(position) == '.') {
            position++
            digits()
            plain = false
        }
        if (text.getOrNull(position) == 'e' || text.getOrNull(position) == 'E') {
            position++
            if (text.getOrNull(position) == '+' || text.getOrNull(position) == '-') position++
            digits()
            plain = false
        }
        val small = plain && integerEnd - start <= 3
        return (if (small) text.substring(start, integerEnd).toInt().takeIf { it in 0..100 } else null)
            ?: ReceiptOpaqueValue
    }

    private fun objectValue(depth: Int): Map<String, Any> {
        require(consume('{'))
        val result = mutableMapOf<String, Any>()
        if (consume('}')) return result
        do {
            whitespace()
            val key = stringValue()
            require(!result.containsKey(key) && consume(':'))
            result[key] = value(depth)
        } while (consume(','))
        require(consume('}'))
        return result
    }

    private fun arrayValue(depth: Int): List<Any> {
        require(consume('['))
        val result = mutableListOf<Any>()
        if (consume(']')) return result
        do {
            result.add(value(depth))
        } while (consume(','))
        require(consume(']'))
        return result
    }

    private fun stringValue(): String {
        require(text.getOrNull(position) == '"') { "quoted string required" }
        val start = position++
        var escaped = false
        while (position < text.length) {
            when (val char = text[position++]) {
                '"' -> return if (escaped) {
                    JSONTokener(text.substring(start, position)).nextValue() as String
                } else {
                    text.substring(start + 1, position - 1)
                }
                '\\' -> {
                    escaped = true
                    escape()
                }
                else -> require(char >= ' ') { "control in receipt string" }
            }
        }
        error("unterminated receipt string")
    }

    private fun escape() {
        val char = text.getOrNull(position++) ?: error("unterminated receipt escape")
        if (char != 'u') {
            require(char in "\"\\/bfnrt") { "invalid receipt escape" }
            return
        }
        repeat(4) {
            val hex = text.getOrNull(position++) ?: error("unterminated Unicode escape")
            require(hex in '0'..'9' || hex in 'a'..'f' || hex in 'A'..'F') { "invalid Unicode escape" }
        }
    }
}
