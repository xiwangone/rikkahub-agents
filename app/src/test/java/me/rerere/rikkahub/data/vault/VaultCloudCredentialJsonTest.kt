package me.rerere.rikkahub.data.vault

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultCloudCredentialJsonTest {
    @Test
    fun `authorized user refresh credentials safely encode special characters`() {
        val source = """{"type":"authorized_user","refresh_token":"refresh\"token\\line\nnext","client_id":"client-1","client_secret":"secret\"value\\path\nline"}"""
        val parsed = VaultCloudCredentialJson.parse("adc.json", source.toByteArray(), source)
        assertTrue(parsed is VaultFileCredential.ParseOutcome.Ok)
        val file = (parsed as VaultFileCredential.ParseOutcome.Ok).file
        assertEquals(CredentialType.OAUTH2_REFRESH, file.suggestedType)

        val encoded = requireNotNull(file.suggestedValue)
        Json.parseToJsonElement(encoded).jsonObject
        val secret = requireNotNull(OAuth2RefreshSecret.parse(encoded))
        assertEquals("refresh\"token\\line\nnext", secret.refreshToken)
        assertEquals("secret\"value\\path\nline", secret.clientSecret)
    }
}
