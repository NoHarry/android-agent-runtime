package cc.noharry.agent.runtime.log

import org.junit.Assert.assertEquals
import org.junit.Test

class LongCredentialViewTest {
    private val redactor = RecordRedactor(SecretValues())

    @Test fun aLargeOrdinaryJsonStringIsPreservedWithoutRecursiveMatching() {
        val text = """{"response":"${"long answer ".repeat(5_000)}"}"""
        assertEquals(text, redactor.redactViewText(text))
    }

    @Test fun aLargeCredentialStringIsMaskedWithoutRecursiveMatching() {
        val text = """{"password":"${"private value ".repeat(5_000)}"}"""
        assertEquals("""{"password":"[redacted]"}""", redactor.redactViewText(text))
        assertEquals("""{"password":"[redacted]"}""", redactPatterns(text))
    }

    @Test fun longEscapedStringsKeepTheirBoundaryBeforeTheNextCredential() {
        val value = "ordinary \\\"quote\\\" ".repeat(5_000)
        val text = """{"text":"$value","token":"credential-value"}"""
        assertEquals("""{"text":"$value","token":"[redacted]"}""", redactor.redactViewText(text))
    }
}
