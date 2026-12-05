package me.rerere.rikkahub.data.model

import java.util.concurrent.ConcurrentHashMap

/**
 * 一次性 SSH 凭据：明文只存在进程内存。
 *
 * 与凭证库引用（`$$NAME`）并行，两条路径都不把明文写进 `workspaces.ssh_config`：
 * 该列随备份与导出扩散，写入明文等于让每一份备份副本都带上凭据。
 * 一次性模式供「不把凭据写进本机」的场景使用，代价是进程结束后需要重新输入。
 *
 * 生命周期随进程：不做持久化、不写日志、不进审计。
 */
object SshInlineCredentials {
    /** 单条凭据。[toString] 不输出明文，避免意外进入日志或异常信息。 */
    class Secret(
        val password: String? = null,
        val privateKey: String? = null,
        val passphrase: String? = null,
    ) {
        val isEmpty: Boolean
            get() = password.isNullOrEmpty() && privateKey.isNullOrEmpty()

        override fun toString(): String = "Secret(present=${!isEmpty})"
    }

    private val store = ConcurrentHashMap<String, Secret>()

    fun put(workspaceId: String, secret: Secret) {
        store[workspaceId] = secret
    }

    fun get(workspaceId: String): Secret? = store[workspaceId]

    fun remove(workspaceId: String) {
        store.remove(workspaceId)
    }
}
