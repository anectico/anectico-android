@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

internal fun NativeReplayController.resetReplay() = runtime.resetReplay()

internal fun NativeReplayController.configure(options: NativeReplayOptions) = runtime.configure(options)

internal fun NativeReplayController.enteredBackground() = runtime.enteredBackground()

internal fun NativeReplayController.enteredForeground() = runtime.enteredForeground()

internal fun NativeReplayController.identityWillChange(
    currentID: String,
    nextID: String,
) = runtime.identityWillChange(currentID, nextID)

internal fun NativeReplayController.installPolicy(bytes: ByteArray): Boolean = runtime.installPolicy(bytes)

internal fun NativeReplayController.flushReplayNow(): ReplayUploadOutcome = runtime.flushReplayNow()

internal fun NativeReplayController.setForeground(foreground: Boolean) {
    if (foreground) runtime.enteredForeground() else runtime.enteredBackground()
}

internal fun NativeReplayController.rotateReplaySource() = runtime.rotateReplaySource()
