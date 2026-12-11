@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

import org.json.JSONArray
import org.json.JSONObject

internal data class NativeReplayPolicy(
    val revision: String,
    val issuedAt: Long,
    val expiresAt: Long,
    val fetchedAt: Long,
    val maxAge: Long,
    val adapters: Set<String>,
    val masks: List<ReplayPrivacyRule>,
    val blocks: List<ReplayPrivacyRule>,
    val labelKeys: Set<String>,
    val limits: NativeReplayLimits,
) {
    val contentDigest: String = replayPolicyContentDigest(this)

    fun remaining(clock: ReplayClock): Long =
        minOf(
            expiresAt - clock.wallMs(),
            maxAge - (clock.monotonicMs() - fetchedAt),
        )

    companion object {
        fun parse(
            bytes: ByteArray,
            options: NativeReplayOptions,
            clock: ReplayClock,
        ): NativeReplayPolicy {
            val root = JSONObject(NativeReplayJson.scan(bytes, maxBytes = 65_536, stringBytes = 512))
            require(root.replayInt("version") == 1L) { "capture schema" }
            val native = root.getJSONObject("native_replay")
            native.replayKeys(
                setOf(
                    "enabled",
                    "schema_version",
                    "settings_revision",
                    "project_id",
                    "issued_at_ms",
                    "expires_at_ms",
                    "max_age_ms",
                    "allowed_formats",
                    "allowed_adapters",
                    "mask_rules",
                    "block_rules",
                    "declared_label_keys",
                    "ceilings",
                ),
            )
            require(
                native.replayBoolean("enabled") && native.replayInt("schema_version") == 1L,
            ) { "native capture disabled" }
            val revision = native.string("settings_revision")
            require(
                Regex("0|[1-9][0-9]{0,19}").matches(revision) &&
                    java.math.BigInteger(revision) <= java.math.BigInteger("18446744073709551615") &&
                    root.get("revision").toString() == revision,
            ) { "capture revision mismatch" }
            require(native.string("project_id") == options.projectId) { "capture project mismatch" }
            val issued = native.replayInt("issued_at_ms", 1, 253402300799999)
            val expires = native.replayInt("expires_at_ms", issued + 1, minOf(issued + 60_000, 253402300799999))
            require(issued <= clock.wallMs() && clock.wallMs() < expires) { "capture policy expired" }
            val maxAge = native.replayInt("max_age_ms", 1, 60_000)
            val formats = native.getJSONArray("allowed_formats")
            require(formats.length() == 1) { "unsupported formats" }
            val format = formats.getJSONObject(0)
            format.replayKeys(setOf("format", "format_version"))
            require(
                format.string("format") == "native_structural" && format.replayInt("format_version") == 1L,
            ) { "format" }
            val adapters = strings(native.getJSONArray("allowed_adapters"), REPLAY_ADAPTERS)
            require(options.adapterId in adapters) { "adapter unavailable" }
            val labels = strings(native.getJSONArray("declared_label_keys"))
            val limits = limits(native.getJSONObject("ceilings"), options.limits)
            return NativeReplayPolicy(
                revision,
                issued,
                expires,
                clock.monotonicMs(),
                maxAge,
                adapters,
                rules(native.getJSONArray("mask_rules")),
                rules(native.getJSONArray("block_rules")),
                labels,
                limits,
            )
        }

        private fun limits(
            ceilings: JSONObject,
            local: NativeReplayLimits,
        ): NativeReplayLimits {
            val names =
                listOf(
                    "frames_per_second",
                    "events_per_second",
                    "nodes_per_frame",
                    "node_depth",
                    "event_bytes",
                    "chunk_bytes",
                    "spool_bytes",
                    "spool_chunks",
                    "spool_age_ms",
                )
            ceilings.replayKeys(names.toSet())
            val values = names.map { ceilings.replayInt(it, 1, Int.MAX_VALUE.toLong()).toInt() }
            return NativeReplayLimits(
                values[0],
                values[1],
                values[2],
                values[3],
                values[4],
                values[5],
                values[6],
                values[7],
                values[8],
            ).also { it.validate() }.intersect(local)
        }

        private fun strings(
            array: JSONArray,
            allowed: Set<String>? = null,
        ): Set<String> {
            require(array.length() <= 50) { "policy list limit" }
            val values =
                (0 until array.length()).map {
                    val value = array.get(it) as? String ?: throw IllegalArgumentException("expected policy token")
                    require(
                        if (allowed !=
                            null
                        ) {
                            value in allowed
                        } else {
                            REPLAY_STATIC_TOKEN.matches(value)
                        },
                    ) { "policy token" }
                    value
                }
            require(values.distinct().size == values.size) { "duplicate policy token" }
            return values.toSet()
        }

        private fun rules(array: JSONArray): List<ReplayPrivacyRule> {
            require(array.length() <= 50) { "privacy rule limit" }
            val rules =
                (0 until array.length()).map {
                    val obj = array.getJSONObject(it)
                    obj.replayKeys(setOf("adapter", "screen", "node_key"))
                    ReplayPrivacyRule(
                        obj.string("adapter"),
                        obj.string("screen"),
                        obj.string("node_key"),
                    ).also { it.validate() }
                }
            require(rules.distinct().size == rules.size) { "duplicate privacy rule" }
            return rules
        }
    }
}
