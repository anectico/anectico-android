package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Collections
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

public class DeliveryStatus(
    public val value: String,
) {
    override fun equals(other: Any?): Boolean = other is DeliveryStatus && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    public companion object {
        @JvmField
        public val ACCEPTED: DeliveryStatus = DeliveryStatus("accepted")

        @JvmField
        public val UNKNOWN: DeliveryStatus = DeliveryStatus("unknown")

        @JvmField
        public val EXPIRED: DeliveryStatus = DeliveryStatus("expired")

        @JvmField
        public val INVALID_REQUEST: DeliveryStatus = DeliveryStatus("invalid_request")

        @JvmField
        public val INVALID_RESPONSE: DeliveryStatus = DeliveryStatus("invalid_response")

        @JvmField
        public val IDENTITY_UNAVAILABLE: DeliveryStatus = DeliveryStatus("identity_unavailable")

        @JvmField
        public val TRANSPORT_ERROR: DeliveryStatus = DeliveryStatus("transport_error")

        @JvmField
        public val REFUSED: DeliveryStatus = DeliveryStatus("refused")

        @JvmField
        public val CANCELLED: DeliveryStatus = DeliveryStatus("cancelled")

        @JvmField
        public val UNCONFIGURED: DeliveryStatus = DeliveryStatus("unconfigured")

        @JvmField
        public val CLOSED: DeliveryStatus = DeliveryStatus("closed")

        @JvmField
        public val BUSY: DeliveryStatus = DeliveryStatus("busy")

        @JvmField
        public val THROTTLED: DeliveryStatus = DeliveryStatus("throttled")

        @JvmField
        public val CAPABILITY_UNAVAILABLE: DeliveryStatus = DeliveryStatus("capability_unavailable")

        @JvmField
        public val TYPE_MISMATCH: DeliveryStatus = DeliveryStatus("type_mismatch")
    }
}

public class DeliveryFailure internal constructor(
    public val status: DeliveryStatus,
    public val code: String,
    public val httpStatus: Int?,
    public val retryable: Boolean,
    public val retryAfter: Duration?,
) {
    public val retryAfterMillis: Long? get() = retryAfter?.inWholeMilliseconds

    override fun equals(other: Any?): Boolean =
        other is DeliveryFailure &&
            other.status == status &&
            other.code == code &&
            other.httpStatus == httpStatus &&
            other.retryable == retryable &&
            other.retryAfter == retryAfter

    override fun hashCode(): Int = listOf(status, code, httpStatus, retryable, retryAfter).hashCode()

    override fun toString(): String =
        "DeliveryFailure(status=$status, code=$code, httpStatus=$httpStatus, retryable=$retryable, " +
            "retryAfter=$retryAfter)"
}

internal data class ApplicationFailure(
    val status: DeliveryStatus,
    val code: String,
    val httpStatus: Int? = null,
    val retryable: Boolean = false,
    val retryAfterMs: Long? = null,
) {
    fun public(): DeliveryFailure =
        DeliveryFailure(
            status,
            code.ifEmpty { status.value }.lowercase(),
            httpStatus,
            retryable,
            retryAfterMs?.milliseconds,
        )
}

internal data class EvaluationBinding(
    val distinctId: String,
    val personProperties: Map<String, Any?>,
    val groups: Map<String, String>,
    val generation: Long,
)

internal object ApplicationProtocol {
    const val MAX_BYTES = 1_048_576
    private val identifier = Regex("[A-Za-z0-9_-]{1,200}")
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val utcTime = Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?Z")

    fun project(value: String) = require(uuid.matches(value)) { "projectId must be a canonical UUID" }

    fun screenPaths(paths: Map<String, String>) {
        require(paths.size <= 250) { "too many screen paths" }
        paths.forEach { (screen, path) ->
            require(screen.isNotBlank() && screen.length <= 200) { "invalid screen name" }
            require(
                path.length in 1..512 &&
                    path.startsWith('/') &&
                    !path.startsWith("//") &&
                    path.none { it.isWhitespace() || it in "?#\\" || Character.isISOControl(it) },
            ) { "invalid screen template" }
        }
    }

    fun timestamp(value: String): Long {
        require(utcTime.matches(value)) { "invalid UTC timestamp" }
        return TimeFmt.parse(value).atMs
    }

    fun captureIdentifier(value: String) {
        require(value.isNotEmpty() && value.toByteArray().size <= 200 && value.trim() == value) { "invalid identifier" }
        require(value.none { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }) {
            "invalid identifier content"
        }
        require(!value.any { it.isSurrogate() } || validSurrogates(value)) { "invalid Unicode" }
    }

    private fun validSurrogates(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val char = value[index++]
            if (char.isLowSurrogate()) return false
            if (char.isHighSurrogate() && (index == value.length || !value[index++].isLowSurrogate())) return false
        }
        return true
    }

    fun flagKeys(keys: List<String>) {
        require(keys.size in 1..100 && keys.toSet().size == keys.size && keys.all(identifier::matches)) {
            "flag keys must be 1–100 unique identifiers"
        }
    }

    fun binding(
        distinctId: String,
        properties: Map<String, Any?>,
        groups: Map<String, String>,
        generation: Long,
    ): EvaluationBinding {
        captureIdentifier(distinctId)
        require(groups.size <= 10) { "too many groups" }
        groups.forEach { (type, key) ->
            captureIdentifier(type)
            captureIdentifier(key)
        }
        var visited = 0
        var textBytes = 0

        fun copy(
            value: Any?,
            depth: Int,
        ): Any? {
            require(depth <= 16 && ++visited <= 4096) { "targeting structure exceeds bound" }
            return when (value) {
                null, JSONObject.NULL -> null
                is String ->
                    value.also {
                        require(validSurrogates(it)) { "invalid targeting Unicode" }
                        textBytes += it.toByteArray().size
                    }
                is Boolean -> value
                is Number -> value.also { require(it.toDouble().isFinite()) { "nonfinite number" } }
                is Map<*, *> -> {
                    require(value.size <= 250) { "too many properties" }
                    immutableMap(
                        value.entries.associate { (key, item) ->
                            require(key is String && key.toByteArray().size <= 512) { "invalid property key" }
                            require(validSurrogates(key)) { "invalid property key Unicode" }
                            textBytes += key.toByteArray().size
                            key to copy(item, depth + 1)
                        },
                    )
                }
                is List<*> -> {
                    require(value.size <= 250) { "too many array entries" }
                    Collections.unmodifiableList(value.map { copy(it, depth + 1) })
                }
                else -> error("targeting values must be JSON")
            }
        }

        @Suppress("UNCHECKED_CAST")
        val frozen = copy(properties, 0) as Map<String, Any?>
        require(textBytes <= 16_384) { "targeting text exceeds bound" }
        val result = EvaluationBinding(distinctId, frozen, immutableMap(groups), generation)
        require(targeting(result).toString().toByteArray().size <= 16_384) { "targeting envelope exceeds bound" }
        return result
    }

    fun targeting(binding: EvaluationBinding): JSONObject =
        JSONObject().apply {
            put("distinct_id", binding.distinctId)
            if (binding.personProperties.isNotEmpty()) put("person_properties", JSONObject(binding.personProperties))
            if (binding.groups.isNotEmpty()) put("groups", JSONObject(binding.groups))
        }

    fun objectBody(bytes: ByteArray): JSONObject {
        require(bytes.size <= MAX_BYTES) { "response exceeds bound" }
        val text =
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        StrictJson(text).validate()
        return JSONObject(text)
    }

    fun value(value: Any?): Any? =
        when (value) {
            null, JSONObject.NULL -> null
            is JSONObject -> immutableMap(value.keys().asSequence().associateWith { value(value.get(it)) })
            is JSONArray -> Collections.unmodifiableList((0 until value.length()).map { value(value.get(it)) })
            else -> value
        }

    fun payload(value: Any?): Any? =
        when (value) {
            null, JSONObject.NULL -> null
            is JSONObject -> immutableMap(value.keys().asSequence().associateWith { payload(value.get(it)) })
            is JSONArray -> Collections.unmodifiableList((0 until value.length()).map { payload(value.get(it)) })
            is Number -> number(value)
            else -> value
        }

    private fun number(value: Number): Number =
        when (value) {
            is Long -> value
            is Int, is Short, is Byte -> value.toLong()
            is BigInteger -> if (value.bitLength() < Long.SIZE_BITS) value.toLong() else value.toDouble()
            is BigDecimal ->
                if (value.scale() == 0 && value.unscaledValue().bitLength() < Long.SIZE_BITS) {
                    value.toLong()
                } else {
                    value.toDouble()
                }
            else -> value.toDouble()
        }

    fun integer(value: Any?): Long {
        require(value is Number && value.toString().matches(Regex("-?[0-9]+"))) { "expected integer" }
        return value.toString().toLong()
    }

    fun optionalBoolean(
        obj: JSONObject,
        key: String,
    ): Boolean? {
        if (!obj.has(key)) return null
        val value = obj.get(key)
        require(value is Boolean) { "expected boolean" }
        return value
    }

    fun <K, V> immutableMap(map: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(LinkedHashMap(map))
}

private class StrictJson(
    private val source: String,
) {
    private var index = 0

    fun validate() {
        node(0)
        space()
        require(index == source.length) { "trailing JSON content" }
    }

    private fun space() {
        while (index < source.length && source[index] in " \t\r\n") index++
    }

    private fun take(char: Char): Boolean {
        space()
        if (index == source.length || source[index] != char) return false
        index++
        return true
    }

    private fun node(depth: Int) {
        require(depth <= 64) { "JSON nesting exceeds bound" }
        space()
        require(index < source.length) { "incomplete JSON" }
        when (source[index]) {
            '{' -> {
                index++
                val keys = HashSet<String>()
                if (!take('}')) {
                    do {
                        space()
                        val start = index
                        string()
                        val key = JSONArray("[${source.substring(start, index)}]").getString(0)
                        require(keys.add(key) && take(':')) { "duplicate or invalid JSON member" }
                        node(depth + 1)
                    } while (take(','))
                    require(take('}')) { "incomplete object" }
                }
            }
            '[' -> {
                index++
                if (!take(']')) {
                    do {
                        node(depth + 1)
                    } while (take(','))
                    require(take(']')) { "incomplete array" }
                }
            }
            '"' -> string()
            else -> {
                val start = index
                while (index < source.length && source[index] !in ",]} \t\r\n") index++
                val token = source.substring(start, index)
                require(
                    token in listOf("null", "true", "false") ||
                        token.matches(Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")),
                ) { "invalid JSON value" }
            }
        }
    }

    private fun string() {
        require(index < source.length && source[index++] == '"') { "expected string" }
        while (index < source.length) {
            val char = source[index++]
            if (char == '"') return
            require(char >= ' ') { "control in JSON string" }
            if (char == '\\') {
                require(index < source.length) { "incomplete escape" }
                when (source[index++]) {
                    'u' -> {
                        require(
                            index + 4 <= source.length &&
                                source.substring(index, index + 4).all { it in "0123456789abcdefABCDEF" },
                        ) {
                            "invalid Unicode escape"
                        }
                        index += 4
                    }
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                    else -> error("invalid escape")
                }
            }
        }
        error("incomplete string")
    }
}

internal fun JSONObject.string(key: String): String = get(key) as? String ?: error("expected string")
