@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@ExperimentalReplayApi
public class ReplayViewObservation internal constructor(
    root: View,
    private val controller: NativeReplayRuntime,
    private val screen: String,
) : AutoCloseable {
    private val root = WeakReference(root)
    private val handler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val resumeGeneration = AtomicReference<ReplayGenerations?>()
    private val changes = ReplayViewChanges(root)
    private val focus =
        ViewTreeObserver.OnGlobalFocusChangeListener { previous, _ ->
            previous?.let(controller::replayInputFocusLost)
        }
    private val tick =
        object : Runnable {
            override fun run() {
                if (closed.get() || paused.get()) return
                val current =
                    this@ReplayViewObservation.root.get() ?: run {
                        close()
                        return
                    }
                controller.captureReplayView(current, screen, coalesce = true, changes = changes)
                if (!closed.get() && !paused.get()) handler.postDelayed(this, 500)
            }
        }
    private val resume =
        Runnable {
            val generation = resumeGeneration.getAndSet(null)
            synchronized(controller.fence) {
                if (generation != null && mayResume(generation)) {
                    val current = this.root.get()
                    if (current != null && current.isAttachedToWindow) {
                        paused.set(false)
                        current.viewTreeObserver.addOnGlobalFocusChangeListener(focus)
                        handler.post(tick)
                    }
                }
            }
        }

    init {
        root.viewTreeObserver.addOnGlobalFocusChangeListener(focus)
        handler.post(tick)
    }

    private fun mayResume(generation: ReplayGenerations): Boolean {
        if (closed.get() || controller.generations != generation) return false
        val allowed = controller.gate() == null
        return allowed && controller.generations == generation
    }

    internal fun pauseForPolicy() {
        changes.dirty()
        if (closed.get() || !paused.compareAndSet(false, true)) return
        handler.removeCallbacks(tick)
        detachFocus()
    }

    internal fun resumeForPolicy(generation: ReplayGenerations) {
        if (closed.get()) return
        resumeGeneration.set(generation)
        handler.removeCallbacks(resume)
        handler.post(resume)
    }

    public override fun close() {
        if (!closed.compareAndSet(false, true)) return
        paused.set(true)
        resumeGeneration.set(null)
        handler.removeCallbacks(tick)
        handler.removeCallbacks(resume)
        changes.close()
        detachFocus()
    }

    private fun detachFocus() {
        val detach =
            Runnable {
                root
                    .get()
                    ?.viewTreeObserver
                    ?.takeIf { it.isAlive }
                    ?.removeOnGlobalFocusChangeListener(focus)
            }
        if (Looper.myLooper() == Looper.getMainLooper()) detach.run() else handler.post(detach)
    }
}
