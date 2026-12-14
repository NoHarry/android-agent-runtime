package cc.noharry.agent.appserver.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app server names its model service's key as a credential only when it reads as one, not as a word. */
class CredentialKeyTest {
    @Test
    fun aServicesKeyIsACredentialAndALocalServersPlaceholderIsNot() {
        listOf("sk-proj-3f9a0c", "AIzaSyD0x1", "abcdefghijklmnopqrstuvwxyz").forEach { assertTrue(it, looksLikeACredential(it)) }
        listOf("lm-studio", "not-needed", "ollama", "", "EMPTY").forEach { assertFalse(it, looksLikeACredential(it)) }
    }
}
