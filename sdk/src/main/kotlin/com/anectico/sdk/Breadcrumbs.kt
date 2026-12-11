package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject

internal data class Breadcrumb(
    val timestamp: String,
    val category: String,
    val message: String,
    val level: String,
    val data: Map<String, Any?>? = null,
)

internal fun serializeBreadcrumbs(crumbs: List<Breadcrumb>): String {
    val arr = JSONArray()
    for (c in crumbs) {
        val obj = JSONObject()
        obj.put("timestamp", c.timestamp)
        obj.put("category", c.category)
        obj.put("message", c.message)
        obj.put("level", c.level)
        val data = c.data
        if (!data.isNullOrEmpty()) {
            obj.put("data", JSONObject(data))
        }
        arr.put(obj)
    }
    return arr.toString()
}

internal class BreadcrumbBuffer(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val entries = ArrayDeque<Breadcrumb>()

    @Synchronized
    fun add(
        category: String,
        message: String,
        level: String = LEVEL_INFO,
        data: Map<String, Any?>? = null,
    ) {
        val crumb =
            Breadcrumb(
                timestamp = TimeFmt.rfc3339(now()),
                category = category,
                message = message,
                level = normalizeLevel(level),
                data = if (!data.isNullOrEmpty()) LinkedHashMap(data) else null,
            )
        entries.addLast(crumb)
        while (entries.size > capacity) {
            entries.removeFirst()
        }
    }

    @Synchronized
    fun isEmpty(): Boolean = entries.isEmpty()

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun snapshot(): List<Breadcrumb> = entries.toList()

    @Synchronized
    fun serialize(): String = serializeBreadcrumbs(entries.toList())

    @Synchronized
    fun clear() {
        entries.clear()
    }

    private fun normalizeLevel(level: String): String = if (level in ALLOWED_LEVELS) level else LEVEL_INFO

    companion object {
        const val DEFAULT_CAPACITY = 100
        const val LEVEL_DEBUG = "debug"
        const val LEVEL_INFO = "info"
        const val LEVEL_WARNING = "warning"
        const val LEVEL_ERROR = "error"
        val ALLOWED_LEVELS = setOf(LEVEL_DEBUG, LEVEL_INFO, LEVEL_WARNING, LEVEL_ERROR)
    }
}
