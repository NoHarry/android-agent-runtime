package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.runtime.log.LogCodec
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.store.LogSchema
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The catalogue the record codecs declare (`docs/design/log-as-source-detail.md` 10.2). */
class LogCatalogTest {
    private val text = LogCatalog.text()
    private val entries: List<String> = text.lines().filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith(" ") }

    @Test
    fun everyRecordTypeIsListedInOrderWithItsIgn() {
        assertEquals(4, LogCodec.FORMAT_VERSION)
        val expected = listOf("format 4") +
            RecordType.entries.map { if (it.ignorable) "${it.wireName} ign" else it.wireName } +
            LogCatalog.CANONICAL_REQUEST + LogCatalog.SCHEMA

        assertEquals(expected, entries)
    }

    @Test
    fun theSchemaIsLastAsTheStoreCreatesIt() {
        val schema = text.substringAfter("\n${LogCatalog.SCHEMA}\n").lines().filter { it.isNotBlank() }.map { it.trim() }

        assertEquals(LogSchema.catalogue(), schema)
        assertTrue(schema.first(), schema.first() == "user_version ${LogSchema.USER_VERSION}")
        assertTrue(schema.any { it.startsWith("records CREATE TABLE records (id INTEGER PRIMARY KEY,") })
    }

    @Test
    fun aPayloadIsWrittenWithTheFieldsItsCodecDeclaresInTheirOrder() {
        (RecordSamples.full + RecordSamples.minimal).forEach { payload ->
            val declared = RecordCodecs.codec(payload.type).fields.map { it.name }
            val written = RecordCodecs.encode(payload).keys.toList()

            assertEquals(payload.type.wireName, declared.filter { it in written }, written)
        }
        val full = RecordSamples.full.associateBy { it.type }
        RecordType.entries.forEach { type ->
            val declared = RecordCodecs.codec(type).fields.map { it.name }
            assertEquals("${type.wireName} sets every field in its full sample", declared, RecordCodecs.encode(full.getValue(type)).keys.toList())
        }
    }

    @Test
    fun nestedFieldsAreListedUnderTheirObject() {
        val message = text.substringAfter("\nmessage\n").substringBefore("\n\n")

        assertTrue(message, "  m object\n  m.role string\n  m.content string|ref\n" in message)
        assertTrue(message, "  m.images[].sha256 string\n" in message)
        assertTrue(text, "\nfact ign\n" in text)
        assertTrue(text, "  origin enum(USER|SUBAGENT|EXTERNAL)\n" in text)
    }

    @Test
    fun theLogCatalogTextEntryReturnsTheCatalogue() {
        assertEquals(text, LogCatalogText().call())
        val nested = RecordSamples.full.filterIsInstance<ThreadCreatedRecord>().single()
        val options = RecordCodecs.encode(nested)["options"] as JsonObject
        assertEquals(listOf("model", "workspace", "scene", "instructions", "approvalPolicy"), options.keys.toList())
    }
}
