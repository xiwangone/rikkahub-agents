package me.rerere.rikkahub.data.vault

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.util.zip.ZipInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultFileCredentialTest {

    private fun ok(outcome: VaultFileCredential.ParseOutcome): VaultFileCredential.ParsedFile {
        assertTrue("expected Ok, got $outcome", outcome is VaultFileCredential.ParseOutcome.Ok)
        return (outcome as VaultFileCredential.ParseOutcome.Ok).file
    }

    private fun rejected(
        outcome: VaultFileCredential.ParseOutcome,
    ): VaultFileCredential.ParseOutcome.Rejected {
        assertTrue("expected Rejected, got $outcome", outcome is VaultFileCredential.ParseOutcome.Rejected)
        return outcome as VaultFileCredential.ParseOutcome.Rejected
    }

    @Test
    fun `pem certificate parses with notAfter and roundtrips bytes`() {
        val generated = X509KeyGenerator.generate(X509KeyGenerator.Kind.SELF_SIGNED_CERTIFICATE, "CN=test")
        val bytes = generated.publicText.toByteArray()
        val file = ok(VaultFileCredential.parse("cert.pem", bytes))
        assertEquals(VaultFileCredential.Kind.CERTIFICATE, file.kind)
        assertNotNull(file.notAfterMs)
        assertTrue((file.notAfterMs ?: 0L) > System.currentTimeMillis())
        assertArrayEquals(bytes, VaultFileCredential.decodeValue(file.encodeValue()))
        assertEquals(CredentialType.FILE, CredentialType.infer("MY_CERT", file.encodeValue()))
        assertEquals("certificate", file.meta()["file_kind"])
    }

    @Test
    fun `pem private key and csr parse`() {
        val generated = X509KeyGenerator.generate(X509KeyGenerator.Kind.CSR, "CN=test")
        val key = ok(VaultFileCredential.parse("key.pem", generated.privateKeyPem.toByteArray()))
        assertEquals(VaultFileCredential.Kind.PRIVATE_KEY, key.kind)
        val csr = ok(VaultFileCredential.parse("req.csr", generated.publicText.toByteArray()))
        assertEquals(VaultFileCredential.Kind.CSR, csr.kind)
    }

    @Test
    fun `cert chain counts multiple certificates`() {
        val a = X509KeyGenerator.generate(X509KeyGenerator.Kind.SELF_SIGNED_CERTIFICATE, "CN=a")
        val b = X509KeyGenerator.generate(X509KeyGenerator.Kind.SELF_SIGNED_CERTIFICATE, "CN=b")
        val file = ok(
            VaultFileCredential.parse("chain.pem", (a.publicText + b.publicText).toByteArray()),
        )
        assertEquals(VaultFileCredential.Kind.CERT_CHAIN, file.kind)
    }

    @Test
    fun `malformed pem rejected`() {
        val outcome = VaultFileCredential.parse(
            "bad.pem",
            "-----BEGIN CERTIFICATE-----\nnot-base64!!\n-----END CERTIFICATE-----\n".toByteArray(),
        )
        assertEquals(VaultFileCredential.RejectCode.MALFORMED, rejected(outcome).code)
    }

    @Test
    fun `kubeconfig yaml validates structure`() {
        val yaml = """
            apiVersion: v1
            kind: Config
            clusters:
            - cluster: {server: https://127.0.0.1:6443}
              name: local
            contexts:
            - context: {cluster: local, user: admin}
              name: local
            users:
            - name: admin
              user: {token: abc}
        """.trimIndent()
        val file = ok(VaultFileCredential.parse("config", yaml.toByteArray()))
        assertEquals(VaultFileCredential.Kind.KUBECONFIG, file.kind)
        assertEquals("KUBECONFIG", VaultFileExportFormat.envVarName(file.kind))
    }

    @Test
    fun `cloud credentials json recognized, arbitrary json rejected as unrecognized`() {
        val gcp = """{"type":"service_account","private_key":"-----BEGIN PRIVATE KEY-----\nx\n-----END PRIVATE KEY-----\n","client_email":"a@b.iam.gserviceaccount.com"}""" // ALLOW-FAKE-SECRET
        val file = ok(VaultFileCredential.parse("sa.json", gcp.toByteArray()))
        assertEquals(VaultFileCredential.Kind.CLOUD_CREDENTIALS, file.kind)
        assertEquals(
            "GOOGLE_APPLICATION_CREDENTIALS",
            VaultFileExportFormat.envVarName(file.kind),
        )
        val other = VaultFileCredential.parse("x.json", """{"hello":"world"}""".toByteArray())
        assertEquals(VaultFileCredential.RejectCode.UNRECOGNIZED, rejected(other).code)
    }

    @Test
    fun `pkcs12 empty password store parses`() {
        val store = KeyStore.getInstance("PKCS12")
        store.load(null, null)
        val out = ByteArrayOutputStream()
        store.store(out, CharArray(0))
        val file = ok(VaultFileCredential.parse("bundle.p12", out.toByteArray()))
        assertEquals(VaultFileCredential.Kind.PKCS12, file.kind)
        assertArrayEquals(out.toByteArray(), VaultFileCredential.decodeValue(file.encodeValue()))
    }

    @Test
    fun `empty and oversized rejected`() {
        assertEquals(
            VaultFileCredential.RejectCode.EMPTY,
            rejected(VaultFileCredential.parse("a.pem", ByteArray(0))).code,
        )
        assertEquals(
            VaultFileCredential.RejectCode.TOO_LARGE,
            rejected(
                VaultFileCredential.parse("a.pem", ByteArray(VaultFileCredential.MAX_FILE_BYTES + 1)),
            ).code,
        )
    }

    @Test
    fun `env var override validated`() {
        assertEquals(
            "MY_KUBE",
            VaultFileExportFormat.envVarName(VaultFileCredential.Kind.KUBECONFIG, "my_kube"),
        )
        assertNull(VaultFileExportFormat.envVarName(VaultFileCredential.Kind.KUBECONFIG, "1BAD"))
        assertNull(VaultFileExportFormat.envVarName(VaultFileCredential.Kind.KUBECONFIG, "BAD-NAME"))
    }

    @Test
    fun `export zip contains original file and metadata markdown`() {
        val meta = mapOf(
            "file_name" to "cert.pem",
            "file_kind" to "certificate",
            "file_size" to "3",
            "file_not_after" to "1893456000000",
        )
        val md = VaultFileExportFormat.metadataMarkdown(
            entryName = "MY_CERT",
            description = "test cert",
            type = CredentialType.FILE,
            meta = meta,
            exportedAtMs = 1767225600000,
        )
        assertTrue(md.contains("MY_CERT"))
        assertTrue(md.contains("test cert"))
        assertTrue(md.contains("cert.pem"))
        assertTrue(md.contains("2030-01-01"))
        val zip = VaultFileExportFormat.exportZipBytes("cert.pem", byteArrayOf(1, 2, 3), md)
        val names = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zip)).use { input ->
            var entry = input.nextEntry
            while (entry != null) {
                names += entry.name
                entry = input.nextEntry
            }
        }
        assertEquals(listOf("cert.pem", "cert.pem.md"), names)
    }

    @Test
    fun `full export formats roundtrip file value and meta`() {
        val generated = X509KeyGenerator.generate(X509KeyGenerator.Kind.SELF_SIGNED_CERTIFICATE, "CN=rt")
        val file = ok(VaultFileCredential.parse("cert.pem", generated.publicText.toByteArray()))
        val quad = VaultExporter.Quad(
            name = "MY_CERT",
            plaintext = file.encodeValue(),
            description = "roundtrip",
            group = "Other",
            type = CredentialType.FILE,
            metaJson = CredentialMeta.encode(file.meta()),
        )
        // .vault
        val vaultJson = VaultExporter.exportWithGroups("pass-1234", listOf(quad))
        val fromVault = VaultExporter.importEntries(vaultJson, "pass-1234").single()
        assertEquals(quad.plaintext, fromVault.value)
        assertEquals(CredentialType.FILE, fromVault.type)
        assertEquals("cert.pem", CredentialMeta.decode(fromVault.metaJson)["file_name"])
        // load-creds.sh
        val script = VaultExporter.toLoadCreds(listOf(quad))
        val fromScript = CredentialImporter.parse(script).single()
        assertEquals(quad.plaintext, fromScript.value)
        assertEquals(CredentialType.FILE, fromScript.type)
        // CSV（无类型列，靠值标记 + meta 还原）
        val csv = VaultFormats.toCsv(listOf(quad))
        val fromCsv = VaultFormats.fromCsv(csv).single().toParsedEntry()
        assertEquals(quad.plaintext, fromCsv.value)
        assertEquals(
            CredentialType.FILE,
            CredentialType.infer(fromCsv.name, fromCsv.value),
        )
        assertEquals("certificate", CredentialMeta.decode(fromCsv.metaJson)["file_kind"])
    }

    @Test
    fun `delete path guard only allows injection dir files`() {
        val id = "123e4567-e89b-12d3-a456-426614174000"
        // 新形态：导出 ID 目录 + 原文件名；旧形态存量导出仍可删。
        assertTrue(isVaultFileExportRelativePath("tmp/vault-files/$id/cert.pem"))
        assertTrue(isVaultFileExportRelativePath("tmp/vault-files/cert.pem"))
        assertTrue(!isVaultFileExportRelativePath("tmp/vault-files/../secret"))
        assertTrue(!isVaultFileExportRelativePath("tmp/vault-files/sub/cert.pem"))
        assertTrue(!isVaultFileExportRelativePath("tmp/vault-files/$id/../secret"))
        assertTrue(!isVaultFileExportRelativePath("tmp/other.txt"))
        assertTrue(!isVaultFileExportRelativePath("/etc/passwd"))
        assertEquals(
            "tmp/vault-files/$id/cert.pem",
            vaultFileExportRelativePath("../cert.pem", id),
        )
    }

    @Test
    fun `same basename exports get independent directories`() {
        val first = vaultFileExportRelativePath("config")
        val second = vaultFileExportRelativePath("config")
        assertTrue(first != second)
        assertTrue(first.endsWith("/config"))
        assertTrue(second.endsWith("/config"))
        assertTrue(isVaultFileExportRelativePath(first))
        assertTrue(isVaultFileExportRelativePath(second))
    }

    @Test
    fun `approved path recovers the export relative path`() {
        val id = "123e4567-e89b-12d3-a456-426614174000"
        assertEquals(
            "tmp/vault-files/$id/config",
            vaultFileExportRelativePathFromApprovedPath(
                "/workspace/tmp/vault-files/$id/config",
                "config",
            ),
        )
        // basename 与当前建议名不一致（审批后元数据被改）或形态不符：不回收。
        assertEquals(
            null,
            vaultFileExportRelativePathFromApprovedPath(
                "/workspace/tmp/vault-files/$id/config",
                "other.pem",
            ),
        )
        assertEquals(
            null,
            vaultFileExportRelativePathFromApprovedPath("/workspace/tmp/other/config", "config"),
        )
        assertEquals(null, vaultFileExportRelativePathFromApprovedPath(null, "config"))
    }

    @Test
    fun `gcp authorized user converts to refresh token`() {
        val json = "{\"type\":\"authorized_user\",\"client_id\":\"cid\"," +
            "\"client_secret\":\"cs\",\"refresh_token\":\"rt\",\"quota_project_id\":\"proj\"}" // ALLOW-FAKE-SECRET
        val file = ok(VaultFileCredential.parse("adc.json", json.toByteArray()))
        assertEquals(CredentialType.OAUTH2_REFRESH, file.suggestedType)
        assertEquals("cid", file.meta()["client_id"])
        assertEquals("proj", file.meta()["project_id"])
        assertTrue(file.suggestedValue.orEmpty().contains("refresh_token"))
    }

    @Test
    fun `gcp external and impersonated recognized`() {
        val ext = "{\"type\":\"external_account\",\"audience\":\"//iam.googleapis.com/x\"}" // ALLOW-FAKE-SECRET
        assertEquals(
            VaultFileCredential.Kind.CLOUD_CREDENTIALS,
            ok(VaultFileCredential.parse("ext.json", ext.toByteArray())).kind,
        )
        val imp = "{\"type\":\"impersonated_service_account\"," +
            "\"service_account_impersonation_url\":\"https://iamcredentials.googleapis.com/v1/x\"}" // ALLOW-FAKE-SECRET
        assertEquals(
            VaultFileCredential.Kind.CLOUD_CREDENTIALS,
            ok(VaultFileCredential.parse("imp.json", imp.toByteArray())).kind,
        )
    }

}
