package com.anectico.sdk

internal class QueueActivity {
    private var pending = false
    private var observer: ((Boolean) -> Unit)? = null

    fun observe(
        callback: ((Boolean) -> Unit)?,
        nonempty: Boolean,
    ) {
        observer = callback
        pending = nonempty
        callback?.invoke(nonempty)
    }

    fun changed(nonempty: Boolean) {
        if (pending == nonempty) return
        pending = nonempty
        observer?.invoke(nonempty)
    }
}
