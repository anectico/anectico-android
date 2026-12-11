@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

internal class ReplayViewChanges(
    root: View,
) : AutoCloseable {
    private val root = WeakReference(root)
    private val changes = AtomicLong(1)
    private var readVersion = 0L
    private var generation: ReplayGenerations? = null
    private var recording: ReplayRecording? = null
    private var screen: String? = null
    private var frame: String? = null
    private var observer: ViewTreeObserver? = null

    @Volatile private var closed = false
    private val preDraw =
        ViewTreeObserver.OnPreDrawListener {
            dirty()
            true
        }
    private val draw = ViewTreeObserver.OnDrawListener { dirty() }
    private val layout = ViewTreeObserver.OnGlobalLayoutListener { dirty() }
    private val focus = ViewTreeObserver.OnWindowFocusChangeListener { dirty() }
    private val attach =
        object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = dirty()

            override fun onViewDetachedFromWindow(view: View) = dirty()
        }

    init {
        root.addOnAttachStateChangeListener(attach)
        beforeRead()
    }

    fun dirty() {
        changes.incrementAndGet()
    }

    fun beforeRead(): Long {
        val next = root.get()?.takeIf { it.isAttachedToWindow }?.viewTreeObserver
        if (!closed && observer !== next) {
            detachObserver()
            next?.takeIf { it.isAlive }?.let {
                it.addOnPreDrawListener(preDraw)
                it.addOnDrawListener(draw)
                it.addOnGlobalLayoutListener(layout)
                it.addOnWindowFocusChangeListener(focus)
                observer = it
            }
        }
        return changes.get()
    }

    fun isCurrent(version: Long): Boolean = !closed && observer != null && version == changes.get()

    fun unchanged(
        current: ReplayRecording?,
        generations: ReplayGenerations,
        declaredScreen: String,
    ): Boolean {
        if (current == null) return false
        return isCurrent(readVersion) &&
            recording === current &&
            generation == generations &&
            screen == declaredScreen &&
            frame != null &&
            frame == current.stream.frame &&
            current.fingerprint != null
    }

    fun remember(
        version: Long,
        current: ReplayRecording,
        generations: ReplayGenerations,
        declaredScreen: String,
    ) {
        if (closed) return
        readVersion = version
        recording = current
        generation = generations.copy()
        screen = declaredScreen
        frame = current.stream.frame
    }

    override fun close() {
        closed = true
        recording = null
        val detach =
            Runnable {
                detachObserver()
                root.get()?.removeOnAttachStateChangeListener(attach)
            }
        if (Looper.myLooper() == Looper.getMainLooper()) detach.run() else Handler(Looper.getMainLooper()).post(detach)
    }

    private fun detachObserver() {
        observer?.takeIf { it.isAlive }?.let {
            it.removeOnPreDrawListener(preDraw)
            it.removeOnDrawListener(draw)
            it.removeOnGlobalLayoutListener(layout)
            it.removeOnWindowFocusChangeListener(focus)
        }
        observer = null
    }
}
