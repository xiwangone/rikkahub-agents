package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import kotlin.uuid.Uuid

@Suppress("LongParameterList") // 上下文对象：开关随能力追加，构造点均为具名传参
class TransformerContext(
    val context: Context,
    val model: Model,
    val assistant: Assistant,
    val settings: Settings,
    val conversationModeInjectionIds: Set<Uuid> = emptySet(),
    val conversationLorebookIds: Set<Uuid> = emptySet(),
    val processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    val workspaceCwd: String? = null,
    val conversationExtraWorkspaceIds: Set<Uuid> = emptySet(),
    // 本轮请求里模型是否真的能按 path 读取文件（下发的工具集中含工作区文件读取工具）。
    // 由请求装配点从**最终工具列表**算出，transformer 不自己猜助手配置。
    val hasReadableFileTool: Boolean = false,
    // 本轮最终工具集中是否真的含 read_document；长附件只在为 true 时降为预览。
    val canReadDocuments: Boolean = false,
)

interface MessageTransformer {
    /**
     * 消息转换器，用于对消息进行转换
     *
     * 对于输入消息，消息会转换被提供给API模块
     *
     * 对于输出消息，会对消息输出chunk进行转换
     */
    suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages
    }

    /**
     * 是否可以对**单条消息**独立做变换。
     *
     * 流式输出期间只有最后一条助手消息在变化，历史消息保持不变；声明为 true 后，
     * 输出路径可以复用历史消息的上次结果，把单块成本从 O(消息数) 降到 O(1)。
     *
     * 声明为 true 必须同时满足：
     *  1. 单条消息的变换结果只取决于该消息自身，不依赖同批次的其他消息；
     *  2. 变换不改变消息条数。
     *
     * 默认 false：任何不满足上述前提的变换器都会让输出路径**整体退回全量处理**，
     * 因此新增变换器时保持默认值即可，无需额外防护。
     */
    val supportsIncremental: Boolean get() = false
}

interface InputMessageTransformer : MessageTransformer

interface OutputMessageTransformer : MessageTransformer {
    /**
     * 一个视觉的转换，例如转换think tag为reasoning parts
     * 但是不实际转换消息，因为流式输出需要处理消息delta chunk
     * 不能还没结束生成就transform，因此提供一个visualTransform
     */
    suspend fun visualTransform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages
    }

    /**
     * 消息生成完成后调用
     */
    suspend fun onGenerationFinish(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages
    }
}

@Suppress("LongParameterList") // 与 TransformerContext 同因：透传参数随能力增长
suspend fun List<UIMessage>.transforms(
    transformers: List<MessageTransformer>,
    context: Context,
    model: Model,
    assistant: Assistant,
    settings: Settings,
    conversationModeInjectionIds: Set<Uuid> = emptySet(),
    conversationLorebookIds: Set<Uuid> = emptySet(),
    processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    workspaceCwd: String? = null,
    conversationExtraWorkspaceIds: Set<Uuid> = emptySet(),
    hasReadableFileTool: Boolean = false,
    canReadDocuments: Boolean = false,
): List<UIMessage> {
    val ctx = TransformerContext(
        context = context,
        model = model,
        assistant = assistant,
        settings = settings,
        conversationModeInjectionIds = conversationModeInjectionIds,
        conversationLorebookIds = conversationLorebookIds,
        processingStatus = processingStatus,
        workspaceCwd = workspaceCwd,
        conversationExtraWorkspaceIds = conversationExtraWorkspaceIds,
        hasReadableFileTool = hasReadableFileTool,
        canReadDocuments = canReadDocuments,
    )
    return transformers.fold(this) { acc, transformer ->
        transformer.transform(ctx, acc)
    }
}

suspend fun List<UIMessage>.visualTransforms(
    transformers: List<MessageTransformer>,
    context: Context,
    model: Model,
    assistant: Assistant,
    settings: Settings,
): List<UIMessage> {
    val ctx = TransformerContext(context, model, assistant, settings)
    return transformers.fold(this) { acc, transformer ->
        if (transformer is OutputMessageTransformer) {
            transformer.visualTransform(ctx, acc)
        } else {
            acc
        }
    }
}

/**
 * 增量输出变换的缓存：只保存「历史消息段」的变换结果。
 *
 * 生命周期与一个 step 的流式输出一致（step 边界清空），避免跨 step 上下文变化后脏读。
 * 只缓存历史段，末条消息每次都重算——它正是流式期间唯一在变的那条。
 *
 * 缓存键必须含内容哈希、不能只看 id：合成提醒（user 角色）追加到历史末尾后，
 * 本轮助手消息落进历史段且仍在流式增长，只看 id 会命中旧结果，
 * 把续写文本整段吞掉。内容变了就重算历史段，正常流式（助手在末尾）历史段
 * 不变，仍命中缓存。
 */
class OutputTransformCache {
    private var headKey: List<Pair<Uuid, Int>>? = null
    private var headResult: List<UIMessage>? = null

    fun clear() {
        headKey = null
        headResult = null
    }

    internal fun cachedHead(head: List<UIMessage>): List<UIMessage>? =
        if (headKey == headCacheKey(head)) headResult else null

    internal fun storeHead(
        head: List<UIMessage>,
        result: List<UIMessage>,
    ) {
        headKey = headCacheKey(head)
        headResult = result
    }
}

/** 历史段缓存键：id + 内容哈希，任一消息内容变化即失效。 */
internal fun headCacheKey(head: List<UIMessage>): List<Pair<Uuid, Int>> =
    head.map { it.id to it.hashCode() }

/**
 * 输出变换的增量版本：历史消息段复用上次结果，只对末条消息重新变换。
 *
 * 前提由 [MessageTransformer.supportsIncremental] 声明；任一变送器未声明支持增量
 * （或变换改变了消息条数）时，整体退回 [visualTransforms] 的全量处理，保证语义一致。
 */
suspend fun List<UIMessage>.visualTransformsIncremental(
    transformers: List<MessageTransformer>,
    cache: OutputTransformCache,
    context: Context,
    model: Model,
    assistant: Assistant,
    settings: Settings,
): List<UIMessage> {
    val outputs = transformers.filterIsInstance<OutputMessageTransformer>()
    // 局部 suspend 函数：普通 lambda 无法调用 suspend 的 visualTransforms
    suspend fun fullFallback(): List<UIMessage> =
        visualTransforms(transformers, context, model, assistant, settings)

    if (outputs.isEmpty() || outputs.any { !it.supportsIncremental } || size <= 1) {
        return fullFallback()
    }

    val head = dropLast(1)
    val transformedHead =
        cache.cachedHead(head)
            ?: run {
                val fresh = head.visualTransforms(transformers, context, model, assistant, settings)
                if (fresh.size != head.size) return fullFallback()
                cache.storeHead(head, fresh)
                fresh
            }
    if (transformedHead.size != head.size) return fullFallback()

    val transformedTail = listOf(last()).visualTransforms(transformers, context, model, assistant, settings)
    if (transformedTail.size != 1) return fullFallback()

    return transformedHead + transformedTail
}

suspend fun List<UIMessage>.onGenerationFinish(
    transformers: List<MessageTransformer>,
    context: Context,
    model: Model,
    assistant: Assistant,
    settings: Settings,
): List<UIMessage> {
    val ctx = TransformerContext(context, model, assistant, settings)
    return transformers.fold(this) { acc, transformer ->
        if (transformer is OutputMessageTransformer) {
            transformer.onGenerationFinish(ctx, acc)
        } else {
            acc
        }
    }
}
