package me.rerere.rikkahub.ui.components.ai.completion

import org.junit.Assert.assertEquals
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.db.dao.CREDENTIAL_NAME_PROJECTION_SQL
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AtReferenceCompletionProviderTest {
    @Test
    fun mentionUsesLastBoundaryAtAndKeepsReplacementRange() {
        val text = "hello @API_KEY"
        val mention = findAtCompletionMention(text, text.length)

        assertEquals("API_KEY", mention?.query)
        assertEquals(6, mention?.range?.min)
        assertEquals(text.length, mention?.range?.max)
    }

    @Test
    fun mentionRequiresBoundaryAndDoesNotCrossWhitespace() {
        assertNull(findAtCompletionMention("email@host.test", 15))
        assertNull(findAtCompletionMention("@file path", 10))
    }

    @Test
    fun toolActionsMapToTheExistingAssistantLocalToolSwitch() {
        assertEquals(LocalToolOption.Files, localToolOptionForRegisteredVia("LocalToolOption.Files"))
        assertNull(localToolOptionForRegisteredVia("LocalToolOption.NotRegistered"))
    }
    @Test
    fun credentialReferenceContainsOnlyNameAndReferencePrefix() {
        assertEquals("\$\$API_KEY ", credentialReferenceText("API_KEY"))
    }

    @Test
    fun credentialNameQueryProjectsOnlyRequiredNonSecretColumns() {
        assertTrue(CREDENTIAL_NAME_PROJECTION_SQL.contains("SELECT name, metaJson", ignoreCase = true))
        assertFalse(CREDENTIAL_NAME_PROJECTION_SQL.contains("*"))
        assertFalse(CREDENTIAL_NAME_PROJECTION_SQL.contains("valueEncrypted", ignoreCase = true))
        assertFalse(CREDENTIAL_NAME_PROJECTION_SQL.contains("valueLength", ignoreCase = true))
    }
}
