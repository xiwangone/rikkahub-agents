package me.rerere.rikkahub.ui.components.message

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AskPromptCardTest {
    @Test fun customTextOverridesSelectedOptionWhenAllowed() {
        assertEquals("custom", resolveAskSingleAnswer(true, "option", "custom"))
    }
    @Test fun disallowedCustomTextDoesNotReplaceSelectedOption() {
        assertEquals("option", resolveAskSingleAnswer(false, "option", "stale"))
    }
    @Test fun customTextCanAnswerWithoutSelectingAnOption() {
        assertEquals("free response", resolveAskSingleAnswer(true, null, "free response"))
    }

    private fun singleQuestion(id: String = "q1", allowCustomInput: Boolean = true) =
        AskPromptQuestion(
            id = id,
            question = "Pick one",
            options = listOf("A", "B"),
            selectionType = "single",
            allowCustomInput = allowCustomInput,
        )

    private fun textQuestion(id: String = "q1") =
        AskPromptQuestion(id = id, question = "Say something", selectionType = "text")

    private fun multiQuestion(id: String = "q1") =
        AskPromptQuestion(
            id = id,
            question = "Pick any",
            options = listOf("A", "B"),
            selectionType = "multi",
        )

    /** P1-1: tapping an option in a single-choice question must enable submit. */
    @Test fun singleChoiceWithOptionSelectedIsSubmittable() {
        assertTrue(
            isAskSubmitEnabled(
                questions = listOf(singleQuestion()),
                singleOptions = mapOf("q1" to "A"),
                multiAnswers = emptyMap(),
                customTexts = emptyMap(),
            ),
        )
    }

    @Test fun singleChoiceWithNothingSelectedIsNotSubmittable() {
        assertFalse(
            isAskSubmitEnabled(
                questions = listOf(singleQuestion()),
                singleOptions = emptyMap(),
                multiAnswers = emptyMap(),
                customTexts = emptyMap(),
            ),
        )
    }

    @Test fun singleChoiceWithCustomTextOnlyIsSubmittable() {
        assertTrue(
            isAskSubmitEnabled(
                questions = listOf(singleQuestion()),
                singleOptions = emptyMap(),
                multiAnswers = emptyMap(),
                customTexts = mapOf("q1" to "free response"),
            ),
        )
    }

    @Test fun textQuestionWithCustomTextIsSubmittable() {
        assertTrue(
            isAskSubmitEnabled(
                questions = listOf(textQuestion()),
                singleOptions = emptyMap(),
                multiAnswers = emptyMap(),
                customTexts = mapOf("q1" to "hello"),
            ),
        )
    }

    @Test fun textQuestionEmptyIsNotSubmittable() {
        assertFalse(
            isAskSubmitEnabled(
                questions = listOf(textQuestion()),
                singleOptions = emptyMap(),
                multiAnswers = emptyMap(),
                customTexts = emptyMap(),
            ),
        )
    }

    @Test fun multiChoiceWithOptionSelectedIsSubmittable() {
        assertTrue(
            isAskSubmitEnabled(
                questions = listOf(multiQuestion()),
                singleOptions = emptyMap(),
                multiAnswers = mapOf("q1" to setOf("A")),
                customTexts = emptyMap(),
            ),
        )
    }

    @Test fun multiChoiceWithNothingSelectedIsNotSubmittable() {
        assertFalse(
            isAskSubmitEnabled(
                questions = listOf(multiQuestion()),
                singleOptions = emptyMap(),
                multiAnswers = emptyMap(),
                customTexts = emptyMap(),
            ),
        )
    }

    @Test fun emptyQuestionsAreNotSubmittable() {
        assertFalse(
            isAskSubmitEnabled(
                questions = emptyList(),
                singleOptions = emptyMap(),
                multiAnswers = emptyMap(),
                customTexts = emptyMap(),
            ),
        )
    }
}
