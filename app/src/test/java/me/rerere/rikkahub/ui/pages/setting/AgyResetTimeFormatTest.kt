package me.rerere.rikkahub.ui.pages.setting

import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class AgyResetTimeFormatTest {
    @Test
    fun isoInstantRendersInGivenZone() {
        val zone = ZoneId.of("Asia/Shanghai")
        assertEquals(
            "2027-01-03 01:12",
            agyFormatResetTime("2027-01-02T17:12:47Z", zone, currentYear = 2026),
        )
    }

    @Test
    fun unparseablePassesThrough() {
        assertEquals("soon", agyFormatResetTime("soon", ZoneId.of("UTC"), currentYear = 2026))
    }
}
