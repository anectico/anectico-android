@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.os.Build
import android.os.Trace

internal inline fun <T> replayTrace(
    name: String,
    action: () -> T,
): T {
    val enabled = Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()
    if (enabled) Trace.beginSection(name)
    return try {
        action()
    } finally {
        if (enabled) Trace.endSection()
    }
}
