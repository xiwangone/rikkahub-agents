package me.rerere.rikkahub.data.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 凭证库「导出 → 导入」往返契约测试（四种格式的对称性）。
 *
 * 为什么需要这一层：导入与导出是**两份手工维护的对称实现**（分散在 [VaultExporter] /
 * [VaultFormats] / [CredentialImporter]），任一侧改了而另一侧忘改，用户看到的现象就是
 * 「导出的东西导不回来」或「值里平白多出反斜杠」——只有把导出物再喂回导入端比对才能拦住。
 *
 * 样例值一律使用 `example-*` 假值（公开面检查会拦下密钥形态的字符串）。
 */
class CredentialImportRoundTripTest {

    private val password = "example-passphrase-0001"

    /** 覆盖：普通值 / shell 特殊字符 / 多行值 / 逗号与引号 / 结尾反斜杠。 */
    private val samples = listOf(
        VaultExporter.Quad(
            name = "EXAMPLE_API_KEY",
            plaintext = "example-api-value-0001",
            description = "示例接口密钥",
            group = "AI",
            type = CredentialType.API_KEY,
            // 非敏感元数据（白名单产出）：验证四条通道都能往返搬运
            metaJson = CredentialMeta.encode(
                mapOf("endpoint" to "https://api.example.com/v1", "header" to "Authorization"),
            ),
        ),
        VaultExporter.Quad(
            name = "EXAMPLE_SPECIAL",
            // 双引号 / 反斜杠 / 美元符 / 反引号：覆盖 load-creds.sh 双引号转义的正反两向
            plaintext = "example-a\"b\\c\$1d`e",
            description = "含 shell 特殊字符",
            group = "Git",
            type = CredentialType.API_KEY,
        ),
        VaultExporter.Quad(
            name = "EXAMPLE_MULTILINE",
            plaintext = "example-line-one\nexample-line-two\nexample-line-three",
            description = "多行值",
            group = "SSH",
            publicKey = "ssh-ed25519 example-public-key-placeholder",
            type = CredentialType.SSH_KEY,
        ),
        VaultExporter.Quad(
            name = "EXAMPLE_CSV_EDGE",
            plaintext = "example-a,b\"c",
            description = "含逗号与引号",
            group = "MCP",
            type = CredentialType.CUSTOM,
        ),
        VaultExporter.Quad(
            name = "EXAMPLE_LITERAL_DOLLAR",
            // Literal $VAR text is the secret itself; export must not expand it.
            plaintext = "prefix-\$PATH-suffix",
            description = "字面美元符",
            group = "Other",
            publicKey = "ssh-ed25519 example-public-key-placeholder",
            type = CredentialType.SSH_KEY,
        ),
        VaultExporter.Quad(
            name = "EXAMPLE_TRAILING_BACKSLASH",
            // 值的最后一个字符是反斜杠：load-creds 导出后行尾是 `\\"`，易被误判成「引号未闭合」
            plaintext = "example-trailing\\",
            description = "结尾反斜杠",
            group = "Other",
            type = CredentialType.BASIC_AUTH,
        ),
    )

    private val expected = samples.map {
        CredentialImporter.ParsedEntry(
            name = it.name,
            value = it.plaintext,
            description = it.description,
            group = it.group,
            publicKey = it.publicKey,
            type = it.type,
            metaJson = it.metaJson,
        )
    }

    @Test
    fun `vault bundle round trips`() {
        val json = VaultExporter.exportWithGroups(password, samples)
        assertSameEntries(VaultExporter.importEntries(json, password))
    }

    @Test
    fun `vault wrong password gives friendly decrypt error`() {
        val json = VaultExporter.exportWithGroups(password, samples)
        val e = assertThrows(VaultDecryptException::class.java) {
            VaultExporter.importEntries(json, "example-wrong-passphrase")
        }
        // 用户可见文案只说口令错或包损坏，不带底层加密库原始报错串
        assertTrue(e.message!!.contains("Incorrect password"))
        assertTrue(!e.message!!.contains("OpenSSL"))
    }

    @Test
    fun `vault truncated package gives friendly decrypt error`() {
        val json = VaultExporter.exportWithGroups(password, samples)
        assertThrows(VaultDecryptException::class.java) {
            VaultExporter.importEntries(json.take(json.length / 2), password)
        }
    }

    @Test
    fun `load creds round trips`() {
        assertSameEntries(CredentialImporter.parse(VaultExporter.toLoadCreds(samples)))
    }

    @Test
    fun `csv round trips`() {
        assertSameEntries(
            actual = VaultFormats.fromCsv(VaultFormats.toCsv(samples)).map { it.toParsedEntry() },
        )
    }

    @Test
    fun `bitwarden json round trips`() {
        assertSameEntries(
            actual = VaultFormats.fromBitwarden(VaultFormats.toBitwarden(samples)).map { it.toParsedEntry() },
        )
    }

    @Test
    fun `each exported payload is detected as its own format`() {
        assertEquals(
            CredentialImporter.Format.VAULT,
            CredentialImporter.detectFormat("example.vault", VaultExporter.exportWithGroups(password, samples)),
        )
        assertEquals(
            CredentialImporter.Format.LOADCREDS,
            CredentialImporter.detectFormat("example.sh", VaultExporter.toLoadCreds(samples)),
        )
        assertEquals(
            CredentialImporter.Format.CSV,
            CredentialImporter.detectFormat("example.csv", VaultFormats.toCsv(samples)),
        )
        assertEquals(
            CredentialImporter.Format.BITWARDEN,
            CredentialImporter.detectFormat("example.json", VaultFormats.toBitwarden(samples)),
        )
    }

    /**
     * 往返比对：按名对齐后逐字段比对。
     *
     * @param carriesType / @param carriesPublicKey 仅当该格式本身带「类型 / SSH 公钥」字段时为真
     *   （CSV 与 Bitwarden 无对应字段，导入后为未分类/空，由后续 [CredentialType.infer] 补全）。
     */
    /**
     * 手写 load-creds.sh 并用**单引号**包多行值（私钥）时，值必须完整收集。
     *
     * 回归背景：多行收集原先只认双引号 → 单引号值被截成第一行，
     * 导入表面上“成功”但存进去的只有首行。单引号是 shell 里唯一的无转义引号，
     * 手写私钥时最常用，必须支持。
     */
    @Test
    fun `single quoted multiline value imports whole`() {
        // 用非真实 PEM 头（公开面检查会拦下真实私钥头这类密钥形态）
        val pem = "-----BEGIN EXAMPLE KEY-----\nexample-body-line-0001\n-----END EXAMPLE KEY-----"
        val content = listOf(
            "# ===== [AI] =====",
            "# 示例私钥（单引号跨行）",
            "export EXAMPLE_PEM_KEY='-----BEGIN EXAMPLE KEY-----",
            "example-body-line-0001",
            "-----END EXAMPLE KEY-----'",
        ).joinToString("\n")

        val entries = CredentialImporter.parse(content)

        assertEquals(1, entries.size)
        assertEquals("EXAMPLE_PEM_KEY", entries[0].name)
        assertEquals(pem, entries[0].value)
    }

    @Test
    fun `load creds multiline continuation keeps indentation`() {
        val content = "export EXAMPLE_INDENTED=\"line-one\n    indented line-two  \nline-three\"\n"
        val entries = CredentialImporter.parse(content)
        assertEquals(1, entries.size)
        assertEquals("line-one\n    indented line-two  \nline-three", entries[0].value)
    }

    @Test
    fun `load creds unterminated quote fails instead of swallowing later entries`() {
        val content = listOf(
            "export EXAMPLE_BROKEN='never-closed",
            "export EXAMPLE_OK=\"example-value-0001\"",
        ).joinToString("\n")
        val e = assertThrows(IllegalArgumentException::class.java) {
            CredentialImporter.parse(content)
        }
        assertTrue(e.message!!.contains("EXAMPLE_BROKEN"))
        assertTrue(e.message!!.contains("line 1"))
    }

    @Test
    fun `null export stream is a failure not a success`() {
        assertThrows(java.io.IOException::class.java) {
            VaultFormats.writeExportBytes(null, "example".encodeToByteArray())
        }
        val out = java.io.ByteArrayOutputStream()
        VaultFormats.writeExportBytes(out, "example".encodeToByteArray())
        assertEquals("example", out.toString())
    }

    private fun assertSameEntries(
        actual: List<CredentialImporter.ParsedEntry>,
        carriesType: Boolean = true,
        carriesPublicKey: Boolean = true,
    ) {
        assertEquals("条目名集合不一致", expected.map { it.name }.toSet(), actual.map { it.name }.toSet())
        val byName = actual.associateBy { it.name }
        expected.forEach { e ->
            val a = byName.getValue(e.name)
            assertEquals("${e.name} 的 value", e.value, a.value)
            assertEquals("${e.name} 的 description", e.description, a.description)
            assertEquals("${e.name} 的 group", e.group, a.group)
            if (carriesPublicKey) assertEquals("${e.name} 的 publicKey", e.publicKey, a.publicKey)
            if (carriesType) assertEquals("${e.name} 的 type", e.type, a.type)
            // 元数据也必须往返（批 B 的验收点）；空 meta 同样比对
            assertEquals("${e.name} 的 metaJson", e.metaJson, a.metaJson)
        }
    }
}
