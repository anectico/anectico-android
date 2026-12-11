@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.graphics.Rect
import android.view.View
import java.lang.ref.WeakReference

internal class NativeReplayFactSignature(
    snapshot: ReplayViewSnapshot,
    val screen: String,
) {
    private val viewport = snapshot.viewport?.let(::Rect)
    private val density = snapshot.density
    private val origin = snapshot.origin.copyOf()
    private val ancestors = snapshot.ancestors
    private val rows = (0 until snapshot.count).map { Row(requireNotNull(snapshot.rows[it])) }

    fun matches(
        snapshot: ReplayViewSnapshot,
        screen: String,
    ): Boolean {
        if (this.screen != screen || viewport != snapshot.viewport || density != snapshot.density) return false
        if (!origin.contentEquals(snapshot.origin) ||
            rows.size != snapshot.count ||
            snapshot.limit != null
        ) {
            return false
        }
        if (ancestors.size != snapshot.ancestors.size) return false
        if (ancestors.indices.any { !ancestors[it].sameFacts(snapshot.ancestors[it]) }) return false
        return rows.indices.all { rows[it].matches(requireNotNull(snapshot.rows[it])) }
    }

    private class Row(
        raw: ReplayRawView,
    ) {
        val view = WeakReference<View>(raw.view)
        val parent = raw.parent
        val depth = raw.depth
        val end = raw.end
        val visible = raw.visible
        val kind = raw.kind
        val declaration = raw.declaration
        val geometry = raw.geometry
        val global = raw.global

        fun matches(raw: ReplayRawView): Boolean =
            view.get() === raw.view &&
                parent == raw.parent &&
                depth == raw.depth &&
                end == raw.end &&
                visible == raw.visible &&
                kind == raw.kind &&
                declaration == raw.declaration &&
                global == raw.global &&
                geometry.sameFacts(raw.geometry)
    }
}

private fun ReplayGeometryFact.sameFacts(other: ReplayGeometryFact): Boolean =
    left == other.left &&
        top == other.top &&
        width == other.width &&
        height == other.height &&
        scrollX == other.scrollX &&
        scrollY == other.scrollY &&
        parentClips == other.parentClips &&
        padding == other.padding &&
        clip == other.clip &&
        if (matrix == null) other.matrix == null else other.matrix?.let { matrix.contentEquals(it) } == true
