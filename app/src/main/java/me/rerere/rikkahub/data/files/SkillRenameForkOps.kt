package me.rerere.rikkahub.data.files

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.log.AppLog

private const val SKILL_RENAME_TAG = "SkillManager"

/**
 * Rename a user skill: directory, declared name in every root SKILL*.md,
 * rollback snapshot, JS secrets, and assistant enablement references all
 * move together; the origin sidecar rides inside the directory and its
 * baseline hash is refreshed so the rename alone does not read as a local
 * modification. Read-only builtins have no user directory and are refused.
 * Renaming a seeded bundled skill records the old name as deleted so the
 * seed loop does not resurrect it under the old name.
 */
suspend fun SkillManager.renameSkill(oldName: String, newName: String): me.rerere.rikkahub.skills.SkillRenameResult =
    withContext(Dispatchers.IO) {
        val targetName = newName.trim()
        me.rerere.rikkahub.skills.skillNameProblem(
            candidate = targetName,
            existingNames = listSkills().map { it.name },
            currentName = oldName,
        )?.let { return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Rejected(it) }

        val oldDir = resolveUserSkillDir(oldName)
            ?.takeIf { it.isDirectory && it.resolve("SKILL.md").isFile }
            ?: return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Failed
        val newDir = resolveUserSkillDir(targetName)
            ?: return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Failed
        val versionsRoot = getSkillsDir().resolve(SkillManager.VERSIONS_DIR_NAME)
        val oldVersions = versionsRoot.resolve(oldName)
        val newVersions = versionsRoot.resolve(targetName)
        if (existsNoFollow(newDir) || existsNoFollow(newVersions)) {
            return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Rejected(
                me.rerere.rikkahub.skills.SkillNameProblem.CONFLICT
            )
        }
        // Rewrite plan computed before anything moves: a malformed SKILL.md
        // refuses the rename with the old directory untouched.
        val plan = planSkillMdRewrites(oldDir, targetName)
            ?: return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Failed

        // Secrets move first, while nothing else has changed: a failure here
        // leaves the skill exactly as it was instead of reporting success
        // with the secrets still bound to the old name.
        if (!moveSkillSecrets(oldName, targetName)) {
            return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Failed
        }
        if (!oldDir.renameTo(newDir)) {
            AppLog.w(SKILL_RENAME_TAG, "renameSkill: could not move $oldName to $targetName")
            moveSkillSecrets(targetName, oldName)
            return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Failed
        }
        val applied = applySkillRename(
            oldName = oldName,
            targetName = targetName,
            oldDir = oldDir,
            newDir = newDir,
            versionsRoot = versionsRoot,
            oldVersions = oldVersions,
            newVersions = newVersions,
            plan = plan,
        )
        if (!applied) {
            moveSkillSecrets(targetName, oldName)
            return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Failed
        }
        if (!syncSkillRenameReferences(oldName, targetName)) {
            rollbackSkillRename(oldName, targetName, oldDir, newDir, oldVersions, newVersions, plan)
            moveSkillSecrets(targetName, oldName)
            return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Failed
        }
        me.rerere.rikkahub.skills.SkillRenameResult.Success
    }


/** Original and rewritten root SKILL*.md contents for a rename. */
private data class SkillMdRewritePlan(
    val originals: Map<String, String>,
    val rewrites: Map<String, String>,
)

private fun SkillManager.planSkillMdRewrites(dir: File, targetName: String): SkillMdRewritePlan? {
    val rewrites = LinkedHashMap<String, String>()
    val originals = LinkedHashMap<String, String>()
    for (file in dir.listFiles().orEmpty()) {
        if (!file.isFile || !me.rerere.rikkahub.skills.isSkillMdPath(file.name)) continue
        // Any root SKILL*.md that cannot be read within the size cap aborts
        // the rename before anything moves; silently skipping it would leave
        // the old declared name behind in a localized file.
        val original = runCatching {
            readBoundedSkillText(file, SkillManager.MAX_SKILL_FILE_BYTES)
        }.getOrNull() ?: return null
        val rewritten = me.rerere.rikkahub.skills.rewriteSkillMdName(original, targetName)
        if (file.name == "SKILL.md" && rewritten == null) return null
        if (rewritten != null) {
            originals[file.name] = original
            rewrites[file.name] = rewritten
        }
    }
    return if ("SKILL.md" in rewrites) SkillMdRewritePlan(originals, rewrites) else null
}

/**
 * Land a rename whose directory already moved: rewrite SKILL*.md, move and
 * retarget the rollback snapshot, refresh the origin baseline. Any failure
 * rolls the directory and snapshot back and restores the original files.
 */
private fun SkillManager.applySkillRename(
    oldName: String,
    targetName: String,
    oldDir: File,
    newDir: File,
    versionsRoot: File,
    oldVersions: File,
    newVersions: File,
    plan: SkillMdRewritePlan,
): Boolean {
    var versionsMoved = false
    try {
        for ((fileName, rewritten) in plan.rewrites) {
            if (!saveSkillFile(targetName, fileName, rewritten)) {
                throw IOException("could not rewrite $fileName for $targetName")
            }
        }
        if (existsNoFollow(oldVersions)) {
            versionsRoot.mkdirs()
            if (!oldVersions.renameTo(newVersions)) {
                throw IOException("could not move rollback snapshot for $oldName")
            }
            versionsMoved = true
            retargetRollbackSnapshot(newVersions, targetName)
        }
        refreshOriginBaselineHash(targetName)
        if (!markUserOverrideIfBundled(targetName, newDir)) {
            throw IOException("could not mark $targetName as user-overridden")
        }
        return true
    } catch (e: IOException) {
        AppLog.w(SKILL_RENAME_TAG, "renameSkill: rolling back $oldName -> $targetName", e)
        rollbackSkillRename(
            oldName, targetName, oldDir, newDir,
            if (versionsMoved) oldVersions else null,
            if (versionsMoved) newVersions else null,
            plan,
        )
        return false
    }
}

/**
 * Undo a landed rename: snapshot and directory move back, original
 * SKILL*.md contents restored. Every step is checked and logged; a failed
 * rollback is reported in the log instead of passing silently.
 */
private fun SkillManager.rollbackSkillRename(
    oldName: String,
    targetName: String,
    oldDir: File,
    newDir: File,
    oldVersions: File?,
    newVersions: File?,
    plan: SkillMdRewritePlan,
) {
    if (oldVersions != null && newVersions != null && existsNoFollow(newVersions)) {
        if (!newVersions.renameTo(oldVersions)) {
            AppLog.e(SKILL_RENAME_TAG, "renameSkill: rollback snapshot move failed for $targetName")
        }
    }
    if (newDir.renameTo(oldDir)) {
        for ((fileName, original) in plan.originals) {
            if (!saveSkillFile(oldName, fileName, original)) {
                AppLog.e(SKILL_RENAME_TAG, "renameSkill: rollback restore failed for $fileName")
            }
        }
    } else {
        AppLog.e(SKILL_RENAME_TAG, "renameSkill: rollback move failed for $targetName")
    }
}

/** Move JS secrets between skill names; false when the move failed. */
private fun SkillManager.moveSkillSecrets(fromName: String, toName: String): Boolean =
    runCatching {
        me.rerere.rikkahub.skills.js.SkillSecretsStore(context)
            .renameSkill(fromName, toName)
    }.onFailure {
        AppLog.w(SKILL_RENAME_TAG, "renameSkill: could not move JS secrets for $fromName", it)
    }.isSuccess

/** Move assistant enablement references to the new name; false on failure. */
private suspend fun SkillManager.syncSkillRenameReferences(
    oldName: String,
    targetName: String,
): Boolean = runCatching {
    val oldIsBundled = oldName in bundledSkillNames()
    settingsStore.updateOrThrow { settings ->
        settings.copy(
            deletedBundledSkills = if (oldIsBundled) {
                settings.deletedBundledSkills + oldName
            } else {
                settings.deletedBundledSkills
            },
            assistants = settings.assistants.map { assistant ->
                if (oldName in assistant.enabledSkills) {
                    assistant.copy(
                        enabledSkills = assistant.enabledSkills
                            .mapTo(LinkedHashSet()) { if (it == oldName) targetName else it }
                    )
                } else {
                    assistant
                }
            },
        )
    }
}.onFailure {
    AppLog.w(SKILL_RENAME_TAG, "renameSkill: could not sync references for $oldName", it)
}.isSuccess

/**
 * Copy a skill package under a new name, builtins included: the source may
 * be the read-only builtin mirror, the copy always lands as a user skill.
 * App-reserved markers are not copied and JS secrets stay with the source;
 * recording the DERIVED origin is the caller's step.
 */
suspend fun SkillManager.duplicateSkill(
    sourceName: String,
    newName: String,
): me.rerere.rikkahub.skills.SkillRenameResult = withContext(Dispatchers.IO) {
    val targetName = newName.trim()
    me.rerere.rikkahub.skills.skillNameProblem(
        candidate = targetName,
        existingNames = listSkills().map { it.name },
    )?.let { return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Rejected(it) }
    val sourceDir = resolveSkillDir(sourceName)
        ?.takeIf { it.isDirectory && it.resolve("SKILL.md").isFile }
        ?: return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Failed
    val files = try {
        readSkillPackage(sourceDir)
    } catch (e: IOException) {
        AppLog.w(SKILL_RENAME_TAG, "duplicateSkill: cannot read package for $sourceName", e)
        return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Failed
    }
    val retargeted = me.rerere.rikkahub.skills.retargetSkillPackage(files, targetName)
        ?: return@withContext me.rerere.rikkahub.skills.SkillRenameResult.Failed
    if (saveSkillFileBytesAtomically(targetName, retargeted)) {
        me.rerere.rikkahub.skills.SkillRenameResult.Success
    } else {
        me.rerere.rikkahub.skills.SkillRenameResult.Failed
    }
}

/** Package files of [dir], reserved markers excluded, links refused. */
private fun SkillManager.readSkillPackage(dir: File): Map<String, ByteArray> {
    val files = LinkedHashMap<String, ByteArray>()
    var totalBytes = 0L
    Files.walk(dir.toPath()).use { stream ->
        val iterator = stream.iterator()
        while (iterator.hasNext()) {
            val path = iterator.next()
            if (path == dir.toPath()) continue
            val relative = dir.toPath().relativize(path).toString()
                .replace(File.separatorChar, '/')
            if (Files.isSymbolicLink(path)) {
                throw IOException("skill package contains a symbolic link: $relative")
            }
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue
            if (SkillPaths.isReservedFilePath(relative)) continue
            if (files.size >= SkillManager.MAX_SKILL_PACKAGE_FILES) {
                throw IOException("skill package contains too many files")
            }
            val bytes = path.toFile().readBytes()
            totalBytes += bytes.size
            if (totalBytes > SkillManager.MAX_SKILL_PACKAGE_BYTES) {
                throw IOException("skill package exceeds the size cap")
            }
            files[relative] = bytes
        }
    }
    return files
}

/**
 * After a rename, point the rollback snapshot at the new name: rewrite the
 * declared name in its SKILL*.md files and refresh the recorded baseline
 * hash, so rollback validation still matches the renamed skill.
 */
private fun SkillManager.retargetRollbackSnapshot(versionsDir: File, newName: String) {
    val previousDir = versionsDir.resolve("previous")
    if (!previousDir.isDirectory) return
    for (file in previousDir.listFiles().orEmpty()) {
        if (!file.isFile || !me.rerere.rikkahub.skills.isSkillMdPath(file.name)) continue
        val original = runCatching {
            readBoundedSkillText(file, SkillManager.MAX_SKILL_FILE_BYTES)
        }.getOrNull() ?: throw IOException("could not read rollback snapshot ${file.name}")
        val rewritten = me.rerere.rikkahub.skills.rewriteSkillMdName(original, newName)
            ?: continue
        val tmp = File(previousDir, ".${file.name}.save.tmp-${java.util.UUID.randomUUID()}")
        tmp.writeText(rewritten)
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("could not retarget rollback snapshot ${file.name}")
        }
    }
    refreshSidecarHash(
        sidecar = versionsDir.resolve("previous-meta.json"),
        packageDir = previousDir,
    )
}

/** Refresh the origin sidecar baseline hash after a rename rewrote SKILL.md. */
private fun SkillManager.refreshOriginBaselineHash(skillName: String) {
    val dir = resolveUserSkillDir(skillName) ?: return
    refreshSidecarHash(dir.resolve(".skill-origin.json"), dir)
}

/**
 * Recompute `installed_hash` in an origin sidecar from [packageDir] when a
 * baseline was recorded; an unknown (blank) baseline stays unknown.
 */
private fun SkillManager.refreshSidecarHash(sidecar: File, packageDir: File) {
    if (!sidecar.isFile) return
    try {
        val raw = readBoundedSkillText(sidecar, SkillManager.MAX_SKILL_FILE_BYTES)
            ?: throw IOException("could not read origin sidecar ${sidecar.name}")
        val meta = me.rerere.rikkahub.skills.SkillOriginMeta.decode(raw)
            ?: throw IOException("could not decode origin sidecar ${sidecar.name}")
        if (meta.installedHash.isBlank()) return
        val hash = me.rerere.rikkahub.skills.hashSkillFiles(readSkillPackage(packageDir))
        val temp = File(sidecar.parentFile, sidecar.name + ".tmp-" + java.util.UUID.randomUUID())
        temp.writeText(meta.copy(installedHash = hash).encode())
        if (!temp.renameTo(sidecar)) {
            temp.delete()
            throw IOException("could not refresh origin sidecar ${sidecar.name}")
        }
    } catch (e: IOException) {
        AppLog.w(SKILL_RENAME_TAG, "refreshSidecarHash: could not refresh ${sidecar.absolutePath}", e)
        throw e
    }
}
