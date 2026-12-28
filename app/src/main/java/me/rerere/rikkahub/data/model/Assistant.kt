package me.rerere.rikkahub.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.ai.tools.LenientLocalToolListSerializer
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.utils.SimpleCache
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

private const val TAG = "Assistant"

@Serializable
data class Assistant(
    val id: Uuid = Uuid.random(),
    val chatModelId: Uuid? = null, // 如果为null, 使用全局默认模型
    /** 允许在单个会话里另选模型（只影响该会话）；关掉 = 该助手的所有会话都用上面的默认模型 */
    val allowPerConversationModel: Boolean = true,
    val name: String = "",
    val avatar: Avatar = Avatar.Dummy,
    val useAssistantAvatar: Boolean = false, // 使用助手头像替代模型头像
    val tags: List<Uuid> = emptyList(),
    val systemPrompt: String = "",
    val temperature: Float? = null,
    val topP: Float? = null,
    val frequencyPenalty: Float? = null,
    val presencePenalty: Float? = null,
    // 上下文消息条数上限, 超出后阶梯式截断; 0 表示不限制
    val contextMessageLimit: Int = 0,
    val streamOutput: Boolean = true,
    /** 流式空闲看门狗：单 chunk 间隔超过该值（毫秒）判卡死并走重试；**0 = 关闭**。默认 120s。 */
    val streamIdleTimeoutMs: Long = 120_000L,
    val enableMemory: Boolean = false,
    val useGlobalMemory: Boolean = false, // 使用全局共享记忆而非助手隔离记忆
    val enableRecentChatsReference: Boolean = false,
    val messageTemplate: String = "{{ message }}",
    val presetMessages: List<UIMessage> = emptyList(),
    val quickMessageIds: Set<Uuid> = emptySet(),
    val regexes: List<AssistantRegex> = emptyList(),
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val maxTokens: Int? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val mcpServers: Set<Uuid> = emptySet(),
    @Serializable(with = LenientLocalToolListSerializer::class)
    val localTools: List<LocalToolOption> = listOf(LocalToolOption.TimeInfo),
    val enableWebSearch: Boolean = false, // 网络搜索开关(每个助手独立)
    /**
     * 额外按**冷档**注入的工具名（助手级，默认空 = 沿用仓库默认档位）。
     *
     * 只用于「**少注入**」：命中即按 COLD 处理（保留一行说明 + 空参数 schema，需要时用
     * get_tool_schema 取回完整参数）。**刻意不提供"升档"** —— 扩大注入集会改变请求前缀、
     * 击穿长会话的 provider 前缀缓存（代价远超省下的那点 schema）。
     */
    val extraColdTools: List<String> = emptyList(),

    /**
     * 只注入这些工具（助手级白名单）；留空 = 不限制。
     *
     * `list_tools` / `get_tool_schema` / `ask_user` 等保命工具始终保留 ——
     * 否则会出现"看不见工具、也取不回参数表"的死局。
     */
    val onlyTools: List<String> = emptyList(),

    /**
     * 这些工具的**输出**按「紧凑阈值」截断（助手级，默认空 = 不生效）。
     *
     * 只做收紧：命中的工具用 `Settings.toolOutputCompactMaxChars`（默认 2K），
     * 其余工具仍用 `Settings.toolOutputMaxChars`（默认 8K）兜底。
     * 与 [extraColdTools] 同形（只填工具名、按行编辑），但**不改变请求前缀** ——
     * 它只影响工具结果写回 prompt 的大小，因此**不会击穿长会话缓存**。
     */
    val toolOutputCompactTools: List<String> = emptyList(),

    /** 摘要模式保留哪些行（大小写不敏感的子串匹配）；默认空 = 用内置集（error/FAILED/Exception/✗/失败/异常） */
    val toolOutputDigestKeywords: List<String> = emptyList(),

    /**
     * 这些工具的**输出**走「规则化摘要」（助手级，默认空 = 不生效）。
     *
     * 与 [toolOutputCompactTools] 的区别：截断只保留前 N 字符；摘要保留
     * 「首段 + 命中关键词的行 + 末尾几行 + 落盘提示」，信息密度更高、上下文更省。
     * 适合 diagnostics / 网页抓取这类「块大但只需要骨架」的输出。
     */
    val toolOutputDigestTools: List<String> = emptyList(),
    val workspaceId: Uuid? = null,
    /**
     * 额外绑定的工作区（主工作区之外）。默认空集，旧数据免迁移。
     * 绑定集只用于系统提示介绍与多区时工具参数必填化，不收紧可达范围：
     * workspace_* 工具仍可按 label 打到全部已建工作区，审批按目标区判定。
     */
    val extraWorkspaceIds: Set<Uuid> = emptySet(),
    /**
     * 排除的工作区（助手级）：排除后该助手工具/系统提示/workspace_list 均不可见不可达，
     * 排除优先于绑定（主区被排除时工作区工具不下发）。默认空集，旧数据免迁移。
     */
    val excludedWorkspaceIds: Set<Uuid> = emptySet(),
    val background: String? = null, // 聊天页背景图地址(本地文件 URI 或网络 URL), 为 null 时无背景
    val backgroundOpacity: Float = 1.0f, // 背景图不透明度(0~1)
    val useGradientBackground: Boolean = false, // 开启后聊天页使用动态渐变背景
    val modeInjectionIds: Set<Uuid> = emptySet(),      // 关联的模式注入 ID
    val lorebookIds: Set<Uuid> = emptySet(),            // 关联的 Lorebook ID
    val enabledSkills: Set<String> = emptySet(),        // 启用的 skill 名称列表
    /**
     * Character budget for the lazy-skill catalog injected into the system prompt.
     * Entries keep their existing order and only the tail is truncated (omitted
     * skills stay discoverable via skill_search); 0 means unlimited. Auto-load
     * skill bodies are inlined in full and are not charged against this budget.
     */
    val skillCatalogBudgetChars: Int = 8_000,
    val enableTimeReminder: Boolean = false,            // 时间间隔提醒注入
    // Phase 11 — Sub-agents settings. Defaults to "inherit from main" (null model id +
    // empty system prompt → built-in focused-sub-agent prompt). Each assistant has its
    // own concurrency cap; we hard-cap globally at 16 across all assistants in the engine.
    val subAgentModelId: Uuid? = null,
    val subAgentSystemPrompt: String = "",
    val maxConcurrentSubAgents: Int = 3,
    // Phase 15 — Per-task token budget. Both null = no budget enforcement. The LLM
    // checks via `check_token_usage`; auto-stop integration into GenerationLoop is
    // Phase 15.5 follow-up.
    val tokenBudgetSoftCap: Int? = null,
    val tokenBudgetHardCap: Int? = null,
    // Phase 16 — Fast-path router. Off by default per spec. When ON, ChatService runs
    // FastPathRouter.route() on the user's message before firing the LLM; matched intents
    // execute the matching tool directly and skip the LLM. Conservative matching — falls
    // through to the LLM whenever in doubt. Per-tool HARDLINE / approval still apply at
    // the dispatch level; v1 only matches read-only tools so approval is a non-issue.
    val fastPathRouterEnabled: Boolean = false,
    val timeReminderIntervalMinutes: Int = 60,          // 时间提醒间隔（分钟，至少 1 分钟）
    val allowConversationSystemPrompt: Boolean = false, // 允许对话单独重写 system prompt
    val allowConversationPromptInjection: Boolean = false, // 允许对话单独绑定提示词注入
)

@Serializable
data class QuickMessage(
    val id: Uuid = Uuid.random(),
    val title: String = "",
    val content: String = "",
)

@Serializable
data class AssistantMemory(
    val id: Int,
    val content: String = "",
    /** 记忆分层：core = 常驻注入（纪律/决策/指针）；conditional = 按需检索（场景细节） */
    val tier: String = "core",
)

@Serializable
enum class AssistantAffectScope {
    USER,
    ASSISTANT,
}

@Serializable
data class AssistantRegex(
    val id: Uuid,
    val name: String = "",
    val enabled: Boolean = true,
    val findRegex: String = "", // 正则表达式
    val replaceString: String = "", // 替换字符串
    val affectingScope: Set<AssistantAffectScope> = setOf(),
    val visualOnly: Boolean = false, // 是否仅在视觉上影响
)

// 流式输出时每个chunk都会调用replaceRegexes，正则必须缓存编译结果，
// 否则长回复期间会重复编译上万次；编译失败也缓存，避免反复构造异常
private val regexCache = SimpleCache.builder<String, Result<Regex>>()
    .expireAfterWrite(10, TimeUnit.MINUTES)
    .build()

private fun compileRegexCached(pattern: String): Regex? {
    regexCache.getIfPresent(pattern)?.let { return it.getOrNull() }
    val result = runCatching { Regex(pattern) }.onFailure {
        // 非法正则只是跳过该条规则，生成继续，用 w 而不用 e。
        AppLog.w(TAG, "compileRegexCached: invalid regex pattern", it)
    }
    regexCache.put(pattern, result)
    return result.getOrNull()
}

/**
 * 替换结果缓存的条目上限。键与值都是整段文本，所以必须封顶——
 * 最坏情况约等于「上限条数 × 2 × [REPLACE_CACHE_MAX_CHARS] 个字符」，
 * 且长会话 + 多助手下条目只会轮转、不会累积。
 */
private const val REPLACE_CACHE_MAX_ENTRIES = 16

/**
 * 超过此长度的文本不进结果缓存，与 :highlight 模块的 HIGHLIGHT_CACHE_MAX_CHARS 同口径：
 * 数十 KB 的键 + 值长期占内存，代价高于重跑一遍替换。
 */
private const val REPLACE_CACHE_MAX_CHARS = 20_000

/**
 * 缓存键 = 影响输出的全部输入。[replaceRegexes] 只读 assistant.regexes（不读助手 id），
 * 所以按「规则集内容」而不是「助手身份」建键：
 * - 编辑过规则集后键随之改变，不会拿到编辑前的旧结果（只按文本建键就会）
 * - 两个助手配了同一套规则时共用一条，命中率更高
 * [scope] 与 [visual] 同样参与过滤，必须进键。
 */
private data class ReplaceRegexesKey(
    val text: String,
    val scope: AssistantAffectScope,
    val visual: Boolean,
    val regexes: List<AssistantRegex>,
)

// 编译缓存只省掉构造 Regex，替换本身仍要在全文上重跑；这里缓存整轮替换的结果，
// 命中即 0 次替换。放在文件级：组合期每次重组都会新建的持有者对象里缓存等于没缓存。
// accessOrder = true：最久未访问的排在前面，超限即从头淘汰
private val replaceResultCache =
    LinkedHashMap<ReplaceRegexesKey, String>(REPLACE_CACHE_MAX_ENTRIES, 0.75f, true)

@Suppress("TooGenericExceptionCaught") // String.replace 对不存在的分组引用只抛 IndexOutOfBoundsException，属有意兜底（detekt 默认把它归入过宽类型）
fun String.replaceRegexes(
    assistant: Assistant?,
    scope: AssistantAffectScope,
    visual: Boolean = false
): String {
    if (assistant == null) return this
    if (assistant.regexes.isEmpty()) return this
    val key = if (length <= REPLACE_CACHE_MAX_CHARS) {
        ReplaceRegexesKey(this, scope, visual, assistant.regexes)
    } else {
        null
    }
    if (key != null) {
        synchronized(replaceResultCache) { replaceResultCache[key]?.let { return it } }
    }
    val replaced = applyRegexes(assistant, scope, visual)
    if (key != null) {
        synchronized(replaceResultCache) {
            replaceResultCache[key] = replaced
            val excess = replaceResultCache.size - REPLACE_CACHE_MAX_ENTRIES
            if (excess > 0) {
                replaceResultCache.keys.take(excess).forEach { replaceResultCache.remove(it) }
            }
        }
    }
    return replaced
}

private fun String.applyRegexes(
    assistant: Assistant,
    scope: AssistantAffectScope,
    visual: Boolean
): String = assistant.regexes.fold(this) { acc, regex ->
    if (regex.enabled && regex.visualOnly == visual && regex.affectingScope.contains(scope)) {
        val compiled = compileRegexCached(regex.findRegex) ?: return@fold acc
        replaceRegexSafely(acc, compiled, regex.replaceString)
    } else {
        acc
    }
}

/**
 * 注入位置
 */
@Serializable
enum class InjectionPosition {
    @SerialName("before_system_prompt")
    BEFORE_SYSTEM_PROMPT,   // 系统提示词之前

    @SerialName("after_system_prompt")
    AFTER_SYSTEM_PROMPT,    // 系统提示词之后（最常用）

    @SerialName("top_of_chat")
    TOP_OF_CHAT,            // 对话最开头（第一条用户消息之前）

    @SerialName("bottom_of_chat")
    BOTTOM_OF_CHAT,         // 最新消息之前（当前用户输入之前）

    @SerialName("at_depth")
    AT_DEPTH,               // 在指定深度位置插入（从最新消息往前数）
}

/**
 * 提示词注入
 *
 * - ModeInjection: 基于模式开关的注入（如学习模式）
 * - RegexInjection: 基于正则匹配的注入（Lorebook）
 */
@Serializable
sealed class PromptInjection {
    abstract val id: Uuid
    abstract val name: String
    abstract val enabled: Boolean
    abstract val priority: Int
    abstract val position: InjectionPosition
    abstract val content: String
    abstract val injectDepth: Int  // 当 position 为 AT_DEPTH 时使用，表示从最新消息往前数的位置
    abstract val role: MessageRole  // 注入角色：USER 或 ASSISTANT

    /**
     * 模式注入 - 基于开关状态触发
     */
    @Serializable
    @SerialName("mode")
    data class ModeInjection(
        override val id: Uuid = Uuid.random(),
        override val name: String = "",
        override val enabled: Boolean = true,
        override val priority: Int = 0,
        override val position: InjectionPosition = InjectionPosition.AFTER_SYSTEM_PROMPT,
        override val content: String = "",
        override val injectDepth: Int = 4,
        override val role: MessageRole = MessageRole.USER,
    ) : PromptInjection()

    /**
     * 正则注入 - 基于内容匹配触发（世界书）
     */
    @Serializable
    @SerialName("regex")
    data class RegexInjection(
        override val id: Uuid = Uuid.random(),
        override val name: String = "",
        override val enabled: Boolean = true,
        override val priority: Int = 0,
        override val position: InjectionPosition = InjectionPosition.AFTER_SYSTEM_PROMPT,
        override val content: String = "",
        override val injectDepth: Int = 4,
        override val role: MessageRole = MessageRole.USER,
        val keywords: List<String> = emptyList(),  // 触发关键词
        val useRegex: Boolean = false,             // 是否使用正则匹配
        val caseSensitive: Boolean = false,        // 大小写敏感
        val scanDepth: Int = 4,                    // 扫描最近N条消息
        val constantActive: Boolean = false,       // 常驻激活（无需匹配）
    ) : PromptInjection()
}

/**
 * Lorebook - 组织管理多个 RegexInjection
 */
@Serializable
data class Lorebook(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val description: String = "",
    val enabled: Boolean = true,
    val entries: List<PromptInjection.RegexInjection> = emptyList(),
)

/**
 * 检查 RegexInjection 是否被触发
 *
 * @param context 要扫描的上下文文本
 * @return 是否触发
 */
fun PromptInjection.RegexInjection.isTriggered(context: String): Boolean {
    if (!enabled) return false
    if (constantActive) return true
    if (keywords.isEmpty()) return false

    return keywords.any { keyword ->
        if (useRegex) {
            try {
                val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
                Regex(keyword, options).containsMatchIn(context)
            } catch (_: IllegalArgumentException) {
                false
            }
        } else {
            if (caseSensitive) {
                context.contains(keyword)
            } else {
                context.contains(keyword, ignoreCase = true)
            }
        }
    }
}

/**
 * 从消息列表中提取用于匹配的上下文文本
 *
 * @param messages 消息列表
 * @param scanDepth 扫描深度（最近N条消息）
 * @return 拼接的文本内容
 */
fun extractContextForMatching(
    messages: List<UIMessage>,
    scanDepth: Int
): String {
    return messages
        .takeLast(scanDepth)
        .joinToString("\n") { it.toText() }
}

/**
 * 获取所有被触发的注入，按优先级排序
 *
 * @param injections 所有注入规则
 * @param context 上下文文本
 * @return 被触发的注入列表，按优先级降序排列
 */
fun getTriggeredInjections(
    injections: List<PromptInjection.RegexInjection>,
    context: String
): List<PromptInjection.RegexInjection> {
    return injections
        .filter { it.isTriggered(context) }
        .sortedByDescending { it.priority }
}
