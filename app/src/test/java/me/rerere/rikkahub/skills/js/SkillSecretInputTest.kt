package me.rerere.rikkahub.skills.js

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The detail-page secret form validates before anything reaches encrypted
 * storage, and listings expose names only, scoped to the owning skill.
 */
class SkillSecretInputTest {

    @Test fun `valid new secret passes`() {
        assertEquals(
            SkillSecretInputProblem.OK,
            validateSkillSecretInput("owm_key", "value", emptyList(), isNew = true),
        )
        assertEquals(
            SkillSecretInputProblem.OK,
            validateSkillSecretInput("api-key.v2", "value", listOf("other"), isNew = true),
        )
    }

    @Test fun `blank or malformed names are rejected`() {
        assertEquals(
            SkillSecretInputProblem.NAME_BLANK,
            validateSkillSecretInput("  ", "value", emptyList(), isNew = true),
        )
        assertEquals(
            SkillSecretInputProblem.NAME_INVALID,
            validateSkillSecretInput("has space", "value", emptyList(), isNew = true),
        )
        assertEquals(
            SkillSecretInputProblem.NAME_INVALID,
            validateSkillSecretInput("-leading", "value", emptyList(), isNew = true),
        )
        assertEquals(
            SkillSecretInputProblem.NAME_INVALID,
            validateSkillSecretInput(
                "a".repeat(MAX_SKILL_SECRET_NAME_LENGTH + 1),
                "value",
                emptyList(),
                isNew = true,
            ),
        )
    }

    @Test fun `duplicate name is rejected only when adding`() {
        assertEquals(
            SkillSecretInputProblem.NAME_TAKEN,
            validateSkillSecretInput("owm_key", "value", listOf("OWM_KEY"), isNew = true),
        )
        assertEquals(
            SkillSecretInputProblem.OK,
            validateSkillSecretInput("owm_key", "new-value", listOf("owm_key"), isNew = false),
        )
    }

    @Test fun `blank or oversized values are rejected`() {
        assertEquals(
            SkillSecretInputProblem.VALUE_BLANK,
            validateSkillSecretInput("owm_key", "  ", emptyList(), isNew = true),
        )
        assertEquals(
            SkillSecretInputProblem.VALUE_TOO_LONG,
            validateSkillSecretInput(
                "owm_key",
                "a".repeat(MAX_SKILL_SECRET_VALUE_LENGTH + 1),
                emptyList(),
                isNew = true,
            ),
        )
    }

    @Test fun `names are listed per skill without values`() {
        val pairs = listOf(
            "weather" to "owm_key",
            "weather" to "backup_key",
            "news" to "owm_key",
            "weather" to "owm_key",
        )
        assertEquals(listOf("backup_key", "owm_key"), secretNamesFor(pairs, "weather"))
        assertEquals(listOf("owm_key"), secretNamesFor(pairs, "news"))
        assertEquals(emptyList<String>(), secretNamesFor(pairs, "missing"))
    }
}
