package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject

internal object OtlpErrorSerializer {
    const val SPAN_NAME = "error.capture"
    const val MESSAGE_SPAN_NAME = "message.capture"
    const val STATUS_CODE_UNSET = 0
    const val STATUS_CODE_ERROR = 2
    private const val SPAN_KIND_INTERNAL = 1

    fun serialize(report: ErrorReport): JSONObject {
        val root = JSONObject()
        val resourceSpans = JSONArray()
        resourceSpans.put(resourceSpan(report))
        root.put("resourceSpans", resourceSpans)
        return root
    }

    private fun resourceSpan(report: ErrorReport): JSONObject {
        val rs = JSONObject()
        rs.put("resource", JSONObject().put("attributes", resourceAttributes(report.resource)))

        val scopeSpan = JSONObject()
        scopeSpan.put(
            "scope",
            JSONObject()
                .put("name", report.resource.sdkName)
                .put("version", report.resource.sdkVersion),
        )
        scopeSpan.put("spans", JSONArray().put(span(report)))

        rs.put("scopeSpans", JSONArray().put(scopeSpan))
        return rs
    }

    private fun resourceAttributes(r: ResourceAttributes): JSONArray {
        val arr = JSONArray()
        arr.put(stringAttr("service.name", r.serviceName))
        putIfPresent(arr, "service.version", r.serviceVersion)
        putIfPresent(arr, "deployment.environment", r.environment)
        if (r.release.isNotEmpty()) arr.put(stringAttr("release", r.release))
        if (r.dist.isNotEmpty()) arr.put(stringAttr("dist", r.dist))
        putIfPresent(arr, "app.version", r.appVersion)
        putIfPresent(arr, "app.build_id", r.appBuild.ifBlank { r.dist })
        putIfPresent(arr, "device.manufacturer", r.deviceManufacturer)
        putIfPresent(arr, "device.model.identifier", r.deviceModel)
        putIfPresent(arr, "device.model.name", r.deviceModel)
        arr.put(stringAttr("telemetry.sdk.name", r.sdkName))
        arr.put(stringAttr("telemetry.sdk.version", r.sdkVersion))
        arr.put(stringAttr("telemetry.sdk.language", r.sdkLanguage))
        putIfPresent(arr, "telemetry.distro.name", r.distroName)
        putIfPresent(arr, "telemetry.distro.version", r.distroVersion)
        arr.put(stringAttr("os.type", r.osType))
        putIfPresent(arr, "os.name", r.osName)
        putIfPresent(arr, "os.version", r.osVersion)
        return arr
    }

    private fun span(report: ErrorReport): JSONObject {
        val span = JSONObject()
        span.put("traceId", report.traceId)
        span.put("spanId", report.spanId)
        span.put("name", report.spanName)
        span.put("kind", SPAN_KIND_INTERNAL)
        span.put("startTimeUnixNano", report.startNanos.toString())
        span.put("endTimeUnixNano", report.endNanos.toString())
        val status = JSONObject().put("code", report.statusCode)
        if (report.statusCode == STATUS_CODE_ERROR) status.put("message", report.errorType)
        span.put("status", status)
        span.put("attributes", spanAttributes(report))
        val event = if (report.messageEventLevel == null) exceptionEvent(report) else messageEvent(report)
        span.put("events", JSONArray().put(event))
        return span
    }

    private fun spanAttributes(report: ErrorReport): JSONArray {
        val arr = JSONArray()
        putIfPresent(arr, "anectico.distinct_id", report.distinctId)
        putIfPresent(arr, "session.id", report.sessionId)
        val idKey = if (report.spanName == MESSAGE_SPAN_NAME) "message.id" else "error.id"
        arr.put(stringAttr(idKey, report.errorId))
        putIfPresent(arr, "error.fingerprint", report.fingerprint)
        putIfPresent(arr, "release", report.release)
        putIfPresent(arr, "dist", report.dist)
        putIfPresent(arr, "enduser.id", report.userId)
        putIfPresent(arr, "enduser.email", report.userEmail)
        putIfPresent(arr, "enduser.username", report.username)
        putIfPresent(arr, "enduser.ip_address", report.userIpAddress)
        putIfPresent(arr, "enduser.segment", report.userSegment)
        for ((k, v) in report.tags) arr.put(stringAttr("anectico.tag.$k", v))
        for ((k, v) in report.extra) arr.put(stringAttr("extra.$k", v))
        putIfPresent(arr, "exception.stacktrace_frames", report.framesJson)
        putIfPresent(arr, "anectico.breadcrumbs", report.breadcrumbsJson)
        return arr
    }

    private fun exceptionEvent(report: ErrorReport): JSONObject {
        val event = JSONObject()
        event.put("name", "exception")
        event.put("timeUnixNano", report.exceptionNanos.toString())
        val attrs = JSONArray()
        attrs.put(stringAttr("exception.type", report.errorType))
        attrs.put(stringAttr("exception.message", report.message))
        attrs.put(stringAttr("exception.stacktrace", report.stackTrace))
        event.put("attributes", attrs)
        return event
    }

    private fun messageEvent(report: ErrorReport): JSONObject {
        val event = JSONObject()
        event.put("name", "message")
        event.put("timeUnixNano", report.exceptionNanos.toString())
        val attrs = JSONArray()
        attrs.put(stringAttr("message.level", report.messageEventLevel.orEmpty()))
        attrs.put(stringAttr("message.content", report.message))
        event.put("attributes", attrs)
        return event
    }

    private fun putIfPresent(
        arr: JSONArray,
        key: String,
        value: String?,
    ) {
        if (!value.isNullOrEmpty()) arr.put(stringAttr(key, value))
    }

    private fun stringAttr(
        key: String,
        value: String,
    ): JSONObject = JSONObject().put("key", key).put("value", JSONObject().put("stringValue", value))
}
