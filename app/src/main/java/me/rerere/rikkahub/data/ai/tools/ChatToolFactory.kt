package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.provider.Model
import me.rerere.common.http.jsonObjectOrEmpty
import me.rerere.rikkahub.costguards.runToolSurfaceReport
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.buildMcpToolName
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.DocumentReader
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus

private const val TAG = "ChatToolFactory"

/** L4 观测工具名；装配出口据此把报告重绑到裁剪后的实际注入集。 */
private const val TOOL_SURFACE_REPORT_TOOL_NAME = "tool_surface_report"

/** MCP 服务器名不符合 `^[a-zA-Z0-9_-]+$` 时抛出，由调用方转成用户可见错误。 */
class InvalidMcpServerNamesException(val names: List<String>) :
    IllegalStateException("Invalid MCP server names: ${names.joinToString(", ")}")

/**
 * 单次生成所需的完整工具面装配点。
 *
 * 装配顺序即对外暴露顺序（顺序参与请求前缀字节，改动会影响前缀缓存命中）：
 * memory → search → local → workspace → skill → mcp
 */
@Suppress("LongParameterList") // 装配类：参数随模块增长，拆构造只会把装配关系割裂到多处
class ChatToolFactory(
    private val context: android.app.Application,
    private val json: Json,
    private val memoryRepository: MemoryRepository,
    private val localTools: LocalTools,
    private val mcpManager: McpManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
    private val conversationRepository: me.rerere.rikkahub.data.repository.ConversationRepository,
) {
    suspend fun createTools(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        invocationCtx: ToolInvocationContext,
        workspaceCwd: String? = null,
        // 会话级作用域覆盖（目前由 SubAgentEngine 写入；null = 跟随助手设置）：
        //  - workspaceIdOverride：workspace_* 工具绑定到哪个工作区
        //  - toolScopeOverride：工具白名单（只减不增）
        workspaceIdOverride: String? = null,
        conversationExtraWorkspaceIds: Set<String> = emptySet(),
        toolScopeOverride: List<String>? = null,
        // 本轮历史切片内可见的附件；read_document 只能读这些，未来附件不可见。
        conversationDocuments: List<UIMessagePart.Document> = emptyList(),
    ): List<Tool> {
        // 模型未启用 TOOL 能力时不装配工具，避免把 use_skill / 工具指引注入系统提示词却不下发 tools schema
        if (!model.abilities.contains(me.rerere.ai.provider.ModelAbility.TOOL)) {
            return emptyList()
        }
        // schedule_job 校验用的非本地工具名：本次装配一份新的集合，两个会话
        // 并发装配不会互相串名；provider 是懒求值，装配完填入即可。
        val cronExtraKnownToolNames = mutableSetOf<String>()
        return buildList {
        // 统计总开关：**默认关**（普通用户不需要埋点）；开启后 usage / tool_scope 才有数据。
        ToolUsageTracker.setEnabled(settings.displaySetting.toolStatsEnabled)
        // 记忆分层：只注入 core 常驻；conditional 由模型按需检索。
        addAll(memoryToolsIfEnabled(assistant))

        // 会话检索：按需查询历史会话，不静态注入（保提示缓存）。
        addAll(createConversationTools(conversationRepository, assistant.id))

        // 长附件按需读取：只有本轮可见附件超过内联阈值时才下发。
        addAll(
            createDocumentTools(
                documents = conversationDocuments,
                inlineLimitChars = settings.displaySetting.attachmentInlineThreshold,
                reader = DocumentReader(context.cacheDir),
            ),
        )

        if (shouldUseExternalWebSearch(assistant.enableWebSearch, model)) {
            addAll(createSearchTools(settings))
        }

        addAll(localTools.getTools(assistant.localTools, invocationCtx, cronExtraKnownToolNames))

        addAll(workspaceAndSkillTools(assistant, workspaceIdOverride, workspaceCwd, invocationCtx, conversationExtraWorkspaceIds))

        val mcpTools = mcpManager.getAllAvailableTools(assistant.id)
        // 服务器名不是纯英文+数字（允许 _ 和 -）时无法组成合法的 mcp__<name>__tool 名，
        // 报错而非下发模型无法寻址的工具。
        val invalidNames = mcpTools
            .map { it.second }
            .distinct()
            .filter { name ->
                name.isEmpty() ||
                    !name.all {
                        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-'
                    }
            }
        if (invalidNames.isNotEmpty()) {
            throw InvalidMcpServerNamesException(invalidNames)
        }
        mcpTools.forEach { (serverId, serverName, tool) ->
            // 统一走 McpManager.buildMcpToolName：名字必须与 mcp_list_tools 显示给模型的一致，
            // 否则出现「列出来的名字调不动」。该函数同时负责归一化与长度上限。
            val mcpToolName = buildMcpToolName(serverId, serverName, tool.name)
            add(
                Tool(
                    name = mcpToolName,
                    description = tool.description ?: "",
                    parameters = { tool.inputSchema },
                    // 单工具开关说了算（见 ToolApprovalDefaults.mcpRelayNeedsApproval）：
                    // 名字规则与开关取与；新发现工具默认 true，开关拨到 false 才放行。
                    // YOLO / 会话级 💬 / 持久“总是允许”仍按统一逻辑在审批决策层生效。
                    needsApproval = {
                        ToolApprovalDefaults.mcpRelayNeedsApproval(mcpToolName, tool.needsApproval)
                    },
                    execute = {
                        mcpManager.callTool(serverId, tool.name, it.jsonObjectOrEmpty)
                    },
                )
            )
        }
    }.let { full ->
        // 固定按工具名排序：工具顺序参与请求前缀，排序后集合与顺序稳定，避免
        // MCP/技能装配顺序抖动击穿缓存。
        // 统一出口审批包装：LocalTools 内部已有同口径包装，但工作区/技能等
        // 在本装配点直加的工具不经过它，漏写 needsApproval 就会免确认执行
        // （save_remote_workspace 等三工具曾因此绕过逐次确认）。在此对全部
        // 来源统一补中央门，compose_steps 在此之后注入、不受影响（其审批
        // 按步骤参数判定，只读批次不弹卡）。
        val stableFull = applyCentralApprovalGate(full).sortedBy { it.name }
        // 注入视图：冷档固定保留工具名，但未解锁时只发空 schema；工具集合/顺序不变。
        // get_tool_schema 成功后按会话记忆，下一次请求恢复完整 schema。
        // 检索元工具与其余工具**一起参与排序**：此前它们是追加在列表末尾的，使注入集
        // 并非全局有序（tool_surface_report 的 order_is_sorted 恒为 false，观测口径失真，
        // 容易被误读成"顺序抖动"）。顺序本来稳定，这里只是让它同时自洽、可观测。
        // 工具范围（助手级白名单）：留空 = 不限制；非空 = 只注入名单内工具（保命工具始终保留）。
        // 工具范围：会话级覆盖优先（子代理），否则助手级白名单；留空 = 不限制；非空 = 只注入名单内工具（保命工具始终保留）。
        val effectiveToolScope = toolScopeOverride ?: assistant.onlyTools
        val trimEnabled =
            settings.displaySetting.toolSurfaceTrimming && ToolSurfacePolicy.TRIM_ENABLED
        val (listFiltered, scopeAsTier) =
            resolveToolScope(stableFull, effectiveToolScope, trimEnabled)
        // 补给 schedule_job 校验的名字集：模型实际看到的工具名（白名单过滤后、
        // 不含 list_tools/get_tool_schema 等检索元工具）。工作区/技能/MCP
        // 工具至此才组装完，此前只认本地工具名正是 -32601 的根因。
        cronExtraKnownToolNames.addAll(listFiltered.map { it.name })
        val surfaceTools = withComposeSteps(listFiltered, assistant, effectiveToolScope, scopeAsTier)
        // 白名单里拼错/过期的名字不会报错, 只会静默失效; 统一算出未匹配项,
        // 记一条日志并透出给 tool_surface_report, 便于事后自查。
        val onlyToolsUnmatched =
            if (effectiveToolScope.isEmpty()) {
                emptyList()
            } else {
                val knownNames = stableFull.mapTo(HashSet()) { it.name } + COMPOSE_STEPS_TOOL_NAME
                effectiveToolScope.filterNot { it in knownNames }
            }
        if (onlyToolsUnmatched.isNotEmpty()) {
            AppLog.w(TAG, "tool scopes has ${onlyToolsUnmatched.size} unmatched name(s): $onlyToolsUnmatched")
        }

        val injected =
            (
                surfaceTools.map {
                    surfaceView(
                        it,
                        invocationCtx.callerConversationId,
                        trimEnabled = trimEnabled,
                        extraCold = assistant.extraColdTools.toSet(),
                        scope = if (scopeAsTier) effectiveToolScope else emptyList(),
                                            )
                } +
                    buildToolDiscoveryTools(
                        surfaceTools,
                        invocationCtx.callerConversationId,
                        extraCold = assistant.extraColdTools.toSet(),
                        context = context,
                                                trimEnabled = trimEnabled,
                        scope = if (scopeAsTier) effectiveToolScope else emptyList(),
                    )
            ).sortedBy { it.name }
        // 工具重绑到与模型看到的一致的那份列表上，否则「省了多少」永远是 0。
        val measured =
            injected.map { tool ->
                if (tool.name != TOOL_SURFACE_REPORT_TOOL_NAME) {
                    tool
                } else {
                    tool.copy(
                        execute = { args ->
                            runToolSurfaceReport(
                                args = args,
                                toolsInput = injected,
                                onlyToolsUnmatched = onlyToolsUnmatched,
                                // 未裁剪基准：已按白名单过滤、但**未经档位裁剪**的那份。
                                // 报告拿它与实际注入对比，才能得出真实省幅（自己“估”会双算）。
                                baselineInput = surfaceTools,
                            )
                        },
                    )
                }
            }
        // 登记本次注入集合：让 tool_usage_stats 能直接识别"已启用但从未调用"的工具。
        val injectedNames = measured.map { it.name }
        ToolUsageTracker.recordInjected(context, injectedNames)
        // 注入集哈希：与上次不同就意味着“这一轮之后的前缀缓存会失效”——记下来才能解释
        // “为什么突然全价”。算法与 `tool_surface_report` 的 surface_hash 保持一致（名字序列）。
        ToolUsageTracker.recordSurfaceHash(
            context,
            injectedNames.joinToString("\u0000").hashCode().toUInt().toString(16),
        )
        trackUsage(measured)
    }
    }

    /**
     * 统一埋点：记录工具名/次数/失败/耗时（**不含参数**）。
     *
     * 放在装配出口而不是各工具内部，是为了覆盖所有来源（本地工具 / 工作区 / MCP / 技能），
     * 否则统计只覆盖 LocalTools 一族，分档判断会失真。
     */
    private fun trackUsage(tools: List<Tool>): List<Tool> =
        tools.map { tool ->
            tool.copy(
                execute = { args ->
                    val startedAt = android.os.SystemClock.elapsedRealtime()
                    var failed = false
                    // 失败原因只记**异常类名**（不自造分类、不含消息/参数）：用来回答
                    // “某工具的高失败率到底是参数错还是 IO 错”。
                    var failureKind: String? = null
                    try {
                        tool.execute(args)
                    } catch (error: Throwable) {
                        failed = true
                        failureKind = error::class.simpleName ?: "Throwable"
                        throw error
                    } finally {
                        ToolUsageTracker.record(
                            context = context,
                            name = tool.name,
                            durationMs = android.os.SystemClock.elapsedRealtime() - startedAt,
                            failed = failed,
                            failureKind = failureKind,
                        )
                    }
                },
            )
        }

    /** 工作区 shell 未就绪时不下发工作区工具（避免模型调用必然失败的工具）。 */
    /** 记忆工具：按助手开关注入（独立函数仅为压低工具装配主函数的复杂度）。 */
    private suspend fun memoryToolsIfEnabled(assistant: Assistant): List<Tool> {
        if (!assistant.enableMemory) return emptyList()
        val memoryAssistantId = if (assistant.useGlobalMemory) {
            MemoryRepository.GLOBAL_MEMORY_ID
        } else {
            assistant.id.toString()
        }
        return buildMemoryTools(
            scopeId = memoryAssistantId,
            onCreation = { content, tier -> memoryRepository.addMemory(memoryAssistantId, content, tier) },
            onUpdate = { id, content, tier ->
                if (tier == null) {
                    memoryRepository.updateContentKeepingTier(memoryAssistantId, id, content)
                } else {
                    memoryRepository.updateContent(memoryAssistantId, id, content, tier)
                }
            },
            onDelete = { id -> memoryRepository.deleteMemory(memoryAssistantId, id) },
            onSearch = { keyword -> memoryRepository.searchConditionalMemories(memoryAssistantId, keyword) },
            onListAll = { memoryRepository.getMemoriesOfAssistant(memoryAssistantId) },
        )
    }

    /**
     * 工作区工具（会话级覆盖优先于助手级）+ 技能工具。
     * 抽成独立函数：既让主装配函数保持可读，也避免复杂度门限（detekt）。
     */
    private suspend fun workspaceAndSkillTools(
        assistant: Assistant,
        workspaceIdOverride: String?,
        workspaceCwd: String?,
        invocationCtx: ToolInvocationContext,
        conversationExtraWorkspaceIds: Set<String> = emptySet(),
    ): List<Tool> = buildList {
        val excludedIds = assistant.excludedWorkspaceIds.map { it.toString() }.toSet()
        val boundTools = createWorkspaceToolsIfReady(
            workspaceIdOverride ?: assistant.workspaceId?.toString(),
            workspaceCwd,
            assistant.extraWorkspaceIds.map { it.toString() }.toSet() + conversationExtraWorkspaceIds,
            excludedIds,
        )
        addAll(boundTools)
        // 新建/编辑远程工作区与云沙箱不依赖已绑定工作区：没绑时也要能建第一个，
        // 列表工具随之补上供发现现有条目。排除集内的工作区在工具内拒绝触碰。
        if (boundTools.none { it.name == "workspace_list" }) {
            add(createWorkspaceListTool(workspaceRepository, excludedIds))
        }
        addAll(createWorkspaceManageTools(workspaceRepository, excludedIds, invocationCtx.callerConversationUuid))
        // Offered whenever skills are installed, not only when some are enabled:
        // skill_search discovery must work for disabled and catalog-truncated
        // skills. createSkillTools returns empty when nothing is installed.
        addAll(
            createSkillTools(
                enabledSkills = assistant.enabledSkills,
                allSkills = skillManager.listSkills(),
                skillManager = skillManager,
                skillCatalogBudgetChars = assistant.skillCatalogBudgetChars,
            )
        )
    }

    private suspend fun createWorkspaceToolsIfReady(
        workspaceId: String?,
        cwd: String?,
        extraWorkspaceIds: Set<String> = emptySet(),
        excludedWorkspaceIds: Set<String> = emptySet(),
    ): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        // 主区被排除：排除优先，工作区工具整组不下发。
        if (workspaceId in excludedWorkspaceIds) return emptyList()
        val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            AppLog.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}",
            )
            return emptyList()
        }
        return createWorkspaceTools(workspaceId, workspaceRepository, cwd, extraWorkspaceIds, excludedWorkspaceIds)
    }
}


/**
 * 装配出口统一审批包装：中央集合（[ToolApprovalDefaults.requiresApproval]）
 * 命中的工具，无论来自哪个装配来源，needsApproval 都补上中央判定，与工具
 * 自带的参数感知判定取或（自带判定只增不减，如工作区可写区外路径）。
 * dry_run 预览豁免由 [needsApprovalFor] 保留。
 *
 * MCP 中转工具（`mcp__*`）除外：其判定是名字规则与单工具开关取与
 * （[ToolApprovalDefaults.mcpRelayNeedsApproval]），用户拨关单个只读工具
 * 是既有契约，统一取或会把开关顶掉；装配时已单独包装。
 */
internal fun applyCentralApprovalGate(tools: List<Tool>): List<Tool> =
    tools.map { tool ->
        if (tool.name.startsWith("mcp__") || !ToolApprovalDefaults.requiresApproval(tool.name)) {
            tool
        } else {
            val original = tool.needsApproval
            tool.copy(
                needsApproval = { args -> original(args) || needsApprovalFor(tool.name, args) },
            )
        }
    }

/**
 * compose_steps binds to the assembled surface (local + workspace + skill +
 * MCP), so it is injected here rather than in LocalTools. It stays out of
 * the cron known-tool names: headless direct actions assemble their own
 * surface without it. The assistant whitelist still applies unless
 * trimming turns it into a cold tier.
 */
private fun withComposeSteps(
    listFiltered: List<Tool>,
    assistant: Assistant,
    effectiveToolScope: List<String>,
    scopeAsTier: Boolean,
): List<Tool> {
    val composeAllowed = LocalToolOption.ComposeSteps in assistant.localTools &&
        (scopeAsTier || effectiveToolScope.isEmpty() || COMPOSE_STEPS_TOOL_NAME in effectiveToolScope)
    return if (composeAllowed) listFiltered + composeStepsTool { listFiltered } else listFiltered
}

/**
 * 冷档工具保留固定名称，但首次只带一行说明和空 schema；get_tool_schema 成功后，
 * 会话内后续请求恢复完整 schema。工具集合和顺序不变，避免前缀缓存抖动。
 */
private fun surfaceView(
    tool: Tool,
    conversationId: String?,
    trimEnabled: Boolean,
    extraCold: Set<String>,
    // 非空 = 把助手级白名单当“中间档”用：名单内照常判档，名单外降冷水（而非硬删）；保命工具不受影响。
    scope: List<String> = emptyList(),
): Tool {
    // 助手级黑名单（「这些工具只发简要说明」）**独立于**全局裁剪开关：名单非空即生效，
    // 与助手级白名单（onlyTools）语义对齐——填了就生效、清空保存即恢复。
    if (tool.name in extraCold) return toColdView(tool, conversationId)
    // 全局开关：设置页的「精简工具说明」与编译期总开关取与关系，任一关闭即完全不做裁剪。
    if (!trimEnabled) return tool
    val tier =
        if (scope.isEmpty()) {
            ToolSurfacePolicy.tierOf(tool.name, extraCold)
        } else {
            ToolSurfacePolicy.tierOfWithScope(tool.name, scope, extraCold)
        }
    if (tier == SurfaceTier.HOT) return tool

    if (tier == SurfaceTier.WARM) {
        // WARM 档：描述收敛为首段以压低常驻体积，**参数表完整保留** ——
        // 与 COLD 的「空 schema + 拦截」不同，模型据此仍可直接调用，无需 get_tool_schema 往返。
        // 只对「明显偏长」的描述动手：短描述原样保留，避免白白丢信息。
        if (tool.description.length <= WARM_DESCRIPTION_KEEP_CHARS) return tool
        val compact = tool.description.toCompactDescription()
        return if (compact.isBlank() || compact == tool.description) tool else tool.copy(description = compact)
    }

    return toColdView(tool, conversationId)
}

/**
 * 冷档注入视图：只发一行用途 + 空 schema，调用被拦截直到 get_tool_schema 解锁。
 * 抽为独立函数，使「工具名单（deny）」在不开启全局裁剪时也能复用同一形态。
 */
private fun toColdView(tool: Tool, conversationId: String?): Tool {
    if (ToolSurfaceSession.isLoaded(conversationId, tool.name)) return tool
    return tool.copy(
        description = tool.description.toSingleLine() +
            " Before calling, use get_tool_schema with this exact tool name, then retry with the returned parameters.",
        // 动态读取会话状态：get_tool_schema 在同一生成回合执行后，下一次请求无需重建 Tool 列表。
        parameters = {
            if (ToolSurfaceSession.isLoaded(conversationId, tool.name)) {
                tool.parameters()
            } else {
                InputSchema.Obj(properties = buildJsonObject {}, required = emptyList())
            }
        },
        execute = { args ->
            if (!ToolSurfaceSession.isLoaded(conversationId, tool.name)) {
                listOf(
                    UIMessagePart.Text(
                        ToolErrors.envelopeFor(error = "tool_schema_not_loaded", message = "Tool '${tool.name}' schema not loaded. Call get_tool_schema first.", hint = "Call get_tool_schema with this exact tool name, then retry the tool.", extra = ToolErrors.extraOf("tool" to JsonPrimitive(tool.name))).toString(),
                    ),
                )
            } else {
                tool.execute(args)
            }
        },
    )
}

/**
 * 助手级白名单 + 精简开关的合成：决定“是否硬过滤”以及“是否把名单当档位用”。
 *
 * 白名单没配 → 不限制；配了且**裁剪开启** → **不硬删**，改由 `surfaceView` 把名单外降冷
 * （保留“可发现 + 按需解锁”）；裁剪关闭 → 维持原有硬过滤语义（向后兼容）。
 *
 * 抽成独立函数：既降低 `createTools` 的圈复杂度，也让这段判定可单独阅读与测试。
 */
private fun resolveToolScope(
    stableFull: List<Tool>,
    effectiveToolScope: List<String>,
    trimEnabled: Boolean,
): Pair<List<Tool>, Boolean> {
    val scopeAsTier = trimEnabled && effectiveToolScope.isNotEmpty()
    val filtered =
        if (scopeAsTier) stableFull else applyToolScopeFilter(stableFull, effectiveToolScope)
    return filtered to scopeAsTier
}

/**
 * 工具范围过滤（助手级白名单）：非空时只保留名单内工具 + 保命工具。
 *
 * 抽为独立函数既降低 `createTools` 的圈复杂度，也让「白名单过滤」可被单测覆盖。
 */
private fun applyToolScopeFilter(tools: List<Tool>, only: List<String>): List<Tool> {
    if (only.isEmpty()) return tools
    val allow = only.toSet()
    return tools.filter { it.name in allow || it.name in ToolSurfacePolicy.ALWAYS_KEEP_TOOL_NAMES }
}

/** 描述长度阈值：超过它才做 WARM 档收敛（短的保持原样，不丢信息）。 */
private const val WARM_DESCRIPTION_KEEP_CHARS = 200

/** 取描述的首句（英文句点或换行分隔），并限制长度。 */
private fun String.toSingleLine(maxChars: Int = 120): String {
    val normalized = replace("\n", " ").trim()
    val head = normalized.substringBefore(". ").substringBefore("。")
    return if (head.length <= maxChars) head else head.take(maxChars).trimEnd() + "…"
}

/**
 * WARM 档描述收敛：保留**首段**（首个空行之前）并限制长度。
 *
 * 相比 [toSingleLine] 只取首句，这里保留整段，确保「用途 + 关键用法」不丢；
 * 且 WARM 档的参数表（schema）**完整保留**，模型据此仍可直接调用、无需额外往返。
 */
private fun String.toCompactDescription(maxChars: Int = 400): String {
    val normalized = substringBefore("\n\n").replace("\n", " ").trim()
    return if (normalized.length <= maxChars) normalized else normalized.take(maxChars).trimEnd() + "…"
}
