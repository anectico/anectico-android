@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal class NativeReplayJson private constructor(
    private val source: String,
    private val stringBytes: Int,
    private val eventBytes: Int,
    private val rootItems: Int,
    private val maxFrames: Int,
) {
    private var index = 0
    private var frames = 0

    private fun scan(): String {
        value(0, "")
        whitespace()
        require(index == source.length) { "trailing JSON" }
        return source
    }

    private fun whitespace() {
        while (index < source.length && source[index] in " \t\r\n") index++
    }

    private fun take(char: Char): Boolean {
        whitespace()
        if (index == source.length || source[index] != char) return false
        index++
        return true
    }

    private fun value(
        depth: Int,
        field: String,
    ) {
        require(depth <= 16) { "JSON depth limit" }
        whitespace()
        require(index < source.length) { "incomplete JSON" }
        when (source[index]) {
            '{' -> objectValue(depth)
            '[' -> arrayValue(depth, field)
            '"' -> {
                val decoded = string()
                if (field == "kind" && decoded == "frame") replayLimit(++frames <= maxFrames, "rate_limit")
            }
            else -> {
                val start = index
                while (index < source.length && source[index] !in ",]} \t\r\n") index++
                val token = source.substring(start, index)
                require(token == "true" || token == "false" || token == "null" || replayUnsignedToken(token)) {
                    "expected NR1 integer or literal"
                }
            }
        }
    }

    private fun objectValue(depth: Int) {
        index++
        val keys = HashSet<String>()
        if (take('}')) return
        do {
            require(keys.size < 32) { "JSON key limit" }
            val key = string()
            require(keys.add(key) && take(':')) { "duplicate or invalid key" }
            value(depth + 1, key)
        } while (take(','))
        require(take('}')) { "incomplete object" }
    }

    private fun arrayValue(
        depth: Int,
        field: String,
    ) {
        index++
        var count = 0
        val max =
            when {
                field == "nodes" -> 256
                depth == 0 -> rootItems
                else -> 64
            }
        if (take(']')) return
        do {
            replayLimit(++count <= max, if (field == "nodes") "node_limit" else "rate_limit")
            val start = index
            value(depth + 1, "")
            if (depth ==
                0
            ) {
                replayLimit(source.substring(start, index).toByteArray().size <= eventBytes, "byte_limit")
            }
        } while (take(','))
        require(take(']')) { "incomplete array" }
    }

    private fun string(): String {
        whitespace()
        val start = index
        require(index < source.length && source[index++] == '"') { "expected string" }
        while (index < source.length && index - start <= stringBytes * 6 + 2) {
            val char = source[index++]
            if (char == '"') {
                val decoded = JSONArray("[${source.substring(start, index)}]").getString(0)
                require(decoded.toByteArray().size <= stringBytes) { "string limit" }
                validateSurrogates(decoded)
                return decoded
            }
            require(char >= ' ') { "control in string" }
            if (char == '\\') {
                require(index < source.length) { "incomplete escape" }
                when (source[index++]) {
                    'u' -> {
                        require(
                            index + 4 <= source.length &&
                                source.substring(index, index + 4).all {
                                    it in "0123456789abcdefABCDEF"
                                },
                        ) { "invalid Unicode escape" }
                        index += 4
                    }
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                    else -> throw IllegalArgumentException("invalid escape")
                }
            }
        }
        throw IllegalArgumentException("incomplete or overlong string")
    }

    companion object {
        fun scan(
            bytes: ByteArray,
            maxBytes: Int = 262_144,
            stringBytes: Int = 64,
            eventBytes: Int = 65_536,
            rootItems: Int = 64,
            maxFrames: Int = 8,
        ): String {
            require(bytes.isNotEmpty()) { "empty JSON" }
            replayLimit(bytes.size <= maxBytes, "byte_limit")
            val text =
                try {
                    Charsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString()
                } catch (_: Exception) {
                    throw IllegalArgumentException("invalid UTF-8")
                }
            return NativeReplayJson(text, stringBytes, eventBytes, rootItems, maxFrames).scan()
        }

        private fun validateSurrogates(value: String) {
            var i = 0
            while (i < value.length) {
                val c = value[i++]
                require(!c.isLowSurrogate()) { "unpaired surrogate" }
                if (c.isHighSurrogate()) {
                    require(
                        i < value.length && value[i++].isLowSurrogate(),
                    ) { "unpaired surrogate" }
                }
            }
        }
    }
}

internal fun JSONObject.replayKeys(
    required: Set<String>,
    optional: Set<String> = emptySet(),
) {
    val keys = keys().asSequence().toSet()
    require(keys.containsAll(required) && keys.all { it in required || it in optional }) { "closed NR1 object" }
}

internal fun JSONObject.replayInt(
    key: String,
    min: Long = 0,
    max: Long = Long.MAX_VALUE,
): Long {
    val value = get(key)
    require(value is Int || value is Long) { "expected integer" }
    return (value as Number).toLong().also { require(it in min..max) { "integer bound" } }
}

internal fun JSONObject.replayBoolean(key: String): Boolean =
    (get(key) as? Boolean) ?: throw IllegalArgumentException("expected boolean")

private fun replayUnsignedToken(value: String): Boolean =
    value == "0" || (value.length in 1..20 && value[0] in '1'..'9' && value.all { it in '0'..'9' })
