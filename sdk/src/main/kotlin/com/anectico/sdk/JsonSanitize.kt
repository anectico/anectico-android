package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject

internal object JsonSanitize {
    private const val MAX_DEPTH = 32

    fun obj(
        map: Map<String, Any?>,
        canonicalNumbers: Boolean = false,
    ): JSONObject = obj(map, 0, canonicalNumbers)

    private fun obj(
        map: Map<String, Any?>,
        depth: Int,
        canonicalNumbers: Boolean,
    ): JSONObject {
        val out = JSONObject()
        for ((key, value) in map) out.put(key, sanitize(value, depth + 1, canonicalNumbers))
        return out
    }

    private fun sanitize(
        value: Any?,
        depth: Int,
        canonicalNumbers: Boolean,
    ): Any {
        if (depth >= MAX_DEPTH) return "[MaxDepth]"
        return when (value) {
            null, JSONObject.NULL -> JSONObject.NULL
            is Double -> if (value.isFinite()) number(value, canonicalNumbers) else value.toString()
            is Float -> if (value.isFinite()) number(value.toDouble(), canonicalNumbers) else value.toString()
            is String, is Boolean -> value
            is Number -> number(value, canonicalNumbers)
            is Map<*, *> -> obj(value.entries.associate { (k, v) -> k.toString() to v }, depth, canonicalNumbers)
            is Collection<*> -> arr(value, depth, canonicalNumbers)
            is Array<*> -> arr(value.asList(), depth, canonicalNumbers)
            is JSONObject -> jsonObj(value, depth, canonicalNumbers)
            is JSONArray -> jsonArr(value, depth, canonicalNumbers)
            else -> {
                if (value.javaClass.isArray) {
                    arr(
                        (
                            0 until
                                java.lang.reflect.Array
                                    .getLength(value)
                        ).map {
                            java.lang.reflect.Array
                                .get(value, it)
                        },
                        depth,
                        canonicalNumbers,
                    )
                } else {
                    value.toString()
                }
            }
        }
    }

    private fun number(
        value: Number,
        canonical: Boolean,
    ): Any {
        if (!canonical) return value
        return when (value) {
            is Int, is Long, is Short, is Byte -> value
            else -> JSONArray(JSONArray().put(value).toString()).get(0)
        }
    }

    private fun arr(
        items: Collection<*>,
        depth: Int,
        canonicalNumbers: Boolean,
    ): JSONArray {
        val out = JSONArray()
        for (item in items) out.put(sanitize(item, depth + 1, canonicalNumbers))
        return out
    }

    private fun jsonObj(
        source: JSONObject,
        depth: Int,
        canonicalNumbers: Boolean,
    ): JSONObject {
        val out = JSONObject()
        for (key in source.keys()) {
            out.put(key, sanitize(if (source.isNull(key)) null else source.get(key), depth + 1, canonicalNumbers))
        }
        return out
    }

    private fun jsonArr(
        source: JSONArray,
        depth: Int,
        canonicalNumbers: Boolean,
    ): JSONArray {
        val out = JSONArray()
        for (i in 0 until source.length()) {
            out.put(sanitize(if (source.isNull(i)) null else source.get(i), depth + 1, canonicalNumbers))
        }
        return out
    }
}
