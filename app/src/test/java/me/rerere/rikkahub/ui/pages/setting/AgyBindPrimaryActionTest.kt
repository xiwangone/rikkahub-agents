package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.ai.tools.local.AgyBindState
import org.junit.Assert.assertEquals
import org.junit.Test

class AgyBindPrimaryActionTest {
    @Test
    fun uncheckedAndFailedLeadWithConnect() {
        assertEquals(AgyBindPrimaryAction.Check, agyBindPrimaryAction(AgyBindState.Unknown))
        assertEquals(AgyBindPrimaryAction.Check, agyBindPrimaryAction(AgyBindState.Failed("down")))
        assertEquals(
            AgyBindPrimaryAction.Check,
            agyBindPrimaryAction(AgyBindState.NotInstalled("missing")),
        )
    }

    @Test
    fun signedOutLeadsWithSignInAndSignedInOpensClient() {
        assertEquals(
            AgyBindPrimaryAction.SignIn,
            agyBindPrimaryAction(AgyBindState.SignedOut("1.0")),
        )
        assertEquals(
            AgyBindPrimaryAction.OpenClient,
            agyBindPrimaryAction(AgyBindState.SignedIn("1.0", "a***@x.com")),
        )
    }
}
