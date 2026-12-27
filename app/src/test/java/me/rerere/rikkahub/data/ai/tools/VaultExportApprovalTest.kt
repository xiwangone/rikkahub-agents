package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.vault.VAULT_EXPORT_FILE_MODE
import me.rerere.rikkahub.data.vault.prepareVaultExportApprovalInput
import me.rerere.rikkahub.data.vault.vaultExportDefaultRelativePath
import me.rerere.rikkahub.data.vault.writeVaultExportFile
import me.rerere.rikkahub.ui.components.message.tools.vaultExportApprovalDetails
import me.rerere.rikkahub.ui.components.message.tools.vaultExportSafeArguments
import me.rerere.workspace.WorkspaceStorageArea
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class VaultExportApprovalTest {
    @Test fun encryptedDefaultPathUsesJsonSuffix() {
        assertEquals("tmp/load-creds-export.vault.json", vaultExportDefaultRelativePath("encrypted"))
        assertEquals("tmp/load-creds-export.sh", vaultExportDefaultRelativePath("script"))
        assertEquals("tmp/load-creds-export.sh", vaultExportDefaultRelativePath(""))
    }
    @get:Rule
    val tempFolder = TemporaryFolder()
    private var harness: TestWorkspaceRepository? = null

    @After
    fun tearDown() {
        harness?.close()
    }

    @Test
    fun `approval summary shows resolved workspace path without credential values`() = runBlocking {
        val workspaceId = "synthetic-vault-workspace"
        harness = newTestWorkspaceRepository(
            baseDir = tempFolder.newFolder("workspace-base"),
            dao = listBackedWorkspaceDao(
                listOf(WorkspaceEntity(id = workspaceId, name = "Synthetic Vault", root = "default", createdAt = 1, updatedAt = 1)),
            ),
            context = RuntimeEnvironment.getApplication(),
        )
        val secretCanary = "NEVER_SHOW_SYNTHETIC_CREDENTIAL_VALUE"
        val raw = buildJsonObject {
            put("ttl_hours", 1)
            put("credential_value", secretCanary)
        }
        val prepared = prepareVaultExportApprovalInput(
            harness!!.repository,
            raw,
            "tmp/vault-env.sh",
        ) as me.rerere.ai.core.ToolApprovalPreparation.Prepared
        val expectedPath = harness!!.repository.layout(workspaceId)!!
            .absolutePath(WorkspaceStorageArea.FILES, "tmp/vault-env.sh")
        val details = vaultExportApprovalDetails("vault_export_env", prepared.input)!!
        assertEquals("Synthetic Vault", details.targetWorkspaceName)
        assertEquals(expectedPath, details.targetPath)
        assertFalse(details.toString().contains(secretCanary))
        val loadCredsRaw = buildJsonObject {
            put("workspace", "Synthetic Vault#syntheti")
            put("credential_value", secretCanary)
        }
        val loadCredsPrepared = prepareVaultExportApprovalInput(
            harness!!.repository,
            loadCredsRaw,
            "tmp/load-creds-export.sh",
        ) as me.rerere.ai.core.ToolApprovalPreparation.Prepared
        val expectedLoadCredsPath = harness!!.repository.layout(workspaceId)!!
            .absolutePath(WorkspaceStorageArea.FILES, "tmp/load-creds-export.sh")
        val loadCredsDetails = vaultExportApprovalDetails("vault_export_loadcreds", loadCredsPrepared.input)!!
        assertEquals("Synthetic Vault", loadCredsDetails.targetWorkspaceName)
        assertEquals(expectedLoadCredsPath, loadCredsDetails.targetPath)
        assertFalse(loadCredsDetails.toString().contains(secretCanary))
        val safeArguments = vaultExportSafeArguments("vault_export_env", raw)!!
        assertFalse(safeArguments.toString().contains(secretCanary))
        assertFalse(safeArguments.toString().contains("credential_value"))
        val loadCredsSafeArguments = vaultExportSafeArguments("vault_export_loadcreds", loadCredsRaw)!!
        assertFalse(loadCredsSafeArguments.toString().contains(secretCanary))
        assertFalse(loadCredsSafeArguments.toString().contains("credential_value"))
        assertEquals("600", VAULT_EXPORT_FILE_MODE)
    }

    @Test
    fun `both export writers receive explicit 0600 mode`() = runBlocking {
        var observedId: String? = null
        var observedPath: String? = null
        var observedContent: String? = null
        var observedOverwrite: Boolean? = null
        var observedMode: String? = null
        writeVaultExportFile("synthetic-id", "/synthetic/remote/tmp/export.sh", "synthetic") { id, path, content, overwrite, mode ->
            observedId = id
            observedPath = path
            observedContent = content
            observedOverwrite = overwrite
            observedMode = mode
        }
        assertEquals("synthetic-id", observedId)
        assertEquals("/synthetic/remote/tmp/export.sh", observedPath)
        assertEquals("synthetic", observedContent)
        assertEquals(true, observedOverwrite)
        assertEquals("600", observedMode)
    }
}
