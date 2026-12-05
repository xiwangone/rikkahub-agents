package me.rerere.rikkahub.data.vault

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 改名重试的续做判定：目标名被占用时，只有确认是上次「部分同步」留下的同值副本才允许继续。
 *
 * 指纹相同是快速路径（不解密）；指纹缺失或跨代不相等时退化为比明文。
 */
class ResumableRenameTargetTest {

    private fun entry(name: String, fingerprint: String?, type: String = "api-key") =
        VaultCredentialEntity(
            name = name,
            type = type,
            metaJson = fingerprint?.let { CredentialMeta.encode(mapOf("value_fp" to it)) } ?: "",
            valueEncrypted = "",
        )

    @Test
    fun `same fingerprint resumes without decrypting`() = runBlocking {
        var decryptCalls = 0
        val resumed = resumableRenameTarget(entry("OLD", "aaaa"), entry("NEW", "aaaa")) {
            decryptCalls++
            error("fingerprints match; the value must not be decrypted")
        }
        assertTrue(resumed)
        assertEquals(0, decryptCalls)
    }

    @Test
    fun `missing fingerprints fall back to comparing the decrypted value`() = runBlocking {
        assertTrue(resumableRenameTarget(entry("OLD", null), entry("NEW", null)) { "same-secret" })
    }

    @Test
    fun `fingerprints from different generations resume when the value matches`() = runBlocking {
        // 指纹算法换代前写入的条目与新条目指纹不同，但值本身相同。
        assertTrue(resumableRenameTarget(entry("OLD", "aaaa"), entry("NEW", "bbbb")) { "same-secret" })
    }

    @Test
    fun `different values never resume`() = runBlocking {
        val resumed = resumableRenameTarget(entry("OLD", null), entry("NEW", null)) { it.name }
        assertFalse(resumed)
    }

    @Test
    fun `different types never resume`() = runBlocking {
        val resumed = resumableRenameTarget(
            entry("OLD", "aaaa", type = "api-key"),
            entry("NEW", "aaaa", type = "ssh-key"),
        ) { "same-secret" }
        assertFalse(resumed)
    }

    @Test
    fun `an unclassified side does not count as a type conflict`() = runBlocking {
        // 历史数据或副本还没回填类型：空类型只是“未分类”，不代表另一种用途，值相同仍可续做。
        val source = entry("OLD", null, type = "")
        val target = entry("NEW", null, type = "api-key")
        assertTrue(resumableRenameTarget(source, target) { "same-secret" })
        assertNull(renameResumeBlockReason(source, target))
    }

    @Test
    fun `two concrete different types are a conflict even when the value matches`() = runBlocking {
        val source = entry("OLD", null, type = "ssh-key")
        val target = entry("NEW", null, type = "api-key")
        assertFalse(resumableRenameTarget(source, target) { "same-secret" })
        val reason = renameResumeBlockReason(source, target)
        assertTrue(reason != null && "ssh-key" in reason && "api-key" in reason)
    }

    @Test
    fun `empty values never resume`() = runBlocking {
        // 两条空占位值都是空串，但没有秘密能证明“同一条”，合并只会平白少一条，宁可不续做。
        assertFalse(resumableRenameTarget(entry("OLD", null), entry("NEW", null)) { "" })
    }

    @Test
    fun `a plain value mismatch is not reported as a type conflict`() = runBlocking {
        // 原因只有在类型冲突时才给；值不同要落到“换名字”分支，不能误报成“对齐类型”。
        val source = entry("OLD", null)
        val target = entry("NEW", null)
        assertFalse(resumableRenameTarget(source, target) { it.name })
        assertNull(renameResumeBlockReason(source, target))
    }

    @Test
    fun `a value that cannot be read blocks the rename`() = runBlocking {
        val resumed = resumableRenameTarget(entry("OLD", null), entry("NEW", null)) { null }
        assertFalse(resumed)
    }
}
