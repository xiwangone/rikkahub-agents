package me.rerere.rikkahub.data.repository

import android.content.Context
import android.net.Uri
import me.rerere.rikkahub.data.log.AppLog
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.uuid.Uuid
import me.rerere.workspace.deleteRecursivelyNoFollow

private const val TAG = "TempChatAttachments"
private const val ROOT_DIR_NAME = "temporary_chat_attachments"

/**
 * Isolated temporary attachment storage for incognito/temporary conversations.
 *
 * Files are stored under [Context.getCacheDir]/temporary_chat_attachments/<conversationId>/
 * rather than persistent app storage, deleted immediately when a temporary conversation is
 * discarded, and swept on every app startup to guarantee no residues remain after process death.
 */
object TemporaryChatAttachmentStore {

    fun rootDir(cacheDir: File): File = File(cacheDir, ROOT_DIR_NAME)

    fun conversationDir(cacheDir: File, conversationId: Uuid): File =
        File(rootDir(cacheDir), conversationId.toString())

    fun copyIntoTemporaryDir(
        context: Context,
        conversationId: Uuid,
        sourceUri: Uri,
        fileName: String,
    ): File? = runCatching {
        val dir = conversationDir(context.cacheDir, conversationId)
        if (!dir.exists() && !dir.mkdirs()) {
            AppLog.w(TAG, "Failed to create temporary attachment dir: ${dir.absolutePath}")
            return null
        }
        val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "attachment" }
        val target = File(dir, "${Uuid.random()}_$safeName")
        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        } ?: return null
        target
    }.onFailure { err ->
        AppLog.w(TAG, "Failed to stage temporary attachment for $conversationId", err)
    }.getOrNull()

    fun deleteConversationFiles(cacheDir: File, conversationId: Uuid): Boolean {
        // 根目录是软链时 conversationDir 会穿过链接落到目标内，跳过清理不碰目标。
        if (Files.isSymbolicLink(rootDir(cacheDir).toPath())) {
            AppLog.w(TAG, "Temporary attachment root is a symbolic link, skipping cleanup")
            return false
        }
        val dir = conversationDir(cacheDir, conversationId)
        if (!Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
        val deleted = deleteRecursivelyNoFollow(dir)
        if (!deleted) {
            AppLog.w(TAG, "Failed to delete temporary attachments for $conversationId")
        }
        return deleted
    }

    fun cleanupAll(cacheDir: File): Boolean {
        val root = rootDir(cacheDir)
        // 根目录本身是软链时跳过清理、保留链接，不碰它指向的内容。
        if (Files.isSymbolicLink(root.toPath())) {
            AppLog.w(TAG, "Temporary attachment root is a symbolic link, skipping cleanup")
            return false
        }
        if (!Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
        val deleted = deleteRecursivelyNoFollow(root)
        if (!deleted) {
            AppLog.w(TAG, "Failed to clean up temporary attachment root: ${root.absolutePath}")
        }
        return deleted
    }
}
