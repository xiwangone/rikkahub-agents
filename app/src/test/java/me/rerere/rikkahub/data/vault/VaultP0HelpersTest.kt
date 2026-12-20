package me.rerere.rikkahub.data.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultP0HelpersTest {

    @Test
    fun `error envelope shape`() {
        val text = vaultErrorEnvelope("x_code", "stage_a", "do y")
        assertTrue(text.contains("\"error\""))
        assertTrue(text.contains("\"code\":\"x_code\""))
        assertTrue(text.contains("\"stage\":\"stage_a\""))
        assertTrue(text.contains("\"hint\":\"do y\""))
    }

    @Test
    fun `meta header and prefix supply defaults`() {
        val d = resolveVaultHttpDefaults(
            meta = mapOf("header" to "x-api-key", "prefix" to "Token "),
            urlParam = "https://api.example.com/v1",
            schemeParam = null,
            headerParam = null,
        )
        assertEquals("x-api-key", d.headerName)
        assertEquals("Token", d.scheme)
    }

    @Test
    fun `custom header without prefix is raw and explicit params win`() {
        val raw = resolveVaultHttpDefaults(
            meta = mapOf("header" to "x-api-key"),
            urlParam = "https://api.example.com",
            schemeParam = null,
            headerParam = null,
        )
        assertEquals("raw", raw.scheme)
        val explicit = resolveVaultHttpDefaults(
            meta = mapOf("header" to "x-api-key", "prefix" to "Token"),
            urlParam = "https://api.example.com",
            schemeParam = "Bearer",
            headerParam = "Authorization",
        )
        assertEquals("Bearer", explicit.scheme)
        assertEquals("Authorization", explicit.headerName)
    }

    @Test
    fun `relative url joins endpoint and endpoint path fills omitted url`() {
        val joined = resolveVaultHttpDefaults(
            meta = mapOf("endpoint" to "https://api.example.com/base/"),
            urlParam = "/items",
            schemeParam = null,
            headerParam = null,
        )
        assertEquals("https://api.example.com/base/items", joined.url)
        val filled = resolveVaultHttpDefaults(
            meta = mapOf("endpoint" to "https://api.example.com", "path" to "/v1/items"),
            urlParam = null,
            schemeParam = null,
            headerParam = null,
        )
        assertEquals("https://api.example.com/v1/items", filled.url)
    }

    @Test
    fun `no metadata keeps legacy defaults`() {
        val d = resolveVaultHttpDefaults(emptyMap(), "https://a.example.com", null, null)
        assertEquals("Authorization", d.headerName)
        assertEquals("Bearer", d.scheme)
    }

    @Test
    fun `usage hints by type`() {
        assertTrue(vaultUsageHint(CredentialType.SSH_KEY, emptyMap()).contains("auth=key"))
        assertTrue(vaultUsageHint(CredentialType.OAUTH2_CC, emptyMap()).contains("oauth2"))
        assertTrue(
            vaultUsageHint(CredentialType.CLOUD_AK, mapOf("sign_profile" to "volc"))
                .contains("profile=volc"),
        )
        assertTrue(vaultUsageHint("weird-old-type", emptyMap()).contains("unknown"))
    }

    @Test
    fun `ssh auth and user inference`() {
        assertEquals("key", inferVaultSshAuth(CredentialType.SSH_KEY, null))
        assertEquals("password", inferVaultSshAuth(CredentialType.BASIC_AUTH, null))
        assertEquals("password", inferVaultSshAuth(CredentialType.SSH_KEY, "password"))
        assertNull(inferVaultSshAuth(CredentialType.API_KEY, null))
        assertEquals("deploy", inferVaultSshUser(mapOf("username" to "deploy"), null))
        assertEquals("root", inferVaultSshUser(mapOf("endpoint" to "ssh://root@host:22"), null))
        assertEquals("alice", inferVaultSshUser(mapOf("username" to "deploy"), "alice"))
        assertNull(inferVaultSshUser(mapOf("account" to "a@example.com"), null))
    }
}
