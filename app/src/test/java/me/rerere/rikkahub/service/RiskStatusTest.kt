package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RiskStatusTest {

    @Test
    fun `nothing active hides the entry`() {
        val status = RiskStatus()
        assertFalse(status.anyActive)
        assertEquals(emptyList<String>(), status.activeKeys())
    }

    @Test
    fun `each switch alone shows the entry`() {
        assertTrue(RiskStatus(yolo = true).anyActive)
        assertTrue(RiskStatus(webServer = true).anyActive)
        assertTrue(RiskStatus(debugApi = true).anyActive)
        assertTrue(RiskStatus(tunnel = true).anyActive)
    }

    @Test
    fun `approved cleartext hosts alone show the entry`() {
        val status = RiskStatus(cleartextHosts = listOf("example.com"))
        assertTrue(status.anyActive)
        assertEquals(emptyList<String>(), status.activeKeys())
    }

    @Test
    fun `active keys keep display order`() {
        val status = RiskStatus(tunnel = true, yolo = true, debugApi = true)
        assertEquals(
            listOf(RiskStatus.KEY_YOLO, RiskStatus.KEY_DEBUG_API, RiskStatus.KEY_TUNNEL),
            status.activeKeys(),
        )
    }

    @Test
    fun `always and session grants alone show the entry`() {
        assertTrue(RiskStatus(alwaysAllowTools = setOf("ssh_exec")).anyActive)
        assertTrue(RiskStatus(sessionAllowGrants = setOf("c::ssh_exec")).anyActive)
    }

    @Test
    fun `first observation never alerts`() {
        assertEquals(RiskNotice.None, riskNoticeFor(null, RiskStatus()))
        assertEquals(
            RiskNotice.ShowSilently,
            riskNoticeFor(null, RiskStatus(alwaysAllowTools = setOf("ssh_exec"))),
        )
    }

    @Test
    fun `grant expansion alerts and clearing announces off`() {
        val one = RiskStatus(alwaysAllowTools = setOf("ssh_exec"))
        val two = RiskStatus(alwaysAllowTools = setOf("ssh_exec", "tap"))
        assertEquals(RiskNotice.AnnounceExpanded, riskNoticeFor(RiskStatus(), one))
        assertEquals(RiskNotice.AnnounceExpanded, riskNoticeFor(one, two))
        assertEquals(RiskNotice.ShowSilently, riskNoticeFor(two, one))
        assertEquals(RiskNotice.AnnounceOff, riskNoticeFor(one, RiskStatus()))
        assertEquals(RiskNotice.None, riskNoticeFor(one, one))
    }

    @Test
    fun `service switch expansion alerts on top of existing risk`() {
        val previous = RiskStatus(cleartextHosts = listOf("example.com"))
        assertEquals(
            RiskNotice.AnnounceExpanded,
            riskNoticeFor(previous, previous.copy(webServer = true)),
        )
        assertEquals(
            RiskNotice.AnnounceExpanded,
            riskNoticeFor(previous, previous.copy(debugApi = true)),
        )
        assertEquals(
            RiskNotice.AnnounceExpanded,
            riskNoticeFor(previous, previous.copy(tunnel = true)),
        )
        val allOn = previous.copy(webServer = true, debugApi = true, tunnel = true)
        assertEquals(RiskNotice.ShowSilently, riskNoticeFor(allOn, previous))
    }
}
