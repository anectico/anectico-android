package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executor

public class AgentRunOptions private constructor(
    builder: Builder,
) {
    public val agentId: String? = builder.agentId
    public val agentVersion: String? = builder.agentVersion
    public val conversationId: String? = builder.conversationId

    public class Builder {
        public var agentId: String? = null
        public var agentVersion: String? = null
        public var conversationId: String? = null

        public fun agentId(value: String?): Builder = apply { agentId = value }

        public fun agentVersion(value: String?): Builder = apply { agentVersion = value }

        public fun conversationId(value: String?): Builder = apply { conversationId = value }

        public fun build(): AgentRunOptions = AgentRunOptions(this)
    }

    override fun equals(other: Any?): Boolean =
        other is AgentRunOptions &&
            other.agentId == agentId &&
            other.agentVersion == agentVersion &&
            other.conversationId == conversationId

    override fun hashCode(): Int = listOf(agentId, agentVersion, conversationId).hashCode()

    override fun toString(): String =
        "AgentRunOptions(agentId=$agentId, agentVersion=$agentVersion, conversationId=$conversationId)"
}

public enum class AgentRunTerminalStatus(
    internal val wireValue: String,
) {
    COMPLETED("completed"),
    FAILED("failed"),
    TIMED_OUT("timed_out"),
    CANCELLED("cancelled"),
    MAX_STEPS("max_steps"),
    ;

    internal companion object {
        fun fromWireValue(value: String): AgentRunTerminalStatus? = entries.firstOrNull { it.wireValue == value }
    }
}

public class AgentRun internal constructor(
    private val emit: (AgentRunTerminalStatus, String) -> Boolean,
) {
    private val lock = Any()
    private var ended = false

    @JvmOverloads
    public fun end(
        status: AgentRunTerminalStatus = AgentRunTerminalStatus.COMPLETED,
        terminalReason: String = defaultReason(status),
    ): Boolean {
        val reason = terminalReason.trim().lowercase(Locale.ROOT)
        if (!REASON_CODE.matches(reason)) return false
        synchronized(lock) {
            if (ended) return true
            if (!emit(status, reason)) return false
            ended = true
            return true
        }
    }

    private companion object {
        val REASON_CODE = Regex("^[a-z][a-z0-9_]{0,63}$")

        fun defaultReason(status: AgentRunTerminalStatus): String =
            when (status) {
                AgentRunTerminalStatus.TIMED_OUT -> "timeout"
                AgentRunTerminalStatus.CANCELLED -> "user_cancelled"
                else -> status.wireValue
            }
    }
}

internal class AgentRunClient(
    private val transport: Transport,
    private val identity: IdentityManager,
    private val session: SessionManager,
    private val resource: ResourceAttributes,
    private val executor: Executor,
    private val nowNanos: () -> Long = { System.currentTimeMillis() * NANOS_PER_MILLISECOND },
    private val outcomes: OtlpDeliveryOutcomes = OtlpDeliveryOutcomes(),
    private val pending: PendingErrorStore? = null,
) {
    fun start(
        agent: String,
        options: AgentRunOptions = AgentRunOptions(),
        startTimeUnixNano: Long = nowNanos(),
    ): AgentRun {
        val distinctId = identity.getDistinctId()
        val sessionId = session.peekSessionId()
        return AgentRun { status, reason ->
            outcomes.enqueue()
            val submission =
                runCatching {
                    executor.execute {
                        try {
                            runCatching {
                                val body =
                                    OtlpAgentRunSerializer
                                        .serialize(
                                            AgentRunExport(
                                                agent = agent,
                                                options = options,
                                                status = status,
                                                terminalReason = reason,
                                                distinctId = distinctId,
                                                sessionId = sessionId,
                                                resource = resource,
                                                startNanos = startTimeUnixNano,
                                                endNanos = nowNanos(),
                                            ),
                                        ).toString()
                                val result = transport.sendOtlp(body)
                                if (result is TransportResult.Retryable && pending?.save(body) != true) {
                                    outcomes.record(TransportResult.Unknown("agent_run_not_spooled"), 1)
                                }
                            }.onFailure { outcomes.record(TransportResult.Unknown("agent_run_export_failed"), 1) }
                        } finally {
                            outcomes.completed()
                        }
                    }
                }
            if (submission.isFailure) {
                outcomes.completed()
                outcomes.reject("queue_admission_failed")
            }
            submission.isSuccess
        }
    }

    fun record(
        agent: String,
        options: AgentRunOptions,
        status: String,
        terminalReason: String,
        startTimeUnixNano: String,
    ): Boolean {
        val normalizedStatus = status.trim().lowercase(Locale.ROOT)
        val terminalStatus = AgentRunTerminalStatus.fromWireValue(normalizedStatus) ?: return false
        val startNanos = startTimeUnixNano.toLongOrNull()?.takeIf { it > 0 } ?: return false
        return start(agent, options, startNanos).end(terminalStatus, terminalReason)
    }

    private companion object {
        const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}

private data class AgentRunExport(
    val agent: String,
    val options: AgentRunOptions,
    val status: AgentRunTerminalStatus,
    val terminalReason: String,
    val distinctId: String,
    val sessionId: String,
    val resource: ResourceAttributes,
    val startNanos: Long,
    val endNanos: Long,
)

private object OtlpAgentRunSerializer {
    fun serialize(export: AgentRunExport): JSONObject {
        val attributes = JSONArray()
        attributes.put(stringAttribute("gen_ai.operation.name", "invoke_agent"))
        attributes.put(stringAttribute("gen_ai.agent.name", export.agent))
        putIfNotBlank(attributes, "gen_ai.agent.id", export.options.agentId)
        putIfNotBlank(attributes, "gen_ai.agent.version", export.options.agentVersion)
        putIfNotBlank(attributes, "gen_ai.conversation.id", export.options.conversationId)
        putIfNotBlank(attributes, "anectico.distinct_id", export.distinctId)
        putIfNotBlank(attributes, "session.id", export.sessionId)
        attributes.put(stringAttribute("anectico.agent.run.status", export.status.wireValue))
        attributes.put(stringAttribute("anectico.agent.run.terminal_reason", export.terminalReason))

        val span =
            JSONObject()
                .put("traceId", Ids.traceId())
                .put("spanId", Ids.spanId())
                .put("name", "invoke_agent ${export.agent}")
                .put("kind", SPAN_KIND_INTERNAL)
                .put("startTimeUnixNano", export.startNanos.toString())
                .put("endTimeUnixNano", export.endNanos.toString())
                .put("status", JSONObject().put("code", statusCode(export.status)))
                .put("attributes", attributes)
        val scopeSpans =
            JSONObject()
                .put(
                    "scope",
                    JSONObject().put("name", export.resource.sdkName).put("version", export.resource.sdkVersion),
                ).put("spans", JSONArray().put(span))
        val resourceSpan =
            JSONObject()
                .put("resource", JSONObject().put("attributes", resourceAttributes(export.resource)))
                .put("scopeSpans", JSONArray().put(scopeSpans))
        return JSONObject().put("resourceSpans", JSONArray().put(resourceSpan))
    }

    private fun statusCode(status: AgentRunTerminalStatus): Int =
        when (status) {
            AgentRunTerminalStatus.COMPLETED -> STATUS_CODE_OK
            AgentRunTerminalStatus.FAILED, AgentRunTerminalStatus.TIMED_OUT -> STATUS_CODE_ERROR
            AgentRunTerminalStatus.CANCELLED, AgentRunTerminalStatus.MAX_STEPS -> STATUS_CODE_UNSET
        }

    private fun resourceAttributes(resource: ResourceAttributes): JSONArray =
        JSONArray().apply {
            put(stringAttribute("service.name", resource.serviceName))
            putIfNotBlank(this, "service.version", resource.serviceVersion)
            putIfNotBlank(this, "deployment.environment", resource.environment)
            putIfNotBlank(this, "release", resource.release)
            putIfNotBlank(this, "dist", resource.dist)
            putIfNotBlank(this, "app.version", resource.appVersion)
            putIfNotBlank(this, "app.build", resource.appBuild)
            putIfNotBlank(this, "device.manufacturer", resource.deviceManufacturer)
            putIfNotBlank(this, "device.model.identifier", resource.deviceModel)
            putIfNotBlank(this, "device.model.name", resource.deviceModel)
            put(stringAttribute("telemetry.sdk.name", resource.sdkName))
            put(stringAttribute("telemetry.sdk.version", resource.sdkVersion))
            put(stringAttribute("telemetry.sdk.language", resource.sdkLanguage))
            putIfNotBlank(this, "telemetry.distro.name", resource.distroName)
            putIfNotBlank(this, "telemetry.distro.version", resource.distroVersion)
            put(stringAttribute("os.type", resource.osType))
        }

    private fun putIfNotBlank(
        attributes: JSONArray,
        key: String,
        value: String?,
    ) {
        if (!value.isNullOrBlank()) attributes.put(stringAttribute(key, value))
    }

    private fun stringAttribute(
        key: String,
        value: String,
    ): JSONObject = JSONObject().put("key", key).put("value", JSONObject().put("stringValue", value))

    private const val SPAN_KIND_INTERNAL = 1
    private const val STATUS_CODE_UNSET = 0
    private const val STATUS_CODE_OK = 1
    private const val STATUS_CODE_ERROR = 2
}
