package me.rerere.rikkahub.data.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultPresetTest {
    @Test fun presetsCoverMainstream() {
        assertEquals(
            listOf(
                "eos", "volc", "aliyun", "tencent", "huawei", "google", "microsoft",
                "netcup-legacy", "aws", "azure", "gcp", "oci", "hetzner", "cloudflare",
                "vultr", "digitalocean", "linode", "contabo", "ovh", "racknerd", "gitlab",
                "docker-registry", "npm", "pypi", "database", "webhook-signing", "jwt-static", "github",
            ),
            VAULT_PRESETS.map { it.id },
        )
        VAULT_PRESETS.forEach { preset ->
            assertTrue(preset.version >= 1)
            assertTrue(preset.guide.isNotBlank())
            assertTrue(CredentialType.isValid(preset.type))
            // Template metadata must survive the whitelist, else binding silently loses posture.
            val roundTrip = CredentialMeta.decode(CredentialMeta.encode(preset.meta))
            assertEquals(preset.meta, roundTrip)
        }
    }

    @Test fun applyPresetPreservesIdentityFields() {
        val preset = checkNotNull(vaultPresetById("eos"))
        val merged = applyPresetMeta(
            mapOf("client_id" to "my-client", "endpoint" to "https://old.example", "value_fp" to "abc"),
            preset,
        )
        assertEquals("my-client", merged["client_id"])
        assertEquals("abc", merged["value_fp"])
        assertEquals("https://compute.eoscloud.io", merged["endpoint"])
        assertEquals("eos", merged["preset_id"])
        assertEquals(preset.version.toString(), merged["preset_version"])
    }

    @Test fun presetFillOnlyKeepsUserValues() {
        val preset = checkNotNull(vaultPresetById("netcup-legacy"))
        val merged = applyPresetMetaFillOnly(
            mapOf("endpoint" to "https://mine.example", "body_template" to ""),
            preset,
        )
        assertEquals("https://mine.example", merged["endpoint"])
        assertEquals(preset.meta["body_template"], merged["body_template"])
        assertEquals("customernumber,apikey,apipassword", merged["field_names"])
        assertEquals("netcup-legacy", merged["preset_id"])
    }

    @Test fun presetFieldNamesAppendInOrder() {
        val preset = checkNotNull(vaultPresetById("netcup-legacy"))
        assertEquals(
            listOf("customernumber", "apikey", "apipassword"),
            presetFieldNamesToAdd(emptyList(), preset),
        )
        assertEquals(
            listOf("customernumber", "apipassword"),
            presetFieldNamesToAdd(listOf("apikey", "extra"), preset),
        )
        assertEquals(
            emptyList<String>(),
            presetFieldNamesToAdd(listOf("customernumber", "apikey", "apipassword"), preset),
        )
        val github = checkNotNull(vaultPresetById("github"))
        assertEquals(emptyList<String>(), presetFieldNamesToAdd(emptyList(), github))
    }

    @Test fun presetUpdateDetection() {
        val preset = checkNotNull(vaultPresetById("github"))
        assertNull(presetUpdateAvailable(mapOf("preset_id" to "github", "preset_version" to preset.version.toString())))
        assertNotNull(presetUpdateAvailable(mapOf("preset_id" to "github", "preset_version" to "0")))
        assertNull(presetUpdateAvailable(emptyMap()))
        assertNull(presetUpdateAvailable(mapOf("preset_id" to "nope", "preset_version" to "0")))
    }

    @Test fun namesSummaryIsOneLine() {
        val meta = mapOf("preset_id" to "volc", "preset_version" to "1", "custom.posture_guide" to "long guide")
        val hint = vaultUsageHint(CredentialType.CLOUD_AK, meta + ("sign_profile" to "volc"))
        assertTrue(hint.contains("preset=volc@v1"))
        assertFalse(hint.contains("long guide"))
        assertTrue(vaultPostureSummary(mapOf("posture_name" to "small-vendor")).contains("posture=custom:small-vendor"))
        assertEquals("", vaultPostureSummary(emptyMap()))
    }

    @Test fun customPostureValidation() {
        assertNull(validateCustomPosture("header", "https://api.example.com", "notes"))
        assertNotNull(validateCustomPosture("script", "https://api.example.com", "notes"))
        assertNotNull(validateCustomPosture("header", "api.example.com", "notes"))
        assertNotNull(validateCustomPosture("header", "", "x".repeat(4001)))
    }

    @Test fun exportPostureNeverContainsValue() {
        val json = exportPostureJson(
            "MY_KEY", "api-key",
            mapOf(
                "posture_name" to "vendor", "posture_mode" to "header",
                "endpoint" to "https://api.example.com", "custom.posture_guide" to "call /v1",
                "value_fp" to "deadbeef",
            ),
        )
        assertTrue(json.contains("vendor"))
        assertTrue(json.contains("call /v1"))
        assertFalse(json.contains("deadbeef"))
    }

    @Test fun organizeReportsPresetUpdate() {
        val now = 1_000_000_000_000L
        val findings = planVaultOrganize(
            listOf(
                VaultOrganizeEntry(
                    "GITHUB_TOKEN", "api-key", "Git",
                    mapOf("preset_id" to "github", "preset_version" to "0", "endpoint" to "https://api.github.com"),
                    10, now,
                ),
            ),
            now,
        )
        assertTrue(findings.any { it.kind == "preset_update_available" })
    }

    @Test fun postureApprovalTiers() {
        assertEquals(VaultApprovalTier.USE, vaultApprovalTier("posture_list_presets", false))
        assertEquals(VaultApprovalTier.MUTATE, vaultApprovalTier("posture_apply_preset", false))
        assertEquals(VaultApprovalTier.MUTATE, vaultApprovalTier("posture_define_custom", false))
        assertEquals(VaultApprovalTier.EXTERNAL, vaultApprovalTier("posture_list_presets", true))
    }
}
