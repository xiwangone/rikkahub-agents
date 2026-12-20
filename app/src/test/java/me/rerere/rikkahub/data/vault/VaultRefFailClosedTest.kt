package me.rerere.rikkahub.data.vault

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 引用解析 fail-closed 契约：单一规范化（trim、剥 `\$\$`、名段大写），
 * 空与未命中严格区分，未命中绝不把字面量当真值。
 */
class VaultRefFailClosedTest {

    @Before
    fun setUp() {
        VaultProviderKeyRefs.replaceCacheForTest(
            mapOf(
                "MY_KEY" to "secret-value",
                "MY_KEY.endpoint" to "https://example.invalid/v1",
            ),
        )
    }

    @After
    fun tearDown() {
        VaultProviderKeyRefs.replaceCacheForTest(emptyMap())
    }

    @Test
    fun `normalize accepts bare and prefixed names case insensitively`() {
        assertEquals("MY_KEY", normalizeVaultRefKey("MY_KEY"))
        assertEquals("MY_KEY", normalizeVaultRefKey("\$\$MY_KEY"))
        assertEquals("MY_KEY", normalizeVaultRefKey("  \$\$my_key  "))
        assertEquals("MY_KEY.endpoint", normalizeVaultRefKey("\$\$my_key.endpoint"))
        assertEquals("MY_KEY", vaultRefNameOf(" \$\$my_key.endpoint "))
    }

    @Test
    fun `normalize rejects empty and nameless references`() {
        assertNull(normalizeVaultRefKey(null))
        assertNull(normalizeVaultRefKey(""))
        assertNull(normalizeVaultRefKey("   "))
        assertNull(normalizeVaultRefKey("\$\$"))
        assertNull(normalizeVaultRefKey("  \$\$  "))
        assertNull(normalizeVaultRefKey("\$\$.endpoint"))
        assertNull(normalizeVaultRefKey("\$\$MY_KEY."))
    }

    @Test
    fun `strict resolution separates empty literal resolved unresolved`() {
        assertEquals(
            VaultProviderKeyRefs.Resolution.Empty,
            VaultProviderKeyRefs.resolveStrict("   "),
        )
        assertEquals(
            VaultProviderKeyRefs.Resolution.Literal("plain-password"),
            VaultProviderKeyRefs.resolveStrict("plain-password"),
        )
        assertEquals(
            VaultProviderKeyRefs.Resolution.Resolved("secret-value", "MY_KEY"),
            VaultProviderKeyRefs.resolveStrict(" \$\$my_key "),
        )
        assertEquals(
            VaultProviderKeyRefs.Resolution.Unresolved("GONE_KEY"),
            VaultProviderKeyRefs.resolveStrict("\$\$gone_key"),
        )
        assertTrue(
            VaultProviderKeyRefs.resolveStrict("\$\$") is
                VaultProviderKeyRefs.Resolution.Unresolved,
        )
    }

    @Test
    fun `reference only fields accept bare names and fail closed`() {
        assertEquals(
            VaultProviderKeyRefs.Resolution.Resolved("secret-value", "MY_KEY"),
            VaultProviderKeyRefs.resolveReferenceOnly("my_key"),
        )
        assertEquals(
            VaultProviderKeyRefs.Resolution.Resolved("secret-value", "MY_KEY"),
            VaultProviderKeyRefs.resolveReferenceOnly("\$\$MY_KEY"),
        )
        assertEquals(
            VaultProviderKeyRefs.Resolution.Empty,
            VaultProviderKeyRefs.resolveReferenceOnly(""),
        )
        assertTrue(
            VaultProviderKeyRefs.resolveReferenceOnly("MISSING") is
                VaultProviderKeyRefs.Resolution.Unresolved,
        )
    }

    @Test
    fun `resolveOrNull and resolveValue never return the literal reference`() {
        assertEquals("secret-value", VaultProviderKeyRefs.resolveOrNull("\$\$my_key"))
        assertNull(VaultProviderKeyRefs.resolveOrNull("\$\$MISSING"))
        assertNull(VaultProviderKeyRefs.resolveOrNull("\$\$"))
        assertEquals("", VaultProviderKeyRefs.resolveOrNull("  "))
        assertEquals("plain", VaultProviderKeyRefs.resolveOrNull("plain"))
        assertEquals("", VaultProviderKeyRefs.resolveValue("\$\$MISSING"))
        assertEquals("plain", VaultProviderKeyRefs.resolveValue("plain"))
    }

    @Test
    fun `resolveOrThrow reports config error only for unresolved references`() {
        assertEquals("", VaultProviderKeyRefs.resolveOrThrow("", "Backend token"))
        assertEquals("plain", VaultProviderKeyRefs.resolveOrThrow("plain", "Backend token"))
        assertEquals(
            "secret-value",
            VaultProviderKeyRefs.resolveOrThrow("\$\$my_key", "Backend token"),
        )
        val e = assertThrows(IllegalStateException::class.java) {
            VaultProviderKeyRefs.resolveOrThrow("\$\$MISSING", "Backend token")
        }
        assertTrue(e.message!!.contains("MISSING"))
        assertFalse(e.message!!.contains("secret-value"))
    }

    @Test
    fun `canResolve is case insensitive and accepts prefix`() {
        assertTrue(VaultProviderKeyRefs.canResolve("my_key"))
        assertTrue(VaultProviderKeyRefs.canResolve("\$\$MY_KEY"))
        assertTrue(VaultProviderKeyRefs.canResolve("\$\$my_key.endpoint"))
        assertFalse(VaultProviderKeyRefs.canResolve("\$\$MISSING"))
        assertFalse(VaultProviderKeyRefs.canResolve("\$\$"))
    }

    @Test
    fun `parseVaultRef normalizes name but keeps field case`() {
        assertEquals(VaultRef("MY_KEY", null), parseVaultRef("\$\$my_key"))
        assertEquals(VaultRef("MY_KEY", "endpoint"), parseVaultRef(" my_key.endpoint "))
    }

    @Test
    fun `rename and locator follow case insensitive references`() {
        assertEquals(
            "Bearer \$\$NEW_KEY",
            VaultReferenceSync.renameInText("Bearer \$\$old_key", "OLD_KEY", "NEW_KEY"),
        )
        assertTrue(VaultReferenceLocator.mentions("Bearer \$\$my_key", "MY_KEY"))
        assertEquals(
            listOf("MY_KEY"),
            VaultReferenceLocator.extractRefs("Bearer \$\$my_key"),
        )
    }
}
