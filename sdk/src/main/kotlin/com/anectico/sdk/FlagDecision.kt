package com.anectico.sdk

import org.json.JSONObject
import java.time.Instant

public sealed class FlagValue {
    public abstract val value: Any

    public class BooleanValue internal constructor(
        override val value: Boolean,
    ) : FlagValue()

    public class StringValue internal constructor(
        override val value: String,
    ) : FlagValue()

    override fun equals(other: Any?): Boolean =
        other is FlagValue && other.javaClass == javaClass && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value.toString()

    internal companion object {
        fun of(value: Boolean): FlagValue = BooleanValue(value)

        fun of(value: String): FlagValue = StringValue(value)
    }
}

public class FlagDecisionState(
    public val value: String,
) {
    override fun equals(other: Any?): Boolean = other is FlagDecisionState && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    public companion object {
        @JvmField
        public val EVALUATED: FlagDecisionState = FlagDecisionState("evaluated")

        @JvmField
        public val EVALUATION_ERROR: FlagDecisionState = FlagDecisionState("evaluation_error")

        @JvmField
        public val UNAVAILABLE_FLAG: FlagDecisionState = FlagDecisionState("unavailable_flag")
    }
}

internal data class FlagInputContext(
    val basis: String,
    val requiredInputsPresent: Boolean?,
    val inputBinding: String? = null,
)

public class FlagCoverage internal constructor(
    public val complete: Boolean,
    public val requestedKeyCount: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is FlagCoverage && other.complete == complete && other.requestedKeyCount == requestedKeyCount

    override fun hashCode(): Int = 31 * complete.hashCode() + requestedKeyCount

    override fun toString(): String = "FlagCoverage(complete=$complete, requestedKeyCount=$requestedKeyCount)"
}

public class FlagDecision internal constructor(
    public val key: String,
    public val state: FlagDecisionState,
    public val value: FlagValue?,
    public val payload: Any?,
    public val payloadPresent: Boolean,
    public val isFallback: Boolean,
    public val decisionContextId: String,
    public val coverage: FlagCoverage,
    internal val definitionVersion: String?,
    internal val inputContext: FlagInputContext,
) {
    internal fun bound(
        decisionContextId: String,
        coverage: FlagCoverage,
    ): FlagDecision =
        FlagDecision(
            key,
            state,
            value,
            payload,
            payloadPresent,
            isFallback,
            decisionContextId,
            coverage,
            definitionVersion,
            inputContext,
        )

    private fun fields(): List<Any?> =
        listOf(
            key,
            state,
            value,
            payload,
            payloadPresent,
            isFallback,
            decisionContextId,
            coverage,
            definitionVersion,
            inputContext,
        )

    override fun equals(other: Any?): Boolean = other is FlagDecision && other.fields() == fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String =
        "FlagDecision(key=$key, state=$state, value=$value, payloadPresent=$payloadPresent, isFallback=$isFallback)"
}

internal data class FlagDecisionDocument(
    val projectId: String,
    val evaluatedAt: String,
    val maxAgeSeconds: Int,
    val decisionContextId: String,
    val decisions: Map<String, FlagDecision>,
    val coverage: FlagCoverage,
) {
    val expiresAtMs: Long by lazy(LazyThreadSafetyMode.PUBLICATION) {
        ApplicationProtocol.timestamp(evaluatedAt) + maxAgeSeconds * 1000L
    }

    val expiry: TimeFmt.Timestamp by lazy(LazyThreadSafetyMode.PUBLICATION) {
        TimeFmt.plusMillis(evaluatedAt, maxAgeSeconds * 1000L)
    }
    val expiresAtText: String by lazy(LazyThreadSafetyMode.PUBLICATION) { TimeFmt.rfc3339(expiry) }
}

public class FlagRead internal constructor(
    public val key: String,
    public val status: DeliveryStatus,
    public val decision: FlagDecision? = null,
    internal val expiry: TimeFmt.Timestamp? = null,
    public val failure: DeliveryFailure? = null,
) {
    public val value: FlagValue? get() = decision?.value
    public val payload: Any? get() = decision?.payload
    public val payloadPresent: Boolean get() = decision?.payloadPresent ?: false
    public val expiresAt: Instant?
        get() = expiry?.let { Instant.ofEpochMilli(it.atMs).plusNanos(it.subMillisecondNs.toLong()) }

    internal val expiresAtText: String? get() = expiry?.let { TimeFmt.rfc3339(it) }

    override fun equals(other: Any?): Boolean =
        other is FlagRead &&
            other.key == key &&
            other.status == status &&
            other.decision == decision &&
            other.expiry == expiry &&
            other.failure == failure

    override fun hashCode(): Int = listOf(key, status, decision, expiry, failure).hashCode()

    override fun toString(): String = "FlagRead(key=$key, status=$status, value=$value, failure=$failure)"
}

public class FlagBooleanRead internal constructor(
    public val value: Boolean,
    public val usedFallback: Boolean,
    public val reason: DeliveryStatus,
    public val read: FlagRead,
) {
    override fun equals(other: Any?): Boolean =
        other is FlagBooleanRead &&
            other.value == value &&
            other.usedFallback == usedFallback &&
            other.reason == reason &&
            other.read == read

    override fun hashCode(): Int = listOf(value, usedFallback, reason, read).hashCode()

    override fun toString(): String = "FlagBooleanRead(value=$value, usedFallback=$usedFallback, reason=$reason)"
}

public class FlagReloadResult internal constructor(
    public val status: DeliveryStatus,
    public val failure: DeliveryFailure? = null,
    internal val document: FlagDecisionDocument? = null,
) {
    override fun equals(other: Any?): Boolean =
        other is FlagReloadResult && other.status == status && other.failure == failure

    override fun hashCode(): Int = 31 * status.hashCode() + failure.hashCode()

    override fun toString(): String = "FlagReloadResult(status=$status, failure=$failure)"

    internal companion object {
        fun of(status: DeliveryStatus): FlagReloadResult = FlagReloadResult(status)

        fun of(failure: ApplicationFailure): FlagReloadResult = FlagReloadResult(failure.status, failure.public())
    }
}

public class FlagBootstrap(
    keys: List<String>,
    public val decisionJson: String,
    public val generation: Long,
) {
    public val keys: List<String> = java.util.Collections.unmodifiableList(ArrayList(keys))

    override fun equals(other: Any?): Boolean =
        other is FlagBootstrap &&
            other.keys == keys &&
            other.decisionJson == decisionJson &&
            other.generation == generation

    override fun hashCode(): Int = listOf(keys, decisionJson, generation).hashCode()

    override fun toString(): String = "FlagBootstrap(keys=$keys, generation=$generation)"
}

internal object FlagProtocol {
    fun request(
        binding: EvaluationBinding,
        keys: List<String>,
    ): String {
        ApplicationProtocol.flagKeys(keys)
        val validated =
            ApplicationProtocol.binding(
                binding.distinctId,
                binding.personProperties,
                binding.groups,
                binding.generation,
            )
        return ApplicationProtocol.targeting(validated).put("flag_keys", org.json.JSONArray(keys)).toString()
    }

    fun decode(
        bytes: ByteArray,
        project: String,
        keys: List<String>,
        nowMs: Long,
        nowSubMillisecondNs: Int = 0,
    ): FlagDecisionDocument {
        val obj = ApplicationProtocol.objectBody(bytes)
        require(obj.get("project_id") == project) { "wrong project" }
        val evaluated = obj.string("evaluated_at")
        ApplicationProtocol.timestamp(evaluated)
        require(TimeFmt.parse(evaluated) <= TimeFmt.Timestamp(nowMs, nowSubMillisecondNs)) { "future evaluation" }
        require(ApplicationProtocol.integer(obj.get("max_age_seconds")) == 30L) { "invalid max age" }
        val context = obj.string("decision_context_id")
        require(context.matches(Regex("sha256:[0-9a-f]{64}"))) { "invalid context binding" }
        val coverage = obj.getJSONObject("coverage")
        require(
            coverage.get("complete") == true &&
                ApplicationProtocol.integer(coverage.get("requested_key_count")) == keys.size.toLong(),
        ) { "incomplete coverage" }
        val decisions = obj.getJSONObject("decisions")
        require(decisions.keys().asSequence().toSet() == keys.toSet()) { "wrong selected keys" }
        val parsed = keys.associateWith { decision(it, decisions.getJSONObject(it)) }
        val coverageValue = FlagCoverage(true, keys.size)
        return FlagDecisionDocument(
            project,
            evaluated,
            30,
            context,
            ApplicationProtocol.immutableMap(parsed.mapValues { (_, it) -> it.bound(context, coverageValue) }),
            coverageValue,
        )
    }

    private fun decision(
        key: String,
        obj: JSONObject,
    ): FlagDecision {
        val state = obj.string("state")
        require(state in listOf("evaluated", "evaluation_error", "unavailable_flag")) { "unknown decision state" }
        val fallback = ApplicationProtocol.optionalBoolean(obj, "is_fallback")
        require(fallback != null && (state == "evaluation_error" || !fallback)) { "invalid fallback metadata" }
        val value = value(obj)
        val version =
            if (obj.has(
                    "definition_version",
                )
            ) {
                obj.string("definition_version").takeIf { it.isNotEmpty() }
            } else {
                null
            }
        if (version != null) {
            require(
                state == "evaluated" && !fallback && version.matches(Regex(".*\\.\\d{6}Z")),
            ) { "invalid definition version" }
            ApplicationProtocol.timestamp(version)
        }
        require(state != "evaluated" || (value != null && version != null)) { "evaluated value absent" }
        require(state != "unavailable_flag" || (value == null && version == null)) { "unavailable value" }
        require(state != "evaluation_error" || value == null || fallback) { "unmarked fallback" }
        val present = ApplicationProtocol.optionalBoolean(obj, "payload_present") ?: false
        require(!present || obj.has("payload")) { "missing payload" }
        val input = obj.getJSONObject("input_context")
        val basis = input.string("basis")
        require(basis in listOf("explicit_inputs", "hydrated_context", "unestablished")) { "unknown input basis" }
        val inputBinding = if (input.has("input_binding")) input.string("input_binding") else null
        return FlagDecision(
            key,
            FlagDecisionState(state),
            value,
            if (present) ApplicationProtocol.payload(obj.get("payload")) else null,
            present,
            fallback,
            "",
            FlagCoverage(false, 0),
            version,
            FlagInputContext(
                basis,
                ApplicationProtocol.optionalBoolean(input, "required_inputs_present"),
                inputBinding,
            ),
        )
    }

    private fun value(obj: JSONObject): FlagValue? {
        require(!(obj.has("bool_value") && obj.has("string_value"))) { "two values" }
        return when {
            obj.has("bool_value") -> {
                val bool = obj.get("bool_value")
                require(bool is Boolean) { "invalid boolean value" }
                FlagValue.of(bool)
            }
            obj.has("string_value") -> {
                val string = obj.get("string_value")
                require(string is String && string.isNotEmpty()) { "invalid variant" }
                FlagValue.of(string)
            }
            else -> null
        }
    }
}
