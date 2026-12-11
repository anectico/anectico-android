package com.anectico.sdk

internal data class ErrorSemantics(
    val level: String,
    val handled: Boolean?,
    val mechanism: String?,
) {
    companion object {
        val CAUGHT_JAVA =
            ErrorSemantics(
                level = "error",
                handled = true,
                mechanism = "java.caught_exception",
            )
        val UNCAUGHT_JAVA =
            ErrorSemantics(
                level = "fatal",
                handled = false,
                mechanism = "java.uncaught_exception",
            )

        fun bridge(
            fatal: Boolean,
            mechanism: String?,
        ): ErrorSemantics =
            ErrorSemantics(
                level = if (fatal) "fatal" else "error",
                handled = !fatal,
                mechanism = mechanism?.takeIf { it.isNotBlank() },
            )

        fun message(level: String): ErrorSemantics =
            ErrorSemantics(
                level = level,
                handled = null,
                mechanism = null,
            )
    }
}

internal object ErrorOccurrenceContext {
    private val reservedKeys =
        setOf(
            "level",
            "error.level",
            "error.handled",
            "error.mechanism",
            "release",
            "dist",
            "sdk.name",
            "sdk.version",
            "sdk.platform",
            "device.manufacturer",
            "device.model.identifier",
            "device.model.name",
            "device.name",
            "os.name",
            "os.version",
            "os.type",
            "app.version",
            "app.build",
            "app.build_id",
            "telemetry.sdk.name",
            "telemetry.sdk.version",
            "telemetry.sdk.language",
            "device.id",
            "device.android_id",
            "device.serial_number",
            "device.installation.id",
            "device.imei",
            "device.meid",
            "device.mac",
            "device.advertising.id",
            "android.id",
            "android.advertising_id",
        )

    fun merge(
        userTags: Map<String, String>,
        internalTags: Map<String, String>,
        resource: ResourceAttributes,
        release: String?,
        dist: String?,
        semantics: ErrorSemantics?,
    ): Map<String, String> {
        val tags = LinkedHashMap<String, String>()
        copyUnreserved(tags, userTags)
        copyUnreserved(tags, internalTags)
        putIfNotBlank(tags, "release", release)
        putIfNotBlank(tags, "dist", dist)
        putIfNotBlank(tags, "sdk.name", resource.sdkName)
        putIfNotBlank(tags, "sdk.version", resource.sdkVersion)
        putIfNotBlank(tags, "sdk.platform", resource.sdkLanguage)
        putIfNotBlank(tags, "device.model.identifier", resource.deviceModel)
        putIfNotBlank(tags, "device.model.name", resource.deviceModel)
        putIfNotBlank(tags, "os.name", resource.osName)
        putIfNotBlank(tags, "os.version", resource.osVersion)
        putIfNotBlank(tags, "app.version", resource.appVersion)
        putIfNotBlank(tags, "app.build", resource.appBuild.ifBlank { resource.dist })
        if (semantics != null) {
            putIfNotBlank(tags, "level", semantics.level)
            putIfNotBlank(tags, "error.level", semantics.level)
            if (semantics.handled != null) {
                tags["error.handled"] = semantics.handled.toString()
            }
            putIfNotBlank(tags, "error.mechanism", semantics.mechanism)
        }
        return tags
    }

    private fun copyUnreserved(
        destination: MutableMap<String, String>,
        source: Map<String, String>,
    ) {
        for ((key, value) in source) {
            if (key !in reservedKeys) destination[key] = value
        }
    }

    private fun putIfNotBlank(
        tags: MutableMap<String, String>,
        key: String,
        value: String?,
    ) {
        if (!value.isNullOrBlank()) tags[key] = value
    }
}
