package me.rerere.rikkahub.data.ai.tools.local

/**
 * Stable identity of one external-agent channel target, used as the
 * per-channel settings key. The same host over SSH and over the direct
 * bridge are different channels and keep separate values.
 */
internal fun agyChannelKey(
    channel: String,
    sshHostName: String,
    sandboxRoot: String,
    directHost: String,
    directPort: Int,
): String = when (channel) {
    "sandbox" -> "sandbox:" + sandboxRoot.trim()
    "direct" -> "direct:" + directHost.trim().lowercase() + ":" + directPort
    else -> "ssh:" + sshHostName.trim()
}

/**
 * Effective Turbo for one channel: an explicit per-channel entry wins,
 * otherwise the legacy global switch is the initial value, so upgrading
 * never silently turns Turbo off (or on) for a channel.
 */
internal fun agyTurboFor(
    byChannel: Map<String, Boolean>,
    legacyGlobal: Boolean,
    channelKey: String,
): Boolean = byChannel[channelKey] ?: legacyGlobal

/**
 * Whether a working-directory preset is usable as a session cwd: blank
 * (remote home), a POSIX absolute or home-relative path, or a Windows
 * drive/UNC path. Control characters and plain relative paths are
 * rejected so a typo fails in settings instead of on the host.
 */
internal fun agyCwdLooksValid(raw: String): Boolean {
    val cwd = raw.trim()
    if (cwd.isEmpty()) return true
    if (cwd.any { it.isISOControl() }) return false
    if (cwd.startsWith("/") || cwd == "~" || cwd.startsWith("~/")) return true
    val isDrivePath = cwd.length >= 3 && cwd[1] == ':'
    if (isDrivePath && (cwd[2] == '\\' || cwd[2] == '/')) return true
    return cwd.startsWith("\\\\")
}

/**
 * Resolve a configured default mode against the modes the agent actually
 * offers, matching ids with case and separators normalized (accept-edits
 * vs acceptEdits). Null when the agent does not offer it; the caller
 * reports that instead of sending an unknown mode.
 */
internal fun agyResolveDefaultModeId(availableIds: List<String>, wanted: String): String? {
    val target = wanted.trim().lowercase().filter { it.isLetterOrDigit() }
    if (target.isEmpty()) return null
    return availableIds.firstOrNull {
        it.lowercase().filter { c -> c.isLetterOrDigit() } == target
    }
}

