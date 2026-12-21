package me.rerere.rikkahub.data.permissions

import android.app.AppOpsManager
import me.rerere.rikkahub.data.permissions.PermissionInventory.Status
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure state-mapping tests: never reads or requests permissions from the host/device. */
class PermissionInventoryStatusTest {
    @Test
    fun `settings-backed status distinguishes granted denied and unknown`() {
        assertEquals(Status.GRANTED, statusFromBoolean(true))
        assertEquals(Status.DENIED, statusFromBoolean(false))
        assertEquals(Status.UNKNOWN, statusFromBoolean(null))
    }

    @Test
    fun `usage access requires an explicitly allowed app-op`() {
        assertEquals(Status.GRANTED, statusFromAppOpMode(AppOpsManager.MODE_ALLOWED))
        assertEquals(Status.DENIED, statusFromAppOpMode(AppOpsManager.MODE_DEFAULT))
        assertEquals(Status.DENIED, statusFromAppOpMode(AppOpsManager.MODE_IGNORED))
        assertEquals(Status.DENIED, statusFromAppOpMode(AppOpsManager.MODE_ERRORED))
        assertEquals(Status.UNKNOWN, statusFromAppOpMode(null))
    }
}
