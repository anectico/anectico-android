@file:JvmName("AnecticoDsl")

package com.anectico.sdk

public fun AnecticoOptions(
    apiKey: String,
    block: AnecticoOptions.Builder.() -> Unit = {},
): AnecticoOptions = AnecticoOptions.Builder(apiKey).apply(block).build()

public fun AnecticoUser(block: AnecticoUser.Builder.() -> Unit): AnecticoUser =
    AnecticoUser.Builder().apply(block).build()

public fun ErrorCaptureOptions(block: ErrorCaptureOptions.Builder.() -> Unit): ErrorCaptureOptions =
    ErrorCaptureOptions.Builder().apply(block).build()

public fun AgentRunOptions(block: AgentRunOptions.Builder.() -> Unit = {}): AgentRunOptions =
    AgentRunOptions.Builder().apply(block).build()

@ExperimentalReplayApi
public fun NativeReplayOptions(block: NativeReplayOptions.Builder.() -> Unit = {}): NativeReplayOptions =
    NativeReplayOptions.Builder().apply(block).build()
