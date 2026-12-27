package me.rerere.rikkahub.data.files

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class SkillListCacheTest {

    private fun skill(name: String) = SkillMetadata(
        name = name,
        description = "d",
        skillDir = File("/tmp/$name"),
    )

    @Test
    fun `same fingerprint serves cached list without reloading`() {
        val cache = SkillListCache()
        var loads = 0
        val first = cache.get("fp1") { loads++; listOf(skill("a")) }
        val second = cache.get("fp1") { loads++; listOf(skill("b")) }
        assertEquals(1, loads)
        assertSame(first, second)
    }

    @Test
    fun `changed fingerprint and explicit invalidation reload`() {
        val cache = SkillListCache()
        var loads = 0
        cache.get("fp1") { loads++; listOf(skill("a")) }
        val changed = cache.get("fp2") { loads++; listOf(skill("b")) }
        assertEquals(2, loads)
        assertEquals("b", changed.single().name)
        cache.invalidate()
        cache.get("fp2") { loads++; listOf(skill("c")) }
        assertEquals(3, loads)
    }
}
