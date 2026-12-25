@file:Suppress("TooGenericExceptionCaught", "EmptyElseBlock") // 恢复事务：失败即整体回滚，底层异常类型不可枚举；when 分支需显式兜底
package me.rerere.rikkahub.data.sync


import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Base64
import me.rerere.workspace.deleteRecursivelyNoFollow

/** File-only transaction core shared by startup restore and filesystem fixture tests. */
internal object RestoreFileTransaction {
    fun install(
        transaction: File,
        targets: List<File>,
        stagedToTargets: List<Pair<File, File>>,
        identifyTarget: (File) -> String,
        resolveTarget: (String) -> File,
        validateInstalledState: () -> Unit,
        failAfterOperations: Int? = null,
        syncDir: (File) -> Unit = ::syncDirectory,
    ) {
        check(!transaction.exists()) { "Unrecovered restore transaction" }
        // 移动任何原件之前先预检：暂存源必须齐全，且每个目标的日志编码能往返
        // 解析回同一文件。编码对不上时在这里失败，原件与暂存都原样保留可重试，
        // 不会走到「原件已移走、回滚又解析不了」的死局。
        stagedToTargets.forEach { (staged, target) ->
            require(targets.any { it == target }) { "Install target was not journaled" }
            require(staged.isFile) { "Missing staged restore file: $staged" }
        }
        val identities = targets.map { target ->
            val identity = identifyTarget(target)
            check(resolveTarget(identity).canonicalFile == target.canonicalFile) {
                "Restore target identity does not round-trip: $identity"
            }
            identity
        }
        check(transaction.mkdirs()) { "Cannot create restore transaction" }
        val originals = File(transaction, "originals").apply { check(mkdirs()) }
        val names = targets.indices.map { i -> "$i-${targets[i].name}" }
        val present = targets.map { it.exists() }
        // 日志 v2：文件名与目标标识一律 Base64url 编码，含换行/制表符的合法
        // 文件名也能无损往返；旧版制表符分列日志在 rollback 里兼容解析。
        durableWrite(File(transaction, "journal"), buildString {
            append("v2\n")
            targets.indices.forEach { i ->
                append(encodeJournalField(names[i])).append('\t')
                append(present[i].toString()).append('\t')
                append(encodeJournalField(identities[i])).append('\n')
            }
        })
        syncDir(transaction)
        var operations = 0
        fun operationCompleted() {
            operations++
            if (failAfterOperations == operations) error("Injected restore installation failure")
        }
        try {
            val dirtyOriginalDirs = LinkedHashSet<File>()
            targets.forEachIndexed { i, target ->
                if (present[i]) {
                    move(target, File(originals, names[i]))
                    dirtyOriginalDirs.add(originals)
                    target.parentFile?.let { dirtyOriginalDirs.add(it) }
                    operationCompleted()
                }
            }
            syncDirectories(dirtyOriginalDirs, syncDir)
            val dirtyTargetDirs = LinkedHashSet<File>()
            stagedToTargets.forEach { (staged, target) ->
                require(targets.any { it == target }) { "Install target was not journaled" }
                require(staged.isFile) { "Missing staged restore file: $staged" }
                move(staged, target)
                dirtyTargetDirs.add(requireNotNull(target.parentFile))
                operationCompleted()
            }
            syncDirectories(dirtyTargetDirs, syncDir)
            validateInstalledState()
        } catch (failure: Throwable) {
            try { rollback(transaction, resolveTarget) }
            catch (rollbackFailure: Throwable) { failure.addSuppressed(rollbackFailure) }
            throw failure
        }
    }

    /** Finalize only after the application has opened the restored Room database successfully. */
    fun confirm(transaction: File, pending: File) {
        check(File(transaction, "journal").isFile) { "Restore transaction journal missing" }
        durableWrite(File(transaction, "COMMITTED"), "ok")
        syncDirectory(transaction)
        finalizeCommitted(transaction, pending)
    }

    /**
     * 已提交事务的收尾（正常确认与中断恢复共用，可重复执行）：
     * 先删 pending 并同步父目录，最后才删带 COMMITTED 标记的事务目录。
     * 中途退出时下次启动仍能看到 COMMITTED 并重跑本收尾，不会把已安装、
     * 源文件已移走的任务误当成新恢复。
     */
    fun finalizeCommitted(transaction: File, pending: File) {
        val parent = requireNotNull(transaction.parentFile)
        if (pending.exists()) {
            check(deleteRecursivelyNoFollow(pending)) { "Cannot remove committed staged restore" }
            syncDirectory(parent)
        }
        if (transaction.exists()) {
            check(deleteRecursivelyNoFollow(transaction)) { "Cannot remove committed restore journal" }
            syncDirectory(parent)
        }
    }

    fun rollback(transaction: File, resolveTarget: (String) -> File) {
        val journal = File(transaction, "journal")
        check(journal.isFile) { "Restore rollback journal missing; refusing startup" }
        val originals = File(transaction, "originals")
        val lines = journal.readLines().filter { it.isNotBlank() }
        val versioned = lines.firstOrNull() == "v2"
        (if (versioned) lines.drop(1) else lines).forEach { line ->
            // 旧版日志按制表符分列：只切前两列，目标标识里若含制表符仍可解析。
            val parts = line.split('\t', limit = 3)
            check(parts.size == 3) { "Corrupt restore rollback journal record" }
            val backupName = if (versioned) decodeJournalField(parts[0]) else parts[0]
            val backup = File(originals, backupName)
            val hadOriginal = parts[1].toBooleanStrict()
            val identity = if (versioned) decodeJournalField(parts[2]) else parts[2]
            val target = resolveTarget(identity)
            when {
                backup.exists() -> { if (target.exists()) check(target.delete()); move(backup, target) }
                !hadOriginal -> if (target.exists()) check(target.delete())
                else -> Unit
            }
        }
        check(deleteRecursivelyNoFollow(transaction))
        syncDirectory(requireNotNull(transaction.parentFile))
    }

    fun resolveUnderRoot(root: File, relative: String): File {
        val canonicalRoot = root.canonicalFile
        val target = File(canonicalRoot, relative).canonicalFile
        check(target.path.startsWith(canonicalRoot.path + File.separator)) {
            "Restore target escaped directory boundary"
        }
        var cursor: File? = File(canonicalRoot, relative)
        while (cursor != null && cursor.path != canonicalRoot.path) {
            check(!Files.isSymbolicLink(cursor.toPath())) { "Restore target traverses a symbolic link" }
            cursor = cursor.parentFile
        }
        check(!Files.isSymbolicLink(canonicalRoot.toPath())) { "Restore root is a symbolic link" }
        return target
    }

    /** Reject symlinks and canonical escapes while walking an archive source tree. */
    fun isSafeTreeEntry(root: File, entry: File): Boolean {
        val canonicalRoot = root.canonicalFile
        if (Files.isSymbolicLink(root.toPath())) return false
        var cursor: File? = entry
        while (cursor != null && cursor.path != root.path) {
            if (Files.isSymbolicLink(cursor.toPath())) return false
            cursor = cursor.parentFile
        }
        if (cursor == null) return false
        val canonicalEntry = entry.canonicalFile
        return canonicalEntry == canonicalRoot || canonicalEntry.path.startsWith(canonicalRoot.path + File.separator)
    }

    private fun encodeJournalField(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decodeJournalField(value: String): String =
        String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)

    private fun durableWrite(file: File, text: String) {
        val temp = File(file.parentFile, "${file.name}.tmp-${java.util.UUID.randomUUID()}")
        FileOutputStream(temp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        move(temp, file)
    }

    private fun move(source: File, target: File) {
        val parent = requireNotNull(target.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        try { Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
        catch (_: java.nio.file.AtomicMoveNotSupportedException) { error("Filesystem does not support atomic restore rename") }
    }
}
