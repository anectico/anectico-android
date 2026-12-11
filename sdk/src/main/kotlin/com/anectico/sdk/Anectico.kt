@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

@Suppress("TooManyFunctions")
public object Anectico {
    @Volatile
    private var state: State? = null
    private var retiringState: State? = null
    private val retirementObservers = mutableListOf<(FlushResult) -> Unit>()
    private var finalShutdownResult: FlushResult? = null

    @Volatile
    private var strictUninitialized: Boolean = false

    private val uninitializedReported = AtomicBoolean(false)

    @Volatile
    private var deliveryErrorHandler: ((DeliveryError) -> Unit)? = null

    @Volatile
    private var eventOutcomeHandler: ((EventOutcome) -> Unit)? = null

    @JvmStatic
    @Synchronized
    @Throws(AnecticoConfigurationException::class)
    public fun configure(
        context: Context,
        options: AnecticoOptions,
    ) {
        if (retiringState != null) {
            val failure = IllegalStateException("wait for shutdown completion before configuring")
            throw AnecticoConfigurationException("Anectico.configure() cannot replace a retiring SDK", failure)
        }
        if (state != null) {
            AnecticoLog.w("Anectico.configure() called more than once; ignoring the later call")
            return
        }
        validateOptions(options)
        AnecticoLog.level = options.logLevel
        strictUninitialized = options.logLevel == AnecticoLogLevel.DEBUG || hostAppIsDebuggable(context)
        val wiring =
            try {
                build(context, options)
            } catch (failure: Throwable) {
                AnecticoLog.e("Anectico.configure() failed; the SDK is NOT configured", failure)
                throw AnecticoConfigurationException(
                    "Anectico.configure() failed; the SDK is NOT configured and will send no telemetry",
                    failure,
                )
            }
        state = wiring.state
        finalShutdownResult = null
        uninitializedReported.set(false)
        AnecticoLog.d(
            "configured (service=${wiring.serviceName}, env=${wiring.environment})",
        )
    }

    private fun validateOptions(options: AnecticoOptions) {
        try {
            options.validate()
        } catch (invalid: IllegalArgumentException) {
            throw AnecticoConfigurationException(
                "Anectico.configure() rejected the options: ${invalid.message}",
                invalid,
            )
        }
    }

    private fun build(
        context: Context,
        options: AnecticoOptions,
    ): Wiring {
        val appContext = context.applicationContext
        val runtime = readAndroidRuntime(appContext)
        val config =
            ResolvedConfig.resolve(
                options,
                appContext.packageName,
                runtime.versionName,
                runtime.context,
            )
        return Wiring(wire(appContext, config), config.resource.serviceName, config.resource.environment)
    }

    private fun hostAppIsDebuggable(context: Context): Boolean =
        runCatching {
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        }.getOrDefault(false)

    private fun wire(
        appContext: Context,
        config: ResolvedConfig,
    ): State {
        val store = SharedPreferencesStore(appContext)
        val identity = IdentityManager(store)
        val session = SessionManager(store)
        val breadcrumbs = BreadcrumbBuffer(config.breadcrumbCapacity)
        val executor =
            ScheduledThreadPoolExecutor(1, daemonFactory("anectico-io")).apply { removeOnCancelPolicy = true }
        if (config.captureApiKey == null) {
            AnecticoLog.w("captureApiKey is missing; product analytics collection is unavailable")
        }
        val transport =
            ObservedOtlpTransport(
                GatedTransport(HttpTransport(config.endpoint, config.apiKey, captureApiKey = config.captureApiKey)),
                OtlpDeliveryOutcomes(),
                OtlpDeliveryOutcomes(),
            )
        val analytics =
            wireAnalytics(
                appContext,
                config,
                transport,
                identity,
                session,
                executor,
                eventOutcomeHandler,
            )
        analytics.onDeliveryError = deliveryErrorHandler
        val otlpPaths = OtlpSpoolPaths(appContext.filesDir, config.endpoint, config.apiKey)
        otlpPaths.retireIncompatible(transport.logs, transport.traces)
        val logs = wireLogs(config, transport, identity, session, executor, otlpPaths.logsFile)
        val pending = PendingErrorStore(otlpPaths.errorsDirectory, outcomes = transport.traces)
        val reporter =
            ErrorReporter(
                config,
                identity,
                session,
                breadcrumbs,
                transport,
                executor,
                pending,
                outcomes = transport.traces,
            )
        val agentRuns =
            AgentRunClient(
                transport,
                identity,
                session,
                config.resource,
                executor,
                outcomes = transport.traces,
                pending = pending,
            )

        val crashHandler =
            if (config.enableCrashReporting) CrashHandler.install(reporter, pending) else null
        val lifecycleRuntime = wireLifecycle(appContext, config, analytics, logs, executor)

        executor.execute {
            runCatching { pending.drain(transport) }.onFailure { AnecticoLog.e("pending-crash drain failed", it) }
            runCatching { logs.flush() }.onFailure { AnecticoLog.e("persisted-log drain failed", it) }
        }

        return State(
            identity,
            session,
            breadcrumbs,
            analytics,
            logs,
            reporter,
            agentRuns,
            executor,
            lifecycleRuntime.periodicFlush,
            lifecycleRuntime.application,
            lifecycleRuntime.lifecycle,
            crashHandler,
            transport,
            pending,
            AndroidSDKRuntime(appContext, config),
        ).also(::wireApplicationCapabilities)
    }

    private fun wireApplicationCapabilities(current: State) {
        val config = current.config
        if (config.nativeReplay == null) retireReplayFiles(current.appContext)
        current.replay =
            config.nativeReplay?.let { replayOptions ->
                newReplayController(current, replayOptions).also {
                    if (current.application != null && !current.lifecycle.isInForeground()) it.enteredBackground()
                }
            }
        current.lifecycle.onReplayForeground = { current.replay?.enteredForeground() }
        current.lifecycle.onReplayBackground = { current.replay?.enteredBackground() }
        current.capabilities =
            config.delivery?.let {
                ApplicationCapabilities(
                    it,
                    current.analytics,
                    current.session,
                    config.resource.environment,
                    exposureEnabled = current.captureProjectId == it.projectId,
                )
            }
        current.analytics.onApplicationBoundary = { current.capabilities?.invalidate() }
    }

    private fun newReplayController(
        current: State,
        options: NativeReplayOptions,
    ): NativeReplayController =
        NativeReplayController(
            options,
            File(current.appContext.noBackupFilesDir, "anectico/replay"),
            current.config.endpoint,
            current.config.captureApiKey,
            current.session::peekSessionId,
        ).also { controller ->
            controller.runtime.deliveryErrors = { error -> current.analytics.onDeliveryError?.invoke(error) }
        }

    private fun retireReplayFiles(context: Context) {
        val purged =
            runCatching {
                val directory = File(context.noBackupFilesDir, "anectico/replay")
                !directory.exists() || NativeReplaySpool(directory).healthy
            }.getOrDefault(false)
        if (!purged) AnecticoLog.w("native replay local cleanup failed; replay remains disabled")
    }

    @get:JvmStatic
    public val flags: FlagsClient? get() = state?.capabilities?.flags

    @get:JvmStatic
    public val surveys: SurveysClient? get() = state?.capabilities?.surveys

    @ExperimentalReplayApi
    @get:JvmStatic
    public val replay: NativeReplayController? get() = state?.replay

    @ExperimentalReplayApi
    @JvmStatic
    @Synchronized
    public fun configureReplay(options: NativeReplayOptions?) {
        val current =
            state ?: run {
                reportUninitialized("configureReplay")
                return
            }
        val bound =
            options?.let {
                val replayApiKey = requireNotNull(current.config.replayApiKey) { "configureReplay needs replayApiKey" }
                val projectId = requireNotNull(current.config.projectId) { "configureReplay needs projectId" }
                require(current.config.captureApiKey != null) { "configureReplay needs captureApiKey" }
                require(replayApiKey != current.config.delivery?.deliveryApiKey) { "replay requires a separate key" }
                it.bound(current.config.endpoint, projectId, replayApiKey).also { bound ->
                    bound.validate(current.config.captureApiKey)
                }
            }
        current.replay?.close()
        current.replay =
            bound?.let {
                newReplayController(current, it).also { controller ->
                    if (current.application != null && !current.lifecycle.isInForeground()) {
                        controller.enteredBackground()
                    }
                }
            }
        if (options == null) retireReplayFiles(current.appContext)
    }

    @Synchronized
    internal fun configureDelivery(
        projectId: String?,
        deliveryApiKey: String?,
        screenPaths: Map<String, String>,
    ) {
        val current = checkNotNull(state) { "Anectico is not configured" }
        val delivery =
            deliveryApiKey?.let {
                ApplicationProtocol.project(requireNotNull(projectId) { "deliveryApiKey requires projectId" })
                ApplicationProtocol.screenPaths(screenPaths)
                require(ApiKey.isValid(it) && it != current.config.apiKey && it != current.config.captureApiKey) {
                    "deliveryApiKey must be a valid, separately issued client delivery key"
                }
                DeliveryConfiguration(current.config.endpoint, projectId, it, screenPaths)
            }
        synchronized(current.analytics.applicationLock) {
            current.capabilities?.close()
            current.capabilities =
                delivery?.let {
                    if (current.captureProjectId == null) current.captureProjectId = it.projectId
                    ApplicationCapabilities(
                        it,
                        current.analytics,
                        current.session,
                        current.config.resource.environment,
                        exposureEnabled = current.captureProjectId == it.projectId,
                    )
                }
        }
    }

    @JvmStatic
    @JvmOverloads
    public fun identify(
        distinctId: String,
        properties: Map<String, Any?>? = null,
        options: CaptureOptions = CaptureOptions(),
    ): String {
        val id = options.messageId ?: Ids.uuid()
        return withStateReturning("identify", id) {
            it.replay?.identityWillChange(it.identity.getDistinctId(), distinctId)
            it.analytics.identify(distinctId, properties, id)
        }
    }

    @JvmStatic
    @JvmOverloads
    public fun group(
        groupType: String,
        groupKey: String,
        properties: Map<String, Any?>? = null,
        options: CaptureOptions = CaptureOptions(),
    ): String {
        val id = options.messageId ?: Ids.uuid()
        return withStateReturning("group", id) { it.analytics.group(groupType, groupKey, properties, id) }
    }

    @JvmStatic
    @JvmOverloads
    public fun capture(
        event: String,
        properties: Map<String, Any?>? = null,
        options: CaptureOptions = CaptureOptions(),
    ): String {
        val id = options.messageId ?: Ids.uuid()
        return withStateReturning("capture", id) { it.analytics.capture(event, properties, messageId = id) }
    }

    @JvmStatic
    @JvmOverloads
    public fun captureLog(
        body: String,
        severity: String = CaptureLevel.INFO,
        attributes: Map<String, Any?>? = null,
    ): String? = withStateReturning("captureLog", null) { it.logs.capture(body, severity, attributes).ifEmpty { null } }

    @JvmStatic
    @JvmOverloads
    public fun screen(
        name: String,
        properties: Map<String, Any?>? = null,
        options: CaptureOptions = CaptureOptions(),
    ): String {
        val id = options.messageId ?: Ids.uuid()
        return withStateReturning("screen", id) {
            val props = LinkedHashMap<String, Any?>()
            if (properties != null) props.putAll(properties)
            props["\$screen_name"] = name
            it.analytics.capture("\$screen", props, messageId = id)
        }
    }

    @JvmStatic
    public fun reset(): Unit =
        withState("reset") {
            it.replay?.resetReplay()
            resetLogoutState(it.analytics, it.reporter, it.breadcrumbs)
        }

    @JvmStatic
    @JvmOverloads
    public fun startAgentRun(
        agent: String,
        options: AgentRunOptions = AgentRunOptions(),
    ): AgentRun = withStateReturning("startAgentRun", AgentRun { _, _ -> false }) { it.agentRuns.start(agent, options) }

    internal fun recordAgentRun(
        agent: String,
        options: AgentRunOptions,
        status: String,
        terminalReason: String,
        startTimeUnixNano: String,
    ): Boolean =
        withStateReturning("recordAgentRun", false) {
            it.agentRuns.record(agent, options, status, terminalReason, startTimeUnixNano)
        }

    @JvmStatic
    @JvmOverloads
    public fun captureError(
        throwable: Throwable,
        options: ErrorCaptureOptions? = null,
    ): ErrorCaptureResult =
        withStateReturning("captureError", ErrorCaptureResult.unavailable()) {
            it.reporter.captureError(throwable, options)
        }

    internal fun captureRawError(
        type: String,
        message: String,
        framesJson: String,
        fatal: Boolean,
        mechanism: String? = null,
        tags: Map<String, String>? = null,
        options: ErrorCaptureOptions? = null,
    ): ErrorCaptureResult =
        withStateReturning("captureRawError", ErrorCaptureResult.unavailable()) {
            it.reporter.captureRawError(type, message, framesJson, fatal, mechanism, tags, options)
        }

    internal fun captureFatalReactNativeErrorSynchronously(
        type: String,
        message: String,
        framesJson: String,
        tags: Map<String, String>? = null,
    ): ErrorCaptureResult =
        withStateReturning("captureFatalReactNativeErrorSynchronously", ErrorCaptureResult.unavailable()) {
            it.reporter.captureFatalReactNativeErrorSynchronously(type, message, framesJson, tags)
        }

    @JvmStatic
    @JvmOverloads
    public fun captureMessage(
        message: String,
        level: String = CaptureLevel.INFO,
        options: ErrorCaptureOptions? = null,
    ): ErrorCaptureResult =
        withStateReturning("captureMessage", ErrorCaptureResult.unavailable()) {
            it.reporter.captureMessage(message, level, options)
        }

    @JvmStatic
    @JvmOverloads
    public fun addBreadcrumb(
        category: String,
        message: String,
        level: String = CaptureLevel.INFO,
        data: Map<String, Any?>? = null,
    ): Unit = withState("addBreadcrumb") { it.breadcrumbs.add(category, message, level, data) }

    @JvmStatic
    public fun setUser(user: AnecticoUser): Unit = withState("setUser") { it.reporter.setUser(user) }

    @JvmStatic
    public fun clearUser(): Unit = withState("clearUser") { it.reporter.clearUser() }

    @JvmStatic
    public fun onEventOutcome(listener: EventOutcomeListener?) {
        onEventOutcome(listener?.let { l -> { outcome: EventOutcome -> l.onEventOutcome(outcome) } })
    }

    internal fun onEventOutcome(handler: ((EventOutcome) -> Unit)?) {
        eventOutcomeHandler = handler
        state?.analytics?.onEventOutcome = handler
    }

    @JvmStatic
    public fun onDeliveryError(listener: DeliveryErrorListener?) {
        onDeliveryError(listener?.let { l -> { error: DeliveryError -> l.onDeliveryError(error) } })
    }

    internal fun onDeliveryError(handler: ((DeliveryError) -> Unit)?) {
        deliveryErrorHandler = handler
        state?.analytics?.onDeliveryError = handler
    }

    @JvmStatic
    public fun stats(): AnalyticsStats? = state?.analytics?.stats()

    @JvmStatic
    public fun optOut(): Boolean {
        val result =
            synchronized(this) {
                val current = state ?: return false
                current.analytics.beginDisable()
            }
        result.notify()
        return result.persisted
    }

    @JvmStatic
    public fun optIn(): Boolean {
        val current = synchronized(this) { state }
        return current?.analytics?.enable() ?: false
    }

    public suspend fun flush(): FlushResult = suspendCoroutine { continuation -> flush { continuation.resume(it) } }

    public suspend fun shutdown(): FlushResult =
        suspendCoroutine { continuation -> shutdown { continuation.resume(it) } }

    internal fun flush(completion: ((FlushResult) -> Unit)?) {
        val current = state
        if (current == null) {
            reportUninitialized("flush")
            runCatching { completion?.invoke(FlushResult.unavailable()) }
            return
        }
        flushAllAsync(current, completion)
    }

    internal fun shutdown(completion: ((FlushResult) -> Unit)?) {
        var completed: FlushResult? = null
        val previous =
            synchronized(this) {
                if (retiringState != null) {
                    completion?.let(retirementObservers::add)
                    return
                }
                val previous = state
                previous?.analytics?.closeAdmission()
                state = null
                if (previous != null) {
                    retiringState = previous
                    completion?.let(retirementObservers::add)
                } else {
                    completed = finalShutdownResult
                }
                previous
            }
        ReactNativeFatalErrorMarker.reset()
        if (previous == null) {
            runCatching { completion?.invoke(completed ?: FlushResult.unavailable()) }
            return
        }
        previous.replay?.close()
        previous.capabilities?.close()
        previous.periodicFlush.shutdown()
        previous.application?.unregisterActivityLifecycleCallbacks(previous.lifecycle)
        previous.crashHandler?.uninstall()
        flushAllAsync(previous) { accepted ->
            previous.analytics.closeAdmission(finalizeOutcomes = true)
            previous.executor.execute {
                runCatching { previous.executor.shutdown() }
                val observers =
                    synchronized(this) {
                        if (retiringState === previous) {
                            retiringState = null
                            finalShutdownResult = accepted
                            retirementObservers.toList().also { retirementObservers.clear() }
                        } else {
                            emptyList()
                        }
                    }
                observers.forEach { observer -> runCatching { observer(accepted) } }
            }
        }
    }

    @get:JvmStatic
    public val distinctId: String? get() = state?.identity?.getDistinctId()

    @get:JvmStatic
    public val sessionId: String? get() = state?.session?.peekSessionId()

    @JvmStatic
    public fun propagationHeaders(): Map<String, String> = AnecticoPropagation.headers(distinctId)

    private inline fun withState(
        name: String,
        block: (State) -> Unit,
    ) {
        val s = state
        if (s == null) {
            reportUninitialized(name)
            return
        }
        runCatching { block(s) }.onFailure { AnecticoLog.e("Anectico.$name() failed", it) }
    }

    private inline fun <T> withStateReturning(
        name: String,
        fallback: T,
        block: (State) -> T,
    ): T {
        val s = state
        if (s == null) {
            reportUninitialized(name)
            return fallback
        }
        return runCatching { block(s) }.getOrElse {
            AnecticoLog.e("Anectico.$name() failed", it)
            fallback
        }
    }

    private fun reportUninitialized(name: String) {
        val detail =
            "Anectico.$name() was called but the SDK is NOT configured " +
                "(configure() was never called, or it threw); nothing was recorded and nothing will be sent"
        if (strictUninitialized) throw AnecticoNotConfiguredException(detail)
        if (uninitializedReported.compareAndSet(false, true)) {
            AnecticoLog.e("$detail. Further calls before configure() are logged at WARN.")
        } else {
            AnecticoLog.w("Anectico.$name() called before a successful configure(); no-op")
        }
    }

    private fun flushAllAsync(
        current: State,
        completion: ((FlushResult) -> Unit)? = null,
    ) {
        runCatching {
            current.executor.execute {
                val productAttempt = runCatching { current.analytics.flush() }
                val logAttempt = runCatching { current.logs.flush() }
                val traceAttempt = runCatching { current.pending.drain(current.transport) }
                val stats = current.analytics.stats()
                val product =
                    SignalFlushResult(
                        accepted = stats.delivered - current.lastDelivered,
                        rejected = stats.dropped - current.lastDropped,
                        pending = stats.queued,
                        unavailableReason =
                            if (productAttempt.isFailure) {
                                "flush_failed"
                            } else if (productAttempt.getOrNull() == false &&
                                stats.queued == 0L &&
                                stats.dropped == current.lastDropped
                            ) {
                                "collection_unavailable"
                            } else {
                                null
                            },
                    )
                current.lastDelivered = stats.delivered
                current.lastDropped = stats.dropped
                val logs = current.transport.logs.checkpoint(current.logs.size())
                val traces = current.transport.traces.checkpoint(current.pending.size())
                val result =
                    FlushResult(
                        product,
                        if (logAttempt.isFailure) logs.unavailable("flush_failed") else logs,
                        if (traceAttempt.isFailure) traces.unavailable("flush_failed") else traces,
                    )
                runCatching { completion?.invoke(result) }
            }
        }.onFailure { runCatching { completion?.invoke(FlushResult.unavailable()) } }
    }

    internal fun resetForTest() {
        synchronized(this) {
            val previous = state
            previous?.replay?.close()
            previous?.periodicFlush?.shutdown()
            previous?.application?.unregisterActivityLifecycleCallbacks(previous.lifecycle)
            previous?.crashHandler?.uninstall()
            previous?.executor?.shutdownNow()
            ReactNativeFatalErrorMarker.reset()
            state = null
            finalShutdownResult = null
            strictUninitialized = false
            uninitializedReported.set(false)
            deliveryErrorHandler = null
            eventOutcomeHandler = null
            AnecticoLog.level = AnecticoLogLevel.WARN
        }
    }

    private class Wiring(
        val state: State,
        val serviceName: String,
        val environment: String,
    )

    private class State(
        val identity: IdentityManager,
        val session: SessionManager,
        val breadcrumbs: BreadcrumbBuffer,
        val analytics: AnalyticsClient,
        val logs: LogClient,
        val reporter: ErrorReporter,
        val agentRuns: AgentRunClient,
        val executor: ExecutorService,
        val periodicFlush: PeriodicFlushController,
        val application: Application?,
        val lifecycle: AnecticoLifecycle,
        val crashHandler: CrashHandler?,
        val transport: ObservedOtlpTransport,
        val pending: PendingErrorStore,
        val runtime: AndroidSDKRuntime,
    ) {
        val config: ResolvedConfig get() = runtime.config
        val appContext: Context get() = runtime.context
        var captureProjectId: String? = config.delivery?.projectId

        @Volatile var capabilities: ApplicationCapabilities? = null

        @Volatile var replay: NativeReplayController? = null
        var lastDelivered = 0L
        var lastDropped = 0L
    }
}

private data class AndroidSDKRuntime(
    val context: Context,
    val config: ResolvedConfig,
)

private data class AndroidLifecycleRuntime(
    val periodicFlush: PeriodicFlushController,
    val application: Application?,
    val lifecycle: AnecticoLifecycle,
)

private fun wireLifecycle(
    appContext: Context,
    config: ResolvedConfig,
    analytics: AnalyticsClient,
    logs: LogClient,
    executor: ScheduledExecutorService,
): AndroidLifecycleRuntime {
    val recurringScheduler =
        if (config.flushIntervalMs > 0) ExecutorRecurringTaskScheduler(executor) else null
    val application = appContext as? Application
    val alreadyVisible = application != null && processIsVisible()
    val periodicFlush =
        PeriodicFlushController(
            intervalMs = config.flushIntervalMs,
            scheduler = recurringScheduler,
            initiallyForeground = application == null || alreadyVisible,
        ) {
            analytics.flush()
            logs.flush()
        }
    analytics.onQueueChanged = periodicFlush::analyticsQueueChanged
    logs.onQueueChanged = periodicFlush::logsQueueChanged
    val lifecycle =
        AnecticoLifecycle(
            analytics,
            logs,
            config.resource.lifecycleContext(),
            onForeground = periodicFlush::enteredForeground,
            onBackground = periodicFlush::enteredBackground,
            initiallyForeground = alreadyVisible,
        )
    application?.registerActivityLifecycleCallbacks(lifecycle)
    periodicFlush.start()
    return AndroidLifecycleRuntime(periodicFlush, application, lifecycle)
}

private fun processIsVisible(): Boolean =
    runCatching {
        val info = ActivityManager.RunningAppProcessInfo()
        info.importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE
        ActivityManager.getMyMemoryState(info)
        info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }.getOrDefault(false)

internal fun resetLogoutState(
    analytics: AnalyticsClient,
    reporter: ErrorReporter,
    breadcrumbs: BreadcrumbBuffer,
) {
    analytics.reset()
    reporter.clearUser()
    breadcrumbs.clear()
}

private data class AndroidAppRuntime(
    val versionName: String?,
    val context: AndroidRuntimeContext,
)

private fun readAndroidRuntime(context: Context): AndroidAppRuntime {
    val packageInfo =
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()
    val appBuild =
        packageInfo
            ?.let {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    it.longVersionCode.toString()
                } else {
                    @Suppress("DEPRECATION")
                    it.versionCode.toString()
                }
            }.orEmpty()
    return AndroidAppRuntime(
        versionName = packageInfo?.versionName,
        context =
            AndroidRuntimeContext(
                appBuild = appBuild,
                deviceManufacturer = Build.MANUFACTURER.orEmpty(),
                deviceModel = Build.MODEL.orEmpty(),
                osVersion = Build.VERSION.RELEASE.orEmpty(),
            ),
    )
}

private fun daemonFactory(name: String): ThreadFactory =
    ThreadFactory { runnable ->
        Thread(runnable, name).apply { isDaemon = true }
    }

private fun wireAnalytics(
    appContext: Context,
    config: ResolvedConfig,
    transport: Transport,
    identity: IdentityManager,
    session: SessionManager,
    executor: ExecutorService,
    onEventOutcome: ((EventOutcome) -> Unit)?,
): AnalyticsClient =
    AnalyticsClient(
        transport = transport,
        identity = identity,
        session = session,
        executor = executor,
        flushAt = config.flushAt,
        maxQueueSize = config.maxQueueSize,
        eventStore =
            AnalyticsEventStore(
                File(appContext.filesDir, "anectico/analytics/events.json"),
                config.endpoint,
                config.captureApiKey,
            ),
        releaseTags =
            ReleaseTags(
                release = config.resource.release,
                appVersion = config.resource.appVersion,
                environment = config.resource.environment,
            ),
        credentialAvailable = config.captureApiKey != null,
        onEventOutcome = onEventOutcome,
    )

private fun wireLogs(
    config: ResolvedConfig,
    transport: ObservedOtlpTransport,
    identity: IdentityManager,
    session: SessionManager,
    executor: ExecutorService,
    logsFile: File,
): LogClient =
    LogClient(
        transport,
        identity,
        session,
        config.resource,
        executor,
        config.flushAt,
        config.maxQueueSize,
        store = LogRecordStore(logsFile),
        outcomes = transport.logs,
    )
