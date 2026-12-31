package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.workspace.sandbox.SandboxConfig
import me.rerere.workspace.sandbox.SandboxProviderType
import me.rerere.workspace.ssh.SshAuthType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceManageToolsTest {

    @Test
    fun `create ssh draft requires core fields and vault reference`() {
        val draft = sshWorkspaceDraftFromParams(
            buildJsonObject {
                put("name", "eos")
                put("host", "example.com")
                put("username", "root")
                put("remote_dir", "/root/work")
                put("auth_type", "private_key")
                put("private_key_ref", "\$\$EOS_KEY")
            },
            existingName = null,
            existing = null,
        )
        assertEquals("eos", draft.name)
        assertEquals(22, draft.port)
        assertEquals("\$\$EOS_KEY", draft.privateKeyRef)
    }

    @Test
    fun `plaintext credential reference is rejected`() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            sshWorkspaceDraftFromParams(
                buildJsonObject {
                    put("name", "eos")
                    put("host", "example.com")
                    put("username", "root")
                    put("remote_dir", "/root/work")
                    put("password_ref", "hunter2")
                },
                existingName = null,
                existing = null,
            )
        }
        assertTrue(e.message!!.contains("vault reference"))
    }

    @Test
    fun `partial edit keeps stored ssh values`() {
        val existing = SshWorkspaceSettings(
            host = "old.example.com",
            port = 2200,
            username = "deploy",
            authType = SshAuthType.PRIVATE_KEY,
            remoteDir = "/srv/work",
            privateKeyRef = "\$\$OLD_KEY",
        )
        val draft = sshWorkspaceDraftFromParams(
            buildJsonObject { put("remote_dir", "/srv/other") },
            existingName = "eos",
            existing = existing,
        )
        assertEquals("old.example.com", draft.host)
        assertEquals(2200, draft.port)
        assertEquals("/srv/other", draft.remoteDir)
        // 省略引用传空串，仓储层沿用已存引用
        assertEquals("", draft.privateKeyRef)
    }

    @Test
    fun `create cloud sandbox config validates reference`() {
        val config = sandboxConfigFromParams(
            buildJsonObject {
                put("provider_type", "e2b")
                put("api_key_ref", "\$\$E2B_KEY")
                put("declared_ports", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(8080)) })
            },
            existing = null,
        )
        assertEquals(SandboxProviderType.E2B, config.providerType)
        assertEquals(listOf(8080), config.declaredPorts)
    }

    @Test
    fun `plaintext sandbox key is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            sandboxConfigFromParams(
                buildJsonObject {
                    put("provider_type", "e2b")
                    put("api_key_ref", "sk-plain")
                },
                existing = null,
            )
        }
    }

    @Test
    fun `sandbox provider type cannot change on edit`() {
        val existing = SandboxConfig(
            providerType = SandboxProviderType.E2B,
            apiKeyRef = "\$\$E2B_KEY",
        )
        assertThrows(IllegalArgumentException::class.java) {
            sandboxConfigFromParams(
                buildJsonObject { put("provider_type", "custom") },
                existing = existing,
            )
        }
    }

    @Test
    fun `sandbox partial edit keeps endpoint and reference`() {
        val existing = SandboxConfig(
            providerType = SandboxProviderType.CUSTOM,
            endpoint = "https://sandbox.example.com",
            apiKeyRef = "\$\$SB_KEY",
            idleTimeoutSeconds = 600,
        )
        val config = sandboxConfigFromParams(
            buildJsonObject { put("template", "base-v2") },
            existing = existing,
        )
        assertEquals("https://sandbox.example.com", config.endpoint)
        assertEquals("\$\$SB_KEY", config.apiKeyRef)
        assertEquals(600, config.idleTimeoutSeconds)
        assertEquals("base-v2", config.template)
    }

    @Test
    fun `manage tools are per-call approval`() {
        listOf("save_remote_workspace", "save_sandbox_workspace", "delete_workspace").forEach { name ->
            assertTrue(name, ToolApprovalDefaults.requiresApproval(name))
            assertTrue(name, !ToolApprovalDefaults.allowsAlwaysAllow(name))
        }
    }
}
