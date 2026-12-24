package me.rerere.rikkahub.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillPrivateHostPolicyTest {
    private val lanSource = SkillStoreSource(
        id = "lan-source",
        name = "Home catalog",
        url = "http://NAS.LOCAL.:8080/catalog.json",
    )

    @Test
    fun `configured LAN host can serve an entry on the same host`() {
        assertTrue(
            isPrivateSkillCatalogEntryAllowed(
                sourceId = "lan-source",
                entryUrl = "http://nas.local:9000/skills/example.md",
                configuredSources = listOf(lanSource),
            ),
        )
    }

    @Test
    fun `entry on another private host does not inherit configured source exception`() {
        assertFalse(
            isPrivateSkillCatalogEntryAllowed(
                sourceId = "lan-source",
                entryUrl = "http://192.168.1.20/skill.md",
                configuredSources = listOf(lanSource),
            ),
        )
    }

    @Test
    fun `unconfigured or mismatched source id cannot grant a private host exception`() {
        assertFalse(
            isPrivateSkillCatalogEntryAllowed(
                sourceId = "forged-source-id",
                entryUrl = "http://nas.local/skill.md",
                configuredSources = listOf(lanSource),
            ),
        )
        assertFalse(
            isPrivateSkillCatalogEntryAllowed(
                sourceId = null,
                entryUrl = "http://nas.local/skill.md",
                configuredSources = listOf(lanSource),
            ),
        )
    }

    @Test
    fun `public configured hostname never earns private DNS exception`() {
        val publicSource = lanSource.copy(url = "https://catalog.example/catalog.json")
        assertNull(explicitPrivateSkillSourceHost(publicSource.url))
        assertFalse(
            isPrivateSkillCatalogEntryAllowed(
                sourceId = publicSource.id,
                entryUrl = "http://catalog.example/skill.md",
                configuredSources = listOf(publicSource),
            ),
        )
    }

    @Test
    fun `explicit private IP source remains allowed for its own host`() {
        val ipSource = lanSource.copy(url = "http://192.168.1.10/catalog.json")
        assertEquals("192.168.1.10", explicitPrivateSkillSourceHost(ipSource.url))
        assertTrue(
            isPrivateSkillCatalogEntryAllowed(
                sourceId = ipSource.id,
                entryUrl = "http://192.168.1.10:8081/skill.md",
                configuredSources = listOf(ipSource),
            ),
        )
    }
}
