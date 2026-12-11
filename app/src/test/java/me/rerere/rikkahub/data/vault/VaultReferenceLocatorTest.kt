package me.rerere.rikkahub.data.vault

import kotlinx.coroutines.runBlocking
import me.rerere.asr.ASRProviderSetting
import me.rerere.mediagen.provider.MediaGenerationCustomHeader
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.data.db.dao.SshHostDao
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 引用匹配的边界契约。
 *
 * 这是"安全改名/删除"的判断依据：**误报**会让用户以为有引用而不敢改；
 * **漏报**会让改名切断真实引用。因此前缀相似的场景必须钉死。
 */
class VaultReferenceLocatorTest {

    @Test
    fun `providerSecrets includes model provider overwrite references`() {
        val openAi = me.rerere.ai.provider.ProviderSetting.OpenAI(
            models = listOf(
                me.rerere.ai.provider.Model(
                    modelId = "m1",
                    providerOverwrite = me.rerere.ai.provider.ProviderSetting.OpenAI(apiKey = "\$\$EP_NAME"),
                ),
            ),
        )
        assertTrue(VaultReferenceLocator.mentions(VaultReferenceLocator.providerSecrets(openAi), "EP_NAME"))
    }

    @Test
    fun `providerSecrets includes baseUrl so endpoint references are found`() {
        // baseUrl 可为 $$名字.endpoint：查不到它，改名前预检会漏报、失效引用检查会漏报
        val openAi = me.rerere.ai.provider.ProviderSetting.OpenAI(baseUrl = "\$\$EP_NAME.endpoint")
        assertTrue(VaultReferenceLocator.mentions(VaultReferenceLocator.providerSecrets(openAi), "EP_NAME"))
        val backend = me.rerere.ai.provider.ProviderSetting.Backend(baseUrl = "\$\$EP_NAME.endpoint")
        assertTrue(VaultReferenceLocator.mentions(VaultReferenceLocator.providerSecrets(backend), "EP_NAME"))
        val plain = me.rerere.ai.provider.ProviderSetting.OpenAI(baseUrl = "https://api.example.com/v1")
        assertFalse(VaultReferenceLocator.mentions(VaultReferenceLocator.providerSecrets(plain), "EP_NAME"))
    }

    @Test
    fun `matches exact reference in a header value`() {
        assertTrue(VaultReferenceLocator.mentions("Bearer \$\$GITHUB_TOKEN", "GITHUB_TOKEN"))
    }

    @Test
    fun `matches when reference is the whole value`() {
        assertTrue(VaultReferenceLocator.mentions("\$\$OPENAI_API_KEY", "OPENAI_API_KEY"))
    }

    @Test
    fun `does not match a longer name sharing the prefix`() {
        // `$$GITHUB_TOKEN` 不应被判定为引用了 `GITHUB_TOKEN` 之外的更长名字
        assertFalse(VaultReferenceLocator.mentions("\$\$GITHUB_TOKEN_1", "GITHUB_TOKEN"))
    }

    @Test
    fun `does not match plain text without the prefix`() {
        assertFalse(VaultReferenceLocator.mentions("GITHUB_TOKEN", "GITHUB_TOKEN"))
    }

    @Test
    fun `blank inputs never match`() {
        assertFalse(VaultReferenceLocator.mentions("", "GITHUB_TOKEN"))
        assertFalse(VaultReferenceLocator.mentions("\$\$GITHUB_TOKEN", ""))
    }

    @Test
    fun `matches inside a multi-value list`() {
        assertTrue(VaultReferenceLocator.mentions("\$\$KEY_A,\$\$KEY_B", "KEY_B"))
        assertFalse(VaultReferenceLocator.mentions("\$\$KEY_A,\$\$KEY_B", "KEY_C"))
    }

    // ---------- 字段引用（`$$名字.字段`）：反查要认得，否则改名/删除会漏报 ----------

    @Test
    fun `matches a credential referenced by field`() {
        // 改名前的反查若漏掉 `$$MY_S3.access_key_id`，改完名这处就静默失效了
        assertTrue(VaultReferenceLocator.mentions("\$\$MY_S3.access_key_id", "MY_S3"))
        assertTrue(VaultReferenceLocator.mentions("Bearer \$\$MY_S3.custom.平台", "MY_S3"))
    }

    @Test
    fun `does not attribute a field reference to a longer name sharing the prefix`() {
        assertFalse(VaultReferenceLocator.mentions("\$\$MY_S3.access_key_id", "MY_S3_ACCESS"))
        assertFalse(VaultReferenceLocator.mentions("\$\$MY_S3.access_key_id", "OTHER_KEY"))
    }

    @Test
    fun `still matches when the whole dotted string is itself a stored name`() {
        // 历史带点名字（整名优先容错）：反查同样认得这个整串，两处口径一致
        assertTrue(VaultReferenceLocator.mentions("\$\$MY_S3.access_key_id", "MY_S3.access_key_id"))
    }

    @Test
    fun `new provider credential fields participate in vault reference lookup`() {
        val ref = "\$\$SYNTHETIC_KEY"
        assertTrue(VaultReferenceLocator.mentions(
            VaultReferenceLocator.mediaSecrets(MediaGenerationProviderSetting.OpenAI(apiKey = ref)),
            "SYNTHETIC_KEY",
        ))
        assertTrue(VaultReferenceLocator.mentions(
            VaultReferenceLocator.mediaSecrets(
                MediaGenerationProviderSetting.OpenAI(
                    apiKey = "plain-key",
                    customHeaders = listOf(MediaGenerationCustomHeader("X-Proxy-Token", ref)),
                ),
            ),
            "SYNTHETIC_KEY",
        ))
        assertTrue(VaultReferenceLocator.mentions(
            VaultReferenceLocator.searchSecrets(SearchServiceOptions.TavilyOptions(apiKey = ref)),
            "SYNTHETIC_KEY",
        ))
        assertTrue(VaultReferenceLocator.mentions(
            VaultReferenceLocator.searchSecrets(SearchServiceOptions.SearXNGOptions(password = ref)),
            "SYNTHETIC_KEY",
        ))
        assertTrue(VaultReferenceLocator.mentions(
            VaultReferenceLocator.asrSecrets(ASRProviderSetting.Step(apiKey = ref)),
            "SYNTHETIC_KEY",
        ))
        assertTrue(VaultReferenceLocator.mentions(
            VaultReferenceLocator.ttsSecrets(TTSProviderSetting.OpenAI(apiKey = ref)),
            "SYNTHETIC_KEY",
        ))
    }

    // ---------- 已保存 SSH 主机：certificate 字段同样参与引用反查与悬空检查 ----------

    private fun sshHostDaoWith(vararg hosts: SshHostEntity): SshHostDao = object : SshHostDao {
        override suspend fun getAll(): List<SshHostEntity> = hosts.toList()
        override suspend fun getByName(name: String): SshHostEntity? = hosts.find { it.name == name }
        override suspend fun getById(id: String): SshHostEntity? = hosts.find { it.id == id }
        override suspend fun getByHost(host: String): SshHostEntity? = hosts.find { it.host == host }
        override suspend fun getByHostAndPort(host: String, port: Int): SshHostEntity? =
            hosts.find { it.host == host && it.port == port }
        override suspend fun recordConnectionResult(name: String, atMs: Long, address: String, ok: Boolean): Int = 0
        override suspend fun upsert(host: SshHostEntity) = Unit
        override suspend fun deleteByName(name: String): Int = 0
    }

    private fun sshHost(
        name: String = "host-1",
        certificate: String? = null,
        vaultCertificateRef: String? = null,
    ) = SshHostEntity(
        name = name,
        host = "example.com",
        user = "root",
        createdAtMs = 0L,
        certificate = certificate,
        vaultCertificateRef = vaultCertificateRef,
    )

    @Test
    fun `findSshHostCredentialReferences finds a certificate text reference`() = runBlocking {
        val repository = SshHostRepository(sshHostDaoWith(sshHost(certificate = "\$\$OLD_NAME")))
        val hits = findSshHostCredentialReferences("OLD_NAME", repository)
        assertEquals(listOf("SSH host: host-1 (certificate)"), hits)
    }

    @Test
    fun `findSshHostCredentialReferences finds a vault certificate reference`() = runBlocking {
        val repository = SshHostRepository(sshHostDaoWith(sshHost(vaultCertificateRef = "OLD_NAME")))
        val hits = findSshHostCredentialReferences("OLD_NAME", repository)
        assertEquals(listOf("SSH host: host-1 (Vault certificate reference)"), hits)
    }

    @Test
    fun `findSshHostCredentialReferences ignores a certificate naming another credential`() = runBlocking {
        val repository = SshHostRepository(sshHostDaoWith(sshHost(certificate = "\$\$OTHER_NAME")))
        assertTrue(findSshHostCredentialReferences("OLD_NAME", repository).isEmpty())
    }

    @Test
    fun `danglingSshHostIssues reports a dangling certificate reference`() {
        val issues = danglingSshHostIssues(sshHost(certificate = "\$\$MISSING"), known = emptySet())
        assertEquals(listOf("SSH host: host-1 certificate → \$\$MISSING(not in vault)"), issues)
    }

    @Test
    fun `danglingSshHostIssues reports a dangling vault certificate reference`() {
        val issues = danglingSshHostIssues(sshHost(vaultCertificateRef = "MISSING"), known = emptySet())
        assertEquals(listOf("SSH host: host-1 → MISSING(not in vault)"), issues)
    }

    @Test
    fun `danglingSshHostIssues stays silent when the certificate reference exists`() {
        val host = sshHost(certificate = "\$\$OLD_NAME", vaultCertificateRef = "OLD_NAME")
        assertTrue(danglingSshHostIssues(host, known = setOf("OLD_NAME")).isEmpty())
    }
}
