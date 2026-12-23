package me.rerere.rikkahub.data.permissions

import android.app.AppOpsManager
import android.content.pm.PermissionInfo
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

    @Test
    fun `protection base is extracted from protection level on old APIs`() {
        // protectionLevel packs the base level in the low bits plus flag bits above;
        // API 26-27 have no getProtection(), so the mask extraction must match it.
        assertEquals(
            PermissionInfo.PROTECTION_DANGEROUS,
            protectionBaseFromLevel(
                PermissionInfo.PROTECTION_DANGEROUS or PermissionInfo.PROTECTION_FLAG_PRIVILEGED
            ),
        )
        assertEquals(
            PermissionInfo.PROTECTION_NORMAL,
            protectionBaseFromLevel(PermissionInfo.PROTECTION_NORMAL),
        )
        assertEquals(
            PermissionInfo.PROTECTION_SIGNATURE,
            protectionBaseFromLevel(
                PermissionInfo.PROTECTION_SIGNATURE or PermissionInfo.PROTECTION_FLAG_DEVELOPMENT
            ),
        )
    }
}
