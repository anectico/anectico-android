package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject

internal object OtlpLogSerializer {
    fun serialize(records: List<QueuedLogRecord>): JSONObject {
        val resourceLogs = JSONArray()
        for (record in records) resourceLogs.put(resourceLogs(record))
        return JSONObject().put("resourceLogs", resourceLogs)
    }

    private fun resourceLogs(record: QueuedLogRecord): JSONObject {
        val scopeLogs =
            JSONObject()
                .put(
                    "scope",
                    JSONObject()
                        .put("name", record.resource.sdkName)
                        .put("version", record.resource.sdkVersion),
                ).put("logRecords", JSONArray().put(logRecord(record)))
        return JSONObject()
            .put("resource", JSONObject().put("attributes", resourceAttributes(record.resource)))
            .put("scopeLogs", JSONArray().put(scopeLogs))
    }

    private fun logRecord(record: QueuedLogRecord): JSONObject {
        val attributes = JSONArray()
        for ((key, value) in record.attributes) attributes.put(stringAttribute(key, value))
        return JSONObject()
            .put("timeUnixNano", record.timeUnixNano.toString())
            .put("observedTimeUnixNano", record.timeUnixNano.toString())
            .put("severityNumber", record.severityNumber)
            .put("severityText", record.severityText)
            .put("body", JSONObject().put("stringValue", record.body))
            .put("attributes", attributes)
    }

    private fun resourceAttributes(resource: ResourceAttributes): JSONArray {
        val attributes = JSONArray()
        attributes.put(stringAttribute("service.name", resource.serviceName))
        putIfNotBlank(attributes, "service.version", resource.serviceVersion)
        putIfNotBlank(attributes, "deployment.environment", resource.environment)
        putIfNotBlank(attributes, "release", resource.release)
        putIfNotBlank(attributes, "dist", resource.dist)
        putIfNotBlank(attributes, "app.version", resource.appVersion)
        putIfNotBlank(attributes, "app.build", resource.appBuild)
        putIfNotBlank(attributes, "device.manufacturer", resource.deviceManufacturer)
        putIfNotBlank(attributes, "device.model.identifier", resource.deviceModel)
        putIfNotBlank(attributes, "device.model.name", resource.deviceModel)
        attributes.put(stringAttribute("telemetry.sdk.name", resource.sdkName))
        attributes.put(stringAttribute("telemetry.sdk.version", resource.sdkVersion))
        attributes.put(stringAttribute("telemetry.sdk.language", resource.sdkLanguage))
        putIfNotBlank(attributes, "telemetry.distro.name", resource.distroName)
        putIfNotBlank(attributes, "telemetry.distro.version", resource.distroVersion)
        attributes.put(stringAttribute("os.type", resource.osType))
        return attributes
    }

    private fun putIfNotBlank(
        attributes: JSONArray,
        key: String,
        value: String,
    ) {
        if (value.isNotBlank()) attributes.put(stringAttribute(key, value))
    }

    private fun stringAttribute(
        key: String,
        value: String,
    ): JSONObject = JSONObject().put("key", key).put("value", JSONObject().put("stringValue", value))
}
