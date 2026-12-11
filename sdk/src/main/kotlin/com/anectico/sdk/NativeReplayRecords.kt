@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

internal enum class ReplayPrimitive(
    val wire: String,
) {
    CONTAINER("container"),
    TEXT("text"),
    BUTTON("button"),
    INPUT("input"),
    TOGGLE("toggle"),
    IMAGE("image"),
    SCROLL("scroll"),
    PLACEHOLDER("placeholder"),
}

internal enum class ReplayPrivacy(
    val wire: String,
) {
    STRUCTURAL("structural"),
    MASKED("masked"),
    BLOCKED("blocked"),
    UNSUPPORTED("unsupported"),
    ;

    val omitted: Boolean get() = this == BLOCKED || this == UNSUPPORTED
}

internal enum class ReplayGapReason(
    val wire: String,
) {
    UNSUPPORTED_UI("unsupported_ui"),
    PAUSED("paused"),
    DROPPED_FRAMES("dropped_frames"),
    NODE_LIMIT("node_limit"),
    DEPTH_LIMIT("depth_limit"),
    RATE_LIMIT("rate_limit"),
    BYTE_LIMIT("byte_limit"),
    SPOOL_LIMIT("spool_limit"),
}

internal enum class ReplayActionKind(
    val wire: String,
) {
    TAP("tap"),
    INPUT("input_change"),
    SCROLL("scroll"),
}

internal data class ReplayRect(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val layout: List<String> = ReplayEncodingLayout.rect,
)

internal data class ReplayViewport(
    val width: Int,
    val height: Int,
    val orientation: String = if (width <= height) "portrait" else "landscape",
    val layout: List<String> = ReplayEncodingLayout.viewport,
)

internal data class ReplayNodeRecord(
    val id: String,
    val parent: String?,
    val primitive: ReplayPrimitive,
    val privacy: ReplayPrivacy,
    val rect: ReplayRect,
    val key: String? = null,
    val layout: List<String> = ReplayEncodingLayout.node,
) {
    fun encodedBytes(): Int =
        (
            "{\"id\":\"\",\"parent_id\":null,\"primitive\":\"\",\"rect\":{\"x\":0,\"y\":0," +
                "\"width\":0,\"height\":0},\"privacy\":\"\"}"
        ).length +
            id.length + (parent?.let { it.length - 2 } ?: 0) + primitive.wire.length + privacy.wire.length +
            rect.x.toString().length + rect.y.toString().length + rect.width.toString().length +
            rect.height.toString().length - 4
}

internal data class ReplayLabelRecord(
    val key: String,
    val text: String,
    val layout: List<String> = ReplayEncodingLayout.label,
)

internal sealed class ReplayEventRecord {
    abstract val time: Long
    abstract val ordinal: Int
    abstract val layout: List<String>
    abstract val kind: String

    abstract fun atOrdinal(value: Int): ReplayEventRecord

    data class Screen(
        override val time: Long,
        val screen: String,
        val viewport: ReplayViewport,
        override val ordinal: Int = 0,
        override val layout: List<String> = ReplayEncodingLayout.screen,
    ) : ReplayEventRecord() {
        override val kind: String get() = "screen"

        override fun atOrdinal(value: Int) = copy(ordinal = value)
    }

    data class Viewport(
        override val time: Long,
        val viewport: ReplayViewport,
        override val ordinal: Int = 0,
        override val layout: List<String> = ReplayEncodingLayout.viewportEvent,
    ) : ReplayEventRecord() {
        override val kind: String get() = "viewport"

        override fun atOrdinal(value: Int) = copy(ordinal = value)
    }

    data class Frame(
        override val time: Long,
        val id: String,
        val nodes: List<ReplayNodeRecord>,
        override val ordinal: Int = 0,
        override val layout: List<String> = ReplayEncodingLayout.frame,
    ) : ReplayEventRecord() {
        override val kind: String get() = "frame"

        override fun atOrdinal(value: Int) = copy(ordinal = value)
    }

    data class Action(
        override val time: Long,
        val action: ReplayActionKind,
        val frame: String,
        val node: String,
        val label: ReplayLabelRecord? = null,
        val x: Int = 0,
        val y: Int = 0,
        override val ordinal: Int = 0,
        override val layout: List<String> = ReplayEncodingLayout.action(action, label != null),
    ) : ReplayEventRecord() {
        override val kind: String get() = action.wire

        override fun atOrdinal(value: Int) = copy(ordinal = value)
    }

    data class Gap(
        override val time: Long,
        val reason: ReplayGapReason,
        val from: Long,
        val events: Int = 0,
        val frames: Int = 0,
        val known: Boolean = false,
        val saturated: Boolean = false,
        override val ordinal: Int = 0,
        override val layout: List<String> = ReplayEncodingLayout.gap,
    ) : ReplayEventRecord() {
        override val kind: String get() = "gap"

        override fun atOrdinal(value: Int) = copy(ordinal = value)
    }
}
