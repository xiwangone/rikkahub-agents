package me.rerere.rikkahub.data.ssh

import android.content.Context
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.local.SshAuth
import me.rerere.rikkahub.data.ai.tools.local.runOnHostOnce
import me.rerere.rikkahub.data.db.entity.SshHostEntity

/**
 * 关闭 SSH 密码登录（POSIX 服务端）。
 *
 * 顺序不可换，且每步都要有据可查：
 * 1. 先用要保留的密钥真连一次（whoami）—— 证明"关掉密码后还能进来"；
 * 2. 备份所有声明 `PasswordAuthentication yes` 的文件后改成 `no`；
 *    若一个都没匹配到，写 `00-password-auth-off.conf`（sshd 对同一项取
 *    **首次出现的值**，00- 前缀保证排在 cloud-init 的 50- 之前生效）；
 * 3. `sshd -t` 校验语法 → `systemctl reload ssh`（reload 不断开现存会话）；
 * 4. 再用同一密钥复验一次；任一步失败自动回滚到备份并回报回滚原因。
 *
 * 不做"顺手改端口 / PermitRootLogin / 防火墙"：那些改动没有等价的安全收益，
 * 却各自带一条能把自己锁在门外的失败路径。
 */
internal object SshPasswordAuthHardening {
    /** 备份目录（回滚命令也指向这里，用户可复制后自己执行）。 */
    const val BACKUP_DIR = "/root/sshd-bak"

    /** drop-in 文件名：前缀 00- 保证在 cloud-init 的 50- 之前被 sshd 读到。 */
    const val FALLBACK_DROPIN = "/etc/ssh/sshd_config.d/00-password-auth-off.conf"

    private const val PREFLIGHT_TIMEOUT_MS = 15_000
    private const val APPLY_TIMEOUT_MS = 30_000
    private const val ROLLBACK_TIMEOUT_MS = 20_000

    /**
     * 备份 → 逐文件改 no → 兜底 drop-in → 语法校验 → reload。
     * 用普通字符串拼接（不用 raw string）：命令里满是 `$` 与正则，
     * raw string 要逐处写 `${'$'}`，改动时极易漏转义。
     */
    fun disablePasswordAuthCommand(): String =
        listOf(
            "set -e",
            "mkdir -p $BACKUP_DIR",
            "for f in /etc/ssh/sshd_config.d/*.conf /etc/ssh/sshd_config; do",
            "  [ -f \"\$f\" ] || continue",
            "  if grep -qiE '^[[:space:]]*PasswordAuthentication[[:space:]]+yes' \"\$f\"; then",
            "    cp -a \"\$f\" \"$BACKUP_DIR/\$(basename \"\$f\").bak\"",
            "    sed -i -E 's/^[[:space:]]*PasswordAuthentication[[:space:]]+yes[[:space:]]*\$" +
                "/PasswordAuthentication no/' \"\$f\"",
            "  fi",
            "done",
            "if ! grep -rqiE '^[[:space:]]*PasswordAuthentication[[:space:]]+no' " +
                "/etc/ssh/sshd_config.d/ /etc/ssh/sshd_config; then",
            "  printf 'PasswordAuthentication no\\n' > $FALLBACK_DROPIN",
            "fi",
            "sshd -t",
            "systemctl reload ssh 2>/dev/null || systemctl reload sshd",
            "echo POLICY_APPLIED",
            "grep -rE '^[[:space:]]*PasswordAuthentication' /etc/ssh/sshd_config /etc/ssh/sshd_config.d/ || true",
        ).joinToString("\n")

    /** 回滚：把备份的 drop-in 拷回去并 reload；界面会把这串原样展示给用户。 */
    fun rollbackCommand(): String =
        listOf(
            "set -e",
            "[ -d $BACKUP_DIR ] || { echo NO_BACKUP; exit 1; }",
            "for f in $BACKUP_DIR/*.bak; do",
            "  [ -f \"\$f\" ] || continue",
            "  cp -a \"\$f\" \"/etc/ssh/sshd_config.d/\$(basename \"\$f\" .bak)\"",
            "done",
            "sshd -t",
            "systemctl reload ssh 2>/dev/null || systemctl reload sshd",
            "echo POLICY_ROLLED_BACK",
        ).joinToString("\n")

    /**
     * 执行加固：验证密钥登录 → 关密码 → 复验。任一步失败自动回滚。
     *
     * @param keyAuth 必须是用密钥的认证（密码认证不可能通过前置验证，属预期拒绝）
     * @return `{ok, step, output?, rollback?, error?}`，供 UI 直接展示
     */
    suspend fun apply(
        context: Context,
        host: SshHostEntity,
        targetUser: String,
        keyAuth: SshAuth,
    ): JsonObject {
        if (keyAuth.privateKey.isNullOrBlank()) {
            return failure("key_auth_required", "Password authentication cannot be used to disable password authentication")
        }
        preflight(context, host, targetUser, keyAuth)?.let { return it }
        val applied = applyPolicy(context, host, targetUser, keyAuth)
        if (applied != null) return applied
        return verifyAfterApply(context, host, targetUser, keyAuth)
    }

    /** 前置：确认这把密钥现在就能登录（否则关掉密码 = 锁死）。返回 null 表示通过。 */
    private suspend fun preflight(
        context: Context,
        host: SshHostEntity,
        targetUser: String,
        keyAuth: SshAuth,
    ): JsonObject? {
        val probe = runOnHostOnce(context, host, targetUser, keyAuth, "whoami", PREFLIGHT_TIMEOUT_MS)
        probe.optString("error")?.let { return failure("preflight_failed", it) }
        return null
    }

    /** 应用策略；成功返回 null，失败返回带回滚结果的 JSON。 */
    private suspend fun applyPolicy(
        context: Context,
        host: SshHostEntity,
        targetUser: String,
        keyAuth: SshAuth,
    ): JsonObject? {
        val out = runOnHostOnce(
            context, host, targetUser, keyAuth, disablePasswordAuthCommand(), APPLY_TIMEOUT_MS,
        )
        val text = out.optString("stdout").orEmpty() + out.optString("stderr").orEmpty()
        val err = out.optString("error")
        if (err == null && text.contains("POLICY_APPLIED")) return null
        val rollback = runOnHostOnce(context, host, targetUser, keyAuth, rollbackCommand(), ROLLBACK_TIMEOUT_MS)
        return buildJsonObject {
            put("ok", false)
            put("step", "apply")
            put("error", err ?: "policy marker not observed")
            put("output", text.take(600))
            put("rollback_attempted", true)
            put("rollback_ok", rollback.optString("error") == null)
            put("rollback_output", (rollback.optString("stdout").orEmpty() + rollback.optString("stderr").orEmpty()).take(400))
            put("rollback_command", rollbackCommand())
        }
    }

    /** 复验：新会话仍能用密钥进来。失败也回滚（配置可能让 sshd 拒绝新连接）。 */
    private suspend fun verifyAfterApply(
        context: Context,
        host: SshHostEntity,
        targetUser: String,
        keyAuth: SshAuth,
    ): JsonObject {
        val probe = runOnHostOnce(context, host, targetUser, keyAuth, "whoami", PREFLIGHT_TIMEOUT_MS)
        val probeErr = probe.optString("error")
        if (probeErr == null) {
            return buildJsonObject {
                put("ok", true)
                put("step", "verify")
                put("whoami", probe.optString("stdout").orEmpty().trim())
                put("rollback_command", rollbackCommand())
            }
        }
        val rollback = runOnHostOnce(context, host, targetUser, keyAuth, rollbackCommand(), ROLLBACK_TIMEOUT_MS)
        return buildJsonObject {
            put("ok", false)
            put("step", "verify")
            put("error", probeErr)
            put("rollback_attempted", true)
            put("rollback_ok", rollback.optString("error") == null)
            put("rollback_command", rollbackCommand())
        }
    }

    private fun failure(kind: String, message: String): JsonObject = buildJsonObject {
        put("ok", false)
        put("step", kind)
        put("error", message)
    }
}
