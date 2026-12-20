package me.rerere.rikkahub.data.vault

import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unified multi-value fields: envelope storage, ordered field boxes,
 * single/batch selection, field references, and placeholder boundaries.
 * Placeholder patterns must stay ICU-safe (escaped braces); these cases
 * pin the parse behavior the Android engine relies on.
 */
class VaultMultiValueTest {

    private val fields = listOf(
        VaultMultiValue.Field("customernumber", "12345"),
        VaultMultiValue.Field("apikey", "key-abcdef"),
        VaultMultiValue.Field(
            "apipassword", "pw-secret-1",
            expiresAtMs = 1_900_000_000_000L, biometric = true,
        ),
    )
    private val stored = VaultMultiValue.encode("main-secret", fields)

    @Test
    fun plainValueStaysPlainWithoutFields() {
        assertEquals("main-secret", VaultMultiValue.encode("main-secret", emptyList()))
        val parsed = VaultMultiValue.parse("main-secret")
        assertEquals("main-secret", parsed.main)
        assertTrue(parsed.fields.isEmpty())
    }

    @Test
    fun envelopeRoundTripsInEditorOrder() {
        val parsed = VaultMultiValue.parse(stored)
        assertEquals("main-secret", parsed.main)
        assertEquals(
            listOf("customernumber", "apikey", "apipassword"),
            parsed.fieldNames,
        )
        assertEquals("key-abcdef", parsed.field("apikey")?.value)
        assertEquals(1_900_000_000_000L, parsed.field("apipassword")?.expiresAtMs)
        assertTrue(parsed.field("apipassword")?.biometric == true)
    }

    @Test
    fun corruptEnvelopeFailsInsteadOfLeaking() {
        assertNull(VaultMultiValue.mainOf("vault-multivalue:v1:not-json"))
        assertThrows(VaultTypedException::class.java) {
            VaultMultiValue.parse("vault-multivalue:v1:not-json")
        }
    }

    @Test
    fun invalidDuplicateAndOversizedFieldsAreRejected() {
        assertThrows(VaultTypedException::class.java) {
            VaultMultiValue.encode("m", listOf(VaultMultiValue.Field("1bad", "v")))
        }
        assertThrows(VaultTypedException::class.java) {
            VaultMultiValue.encode(
                "m",
                listOf(
                    VaultMultiValue.Field("a", "1"),
                    VaultMultiValue.Field("a", "2"),
                ),
            )
        }
        assertThrows(VaultTypedException::class.java) {
            VaultMultiValue.encode(
                "m",
                (1..VaultMultiValue.MAX_FIELDS + 1).map {
                    VaultMultiValue.Field("f$it", "v")
                },
            )
        }
    }

    @Test
    fun mainUpdatePreservesFieldsAndExplicitEnvelopeWins() {
        val merged = VaultMultiValue.mergeMainUpdate(stored, "new-main")
        assertEquals("new-main", VaultMultiValue.parse(merged).main)
        assertEquals(3, VaultMultiValue.parse(merged).fields.size)
        val emptied = VaultMultiValue.encode("new-main", emptyList(), forceEnvelope = true)
        val after = VaultMultiValue.mergeMainUpdate(stored, emptied)
        assertTrue(VaultMultiValue.parse(after).fields.isEmpty())
    }

    @Test
    fun selectionSingleBatchAndUnknown() {
        val single = VaultMultiValue.select(stored, includeMain = false, setOf("apikey"))
        assertEquals(listOf("apikey"), VaultMultiValue.parse(single).fieldNames)
        assertEquals("", VaultMultiValue.parse(single).main)
        val batch = VaultMultiValue.select(stored, includeMain = true, null)
        assertEquals(stored, batch)
        val error = assertThrows(VaultTypedException::class.java) {
            VaultMultiValue.select(stored, includeMain = true, setOf("nope"))
        }
        assertTrue(error.message.orEmpty().contains("customernumber"))
        assertFalse(error.message.orEmpty().contains("key-abcdef"))
    }

    @Test
    fun summaryCarriesNamesDatesAndFlagsOnly() {
        val summary = VaultMultiValue.summaryMeta(stored)
        assertEquals("customernumber,apikey,apipassword", summary["field_names"])
        assertTrue(summary["field_expiries"].orEmpty().startsWith("apipassword="))
        assertEquals("apipassword", summary["field_biometric"])
        assertFalse(summary.values.any { it.contains("pw-secret-1") })
        // Summary keys are whitelisted for plaintext meta but not referenceable.
        val encoded = CredentialMeta.encode(summary)
        assertTrue(encoded.contains("field_names"))
        assertNull(CredentialMeta.resolveField(summary, "field_names"))
    }

    @Test
    fun maskingPartsCoverEveryField() {
        val parts = VaultMultiValue.secretParts(stored)
        assertEquals(
            listOf("main-secret", "12345", "key-abcdef", "pw-secret-1"),
            parts,
        )
        val typed = typedSecretParts(CredentialType.API_KEY, stored)
        assertTrue(typed.containsAll(parts))
    }

    @Test
    fun injectionSelectionRejectsBiometricExpiredAndUnknown() {
        val ok = VaultMultiValue.selectForInjection(fields, setOf("apikey"), 0L)
        assertEquals(listOf("apikey"), ok.map { it.name })
        assertThrows(VaultTypedException::class.java) {
            VaultMultiValue.selectForInjection(fields, setOf("apipassword"), 0L)
        }
        val expired = listOf(
            VaultMultiValue.Field("old", "v", expiresAtMs = 100L),
        )
        // Default is remind-only: expired fields still inject.
        assertEquals(1, VaultMultiValue.selectForInjection(expired, null, 200L).size)
        assertThrows(VaultTypedException::class.java) {
            VaultMultiValue.selectForInjection(expired, null, 200L, blockExpired = true)
        }
        assertThrows(VaultTypedException::class.java) {
            VaultMultiValue.selectForInjection(fields, setOf("nope"), 0L)
        }
    }

    @Test
    fun placeholderBoundariesParseExactly() {
        assertEquals(
            listOf("apikey"),
            VaultMultiField.placeholderNames("{\"k\":\"{{apikey}}\"}"),
        )
        assertEquals(
            listOf("apikey", "customernumber"),
            VaultMultiField.placeholderNames("{{ apikey }} {{customernumber}} {{apikey}}"),
        )
        // Single braces, empty braces, and digit-led names are not placeholders.
        assertTrue(VaultMultiField.placeholderNames("{apikey}").isEmpty())
        assertTrue(VaultMultiField.placeholderNames("{{}}").isEmpty())
        assertTrue(VaultMultiField.placeholderNames("{{1apikey}}").isEmpty())
        assertTrue(VaultMultiField.placeholderNames("{{apikey}").isEmpty())
        assertEquals(
            "key-abcdef",
            VaultMultiField.renderTemplate("{{apikey}}", mapOf("apikey" to "key-abcdef")),
        )
        val missing = assertThrows(VaultTypedException::class.java) {
            VaultMultiField.renderTemplate("{{nope}}", mapOf("apikey" to "key-abcdef"))
        }
        assertTrue(missing.message.orEmpty().contains("nope"))
        assertFalse(missing.message.orEmpty().contains("key-abcdef"))
    }

    private fun entry(type: String, meta: Map<String, String>) = VaultCredentialEntity(
        name = "EXAMPLE_CCP",
        type = type,
        metaJson = CredentialMeta.encode(meta),
        valueEncrypted = "example-cipher-text",
    )

    @Test
    fun secretFieldResolutionAndMissingListsNames() {
        val e = entry(
            CredentialType.API_KEY,
            VaultMultiValue.summaryMeta(stored) + ("region" to "eu-central"),
        )
        val granted = CredentialResolver.secretFieldResolution(
            e, stored, "EXAMPLE_CCP", "apikey", 0L,
        )
        assertEquals("key-abcdef", (granted as CredentialResolution.Granted).value)
        val missing = CredentialResolver.secretFieldResolution(
            e, stored, "EXAMPLE_CCP", "nope", 0L,
        ) as CredentialResolution.MissingField
        assertTrue(missing.available.containsAll(listOf("apikey", "region")))
        assertTrue(missing.message.contains("apikey"))
        assertFalse(missing.message.contains("key-abcdef"))
        // Default remind-only: expired field still resolves.
        val expired = CredentialResolver.secretFieldResolution(
            e, stored, "EXAMPLE_CCP", "apipassword", 1_900_000_000_001L,
        )
        assertTrue(expired is CredentialResolution.Granted)
        val blocking = entry(
            CredentialType.API_KEY,
            VaultMultiValue.summaryMeta(stored) + ("expiry_block" to "true"),
        )
        val blocked = CredentialResolver.secretFieldResolution(
            blocking, stored, "EXAMPLE_CCP", "apipassword", 1_900_000_000_001L,
        )
        assertTrue(blocked is CredentialResolution.Rejected)
    }

    @Test
    fun multiFieldsTypeFieldsResolveByName() {
        val multi = VaultMultiField.encodeFields(
            linkedMapOf(
                "customernumber" to "12345",
                "apikey" to "key-abcdef",
                "apipassword" to "pw-secret-1",
            ),
        )
        val e = entry(
            CredentialType.MULTI,
            mapOf("field_names" to "customernumber,apikey,apipassword"),
        )
        val granted = CredentialResolver.secretFieldResolution(
            e, multi, "EXAMPLE_CCP", "apipassword", 0L,
        )
        assertEquals("pw-secret-1", (granted as CredentialResolution.Granted).value)
        assertEquals(
            listOf("customernumber", "apikey", "apipassword"),
            CredentialResolver.secretFieldsOf(e, multi).map { it.name },
        )
    }

    @Test
    fun cacheCarriesSecretFieldsButNotBiometricOnes() {
        val e = entry(
            CredentialType.API_KEY,
            VaultMultiValue.summaryMeta(stored) + ("region" to "eu-central"),
        )
        val cache = VaultProviderKeyRefs.buildCache(listOf(e)) { stored }
        assertEquals("main-secret", cache["EXAMPLE_CCP"])
        assertEquals("key-abcdef", cache["EXAMPLE_CCP.apikey"])
        assertEquals("eu-central", cache["EXAMPLE_CCP.region"])
        assertNull(cache["EXAMPLE_CCP.apipassword"])
    }

    @Test
    fun exportSelectionAndImportFieldNames() {
        val quad = VaultExporter.Quad("EXAMPLE_CCP", stored, "", "Other")
        val selected = applyExportFieldSelection(
            listOf(quad), "EXAMPLE_CCP:apikey", includeMain = false,
        )
        assertEquals(
            listOf("apikey"),
            VaultMultiValue.parse(selected.single().plaintext).fieldNames,
        )
        val all = applyExportFieldSelection(
            listOf(quad), "EXAMPLE_CCP:*", includeMain = true,
        )
        assertEquals(stored, all.single().plaintext)
        assertThrows(VaultTypedException::class.java) {
            applyExportFieldSelection(listOf(quad), "OTHER:apikey", includeMain = true)
        }
        val parsed = CredentialImporter.ParsedEntry(
            name = "EXAMPLE_CCP", value = stored, description = "", group = "",
        )
        assertEquals(
            listOf("customernumber", "apikey", "apipassword"),
            importFieldNames(parsed),
        )
    }

    @Test
    fun parseSelectionsHandleBoundaries() {
        assertEquals(null, parseInjectSelection(null))
        assertEquals(null, parseInjectSelection(" * "))
        assertEquals(setOf("a", "b"), parseInjectSelection(" a, b ,,"))
        assertEquals(emptyMap<String, Set<String>?>(), parseExportFieldSelection(null))
        assertEquals(emptyMap<String, Set<String>?>(), parseExportFieldSelection(" ; "))
        val parsed = parseExportFieldSelection("NAME: a,b ; OTHER:*")
        assertEquals(setOf("a", "b"), parsed["NAME"])
        assertEquals(null, parsed["OTHER"])
    }

    @Test
    fun fieldValueKeepsSurroundingSpaces() {
        val encoded = VaultMultiValue.encode(
            "main",
            listOf(VaultMultiValue.Field("token", " spaced-value ")),
        )
        assertEquals(" spaced-value ", VaultMultiValue.parse(encoded).field("token")?.value)
    }

    @Test
    fun parseExpiryMsAcceptsIsoInstant() {
        assertEquals(
            java.time.Instant.parse("2027-01-01T00:00:00Z").toEpochMilli(),
            parseExpiryMs("2027-01-01T00:00:00Z"),
        )
    }
}
