package com.anectico.sdk

import android.content.Context

internal interface KeyValueStore {
    fun getString(key: String): String?

    fun putString(
        key: String,
        value: String,
    )

    fun putAll(values: Map<String, String>) {
        for ((key, value) in values) putString(key, value)
    }

    fun remove(key: String)
}

internal class InMemoryKeyValueStore : KeyValueStore {
    private val map = HashMap<String, String>()

    @Synchronized
    override fun getString(key: String): String? = map[key]

    @Synchronized
    override fun putString(
        key: String,
        value: String,
    ) {
        map[key] = value
    }

    @Synchronized
    override fun remove(key: String) {
        map.remove(key)
    }
}

internal class SharedPreferencesStore(
    context: Context,
) : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun getString(key: String): String? = runCatching { prefs.getString(key, null) }.getOrNull()

    override fun putString(
        key: String,
        value: String,
    ) {
        runCatching { prefs.edit().putString(key, value).apply() }
    }

    override fun putAll(values: Map<String, String>) {
        runCatching {
            val editor = prefs.edit()
            for ((key, value) in values) editor.putString(key, value)
            editor.apply()
        }
    }

    override fun remove(key: String) {
        runCatching { prefs.edit().remove(key).apply() }
    }

    companion object {
        const val PREFS_NAME = "anectico_sdk"
    }
}
