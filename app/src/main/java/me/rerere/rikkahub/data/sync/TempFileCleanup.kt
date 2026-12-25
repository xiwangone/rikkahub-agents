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

/**
 * 恢复下载落点：cacheDir 下带随机段的唯一文件名，保留原始显示名与后缀。
 *
 * 显示名来自服务器、同一备份可被并发恢复两次：固定名会让两次下载互相覆盖，
 * 上次失败残留的同名文件还可能被当成本次下载内容。随机段让每次尝试互不干扰，
 * 残留文件也不会被误认。[displayName] 只取裸文件名，空白/"."/".." 返回 null，
 * 解析结果必须仍落在 cacheDir 内（服务器给的名字不可信）。
 */
internal fun uniqueRestoreCacheFile(cacheDir: File, displayName: String): File? {
    val baseName = File(displayName).name
    if (baseName.isBlank() || baseName == "." || baseName == "..") return null
    val canonicalCacheDir = cacheDir.canonicalFile
    val candidate = File(
        canonicalCacheDir,
        "restore-${java.util.UUID.randomUUID()}-$baseName",
    ).canonicalFile
    return candidate.takeIf { it.parentFile == canonicalCacheDir }
}
