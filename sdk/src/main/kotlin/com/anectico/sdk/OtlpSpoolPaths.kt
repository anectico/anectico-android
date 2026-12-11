package com.anectico.sdk

import java.io.File
import java.security.MessageDigest

internal class OtlpSpoolPaths(
    filesDir: File,
    endpoint: String,
    apiKey: String,
) {
    private val sdkDirectory = File(filesDir, "anectico")
    private val root = File(sdkDirectory, "otlp")
    private val fingerprint =
        MessageDigest
            .getInstance("SHA-256")
            .digest((endpoint.trimEnd('/') + "\u0000" + apiKey).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    private val directory = File(root, "v1-$fingerprint")
    val logsFile = File(directory, "logs/records.json")
    val errorsDirectory = File(directory, "crashes")

    fun retireIncompatible(
        logs: OtlpDeliveryOutcomes,
        traces: OtlpDeliveryOutcomes,
    ) {
        val old = mutableListOf(File(sdkDirectory, "logs"), File(sdkDirectory, "crashes"))
        if (root.exists()) {
            val entries = root.listFiles()
            if (entries == null) {
                logs.uncertain("otlp_recipient_retirement_failed")
                traces.uncertain("otlp_recipient_retirement_failed")
            } else {
                old.addAll(entries.filter { it.name != directory.name })
            }
        }
        for (path in old) {
            if (!path.exists()) continue
            val retired = runCatching { path.deleteRecursively() }.getOrDefault(false)
            val warning = if (retired) "otlp_recipient_retired" else "otlp_recipient_retirement_failed"
            logs.uncertain(warning)
            traces.uncertain(warning)
        }
    }
}
