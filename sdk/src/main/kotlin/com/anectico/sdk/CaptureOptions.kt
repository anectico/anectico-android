package com.anectico.sdk

import java.util.Collections

public object CaptureLevel {
    public const val TRACE: String = "trace"
    public const val DEBUG: String = "debug"
    public const val INFO: String = "info"
    public const val WARNING: String = "warning"
    public const val ERROR: String = "error"
    public const val FATAL: String = "fatal"
}

public class CaptureOptions(
    public val messageId: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is CaptureOptions && other.messageId == messageId

    override fun hashCode(): Int = messageId.hashCode()

    override fun toString(): String = "CaptureOptions(messageId=$messageId)"
}

public class AnecticoUser private constructor(
    builder: Builder,
) {
    public val id: String? = builder.id
    public val email: String? = builder.email
    public val username: String? = builder.username
    public val ipAddress: String? = builder.ipAddress
    public val segment: String? = builder.segment

    public class Builder {
        public var id: String? = null
        public var email: String? = null
        public var username: String? = null
        public var ipAddress: String? = null
        public var segment: String? = null

        public fun id(value: String?): Builder = apply { id = value }

        public fun email(value: String?): Builder = apply { email = value }

        public fun username(value: String?): Builder = apply { username = value }

        public fun ipAddress(value: String?): Builder = apply { ipAddress = value }

        public fun segment(value: String?): Builder = apply { segment = value }

        public fun build(): AnecticoUser = AnecticoUser(this)
    }

    private fun fields(): List<String?> = listOf(id, email, username, ipAddress, segment)

    override fun equals(other: Any?): Boolean = other is AnecticoUser && other.fields() == fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String = "AnecticoUser(id=$id)"
}

public class ErrorCaptureOptions private constructor(
    builder: Builder,
) {
    public val tags: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(builder.tags))
    public val extra: Map<String, Any?> = Collections.unmodifiableMap(LinkedHashMap(builder.extra))
    public val user: AnecticoUser? = builder.user
    public val level: String? = builder.level
    public val fingerprint: List<String>? = builder.fingerprint?.let { Collections.unmodifiableList(ArrayList(it)) }

    public class Builder {
        public var tags: Map<String, String> = emptyMap()
        public var extra: Map<String, Any?> = emptyMap()
        public var user: AnecticoUser? = null
        public var level: String? = null
        public var fingerprint: List<String>? = null

        public fun tags(value: Map<String, String>): Builder = apply { tags = value }

        public fun extra(value: Map<String, Any?>): Builder = apply { extra = value }

        public fun user(value: AnecticoUser?): Builder = apply { user = value }

        public fun level(value: String?): Builder = apply { level = value }

        public fun fingerprint(value: List<String>?): Builder = apply { fingerprint = value }

        public fun build(): ErrorCaptureOptions = ErrorCaptureOptions(this)
    }

    override fun toString(): String = "ErrorCaptureOptions(tags=$tags, level=$level, fingerprint=$fingerprint)"
}
