package me.rerere.ai.provider.providers.backend

import me.rerere.ai.util.ProviderKeyRefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Backend token/password 引用展开：空与字面量保持原义，未命中报配置错误。 */
class BackendCredentialRefTest {

    @After
    fun tearDown() {
        ProviderKeyRefs.resolve = null
        ProviderKeyRefs.onExpanded = null
    }

    @Test
    fun `empty and literal credentials pass through`() {
        assertEquals("", expandBackendCredential("", "token"))
        assertEquals("plain-token", expandBackendCredential("plain-token", "token"))
    }

    @Test
    fun `reference resolves case insensitively`() {
        ProviderKeyRefs.resolve = { name -> if (name == "BACKEND_TOKEN") "real-token" else null }
        assertEquals("real-token", expandBackendCredential(" \$\$backend_token ", "token"))
    }

    @Test
    fun `unresolved reference throws instead of sending literal`() {
        ProviderKeyRefs.resolve = { null }
        assertThrows(IllegalStateException::class.java) {
            expandBackendCredential("\$\$MISSING_TOKEN", "token")
        }
        assertThrows(IllegalStateException::class.java) {
            expandBackendCredential("\$\$", "password")
        }
    }
}
