package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject

internal data class ErrorFrame(
    val filename: String,
    val function: String,
    val lineno: Int,
    val colno: Int,
    val inApp: Boolean,
    val obfuscated: Boolean? = null,
    val instructionAddr: String? = null,
    val imageUuid: String? = null,
    val imageLoadAddr: String? = null,
)

internal fun serializeFrames(frames: List<ErrorFrame>): String {
    val arr = JSONArray()
    for (f in frames) {
        val obj = JSONObject()
        obj.put("filename", f.filename)
        obj.put("function", f.function)
        obj.put("lineno", f.lineno)
        obj.put("colno", f.colno)
        obj.put("in_app", f.inApp)
        f.obfuscated?.let { obj.put("obfuscated", it) }
        f.instructionAddr?.let { obj.put("instruction_addr", it) }
        f.imageUuid?.let { obj.put("image_uuid", it) }
        f.imageLoadAddr?.let { obj.put("image_load_addr", it) }
        arr.put(obj)
    }
    return arr.toString()
}

internal fun formatStackTrace(frames: List<ErrorFrame>): String =
    frames.joinToString("\n") { "${it.function}\n\t${it.filename}:${it.lineno}:${it.colno}" }

internal data class RawFrames(
    val framesJson: String,
    val stackTrace: String,
)

internal fun toRawFrames(frames: List<ErrorFrame>): RawFrames? =
    if (frames.isEmpty()) null else RawFrames(serializeFrames(frames), formatStackTrace(frames))

internal fun parseRawFrames(framesJson: String): RawFrames? {
    val arr = runCatching { JSONArray(framesJson) }.getOrNull() ?: return null
    if (arr.length() == 0) return null
    val frames = ArrayList<ErrorFrame>(arr.length())
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        frames.add(
            ErrorFrame(
                filename = obj.optString("filename", ""),
                function = obj.optString("function", ""),
                lineno = obj.optInt("lineno", 0),
                colno = obj.optInt("colno", 0),
                inApp = obj.optBoolean("in_app", false),
            ),
        )
    }
    return RawFrames(framesJson, formatStackTrace(frames))
}

internal fun throwableToFrames(
    throwable: Throwable,
    maxFrames: Int,
): List<ErrorFrame> {
    val elements = throwable.stackTrace ?: return emptyList()
    val out = ArrayList<ErrorFrame>(minOf(elements.size, maxFrames))
    for (el in elements) {
        if (out.size >= maxFrames) break
        val className = el.className ?: ""
        out.add(
            ErrorFrame(
                filename = el.fileName ?: "Unknown",
                function = if (className.isEmpty()) el.methodName ?: "" else "$className.${el.methodName}",
                lineno = el.lineNumber.coerceAtLeast(0),
                colno = 0,
                inApp = isInApp(className),
            ),
        )
    }
    return out
}

private val FRAMEWORK_PREFIXES =
    listOf(
        "android.",
        "androidx.",
        "java.",
        "javax.",
        "kotlin.",
        "kotlinx.",
        "dalvik.",
        "com.android.",
        "com.google.android.",
        "sun.",
        "libcore.",
    )

private fun isInApp(className: String): Boolean {
    if (className.isEmpty()) return false
    return FRAMEWORK_PREFIXES.none { className.startsWith(it) }
}
