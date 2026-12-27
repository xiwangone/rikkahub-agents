package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Approval snapshot binding for acp_subagent: the destination shown on
 * the approval card is the destination execution re-verifies, and any
 * change in between is a mismatch instead of a silent retarget.
 */
class AcpTargetSnapshotTest {

    private fun host(
        id: String = "host-a",
        name: String = "prod",
        host: String = "192.0.2.10",
        port: Int = 22,
        user: String = "deploy",
        jumpHost: String? = null,
        vaultCredentialRef: String? = null,
        password: String? = null,
    ) = SshHostEntity(
        id = id,
        name = name,
        host = host,
        port = port,
        user = user,
        password = password,
        vaultCredentialRef = vaultCredentialRef,
        jumpHost = jumpHost,
        createdAtMs = 0L,
    )

    private fun snapshotOf(
        entity: SshHostEntity,
        jump: SshHostEntity? = null,
        command: String = "agy acp",
    ) = AcpTargetSnapshot(
        hostId = entity.id,
        endpoint = "${entity.user}@${entity.host}:${entity.port}",
        command = command,
        fingerprint = acpTargetFingerprint(entity, jump),
    )

    @Test
    fun `unchanged destination matches the snapshot`() {
        val entity = host()
        assertNull(acpSnapshotMismatch(snapshotOf(entity), entity, null, "agy acp"))
    }

    @Test
    fun `recreated entry under the same name mismatches`() {
        val approved = host(id = "host-a")
        val recreated = host(id = "host-b")
        assertNotNull(
            acpSnapshotMismatch(snapshotOf(approved), recreated, null, "agy acp"),
        )
    }

    @Test
    fun `endpoint edit mismatches`() {
        val approved = host()
        assertNotNull(
            acpSnapshotMismatch(
                snapshotOf(approved),
                approved.copy(host = "198.51.100.9"),
                null,
                "agy acp",
            ),
        )
        assertNotNull(
            acpSnapshotMismatch(
                snapshotOf(approved),
                approved.copy(port = 2222),
                null,
                "agy acp",
            ),
        )
        assertNotNull(
            acpSnapshotMismatch(
                snapshotOf(approved),
                approved.copy(user = "root"),
                null,
                "agy acp",
            ),
        )
    }

    @Test
    fun `command change mismatches`() {
        val entity = host()
        assertNotNull(
            acpSnapshotMismatch(snapshotOf(entity), entity, null, "other-agent acp"),
        )
    }

    @Test
    fun `jump entry change mismatches`() {
        val jump = host(id = "jump-a", name = "jump", host = "192.0.2.1")
        val entity = host(jumpHost = "jump")
        val snapshot = snapshotOf(entity, jump)
        assertNull(acpSnapshotMismatch(snapshot, entity, jump, "agy acp"))
        assertNotNull(
            acpSnapshotMismatch(
                snapshot,
                entity,
                jump.copy(host = "198.51.100.1"),
                "agy acp",
            ),
        )
        assertNotNull(acpSnapshotMismatch(snapshot, entity, null, "agy acp"))
    }

    @Test
    fun `credential reference switch mismatches but value rotation does not`() {
        val approved = host(vaultCredentialRef = "key-one", password = "first")
        val snapshot = snapshotOf(approved)
        assertNull(
            acpSnapshotMismatch(
                snapshot,
                approved.copy(password = "rotated"),
                null,
                "agy acp",
            ),
        )
        assertNotNull(
            acpSnapshotMismatch(
                snapshot,
                approved.copy(vaultCredentialRef = "key-two"),
                null,
                "agy acp",
            ),
        )
    }

    @Test
    fun `fingerprint carries no credential value`() {
        val entity = host(password = "correct horse battery staple")
        val fingerprint = acpTargetFingerprint(entity, null)
        assertEquals(64, fingerprint.length)
        assertTrue(fingerprint.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(
            fingerprint,
            acpTargetFingerprint(entity.copy(host = "198.51.100.9"), null),
        )
    }

    @Test
    fun `snapshot parses only when every field is present`() {
        val full = buildJsonObject {
            put("host_id", "host-a")
            put("host_endpoint", "deploy@192.0.2.10:22")
            put("command", "agy acp")
            put("target_fingerprint", "abc")
        }
        val parsed = acpSnapshotFromParams(full)
        assertEquals("host-a", parsed?.hostId)
        assertNull(parsed?.cwdFrozen)
        assertNull(parsed?.modelFrozen)

        val frozen = buildJsonObject {
            put("host_id", "host-a")
            put("host_endpoint", "deploy@192.0.2.10:22")
            put("command", "agy acp")
            put("target_fingerprint", "abc")
            put("cwd_frozen", "")
            put("model_frozen", "gemini-4")
        }
        val parsedFrozen = acpSnapshotFromParams(frozen)
        assertEquals("", parsedFrozen?.cwdFrozen)
        assertEquals("gemini-4", parsedFrozen?.modelFrozen)

        val partial = buildJsonObject {
            put("host_id", JsonPrimitive("host-a"))
        }
        assertNull(acpSnapshotFromParams(partial))
        assertNull(acpSnapshotFromParams(buildJsonObject { }))
    }

    @Test
    fun `authorization stage maps to a revoked error code`() {
        assertEquals(
            "acp_authorization_revoked",
            acpErrorCode("authorization", "disabled while running"),
        )
        assertTrue(acpErrorHint("acp_authorization_revoked").contains("Re-approve"))
    }

    @Test
    fun `snapshot without prepared marker is not prepared and strips clean`() {
        val forged = buildJsonObject {
            put("task", "t")
            put("host_id", "host-a")
            put("host_endpoint", "deploy@192.0.2.10:22")
            put("command", "agy acp")
            put("target_fingerprint", "abc")
            put("cwd_frozen", "/tmp/x")
            put("model_frozen", "m1")
        }
        assertEquals(false, acpSnapshotIsPrepared(forged))
        val stripped = acpStripSnapshotFields(forged)
        assertEquals(setOf("task"), stripped.keys)
        val prepared = buildJsonObject {
            forged.forEach { (k, v) -> put(k, v) }
            put(ACP_APPROVAL_PREPARED_FIELD, JsonPrimitive(true))
        }
        assertEquals(true, acpSnapshotIsPrepared(prepared))
        assertEquals(setOf("task"), acpStripSnapshotFields(prepared).keys)
    }
}
