@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory

import cc.noharry.agent.spi.*

/** Full canonical record, rendered lazily for the debug inspector. */
internal fun SessionEvent.renderRawText(): String = "schemaVersion=$schemaVersion\nthreadId=$threadId\nseq=$seq\nspanId=$spanId\nturnId=$turnId\nrecordedAtEpochMillis=$recordedAtEpochMillis\ntype=${type.wireName}\ncauses=$causes\npayload=$payload"

internal fun canonicalToolCallId(runId: String, raw: String): String =
    if (runId.isNotBlank() && raw.startsWith("$runId:")) raw.removePrefix("$runId:") else raw

internal fun textField(value: SessionJson, key: String): String? =
    ((value as? SessionJson.Object)?.values?.get(key) as? SessionJson.Text)?.value

internal fun numberField(value: SessionJson, key: String): String? =
    ((value as? SessionJson.Object)?.values?.get(key) as? SessionJson.Number)?.literal

internal const val SEARCH_ACTIVITY_KIND = "search_activity"
