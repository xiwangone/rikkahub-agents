package me.rerere.rikkahub.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkChangeMonitorTest {
    @Test
    fun `warns offline when there is no active network`() {
        assertTrue(shouldWarnOffline(hasActiveNetwork = false, hasInternetCapability = false))
        assertTrue(shouldWarnOffline(hasActiveNetwork = false, hasInternetCapability = true))
    }

    @Test
    fun `warns offline when active network has no internet capability`() {
        assertTrue(shouldWarnOffline(hasActiveNetwork = true, hasInternetCapability = false))
    }

    @Test
    fun `does not warn when active network has internet capability`() {
        assertFalse(shouldWarnOffline(hasActiveNetwork = true, hasInternetCapability = true))
    }
}
