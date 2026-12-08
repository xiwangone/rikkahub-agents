package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.data.log.AppLog
import java.io.File

/**
 * Best-effort temp cleanup: tries twice, then logs the leftover path at error
 * level. Temp files must never fail silently — a leftover decrypted backup
 * (plaintext provider keys) or a leftover snapshot is a real residue, not a
 * rounding error. Returns true when nothing of [file] remains.
 * [delete] is injectable so the failure branch is unit-testable (a real delete
 * failure cannot be staged reliably on a local filesystem).
 */
internal fun deleteTempOrLog(
    tag: String,
    file: File,
    what: String,
    delete: (File) -> Boolean = File::delete,
): Boolean {
    if (!file.exists()) return true
    repeat(2) {
        if (delete(file)) return true
        if (!file.exists()) return true
    }
    AppLog.e(tag, "failed to delete $what temp file: ${file.absolutePath}")
    return false
}
