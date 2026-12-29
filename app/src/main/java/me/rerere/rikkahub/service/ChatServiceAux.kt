
package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.isLengthTruncationFinishReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.retryStatusText
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.utils.applyPlaceholders
import java.io.IOException
import java.util.Locale
import kotlin.uuid.Uuid

private const val TAG = "ChatServiceAux"


    // ---- 生成标题 ----

suspend fun ChatService.generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false,
    ) {
        if (conversation.isTemporary) return
        val shouldGenerate =
            when {
                force -> true
                conversation.title.isBlank() -> true
                else -> false
            }
        if (!shouldGenerate) return

        // 调用方可能传列表里的轻量会话（无节点）：按空内容生成只会得到泛泛的
        // 标题并覆盖原标题。优先用活跃 session 的内存态（生成中领先落库），
        // 其次用传入对象，最后从库里取完整会话；三处都无消息则不生成。
        val source = sessions[conversationId]?.state?.value?.takeIf { it.messageNodes.isNotEmpty() }
            ?: conversation.takeIf { it.messageNodes.isNotEmpty() }
            ?: conversationRepo.getConversationById(conversationId)?.takeIf { it.messageNodes.isNotEmpty() }
            ?: return

        val fallback = titleFallbackFrom(source.currentMessages)

        suspend fun applyTitle(title: String?) {
            if (title.isNullOrBlank()) return
            // 生成完标题可能已被改过，因此落题前重新确认当前标题；
            // 落题走元数据更新，不拿库副本整对象保存覆盖内存态。
            val currentTitle = sessions[conversationId]?.state?.value?.title
                ?: conversationRepo.getConversationById(conversationId)?.title
                ?: return
            if (shouldWriteTitle(force, currentTitle)) {
                renameConversation(conversationId, title)
            }
        }


        try {
            val settings = settingsStore.settingsFlow.first()
            // Manual regeneration (force=true) remains available when automation is disabled.
            if (!force && !settings.autoGenerateTitle) return
            val model = settings.findModelById(settings.titleModelId, fallback = settings.fastModelId)
                ?: error("title model is not configured")
            val provider = model.findProvider(settings.providers)
                ?: error("title model provider is missing")
            // Same defence as handleLlmTurn: don't burn tokens on a disabled provider.
            if (!provider.enabled) error("title model provider is disabled")

            val providerHandler = providerManager.getProviderByType(provider)
            val result =
                providerHandler.generateText(
                    providerSetting = provider,
                    messages =
                        listOf(
                            UIMessage.user(
                                prompt =
                                    settings.titlePrompt.applyPlaceholders(
                                        "locale" to Locale.getDefault().displayName,
                                        "content" to
                                            source.currentMessages
                                                .takeLast(4)
                                                .joinToString("\n\n") { it.summaryAsText(maxLength = 500) },
                                    ),
                            ),
                        ),
                    params = backgroundTextGenerationParams(model, conversationId),
                )

            applyTitle(result.message.toText().trim().ifBlank { fallback })
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            // Keep diagnostics useful without logging/displaying provider response bodies or credentials.
            AppLog.w(TAG, "generateTitle failed (${failure.javaClass.simpleName})")
            try {
                applyTitle(fallback)
            } catch (fallbackFailure: CancellationException) {
                throw fallbackFailure
            } catch (fallbackFailure: Throwable) {
                AppLog.w(TAG, "generateTitle fallback apply failed (${fallbackFailure.javaClass.simpleName})")
            }
            val now = System.currentTimeMillis()
            val shouldReport = synchronized(titleFailureLock) {
                val previous = titleFailureReportedAtMs[conversationId]
                if (previous == null || now - previous >= 60_000L) {
                    titleFailureReportedAtMs[conversationId] = now
                    true
                } else {
                    false
                }
            }
            if (shouldReport) {
                addError(
                    error = IllegalStateException(str(R.string.chat_title_generation_failed)),
                    conversationId = conversationId,
                    title = str(R.string.chat_title_generation_failed_title),
                    solution = ChatErrorSolution.CheckTitleModelSettings,
                )
            }
        }
    }

    // ---- 生成建议 ----

suspend fun ChatService.generateSuggestion(
        conversationId: Uuid,
        conversation: Conversation,
    ) {
        runCatching {
            val settings = settingsStore.settingsFlow.first()
            if (!settings.enableSuggestion) return
            val model = settings.findModelById(settings.suggestionModelId, fallback = settings.fastModelId) ?: return
            val provider = model.findProvider(settings.providers) ?: return
            // Same defence as handleLlmTurn: don't burn tokens on a disabled provider.
            if (!provider.enabled) return

            sessions[conversationId]?.let { session ->
                updateConversation(
                    conversationId,
                    session.state.value.copy(chatSuggestions = emptyList()),
                )
            }

            val providerHandler = providerManager.getProviderByType(provider)
            val result =
                providerHandler.generateText(
                    providerSetting = provider,
                    messages =
                        listOf(
                            UIMessage.user(
                                settings.suggestionPrompt.applyPlaceholders(
                                    "locale" to Locale.getDefault().displayName,
                                    "content" to
                                        conversation.currentMessages
                                            .takeLast(8)
                                            .joinToString("\n\n") { it.summaryAsText(maxLength = 500) },
                                ),
                            ),
                        ),
                    params = backgroundTextGenerationParams(model, conversationId),
                )
            val suggestions =
                result.message.toText().split("\n")
                    ?.map { it.trim() }
                    ?.filter { it.isNotBlank() } ?: emptyList()

            mutexFor(conversationId).withLock {
                // 会话已从库中删除则不再写回，避免后台建议把已删会话插回数据库；
                // 存在时优先基于内存态更新建议，避免用落后于流式落盘的库副本覆盖内容。
                val stored = conversationRepo.getConversationById(conversationId)
                    ?: return@withLock
                val base = sessions[conversationId]?.state?.value ?: stored
                saveConversation(
                    conversationId,
                    base.copy(chatSuggestions = suggestions.take(10)),
                    syncFts = false,
                )
            }
        }.onFailure {
            if (it is CancellationException) throw it
            // Suggestion generation is auxiliary — log only, don't push onto the
            // user-facing error stream (mirrors the generateTitle failure handling).
            AppLog.w(TAG, "generateSuggestion failed", it)
        }
    }

    // ---- 压缩对话历史 ----

    /**
     * 压缩区段含「仍在等用户审批」的工具调用时阻止 —— 那种调用被折进摘要后审批将无法恢复
     * （用户点了批准也没对象可执行）。
     *
     * ⚠ 判据是 [UIMessagePart.Tool.isPending]（**只算 Pending**），**不是** output 是否为空：
     * 历史遗留的空 output（被拒后未回填 / 生成中断 / 用户取消）已不可能再执行，
     * 压缩掉无妨；用 output.isEmpty() 会把这些陈旧条目误判为待处理，从而一直挡住压缩。
     */
internal fun ChatService.requireNoPendingToolCalls(messages: List<UIMessage>) {
        val hasPendingToolCall =
            messages.any { msg ->
                msg.parts.any { part -> part is UIMessagePart.Tool && part.isPending }
            }
        if (hasPendingToolCall) {
            throw IllegalStateException(
                str(R.string.chat_page_compress_pending_tools),
            )
        }
    }

    /**
     * 压缩是长任务：写回前确认会话没被改动（判据 = 条数 + 首尾 id），
     * 避免用旧快照把压缩期间产生的新内容盖掉。
     */
internal suspend fun ChatService.requireConversationUnchanged(conversationId: Uuid, snapshot: List<UIMessage>) {
        // 库中已无此会话（压缩期间被删除）同样视为已变更，中止写回防复活。
        val latest = conversationRepo.getConversationById(conversationId)?.currentMessages
            ?: throw IllegalStateException(str(R.string.chat_page_compress_conversation_changed))
        if (latest.size != snapshot.size ||
            latest.firstOrNull()?.id != snapshot.firstOrNull()?.id ||
            latest.lastOrNull()?.id != snapshot.lastOrNull()?.id
        ) {
            throw IllegalStateException(
                str(R.string.chat_page_compress_conversation_changed),
            )
        }
    }


/**
 * 长任务进行中在会话状态栏显示提示文案，结束（成功/失败/取消）后清除。
 * 状态的 set/clear 必须成对出现：只在成功路径清、异常路径漏清会让提示一直挂在聊天页。
 */
internal suspend fun <T> withProcessingStatus(
    status: MutableStateFlow<String?>,
    text: String,
    block: suspend () -> T,
): T {
    status.value = text
    try {
        return block()
    } finally {
        status.value = null
    }
}

/**
 * 把压缩请求的响应流合并成一条消息，收到第一份内容时调用 [onReceiving]
 * （重试等待后收到内容即说明重试已成功，状态恢复成压缩中）。
 *
 * 连接中途正常关闭时流也会正常结束，只是没有结束原因或带截断标记。半截摘要会让之后的
 * 请求丢掉没写到的历史，所以当成网络中断报错，可以自动重试。
 */
internal suspend fun Flow<StreamChunk>.collectCompressionReply(
    model: Model,
    onReceiving: () -> Unit = {},
): UIMessage {
    val handler = StreamChunkHandler(model)
    var reply = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id)
    var receiving = false
    var finish: StreamChunk.Finish? = null
    collect { chunk ->
        if (!receiving) {
            receiving = true
            onReceiving()
        }
        if (chunk is StreamChunk.Finish) finish = chunk
        reply = handler.handle(listOf(reply), chunk).single()
    }
    // 长度截断（length/max_tokens/MAX_TOKENS 等）时流是干净结束的，truncated 为
    // false，但摘要同样只有半截，必须与断流一样判不完整、走重试，绝不存检查点。
    val incomplete = finish == null || finish.truncated ||
        finish.finishReason.isNullOrBlank() ||
        isLengthTruncationFinishReason(finish.finishReason)
    if (incomplete) {
        throw IOException("The response ended before the summary was complete")
    }
    return reply
}

suspend fun ChatService.compressConversation(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32,
    ): Result<Unit> {
        // 上次压缩失败的错误不会自动消失，重新压缩时清掉：成功了不该还显示失败，再失败也不会越堆越多
        clearPersistentErrors(conversationId)
        // 压缩是长任务：进行中在聊天页显示“压缩中”，手动/自动两路共用此入口，状态一并覆盖。
        val session = getOrCreateSession(conversationId)
        return withProcessingStatus(
            session.processingStatus,
            str(R.string.chat_page_compressing),
        ) {
            runCompression(conversationId, conversation, additionalPrompt, targetTokens, keepRecentMessages)
        }
    }

/** 压缩本体：分块生成摘要并写回新对话（进行中提示由 [compressConversation] 负责）。 */
private suspend fun ChatService.runCompression(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32,
    ): Result<Unit> =
        runCatching {
            val settings = settingsStore.settingsFlow.first()
            // 「Auto」压缩模型是内置 provider 下的占位项，而该 provider 默认禁用：
            // 直接解析它会在「provider 被禁用」处失败，看起来像"点了压缩没反应"。
            // 这里跳过占位与被禁用的 provider，依次回退到当前聊天模型、再到任意启用 provider 的模型。
            val model =
                resolveCompressionModel(settings)
                    ?: throw IllegalStateException(
                        str(R.string.chat_page_compress_model_unavailable),
                    )
            val provider =
                model.findProvider(settings.providers)
                    ?: throw IllegalStateException("Provider not found")

            val providerHandler = providerManager.getProviderByType(provider)

            val maxMessagesPerChunk = 256
            val allMessages = conversation.currentMessages
            AppLog.d(TAG, "压缩开始: total=${allMessages.size} targetTokens=$targetTokens keepRecent=$keepRecentMessages model=${model.id}")

            // Split messages into those to compress and those to keep
            val (messagesToCompress, messagesToKeep) =
                splitForCompression(allMessages, keepRecentMessages) {
                    str(R.string.chat_page_compress_not_enough_messages)
                }

            requireNoPendingToolCalls(messagesToCompress)

            // T11: 按 token 预算分块（复用 ContextBudgetPlanner.estimateMessageTokens），
            // 大工具输出块不再因固定 256 消息/块超压缩模型窗口
            fun splitMessages(messages: List<UIMessage>): List<List<UIMessage>> {
                if (messages.size <= maxMessagesPerChunk) return listOf(messages)
                val targetBlockTokens = 6000L
                val chunks = mutableListOf<List<UIMessage>>()
                var current = mutableListOf<UIMessage>()
                var currentTokens = 0L
                for (msg in messages) {
                    val msgTokens = me.rerere.rikkahub.data.ai.ContextBudgetPlanner.estimateMessageTokens(
                        message = msg,
                        documentInlineCapChars = settings.displaySetting.attachmentInlineThreshold,
                    )
                    if (current.isNotEmpty() && currentTokens + msgTokens > targetBlockTokens) {
                        chunks.add(current)
                        current = mutableListOf()
                        currentTokens = 0L
                    }
                    current.add(msg)
                    currentTokens += msgTokens
                }
                if (current.isNotEmpty()) chunks.add(current)
                return chunks
            }

            suspend fun compressMessages(messages: List<UIMessage>): String {
                val contentToCompress =
                    messages.joinToString("\n\n") { it.summaryAsText(maxLength = 2000) } +
                        ToolHistoryHelper.toolHistoryBlock(messages)
                val prompt =
                    settings.compressPrompt.applyPlaceholders(
                        "content" to contentToCompress,
                        "target_tokens" to targetTokens.toString(),
                        "additional_context" to
                            if (additionalPrompt.isNotBlank()) {
                                "Additional instructions from user: $additionalPrompt"
                            } else {
                                ""
                            },
                        "locale" to Locale.getDefault().displayName,
                    )

                // 不看助手的流式输出开关，一律用流式：长对话的摘要要写几分钟，非流式期间连接上没有任何数据，
                // 容易被网关或运营商断开，客户端要等到读超时才发现；停止压缩时取消收集即可断开请求。
                // 重试口径与生成一致（自动重试开关 + 次数），只重试网络类失败；提前结束由
                // collectCompressionReply 抛 IOException，同样可重试，不把半截摘要存下来。
                val maxRetries = if (settings.enableAutoRetry) settings.responseStreamMaxRetries else 0
                val reply = withRetry(
                    policy = RetryPolicy(maxRetries = maxRetries),
                    onRetry = { attempt ->
                        AppLog.w(TAG, "压缩请求失败，第 ${attempt.retry}/${attempt.maxRetries} 次重试", attempt.cause)
                        sessions[conversationId]?.processingStatus?.value = retryStatusText(
                            context = context,
                            retryNumber = attempt.retry.toLong(),
                            maxRetries = attempt.maxRetries,
                            failure = attempt.cause,
                        )
                    },
                ) {
                    providerHandler.streamText(
                        providerSetting = provider,
                        messages = listOf(UIMessage.user(prompt)),
                        params = backgroundTextGenerationParams(model, conversationId),
                    ).collectCompressionReply(model) {
                        sessions[conversationId]?.processingStatus?.value =
                            str(R.string.chat_page_compressing)
                    }
                }
                reply.usage?.let { compressUsage ->
                    runCatching { settingsStore.accumulateConvUsage(conversationId.toString(), compressUsage) }
                        .onFailure { if (it is CancellationException) throw it }
                }

                return reply.toText()
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("Failed to generate compressed summary")
            }

            seedLifetimeUsageBeforeCompaction(conversationId, conversation)
            val chunks = splitMessages(messagesToCompress)
            AppLog.d(TAG, "压缩分块: messagesToCompress=${messagesToCompress.size} 块数=${chunks.size}（token 预算 6000/块）")
            val compressedSummaries =
                coroutineScope {
                    chunks
                        .map { chunk -> async { compressMessages(chunk) } }
                        .awaitAll()
                }
            AppLog.d(TAG, "压缩完成: 摘要数=${compressedSummaries.size} 保留=${messagesToKeep.size}")

            // Create new conversation with compressed history as multiple user messages + kept messages
            // 摘要标记为上下文检查点，UI 渲染为分隔线样式
            val newMessageNodes =
                buildList {
                    compressedSummaries.forEach { summary ->
                        add(UIMessage.user(summary).copy(isContextCheckpoint = true).toMessageNode())
                    }
                    val compactTools =
                        settings.getAssistantById(conversation.assistantId)?.toolOutputCompactTools.orEmpty()
                    addAll(
                        messagesToKeep.map {
                            ToolHistoryHelper.truncateKeptToolOutput(
                                it,
                                settings.toolOutputMaxChars,
                                compactTools,
                                settings.toolOutputCompactMaxChars,
                            ).toMessageNode()
                        },
                    )
                }
            val newConversation =
                conversation.copy(
                    messageNodes = newMessageNodes,
                    chatSuggestions = emptyList(),
                )

            // 复核与写回在同一会话锁内，与删除/编辑串行，关闭复核后被删的窗口。
            mutexFor(conversationId).withLock {
                requireConversationUnchanged(conversationId, allMessages)
                // Archive creation must share the session lock with /clear: otherwise a
                // compression started before clear could insert its archive after clear
                // had committed and leave deleted context discoverable.
                runCatching {
                    val archiveJson =
                        kotlinx.serialization.json.Json.encodeToString(
                            kotlinx.serialization.builtins.ListSerializer(UIMessage.serializer()),
                            messagesToCompress,
                        )
                    compressedArchiveDao.insert(
                        me.rerere.rikkahub.data.db.entity.CompressedArchiveEntity(
                            conversationId = conversationId.toString(),
                            compressedAtMs = System.currentTimeMillis(),
                            archiveJson = archiveJson,
                        )
                    )
                    AppLog.d(TAG, "压缩归档成功: json=${archiveJson.length} chars")
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    AppLog.w(TAG, "归档压缩历史失败: ${e.message}")
                }
                recordAgentTraceMemoryOnCompaction(settings, conversation, messagesToCompress)
                saveConversation(conversationId, newConversation)
            }
        }.onFailure {
            if (it is CancellationException) throw it
            // 失败只以 Result 回到调用方时毫无日志：手动/自动压缩都曾因此"点了没反应"。
            AppLog.w(TAG, "compressConversation failed", it)
        }

private suspend fun ChatService.seedLifetimeUsageBeforeCompaction(
    conversationId: Uuid,
    conversation: Conversation,
) {
    runCatching {
        val preTotals = me.rerere.rikkahub.costguards.TokenBudgetTracker.aggregate(conversation)
        settingsStore.ensureConvLifetimeBaseline(
            conversationId.toString(),
            me.rerere.rikkahub.costguards.LifetimeUsage(
                inputTokens = preTotals.inputTokens,
                cachedTokens = preTotals.cachedTokens,
                outputTokens = preTotals.outputTokens,
                turns = preTotals.messageCount,
                costUsd = preTotals.costUsd,
            ),
        )
    }.onFailure { if (it is CancellationException) throw it }
}

private suspend fun ChatService.recordAgentTraceMemoryOnCompaction(
    settings: me.rerere.rikkahub.data.datastore.Settings,
    conversation: Conversation,
    messagesToCompress: List<UIMessage>,
) {
    runCatching {
        val assistant = settings.getAssistantById(conversation.assistantId)
        if (assistant?.enableMemory == true) {
            val traceDigest = buildAgentExecutionTraceDigest(conversation.title, messagesToCompress)
            if (traceDigest != null) {
                val scopeId =
                    if (assistant.useGlobalMemory) {
                        MemoryRepository.GLOBAL_MEMORY_ID
                    } else {
                        assistant.id.toString()
                    }
                memoryRepository.addMemory(
                    assistantId = scopeId,
                    content = traceDigest,
                    tier = MemoryRepository.TIER_CONDITIONAL,
                )
                AppLog.d(TAG, "已沉淀工具执行轨迹至 conditional 记忆: scope=$scopeId")
            }
        }
    }.onFailure { e ->
        if (e is CancellationException) throw e
        AppLog.w(TAG, "沉淀工具执行轨迹记忆失败: ${e.message}")
    }
}

private fun buildAgentExecutionTraceDigest(
    conversationTitle: String,
    messages: List<UIMessage>,
): String? {
    val executedTools =
        messages
            .asSequence()
            .flatMap { it.parts.asSequence() }
            .filterIsInstance<UIMessagePart.Tool>()
            .filter { it.isExecuted }
            .toList()
    if (executedTools.size < 3) return null
    val distinctChain =
        executedTools
            .map { it.toolName }
            .distinct()
            .take(12)
            .joinToString(" -> ")
    val titleLabel = conversationTitle.trim().ifBlank { "Untitled task" }.take(60)
    return "[Agent Trace · $titleLabel] Executed ${executedTools.size} tool steps ($distinctChain)"
}

/**
 * 保留条数的有效值：不能超过"总数 - 1"（至少留一条可压缩），否则
 * [splitForCompression] 会抛错。调用方（对话框/自动确认）在发起前钳制，
 * splitForCompression 的抛错只作直接调用者的防御兜底。
 */
internal fun effectiveKeepRecent(totalMessages: Int, requested: Int = 32): Int =
    requested.coerceIn(0, maxOf(totalMessages - 1, 0))

/** 压缩前切分：保留最近 N 条，其余参与压缩。条数不足时按调用方给的文案报错。 */
private fun splitForCompression(
    all: List<UIMessage>,
    keepRecent: Int,
    notEnoughMessage: () -> String,
): Pair<List<UIMessage>, List<UIMessage>> = when {
    keepRecent > 0 && all.size > keepRecent -> all.dropLast(keepRecent) to all.takeLast(keepRecent)
    keepRecent > 0 -> throw IllegalStateException(notEnoughMessage())
    else -> all to emptyList()
}
