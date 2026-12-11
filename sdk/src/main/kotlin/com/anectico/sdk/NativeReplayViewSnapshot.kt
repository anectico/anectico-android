@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup

internal data class ReplayViewDeclaration(
    val key: String?,
    val treatment: ReplayViewTreatment,
    val labelKey: String?,
)

internal data class ReplayViewPlan(
    val blocked: Set<ReplayViewDeclaration>,
    val blockUndeclared: Boolean,
) {
    fun omits(
        declaration: ReplayViewDeclaration?,
        kind: ReplayPrimitive?,
    ): Boolean = kind == null || if (declaration == null) blockUndeclared else declaration in blocked
}

internal data class ReplayGeometryFact(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val scrollX: Int,
    val scrollY: Int,
    val parentClips: Boolean,
    val padding: Rect?,
    val clip: Rect?,
    val matrix: FloatArray?,
)

internal data class ReplayRawView(
    val view: View,
    val parent: Int,
    val depth: Int,
    val visible: Boolean,
    val kind: ReplayPrimitive?,
    val declaration: ReplayViewDeclaration?,
    val geometry: ReplayGeometryFact,
    val global: Rect?,
    var end: Int = 0,
)

internal class ReplayViewSnapshot(
    val viewport: Rect?,
    val density: Double,
    val origin: IntArray,
    val ancestors: List<ReplayGeometryFact>,
    limits: NativeReplayLimits,
) {
    val rows = arrayOfNulls<ReplayRawView>(limits.nodesPerFrame + 1)
    var count = 0
    var limit: String? = null

    fun clear() {
        rows.fill(null)
    }
}

internal class ReplayViewReader(
    private val declaration: (View) -> ReplayViewDeclaration?,
) {
    fun read(
        root: View,
        plan: ReplayViewPlan,
        limits: NativeReplayLimits,
    ): ReplayViewSnapshot {
        require(Looper.myLooper() == Looper.getMainLooper()) { "View replay snapshot requires the main thread" }
        val origin = IntArray(2)
        root.getLocationInWindow(origin)
        val ancestors = ArrayList<ReplayGeometryFact>()
        var parent = root.parent
        while (parent is View && ancestors.size <= 64) {
            ancestors.add(geometry(parent))
            parent = parent.parent
        }
        require(ancestors.size <= 64) { "unsupported ancestry" }
        val snapshot =
            ReplayViewSnapshot(
                viewport(root),
                root.resources.displayMetrics.density
                    .toDouble(),
                origin,
                ancestors,
                limits,
            )
        if (snapshot.viewport != null) visit(root, -1, 1, plan, limits, snapshot)
        return snapshot
    }

    private fun visit(
        view: View,
        parent: Int,
        depth: Int,
        plan: ReplayViewPlan,
        limits: NativeReplayLimits,
        snapshot: ReplayViewSnapshot,
    ) {
        if (snapshot.limit != null) return
        if (snapshot.count >= limits.nodesPerFrame) {
            snapshot.limit = "node_limit"
            return
        }
        if (depth > limits.nodeDepth) {
            snapshot.limit = "depth_limit"
            return
        }
        val index = snapshot.count++
        val kind = replayViewKind(view.javaClass.name)
        val declaration = declaration(view)
        val visible = view.visibility == View.VISIBLE
        val geometry = geometry(view)
        val global = if (geometry.matrix != null) Rect().takeIf { view.getGlobalVisibleRect(it) } else null
        val raw = ReplayRawView(view, parent, depth, visible, kind, declaration, geometry, global)
        snapshot.rows[index] = raw
        if (visible && !plan.omits(declaration, kind) && view is ViewGroup) {
            children(view, index, depth, plan, limits, snapshot)
        }
        raw.end = snapshot.count
    }

    private fun children(
        view: ViewGroup,
        index: Int,
        depth: Int,
        plan: ReplayViewPlan,
        limits: NativeReplayLimits,
        snapshot: ReplayViewSnapshot,
    ) {
        val count = view.childCount
        if (count > limits.nodesPerFrame - snapshot.count) {
            snapshot.limit = "node_limit"
            return
        }
        for (child in 0 until count) {
            visit(view.getChildAt(child), index, depth + 1, plan, limits, snapshot)
            if (snapshot.limit != null) break
        }
    }

    private fun geometry(view: View): ReplayGeometryFact {
        val matrix = view.matrix
        val values = if (matrix.isIdentity) null else FloatArray(9).also(matrix::getValues)
        val group = view as? ViewGroup
        val hasPadding =
            view.paddingLeft != 0 || view.paddingTop != 0 || view.paddingRight != 0 || view.paddingBottom != 0
        val padding =
            if (group?.clipToPadding == true &&
                hasPadding
            ) {
                Rect(
                    view.paddingLeft,
                    view.paddingTop,
                    view.width - view.paddingRight,
                    view.height - view.paddingBottom,
                )
            } else {
                null
            }
        return ReplayGeometryFact(
            view.left,
            view.top,
            view.width,
            view.height,
            view.scrollX,
            view.scrollY,
            (view.parent as? ViewGroup)?.clipChildren == true || view.parent == null,
            padding,
            view.clipBounds,
            values,
        )
    }

    private fun viewport(root: View): Rect? {
        val rect = Rect()
        if (!root.getGlobalVisibleRect(rect)) return null
        val window = Rect()
        root.getWindowVisibleDisplayFrame(window)
        val origin = IntArray(2)
        root.rootView.getLocationOnScreen(origin)
        window.offset(-origin[0], -origin[1])
        return rect.takeIf { it.intersect(window) }
    }
}

internal fun replayViewKind(name: String): ReplayPrimitive? =
    when (name) {
        "android.widget.FrameLayout", "android.widget.LinearLayout", "android.widget.RelativeLayout",
        "android.widget.TableLayout", "android.widget.TableRow",
        -> ReplayPrimitive.CONTAINER
        "android.widget.TextView" -> ReplayPrimitive.TEXT
        "android.widget.Button", "android.widget.ImageButton" -> ReplayPrimitive.BUTTON
        "android.widget.EditText" -> ReplayPrimitive.INPUT
        "android.widget.CheckBox", "android.widget.RadioButton",
        "android.widget.Switch", "android.widget.ToggleButton",
        -> ReplayPrimitive.TOGGLE
        "android.widget.ImageView" -> ReplayPrimitive.IMAGE
        "android.widget.ScrollView", "android.widget.HorizontalScrollView" -> ReplayPrimitive.SCROLL
        "android.view.View", "android.widget.Space" -> ReplayPrimitive.PLACEHOLDER
        else -> null
    }
