package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable

/**
 * 后端连接（通用化——backend/SSH/自定义统一模型）。
 *
 * backend 从「模型提供商」改为「后端连接」——可保存/切换/删除。
 * 对话执行后端：[id] 引用一个 provider（[ProviderSetting.Backend]）；`local` 为内置默认（不指定，跟随模型自身 provider）。
 * 存储位置：全局设置（`PreferencesStore.EXECUTION_BACKEND`，默认 `local`）——不是对话级字段。
 */
@Serializable
data class BackendConnection(
    val id: String,
    val name: String,
    /** 类型：backend / ssh / custom */
    val type: String,
    /** 连接地址（backend baseUrl / SSH host:port / 自定义 endpoint） */
    val endpoint: String = "",
    /** 附加配置（backend 的 username/password/token/connectionMode 等——JSON 字符串） */
    val extra: String = "",
    // 历史字段 authRef 已移除：它从未被任何执行路径消费，界面承诺与实际不符；
    // 旧 JSON 里的该键由 ignoreUnknownKeys 忽略。凭据引用走提供方配置的
    // token/password 字段（$$引用，运行时严格解析）。
    val enabled: Boolean = true,
    val createdAt: Long = 0,
)

object BackendTypes {
    const val LOCAL = "local"
    const val BACKEND = "backend"
    const val SSH = "ssh"
    const val CUSTOM = "custom"
}
