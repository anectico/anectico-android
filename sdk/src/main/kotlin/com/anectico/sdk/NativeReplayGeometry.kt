@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.ceil
import kotlin.math.floor

internal class NativeReplayGeometry(
    private val snapshot: ReplayViewSnapshot,
) {
    private val origins = Array(snapshot.count) { IntArray(2) }
    private val clips = arrayOfNulls<Rect>(snapshot.count)
    private val transformed = BooleanArray(snapshot.count)
    private val matrix = Matrix()
    private val floating = RectF()

    fun rectangles(): Array<Rect?> {
        val viewport = snapshot.viewport ?: return emptyArray()
        return Array(snapshot.count) { index ->
            val raw = requireNotNull(snapshot.rows[index])
            val g = raw.geometry
            val ancestorTransformed =
                if (raw.parent <
                    0
                ) {
                    snapshot.ancestors.any { it.matrix != null }
                } else {
                    transformed[raw.parent]
                }
            transformed[index] = ancestorTransformed || g.matrix != null
            if (raw.parent < 0) {
                origins[index][0] = snapshot.origin[0]
                origins[index][1] = snapshot.origin[1]
            } else {
                val parent = requireNotNull(snapshot.rows[raw.parent]).geometry
                origins[index][0] = origins[raw.parent][0] + g.left - parent.scrollX
                origins[index][1] = origins[raw.parent][1] + g.top - parent.scrollY
            }
            val clip = Rect(if (raw.parent < 0) viewport else clips[raw.parent] ?: Rect())
            val x = origins[index][0]
            val y = origins[index][1]
            val rect =
                when {
                    g.matrix != null -> raw.global?.let(::Rect)
                    ancestorTransformed -> transformedRect(index)
                    else -> Rect(x, y, x + g.width, y + g.height).takeIf { it.intersect(clip) }
                }?.takeIf { it.intersect(viewport) }
            if (g.parentClips) intersect(clip, Rect(x, y, x + g.width, y + g.height))
            g.padding?.let { intersect(clip, Rect(it).apply { offset(x, y) }) }
            g.clip?.let { intersect(clip, Rect(it).apply { offset(x, y) }) }
            clips[index] = clip
            rect
        }
    }

    private fun transformedRect(index: Int): Rect? {
        val path = ArrayList<ReplayGeometryFact>()
        var current = index
        while (current >= 0) {
            val raw = requireNotNull(snapshot.rows[current])
            path.add(raw.geometry)
            current = raw.parent
        }
        path.addAll(snapshot.ancestors)
        val first = path.first()
        val result = Rect(0, 0, first.width, first.height)
        for (step in 0 until path.lastIndex) {
            val child = path[step]
            val parent = path[step + 1]
            floating.set(result)
            child.matrix?.let {
                matrix.setValues(it)
                matrix.mapRect(floating)
            }
            floating.offset((child.left - parent.scrollX).toFloat(), (child.top - parent.scrollY).toFloat())
            if (parent.parentClips &&
                !floating.intersect(0f, 0f, parent.width.toFloat(), parent.height.toFloat())
            ) {
                return null
            }
            parent.padding?.let { if (!floating.intersect(RectF(it))) return null }
            parent.clip?.let { if (!floating.intersect(RectF(it))) return null }
            result.set(
                floor(floating.left).toInt(),
                floor(floating.top).toInt(),
                ceil(floating.right).toInt(),
                ceil(floating.bottom).toInt(),
            )
        }
        return result
    }

    private fun intersect(
        rect: Rect,
        clip: Rect,
    ) {
        if (!rect.intersect(clip)) rect.setEmpty()
    }
}
