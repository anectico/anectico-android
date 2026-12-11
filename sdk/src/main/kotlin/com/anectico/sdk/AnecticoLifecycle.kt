@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.app.Activity
import android.app.Application
import android.os.Bundle

internal class AnecticoLifecycle(
    private val analytics: AnalyticsClient,
    private val logs: LogClient,
    private val context: LifecycleContext = LifecycleContext.empty,
    private val onForeground: () -> Unit = {},
    private val onBackground: () -> Unit = {},
    initiallyForeground: Boolean = false,
) : Application.ActivityLifecycleCallbacks {
    private val lock = Any()
    private var startedActivities = 0
    private var startedBeforeRegistration = initiallyForeground
    private var configurationRestarts = 0
    internal var onReplayForeground: () -> Unit = {}
    internal var onReplayBackground: () -> Unit = {}

    internal fun isInForeground(): Boolean = synchronized(lock) { foregroundLocked() }

    private fun foregroundLocked(): Boolean = startedActivities > 0 || startedBeforeRegistration

    override fun onActivityStarted(activity: Activity) {
        activityStarted()
    }

    override fun onActivityStopped(activity: Activity) {
        activityStopped(changingConfigurations = activity.isChangingConfigurations)
    }

    internal fun activityStarted() {
        runCatching {
            val enteredForeground =
                synchronized(lock) {
                    if (configurationRestarts > 0) {
                        configurationRestarts -= 1
                        false
                    } else {
                        startedBeforeRegistration = false
                        startedActivities += 1
                        startedActivities == 1
                    }
                }
            if (enteredForeground) {
                onForeground()
                onReplayForeground()
                analytics.capture(
                    EVENT_APP_OPENED,
                    ownedProperties = context.appOpenedProperties(),
                )
            }
        }.onFailure { AnecticoLog.e("lifecycle capture failed", it) }
    }

    internal fun activityStopped(changingConfigurations: Boolean = false) {
        runCatching {
            val enteredBackground =
                synchronized(lock) {
                    when {
                        changingConfigurations && foregroundLocked() -> {
                            configurationRestarts += 1
                            false
                        }
                        startedActivities > 0 -> {
                            startedActivities -= 1
                            startedActivities == 0
                        }
                        startedBeforeRegistration -> {
                            startedBeforeRegistration = false
                            true
                        }
                        else -> false
                    }
                }
            if (enteredBackground) {
                onBackground()
                onReplayBackground()
                analytics.capture(EVENT_APP_BACKGROUNDED)
                analytics.flushAsync()
                logs.flushAsync()
            }
        }.onFailure { AnecticoLog.e("lifecycle capture failed", it) }
    }

    override fun onActivityCreated(
        activity: Activity,
        savedInstanceState: Bundle?,
    ) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(
        activity: Activity,
        outState: Bundle,
    ) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit

    companion object {
        const val EVENT_APP_OPENED = "\$app_opened"
        const val EVENT_APP_BACKGROUNDED = "\$app_backgrounded"
    }
}

internal data class LifecycleContext(
    val release: String,
    val appVersion: String,
    val appBuild: String,
    val platform: String,
    val osName: String,
    val osVersion: String,
    val deviceFamily: String,
) {
    fun appOpenedProperties(): Map<String, String> =
        mapOf(
            "\$anectico_lifecycle" to "app_opened_v1",
            "\$release" to release,
            "\$app_version" to appVersion,
            "\$app_build" to appBuild,
            "\$platform" to platform,
            "\$os_name" to osName,
            "\$os_version" to osVersion,
            "\$device_family" to deviceFamily,
        )

    companion object {
        val empty =
            LifecycleContext(
                release = "",
                appVersion = "",
                appBuild = "",
                platform = "android",
                osName = "Android",
                osVersion = "",
                deviceFamily = "",
            )
    }
}
