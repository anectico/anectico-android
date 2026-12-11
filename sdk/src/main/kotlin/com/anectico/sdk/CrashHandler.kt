package com.anectico.sdk

internal class CrashHandler private constructor(
    private val reporter: ErrorReporter,
    private val pending: PendingErrorStore,
    private val previous: Thread.UncaughtExceptionHandler?,
    private val markerNowNanos: () -> Long,
) : Thread.UncaughtExceptionHandler {
    override fun uncaughtException(
        thread: Thread,
        throwable: Throwable,
    ) {
        if (!ReactNativeFatalErrorMarker.consumeIfMatching(throwable, markerNowNanos())) {
            runCatching {
                val report = reporter.buildCrashReport(throwable)
                pending.save(reporter.serialize(report))
            }
        }
        previous?.uncaughtException(thread, throwable)
    }

    companion object {
        fun install(
            reporter: ErrorReporter,
            pending: PendingErrorStore,
            markerNowNanos: () -> Long = System::nanoTime,
        ): CrashHandler {
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            val handler = CrashHandler(reporter, pending, previous, markerNowNanos)
            Thread.setDefaultUncaughtExceptionHandler(handler)
            return handler
        }
    }

    fun uninstall() {
        if (Thread.getDefaultUncaughtExceptionHandler() === this) {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }
}

internal object ReactNativeFatalErrorMarker {
    const val WINDOW_NANOS = 5_000_000_000L
    private const val JAVASCRIPT_EXCEPTION = "com.facebook.react.common.JavascriptException"
    private val lock = Any()
    private var deadlineNanos: Long? = null

    fun arm(nowNanos: Long = System.nanoTime()) {
        synchronized(lock) {
            deadlineNanos = nowNanos + WINDOW_NANOS
        }
    }

    fun consumeIfMatching(
        throwable: Throwable,
        nowNanos: Long = System.nanoTime(),
    ): Boolean {
        if (!throwable.hasClassInHierarchy(JAVASCRIPT_EXCEPTION)) return false
        synchronized(lock) {
            val deadline = deadlineNanos ?: return false
            deadlineNanos = null
            return nowNanos <= deadline
        }
    }

    fun reset() {
        synchronized(lock) {
            deadlineNanos = null
        }
    }

    private fun Throwable.hasClassInHierarchy(expectedName: String): Boolean {
        var current: Class<*>? = javaClass
        while (current != null) {
            if (current.name == expectedName) return true
            current = current.superclass
        }
        return false
    }
}
