package me.rerere.rikkahub.skills.js

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The store's v2 pref-key body length-prefixes the skill name so the (skill,
 * secret) split is unambiguous for any names. Encryption needs the Android
 * keystore (instrumented only), so the naming contract is pinned here against
 * the production encoding helpers.
 */
class SkillSecretsStoreNamingTest {

    @Test fun `pairs that collided under the legacy join are distinct now`() {
        // Legacy `__` join: ("a__b", "c") and ("a", "b__c") produced the same key.
        assertFalse(
            encodeSecretKeyBody("a__b", "c") == encodeSecretKeyBody("a", "b__c"),
        )
        assertFalse(
            encodeSecretKeyBody("a_", "b") == encodeSecretKeyBody("a", "_b"),
        )
    }

    @Test fun `key body round trips names with separators and digits`() {
        for ((skill, secret) in listOf(
            "weather" to "owm_key",
            "a__b" to "c:d",
            "3:foo" to "bar",
            "iv_foo" to "apikey",
        )) {
            assertEquals(skill to secret, decodeSecretKeyBody(encodeSecretKeyBody(skill, secret)))
        }
    }

    @Test fun `malformed key bodies decode to null`() {
        assertNull(decodeSecretKeyBody(""))
        assertNull(decodeSecretKeyBody("nocolon"))
        assertNull(decodeSecretKeyBody("5:ab:c"))
        assertNull(decodeSecretKeyBody("x:ab:c"))
    }

    @Test fun `per-skill prefix matches only that skill`() {
        val prefix = encodeKeyBodyPrefix("foo")
        assertTrue(encodeSecretKeyBody("foo", "key").startsWith(prefix))
        assertFalse(encodeSecretKeyBody("foobar", "key").startsWith(prefix))
        assertFalse(encodeSecretKeyBody("fo", "o:key").startsWith(prefix))
    }

    @Test fun `rename moves only the renamed skill secret and iv keys`() {
        val secretKey = "skill_secret_v2_" + encodeSecretKeyBody("old-skill", "api_key")
        val ivKey = "skill_iv_v2_" + encodeSecretKeyBody("old-skill", "api_key")
        assertEquals(
            "skill_secret_v2_" + encodeSecretKeyBody("new-skill", "api_key"),
            renamedSecretKey(secretKey, "old-skill", "new-skill"),
        )
        assertEquals(
            "skill_iv_v2_" + encodeSecretKeyBody("new-skill", "api_key"),
            renamedSecretKey(ivKey, "old-skill", "new-skill"),
        )
        // Another skill, a legacy key, and an unrelated pref never move, so a
        // copy (which never calls rename) cannot inherit secrets either.
        assertNull(
            renamedSecretKey(
                "skill_secret_v2_" + encodeSecretKeyBody("other", "api_key"),
                "old-skill",
                "new-skill",
            )
        )
        assertNull(renamedSecretKey("skill_secret_old-skill__api_key", "old-skill", "new-skill"))
        assertNull(renamedSecretKey("security_degraded", "old-skill", "new-skill"))
    }

    @Test fun `legacy ambiguity is exactly the multi-separator case`() {
        assertFalse(legacyKeyAmbiguous("weather", "owm_key"))
        assertFalse(legacyKeyAmbiguous("iv_foo", "apikey"))
        assertTrue(legacyKeyAmbiguous("a__b", "c"))
        assertTrue(legacyKeyAmbiguous("a", "b__c"))
        assertTrue(legacyKeyAmbiguous("a_", "b"))
        assertEquals(2, countDoubleUnderscore("a___b"))
        assertEquals(1, countDoubleUnderscore("a__b"))
        assertEquals(0, countDoubleUnderscore("a_b"))
    }

    @Test fun `ambiguous legacy bodies are candidates for each possible skill`() {
        val bodies = listOf("a__b__c", "weather__owm__key", "other__x__y")
        // "a__b__c" could be skill a + secret b__c or skill a__b + secret c;
        // both detail pages must surface it for re-binding.
        assertEquals(listOf("a__b__c"), ambiguousLegacyBodiesForSkill(bodies, "a"))
        assertEquals(listOf("a__b__c"), ambiguousLegacyBodiesForSkill(bodies, "a__b"))
        assertEquals(
            listOf("weather__owm__key"),
            ambiguousLegacyBodiesForSkill(bodies, "weather"),
        )
        assertEquals(emptyList<String>(), ambiguousLegacyBodiesForSkill(bodies, "missing"))
        assertEquals(emptyList<String>(), ambiguousLegacyBodiesForSkill(bodies, ""))
    }
}
