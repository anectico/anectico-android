package com.anectico.sdk

import android.util.Log

internal object AnecticoLog {
    private const val TAG = "Anectico"

    @Volatile
    var level: AnecticoLogLevel = AnecticoLogLevel.WARN

    @Volatile
    var listener: ((String, String, Throwable?) -> Unit)? = null

    private fun enabled(at: AnecticoLogLevel): Boolean = level != AnecticoLogLevel.OFF && level.ordinal <= at.ordinal

    fun d(message: String) {
        if (!enabled(AnecticoLogLevel.DEBUG)) return
        emit("D", message, null)
        runCatching { Log.d(TAG, message) }
    }

    fun i(message: String) {
        if (!enabled(AnecticoLogLevel.INFO)) return
        emit("I", message, null)
        runCatching { Log.i(TAG, message) }
    }

    fun w(
        message: String,
        throwable: Throwable? = null,
    ) {
        if (!enabled(AnecticoLogLevel.WARN)) return
        emit("W", message, throwable)
        runCatching {
            if (throwable != null) Log.w(TAG, message, throwable) else Log.w(TAG, message)
        }
    }

    fun e(
        message: String,
        throwable: Throwable? = null,
    ) {
        if (!enabled(AnecticoLogLevel.ERROR)) return
        emit("E", message, throwable)
        runCatching {
            if (throwable != null) Log.e(TAG, message, throwable) else Log.e(TAG, message)
        }
    }

    private fun emit(
        level: String,
        message: String,
        throwable: Throwable?,
    ) {
        val current = listener ?: return
        runCatching { current(level, message, throwable) }
    }
}
