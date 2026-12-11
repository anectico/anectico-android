@file:OptIn(ExperimentalReplayApi::class)

package com.anectico.sdk

internal fun replayPolicyContentDigest(policy: NativeReplayPolicy): String =
    replaySha256(
        buildString {
            policyTokens(listOf(policy.revision))
            policyTokens(policy.adapters.sorted())
            policyTokens(policy.masks.canonicalRules())
            policyTokens(policy.blocks.canonicalRules())
            policyTokens(policy.labelKeys.sorted())
            policyTokens(policy.limits.values().map(Int::toString))
        }.toByteArray(Charsets.UTF_8),
    )

private fun List<ReplayPrivacyRule>.canonicalRules(): List<String> =
    sortedWith(compareBy({ it.adapter }, { it.screen }, { it.nodeKey })).flatMap {
        listOf(it.adapter, it.screen, it.nodeKey)
    }

private fun StringBuilder.policyTokens(values: List<String>) {
    append(values.size).append(':')
    for (value in values) append(value.length).append(':').append(value)
}
