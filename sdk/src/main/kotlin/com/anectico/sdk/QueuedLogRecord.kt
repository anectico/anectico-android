package com.anectico.sdk

import org.json.JSONObject

internal data class QueuedLogRecord(
    val id: String,
    val timeUnixNano: Long,
    val body: String,
    val severityText: String,
    val severityNumber: Int,
    val attributes: Map<String, String>,
    val resource: ResourceAttributes,
) {
    val persistedBytes: ByteArray by lazy { (toJson().toString() + "\n").toByteArray(Charsets.UTF_8) }

    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("time_unix_nano", timeUnixNano.toString())
            .put("body", body)
            .put("severity_text", severityText)
            .put("severity_number", severityNumber)
            .put("attributes", JSONObject(attributes))
            .put("resource", resource.toJson())

    companion object {
        fun fromJson(json: JSONObject): QueuedLogRecord {
            val attributes = LinkedHashMap<String, String>()
            val sourceAttributes = json.getJSONObject("attributes")
            for (key in sourceAttributes.keys()) {
                attributes[key] = sourceAttributes.getString(key)
            }
            return QueuedLogRecord(
                id = json.getString("id"),
                timeUnixNano = json.getString("time_unix_nano").toLong(),
                body = json.getString("body"),
                severityText = json.getString("severity_text"),
                severityNumber = json.getInt("severity_number"),
                attributes = attributes,
                resource = ResourceAttributes.fromJson(json.getJSONObject("resource")),
            )
        }
    }
}

internal fun ResourceAttributes.toJson(): JSONObject =
    JSONObject()
        .put("service_name", serviceName)
        .put("service_version", serviceVersion)
        .put("environment", environment)
        .put("release", release)
        .put("dist", dist)
        .put("app_build", appBuild)
        .put("device_manufacturer", deviceManufacturer)
        .put("device_model", deviceModel)
        .put("app_version", appVersion)
        .put("distro_name", distroName)
        .put("distro_version", distroVersion)

internal fun ResourceAttributes.Companion.fromJson(json: JSONObject): ResourceAttributes =
    ResourceAttributes(
        serviceName = json.getString("service_name"),
        serviceVersion = json.getString("service_version"),
        environment = json.getString("environment"),
        release = json.optString("release"),
        dist = json.optString("dist"),
        appBuild = json.optString("app_build"),
        deviceManufacturer = json.optString("device_manufacturer"),
        deviceModel = json.optString("device_model"),
        appVersion = json.optString("app_version", json.getString("service_version")),
        distroName = json.optString("distro_name"),
        distroVersion = json.optString("distro_version"),
    )
