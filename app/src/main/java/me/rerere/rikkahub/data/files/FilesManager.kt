package me.rerere.rikkahub.data.files

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import me.rerere.rikkahub.data.log.AppLog
import androidx.core.net.toFile
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.utils.exportImage
import me.rerere.rikkahub.utils.exportImageFile
import me.rerere.rikkahub.utils.getActivity
import me.rerere.workspace.deleteRecursivelyNoFollow
import java.nio.file.Files
import java.nio.file.LinkOption
import me.rerere.common.http.addCleartextGate
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class FilesManager(
    private val context: Context,
    private val repository: FilesRepository,
    private val appScope: AppScope,
) {
    companion object {
        private const val TAG = "FilesManager"
    }

    suspend fun saveManagedFromUri(
        folder: String,
        uri: Uri,
        displayName: String? = null,
        mimeType: String? = null,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val resolvedName = displayName ?: getFileNameFromUri(uri) ?: "file"
        val resolvedMime = mimeType ?: getFileMimeType(uri) ?: "application/octet-stream"
        val target = createTargetFile(folder, resolvedName, resolvedMime)
        val input = context.contentResolver.openInputStream(uri)
            ?: error("Failed to open input stream for $uri")
        input.use { copyBounded(it, target) }
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = resolvedName,
            mimeType = resolvedMime,
        )
    }

    suspend fun saveManagedFromBytes(
        folder: String,
        bytes: ByteArray,
        displayName: String,
        mimeType: String = "application/octet-stream",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        require(bytes.size.toLong() <= MAX_ATTACHMENT_BYTES) {
            "Attachment exceeds the $MAX_ATTACHMENT_BYTES byte limit"
        }
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeBytes(bytes)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    suspend fun saveManagedText(
        folder: String,
        text: String,
        displayName: String = "pasted_text.txt",
        mimeType: String = "text/plain",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeText(text)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    /**
     * 保存头像图片到独立 avatars 目录（与聊天图 upload/ 解耦）。
     *
     * 相比聊天图片，头像需要：
     *  1. 独立目录 avatars/ —— 清理聊天图片时不会误删头像，备份时可单独归集；
     *  2. 内容去重 —— 多次设置同一张图不重复落盘（按内容 SHA-256，已存在则复用），
     *     避免反复导入导致 avatars/ 越积越大；
     *  3. 自动清理 —— 返回前删除旧的头像文件（同目录、非本次新文件）。
     *
     * @param uri 待导入头像的 content/file uri
     * @return 保存后的本地 file uri（可能复用已存在的同内容文件）
     */
    suspend fun saveAvatarImage(uri: Uri): Uri = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, FileFolders.AVATARS).apply { mkdirs() }
        val sourceFile = runCatching { uri.toFile() }.getOrNull()
        val mime = getFileMimeType(uri) ?: if (sourceFile != null) {
            guessMimeType(sourceFile, getFileNameFromUri(uri) ?: sourceFile.name)
        } else {
            "image/jpeg"
        }
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_AVATAR_BYTES) {
                    error("Avatar image exceeds the $MAX_AVATAR_BYTES byte limit")
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        } ?: error("Failed to read avatar source $uri")

        // 内容去重：avatars 目录内已有同 SHA-256 文件则直接复用，不重复落盘
        val digest = sha256(bytes)
        val existing = dir.listFiles().orEmpty().firstOrNull { f ->
            f.isFile && f.length() == bytes.size.toLong() && sha256File(f) == digest
        }
        if (existing != null) {
            trackManagedFileAwait(
                folder = FileFolders.AVATARS,
                file = existing,
                displayName = existing.name,
                mimeType = mime,
            )
            return@withContext existing.toUri()
        }

        val avatarExt = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(mime.lowercase()) ?: "jpg"
        val fileName = FileUtils.buildUuidFileName(
            displayName = "avatar.$avatarExt",
            mimeType = mime,
        )
        val file = File(dir, fileName)
        file.writeBytes(bytes)
        trackManagedFileAwait(
            folder = FileFolders.AVATARS,
            file = file,
            displayName = file.name,
            mimeType = mime,
        )
        file.toUri()
    }

    /** 删除磁盘上不再被引用的孤立头像文件（与 DB 记录同步清理）。 */
    suspend fun cleanupAvatarFiles(): Int = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, FileFolders.AVATARS)
        if (!dir.exists()) return@withContext 0
        val referenced = repository.listByFolder(FileFolders.AVATARS).first()
            .mapNotNull { runCatching { getFile(it).canonicalFile.path }.getOrNull() }
            .toSet()
        var removed = 0
        dir.listFiles().orEmpty().forEach { f ->
            if (f.isFile && runCatching { f.canonicalFile.path }.getOrNull() !in referenced) {
                if (f.delete()) removed += 1
            }
        }
        removed
    }

    fun observe(folder: String = FileFolders.UPLOAD): Flow<List<ManagedFileEntity>> =
        repository.listByFolder(folder)

    suspend fun list(folder: String = FileFolders.UPLOAD): List<ManagedFileEntity> =
        repository.listByFolder(folder).first()

    suspend fun get(id: Long): ManagedFileEntity? = repository.getById(id)

    suspend fun getByRelativePath(relativePath: String): ManagedFileEntity? = repository.getByPath(relativePath)

    fun getFile(entity: ManagedFileEntity): File =
        File(context.filesDir, entity.relativePath)

/**
 * 附件落盘结果：成功落盘的本地副本与复制失败的源地址分开返回。
 * 复制失败不能只记日志就丢掉——调用方必须拿 failed 向用户交代（Toast 提示等），
 * 否则分享多附件时个别失败会悄悄少附件。
 */
data class ChatFilesCopyResult(
    val saved: List<Uri>,
    val failed: List<Uri>,
)

    fun createChatFilesByContents(uris: List<Uri>): List<Uri> =
        createChatFilesByContentsWithResult(uris).saved

    fun createChatFilesByContentsWithResult(uris: List<Uri>): ChatFilesCopyResult {
        val newUris = mutableListOf<Uri>()
        val failedUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        // 附件汇总：每附件 1 条 i（压缩后/原样各 1 条）收敛为循环后 1 条。
        var compressedCount = 0
        var keptCount = 0
        var totalBytes = 0L
        uris.forEach { uri ->
            runCatching {
                val sourceName = getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
                val sourceMime = getFileMimeType(uri)

                // 图片优先压缩后再落盘：长边超限才等比缩小，JPEG 质量取 88。
                // 返回 null（无需压缩 / 压缩失败）时按原样复制，保证发送链路不退化。
                val compressedFile: File? =
                    if (ImageCompressor.isCompressibleImage(sourceMime)) {
                        val jpgName = buildUuidFileName(
                            displayName = sourceName.substringBeforeLast('.') + ".jpg",
                            mimeType = "image/jpeg",
                        )
                        val jpgFile = dir.resolve(jpgName)
                        if (!jpgFile.exists()) {
                            jpgFile.createNewFile()
                        }
                        val result = ImageCompressor.compressToFile(context, uri, jpgFile)
                        if (result != null && jpgFile.length() > MAX_ATTACHMENT_BYTES) {
                            jpgFile.delete()
                            error("Attachment exceeds the $MAX_ATTACHMENT_BYTES byte limit")
                        }
                        if (result != null) {
                            compressedCount++
                            jpgFile
                        } else {
                            jpgFile.delete()
                            null
                        }
                    } else {
                        null
                    }

                val file: File
                val guessedMime: String
                if (compressedFile != null) {
                    file = compressedFile
                    guessedMime = "image/jpeg"
                } else {
                    val fileName = buildUuidFileName(displayName = sourceName, mimeType = sourceMime)
                    file = dir.resolve(fileName)
                    if (!file.exists()) {
                        file.createNewFile()
                    }
                    val inputStream = context.contentResolver.openInputStream(uri)
                        ?: error("Failed to open input stream for $uri")
                    inputStream.use { input -> copyBounded(input, file) }
                    guessedMime = sourceMime ?: guessMimeType(file, sourceName)
                    keptCount++
                }
                totalBytes += file.length()
                trackManagedFile(
                    folder = FileFolders.UPLOAD,
                    file = file,
                    displayName = sourceName,
                    mimeType = guessedMime
                )
                newUris.add(file.toUri())
            }.onFailure {
                AppLog.e(TAG, "createChatFilesByContents: Failed to save file from $uri", it)
                Logging.log(
                    TAG,
                    "createChatFilesByContents: Failed to save file from $uri ${it.message} | ${it.stackTraceToString()}"
                )
                failedUris.add(uri)
            }
        }
        AppLog.i(
            TAG,
            "createChatFilesByContents: saved ${newUris.size}/${uris.size} files " +
                "($compressedCount compressed, $keptCount kept as-is, ${totalBytes / 1024}KB)",
        )
        return ChatFilesCopyResult(saved = newUris, failed = failedUris)
    }

    fun createChatFilesByByteArrays(
        byteArrays: List<ByteArray>,
        displayName: String = "image.png",
        mimeType: String = "image/png",
    ): List<Uri> {
        val newUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        byteArrays.forEach { byteArray ->
            require(byteArray.size.toLong() <= MAX_ATTACHMENT_BYTES) {
                "Attachment exceeds the $MAX_ATTACHMENT_BYTES byte limit"
            }
            val fileName = buildUuidFileName(displayName = displayName, mimeType = mimeType)
            val file = dir.resolve(fileName)
            if (!file.exists()) {
                file.createNewFile()
            }
            val newUri = file.toUri()
            file.outputStream().use { outputStream ->
                outputStream.write(byteArray)
            }
            trackManagedFile(
                folder = FileFolders.UPLOAD,
                file = file,
                displayName = displayName,
                mimeType = mimeType
            )
            newUris.add(newUri)
        }
        return newUris
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun convertBase64ImagePartToLocalFile(message: UIMessage): UIMessage =
        withContext(Dispatchers.IO) {
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Image -> {
                            if (part.url.startsWith("data:image")) {
                                val sourceByteArray = Base64.decode(part.url.substringAfter("base64,").toByteArray())
                                val bitmap = BitmapFactory.decodeByteArray(sourceByteArray, 0, sourceByteArray.size)
                                val byteArray = FileUtils.compressBitmapToPng(bitmap)
                                val urls = createChatFilesByByteArrays(listOf(byteArray))
                                AppLog.i(
                                    TAG,
                                    "convertBase64ImagePartToLocalFile: convert base64 img to ${urls.joinToString(", ")}"
                                )
                                part.copy(
                                    url = urls.first().toString(),
                                )
                            } else {
                                part
                            }
                        }

                        else -> part
                    }
                }
            )
        }

    fun deleteChatFiles(uris: List<Uri>) {
        val relativePaths = mutableSetOf<String>()
        val deletedFiles = mutableListOf<File>()
        uris.filter { it.toString().startsWith("file:") }.forEach { uri ->
            val file = uri.toFile()
            getRelativePathInFilesDir(file)?.let { relativePaths.add(it) }
            if (file.exists() && !file.delete()) {
                AppLog.w(TAG, "deleteChatFiles: could not delete ${file.absolutePath}")
            } else {
                deletedFiles.add(file)
            }
        }
        forgetDocumentCache(context, deletedFiles)
        if (relativePaths.isNotEmpty()) {
            appScope.launch(Dispatchers.IO) {
                relativePaths.forEach { path ->
                    repository.deleteByPath(path)
                }
            }
        }
    }

    suspend fun countChatFiles(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val files = context.filesDir.resolve(FileFolders.UPLOAD).listFiles()
        if (files == null) Pair(0, 0) else Pair(files.size, files.sumOf { it.length() })
    }

    fun createChatTextFile(text: String): UIMessagePart.Document {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD).apply { if (!exists()) mkdirs() }
        val fileName = buildUuidFileName(displayName = "pasted_text.txt", mimeType = "text/plain")
        val file = dir.resolve(fileName)
        file.writeText(text)
        trackManagedFile(
            folder = FileFolders.UPLOAD,
            file = file,
            displayName = "pasted_text.txt",
            mimeType = "text/plain"
        )
        return UIMessagePart.Document(
            url = file.toUri().toString(),
            fileName = "pasted_text.txt",
            mime = "text/plain"
        )
    }

    fun getImagesDir(): File =
        context.filesDir.resolve(FileFolders.IMAGES).apply { if (!exists()) mkdirs() }

    @OptIn(ExperimentalEncodingApi::class)
    fun createImageFileFromBase64(base64Data: String, filePath: String): File {
        val data = if (base64Data.startsWith("data:image")) {
            base64Data.substringAfter("base64,")
        } else {
            base64Data
        }

        val byteArray = Base64.decode(data.toByteArray())
        val file = File(filePath)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArray)
        return file
    }

    fun listImageFiles(): List<File> {
        val imagesDir = getImagesDir()
        return imagesDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in listOf("png", "jpg", "jpeg", "webp") }
            ?.toList()
            ?: emptyList()
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun saveMessageImage(activityContext: Context, image: String) = withContext(Dispatchers.IO) {
        val activity = requireNotNull(activityContext.getActivity()) { "Activity not found" }
        when {
            image.startsWith("data:image") -> {
                // Malformed payload or non-image bytes must fail loudly: both callers
                // show a failure toast on exception and a success toast only after this
                // returns normally, so swallowing here would report a false success.
                val payload = image.substringAfter("base64,")
                if (payload.length.toLong() > MAX_MESSAGE_IMAGE_BYTES / 3 * 4 + 4) {
                    AppLog.e(TAG, "saveMessageImage: data:image payload exceeds the size limit")
                    error("Image exceeds the ${MAX_MESSAGE_IMAGE_BYTES / (1024 * 1024)} MB limit")
                }
                val byteArray = runCatching { Base64.decode(payload.toByteArray()) }.getOrNull()
                val bitmap = byteArray?.let { decodeSampled(it) }
                if (bitmap == null) {
                    AppLog.e(TAG, "saveMessageImage: failed to decode data:image payload (${image.take(64)}…)")
                    error("Failed to decode data:image payload")
                } else {
                    activityContext.exportImage(activity, bitmap)
                }
            }

            image.startsWith("file:") -> {
                val file = image.toUri().toFile()
                activityContext.exportImageFile(activity, file)
            }

            image.startsWith("/") -> {
                activityContext.exportImageFile(activity, File(image))
            }

            image.startsWith("http") -> {
                // The URL comes from a model/provider reply: route it through the egress
                // guard so it cannot reach LAN/loopback services, cap the download, and
                // decode sampled so a huge image cannot OOM the save path.
                val client = OkHttpClient.Builder().addCleartextGate().build().withEgressGuard()
                val request = Request.Builder().url(image).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        AppLog.e(
                            TAG,
                            "saveMessageImage: Failed to download image from $image, response code: ${response.code}"
                        )
                        error("Failed to download image from $image, response code: ${response.code}")
                    }
                    val bytes = readBounded(response.body.byteStream(), MAX_MESSAGE_IMAGE_BYTES)
                    val bitmap = decodeSampled(bytes)
                    if (bitmap == null) {
                        AppLog.e(TAG, "saveMessageImage: downloaded content is not a decodable image: $image")
                        error("Downloaded content is not a decodable image: $image")
                    } else {
                        activityContext.exportImage(activity, bitmap)
                    }
                }
            }

            else -> error("Invalid image format")
        }
    }


    suspend fun syncFolder(folder: String = FileFolders.UPLOAD): SyncResult = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        val diskFiles = if (dir.exists()) {
            dir.listFiles()?.filter { it.isFile }
                ?: return@withContext SyncResult(inserted = 0, removed = 0)
        } else {
            emptyList()
        }

        // 磁盘 -> 数据库：补录尚未登记的文件
        var inserted = 0
        val diskRelativePaths = HashSet<String>()
        diskFiles.forEach { file ->
            val relativePath = "${folder}/${file.name}"
            diskRelativePaths.add(relativePath)
            val existing = repository.getByPath(relativePath)
            if (existing == null) {
                val now = System.currentTimeMillis()
                val displayName = file.name
                val mimeType = guessMimeType(file, displayName)
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = file.lastModified().takeIf { it > 0 } ?: now,
                        updatedAt = now,
                    )
                )
                inserted += 1
            }
        }

        // 数据库 -> 磁盘：清理文件已不存在的孤儿记录
        var removed = 0
        repository.listByFolder(folder).first().forEach { entity ->
            if (entity.relativePath !in diskRelativePaths && !getFile(entity).isFile) {
                removed += repository.deleteByPath(entity.relativePath)
            }
        }

        SyncResult(inserted = inserted, removed = removed)
    }

    /**
     * Drop managed records for paths a file tool already deleted from disk, so the
     * files page and storage counts stay accurate without waiting for the next
     * startup sync. Directory paths remove every record under them.
     */
    suspend fun removeManagedRecordsForDeletedPaths(absolutePaths: Collection<String>): Int =
        withContext(Dispatchers.IO) {
            var removed = 0
            absolutePaths.forEach { path ->
                val relative = getRelativePathInFilesDir(File(path)) ?: return@forEach
                removed += repository.deleteByPathPrefix(relative)
            }
            forgetDocumentCache(context, absolutePaths.map { File(it) })
            removed
        }

    /** Relative paths of every managed record in [folders] (storage audit orphan check). */
    suspend fun managedRelativePaths(folders: List<String>): Set<String> =
        withContext(Dispatchers.IO) {
            folders.flatMap { folder -> repository.listByFolder(folder).first() }
                .map { it.relativePath }
                .toSet()
        }

    suspend fun delete(id: Long, deleteFromDisk: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val entity = repository.getById(id) ?: return@withContext false
        if (deleteFromDisk) {
            val file = getFile(entity)
            // The DB row is only dropped when the disk file is actually gone:
            // deleting the row while the file remains would orphan the file
            // (no record left to retry from) and the API would report "deleted"
            // for a file still on disk.
            if (file.exists() && !runCatching { file.delete() }.getOrDefault(false)) {
                AppLog.w(TAG, "delete: could not delete file from disk: ${file.absolutePath}")
                throw IOException("Failed to delete file from disk: ${file.absolutePath}")
            }
            forgetDocumentCache(context, listOf(file))
        }
        repository.deleteById(id) > 0
    }

    suspend fun deleteAll(folder: String = FileFolders.UPLOAD): Boolean = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        val entries = dir.listFiles()
        if (dir.exists() && entries == null) {
            return@withContext false
        }

        val entryFiles = entries.orEmpty().toList()
        var allDeletedFromDisk = true
        entryFiles.forEach { entry ->
            // 不跟随软链删除：条目树里的目录链接只删链接本身，不连带删目标内容
            if (!runCatching { deleteRecursivelyNoFollow(entry) }.getOrDefault(false)) {
                allDeletedFromDisk = false
            }
        }

        forgetDocumentCache(context, entryFiles.filter { !it.exists() })
        if (allDeletedFromDisk) {
            repository.deleteByFolder(folder)
            return@withContext true
        }

        repository.listByFolder(folder).first().forEach { entity ->
            if (!getFile(entity).exists()) {
                repository.deleteById(entity.id)
            }
        }
        false
    }

    suspend fun deleteOlderThan(
        folder: String = FileFolders.UPLOAD,
        cutoffMillis: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        var allDeleted = true
        repository.listByFolder(folder).first()
            .filter { it.createdAt < cutoffMillis }
            .forEach { entity ->
                val file = getFile(entity)
                // 断链也算在盘上：exists() 跟随链接会把断链误判已删、只删数据库行留孤儿链接
                val deletedFromDisk = !Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    runCatching { deleteRecursivelyNoFollow(file) }.getOrDefault(false)

                if (deletedFromDisk) {
                    forgetDocumentCache(context, listOf(file))
                    if (repository.deleteById(entity.id) == 0) {
                        allDeleted = false
                    }
                } else {
                    allDeleted = false
                }
            }
        allDeleted
    }

    private fun createTargetFile(folder: String, displayName: String, mimeType: String?): File {
        val dir = File(context.filesDir, folder)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, FileUtils.buildUuidFileName(displayName = displayName, mimeType = mimeType))
    }

    private fun buildUuidFileName(displayName: String?, mimeType: String?): String =
        FileUtils.buildUuidFileName(displayName, mimeType)

    private suspend fun createManagedFileEntity(
        folder: String,
        file: File,
        displayName: String,
        mimeType: String,
    ): ManagedFileEntity {
        val now = System.currentTimeMillis()
        return repository.insert(
            ManagedFileEntity(
                folder = folder,
                relativePath = buildRelativePath(folder, file),
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = file.length(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    /**
     * 同步登记托管文件（await insert 完成）。头像保存用——fire-and-forget 的 trackManagedFile
     * 不 await，导致 DB 可能在 saveAvatarImage 返回后仍未登记，文件管理页「头像」显示为空。
     */
    private suspend fun trackManagedFileAwait(folder: String, file: File, displayName: String, mimeType: String) {
        val relativePath = buildRelativePath(folder, file)
        val existing = repository.getByPath(relativePath)
        if (existing != null) return
        val now = System.currentTimeMillis()
        repository.insert(
            ManagedFileEntity(
                folder = folder,
                relativePath = relativePath,
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = file.length(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    private fun trackManagedFile(folder: String, file: File, displayName: String, mimeType: String) {
        val relativePath = buildRelativePath(folder, file)
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val existing = repository.getByPath(relativePath)
                if (existing != null) {
                    return@runCatching
                }
                val now = System.currentTimeMillis()
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.e(TAG, "trackManagedFile: Failed to track file ${file.absolutePath}", it)
                Logging.log(
                    TAG,
                    "trackManagedFile: Failed to track file ${file.absolutePath} ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
    }

    private fun buildRelativePath(folder: String, file: File): String =
        FileUtils.buildRelativePath(folder, file)

    private fun getRelativePathInFilesDir(file: File): String? =
        FileUtils.getRelativePathInFilesDir(context.filesDir, file)

    fun getFileNameFromUri(uri: Uri): String? =
        FileUtils.getFileNameFromUri(context, uri)

    fun getFileMimeType(uri: Uri): String? =
        FileUtils.getFileMimeType(context, uri)

    private fun guessMimeType(file: File, fileName: String): String =
        FileUtils.guessMimeType(file, fileName)
}

data class SyncResult(
    val inserted: Int,
    val removed: Int,
)

object FileFolders {
    const val UPLOAD = "upload"
    const val AVATARS = "avatars"
    const val SKILLS = "skills"
    const val FONTS = "fonts"
    const val TOOL_OUTPUTS = "tool_outputs"
    const val IMAGES = "images"
    const val MEDIA_CREATION = "media_creation"
    const val CHAT_DRAFTS = "chat_drafts"
}

suspend fun FilesManager.saveUploadFromUri(
    uri: Uri,
    displayName: String? = null,
    mimeType: String? = null,
): ManagedFileEntity = saveManagedFromUri(
    folder = FileFolders.UPLOAD,
    uri = uri,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadFromBytes(
    bytes: ByteArray,
    displayName: String,
    mimeType: String = "application/octet-stream",
): ManagedFileEntity = saveManagedFromBytes(
    folder = FileFolders.UPLOAD,
    bytes = bytes,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadText(
    text: String,
    displayName: String = "pasted_text.txt",
    mimeType: String = "text/plain",
): ManagedFileEntity = saveManagedText(
    folder = FileFolders.UPLOAD,
    text = text,
    displayName = displayName,
    mimeType = mimeType,
)


    /** Single attachment landing cap; oversized copies fail loudly instead of filling disk. */
    internal const val MAX_ATTACHMENT_BYTES: Long = 100L * 1024 * 1024

    /** Avatar source cap; avatars are images, anything larger is rejected before decoding. */
    internal const val MAX_AVATAR_BYTES: Long = 20L * 1024 * 1024

    /** Remote/data message-image cap, aligned with the encoder download bound. */
    internal const val MAX_MESSAGE_IMAGE_BYTES: Long = 32L * 1024 * 1024

    /** Longest edge kept when decoding a saved message image; bounds bitmap memory. */
    internal const val MAX_MESSAGE_IMAGE_DIMENSION: Int = 8192

    /**
     * Stream-copy [input] to [target] refusing more than [maxBytes]; on overflow the
     * partial file is deleted and an [IOException] is thrown so callers surface the
     * failure instead of silently keeping a truncated attachment.
     */
    internal fun copyBounded(input: java.io.InputStream, target: File, maxBytes: Long = MAX_ATTACHMENT_BYTES) {
        var completed = false
        try {
            target.outputStream().use { output -> copyStreamBounded(input, output, maxBytes) }
            completed = true
        } finally {
            if (!completed) target.delete()
        }
    }

    private fun copyStreamBounded(input: java.io.InputStream, output: java.io.OutputStream, maxBytes: Long) {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IOException("Attachment exceeds the $maxBytes byte limit")
            }
            output.write(buffer, 0, read)
        }
    }

    /** Bounded stream read for message images; overflow is an explicit failure. */
    internal fun readBounded(input: java.io.InputStream, maxBytes: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                error("Image exceeds the ${maxBytes / (1024 * 1024)} MB limit")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

private fun sha256(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

private fun sha256File(file: File): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Decode with power-of-two sampling so the longest edge stays within the cap. */
internal fun decodeSampled(bytes: ByteArray): android.graphics.Bitmap? {
    val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, probe)
    var sample = 1
    while (maxOf(probe.outWidth, probe.outHeight) / sample > MAX_MESSAGE_IMAGE_DIMENSION) {
        sample *= 2
    }
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

/**
 * Whether a picked file's content is text. Known document/text MIME types are
 * decided by the caller; this only sniffs the head bytes. A stream that cannot
 * be opened reports true so the copy step surfaces the real read failure
 * instead of a misleading unsupported-type message.
 */
internal fun isTextContent(context: Context, uri: Uri): Boolean = runCatching {
    val input = context.contentResolver.openInputStream(uri) ?: return@runCatching true
    input.use { detectTextCharset(it) != null }
}.getOrDefault(true)

internal fun forgetDocumentCache(context: Context, files: Collection<File>) {
    if (files.isNotEmpty()) {
        runCatching { DocumentReader(context.cacheDir).forget(files) }
    }
}
