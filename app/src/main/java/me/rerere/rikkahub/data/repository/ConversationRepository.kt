package me.rerere.rikkahub.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import me.rerere.rikkahub.utils.splitSqliteMergedSurrogates
import java.time.Instant
import kotlin.uuid.Uuid

private const val SAVE_NODES_BATCH_SIZE = 32
private const val TAG = "ConversationRepository"

class ConversationRepository(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
) {
    companion object {
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
    }

    /** 数据库里是否还有任意会话引用该文件 URL（附件回收前的保守确认）。 */
    suspend fun hasFileReference(fileUrl: String): Boolean =
        messageNodeDAO.hasFileReference(JsonInstant.encodeToString(fileUrl))

    suspend fun getRecentConversations(assistantId: Uuid, limit: Int = 10, sortByCreatedAt: Boolean = false): List<Conversation> {
        return conversationDAO.getRecentConversationsOfAssistant(
            assistantId = assistantId.toString(),
            limit = limit,
            sortByCreatedAt = sortByCreatedAt,
        ).map { entity ->
            val (nodes, skipped) = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes, skipped)
        }
    }

    fun getConversationsOfAssistant(assistantId: Uuid, sortByCreatedAt: Boolean = false): Flow<List<Conversation>> {
        return conversationDAO
            .getConversationsOfAssistant(assistantId.toString(), sortByCreatedAt)
            .map { flow ->
                flow.map { entity ->
                    // 列表视图不需要完整的 nodes，使用空列表
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun getConversationsOfAssistantPaging(assistantId: Uuid, sortByCreatedAt: Boolean = false): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfAssistantPaging(assistantId.toString(), sortByCreatedAt) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    /** Whole-account paging for the IM home list (sub-agent runs excluded in SQL). */
    fun getAllConversationsPaging(sortByCreatedAt: Boolean = false): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getAllConversationsPaging(sortByCreatedAt) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getUnfiledConversationsOfAssistantPaging(assistantId: Uuid, sortByCreatedAt: Boolean = false): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString(), sortByCreatedAt) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getConversationsOfFolderPaging(folderId: Uuid, sortByCreatedAt: Boolean = false): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfFolderPaging(folderId.toString(), sortByCreatedAt) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
        sortByCreatedAt: Boolean = false,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString(), sortByCreatedAt)
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
        sortByCreatedAt: Boolean = false,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = titleKeyword,
            sortByCreatedAt = sortByCreatedAt,
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getUnfiledConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
        sortByCreatedAt: Boolean = false,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString(), sortByCreatedAt),
        offset,
        limit,
    )

    suspend fun getConversationsOfFolderPage(
        folderId: Uuid,
        offset: Int,
        limit: Int,
        sortByCreatedAt: Boolean = false,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getConversationsOfFolderPaging(folderId.toString(), sortByCreatedAt),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    fun searchConversations(titleKeyword: String, sortByCreatedAt: Boolean = false): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversations(titleKeyword, sortByCreatedAt)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsPaging(titleKeyword: String, sortByCreatedAt: Boolean = false): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.searchConversationsPaging(titleKeyword, sortByCreatedAt) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun searchConversationsOfAssistant(assistantId: Uuid, titleKeyword: String, sortByCreatedAt: Boolean = false): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversationsOfAssistant(assistantId.toString(), titleKeyword, sortByCreatedAt)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsOfAssistantPaging(assistantId: Uuid, titleKeyword: String, sortByCreatedAt: Boolean = false): Flow<PagingData<Conversation>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                initialLoadSize = INITIAL_LOAD_SIZE,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                conversationDAO.searchConversationsOfAssistantPaging(
                    assistantId.toString(),
                    titleKeyword,
                    sortByCreatedAt,
                )
            }
        ).flow.map { pagingData ->
            pagingData.map { entity ->
                conversationSummaryToConversation(entity)
            }
        }

    suspend fun getConversationById(uuid: Uuid): Conversation? {
        val entity = conversationDAO.getConversationById(uuid.toString())
        return if (entity != null) {
            val (nodes, skipped) = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes, skipped)
        } else null
    }

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    /** Persisted, user-facing conversation with the newest update timestamp (not a saved preference). */
    suspend fun getMostRecentlyUpdatedConversationId(): String? =
        conversationDAO.getMostRecentlyUpdatedConversationId()

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }
    suspend fun countConversationsByAssistant(): Map<Uuid, Int> =
        conversationDAO.countByAssistant().mapNotNull { row ->
            runCatching { Uuid.parse(row.assistantId) }.getOrNull()?.let { id -> id to row.count }
        }.toMap()

    suspend fun insertConversation(conversation: Conversation) = withContext(Dispatchers.IO) {
        if (conversation.isTemporary) return@withContext
        val convEntity = conversationToConversationEntity(conversation)
        database.withTransaction {
            conversationDAO.insert(convEntity)
            insertMessageNodesBatched(conversation.id.toString(), conversation.messageNodes)
            // 索引与会话行、节点同事务：任一步失败整份回滚，不留无索引会话或孤儿索引。
            messageFtsManager.indexConversationInTransaction(conversation)
        }
    }

    /**
     * 批量导入的原子插入：整批会话、节点与索引在同一事务内提交，任一会话失败
     * 整批回滚，不留已提交前缀。节点分批序列化写入，整批导入的 JSON 不一次全放内存。
     */
    suspend fun insertConversationsAtomically(conversations: List<Conversation>) =
        withContext(Dispatchers.IO) {
            val prepared = conversations.filterNot { it.isTemporary }
            if (prepared.isNotEmpty()) {
                database.withTransaction {
                    prepared.forEach { conversation ->
                        conversationDAO.insert(conversationToConversationEntity(conversation))
                        insertMessageNodesBatched(
                            conversation.id.toString(),
                            conversation.messageNodes,
                        )
                        messageFtsManager.indexConversationInTransaction(conversation)
                    }
                }
            }
        }

    suspend fun updateConversation(
        conversation: Conversation,
        syncFts: Boolean = true,
    ) = withContext(Dispatchers.IO) {
        if (conversation.isTemporary) return@withContext
        if (shouldRefuseNodeRewrite(conversation)) {
            // 加载时跳过过消息页（blob 超限）或坏节点，快照不完整：按位置重建 node_index
            // 会写错行，全删重插会删掉被跳过的节点。但也不能什么都不写——这一轮新消息
            // 只在内存里，重启即丢（此前只记一条 e 级日志，用户看不到任何提示）。
            // 改按节点 id 增量落盘：已有 id 只更新内容、保留库里的 node_index；新节点
            // 追加在 max(node_index) 之后。这种降级会话里的删除不生效（只记日志）。
            // FTS 只增改快照内消息并保留跳过节点的既有索引，不按不完整快照重建。
            AppLog.e(
                TAG,
                "updateConversation: partial snapshot (skipped=${conversation.skippedNodeCount}), " +
                    "appending nodes by id instead of rewriting conv=${conversation.id}",
            )
            val convEntity = conversationToConversationEntity(conversation)
            val nodeEntities = buildMessageNodeEntities(conversation.id.toString(), conversation.messageNodes)
            database.withTransaction {
                conversationDAO.update(convEntity)
                if (nodeEntities.isNotEmpty()) {
                    val conversationId = conversation.id.toString()
                    val stored = messageNodeDAO.getNodeIdsAndIndexes(conversationId)
                    val plan = planPartialNodeSave(
                        nodeEntities = nodeEntities,
                        storedIndexes = stored.associate { it.id to it.nodeIndex },
                    )
                    plan.updates.forEach { entity -> messageNodeDAO.update(entity) }
                    if (plan.appends.isNotEmpty()) messageNodeDAO.insertAll(plan.appends)
                }
                if (syncFts) {
                    messageFtsManager.indexConversationInTransaction(
                        conversation,
                        preserveMissing = true,
                    )
                }
            }
            return@withContext
        }
        val convEntity = conversationToConversationEntity(conversation)
        database.withTransaction {
            conversationDAO.update(convEntity)
            // 删除旧的节点，插入新的节点（分批序列化写入，仍在同一事务里）
            messageNodeDAO.deleteByConversation(conversation.id.toString())
            insertMessageNodesBatched(conversation.id.toString(), conversation.messageNodes)
            if (syncFts) {
                messageFtsManager.indexConversationInTransaction(conversation)
            }
        }
    }

    /**
     * Clear one conversation's visible context without deleting its shell or settings.
     * The conversation row update, message nodes, compressed archives and search index
     * share one Room transaction so readers never observe a partially cleared history.
     */
    suspend fun clearConversationContext(conversation: Conversation) = withContext(Dispatchers.IO) {
        val conversationId = conversation.id.toString()
        val entity = conversationToConversationEntity(conversation)
        database.withTransaction {
            if (conversationDAO.existsById(conversationId)) {
                conversationDAO.update(entity)
            }
            messageNodeDAO.deleteByConversation(conversationId)
            database.compressedArchiveDao().deleteByConversation(conversationId)
            messageFtsManager.deleteConversationInTransaction(conversationId)
        }
    }

    suspend fun deleteConversation(conversation: Conversation) {
        // 获取完整的 Conversation（包含 messageNodes）以正确清理文件
        val fullConversation = if (conversation.messageNodes.isEmpty()) {
            getConversationById(conversation.id) ?: conversation
        } else {
            conversation
        }
        database.withTransaction {
            messageFtsManager.deleteConversationInTransaction(conversation.id.toString())
            // message_node 会通过 CASCADE 自动删除
            conversationDAO.delete(
                conversationToConversationEntity(conversation)
            )
        }
        filesManager.deleteChatFiles(fullConversation.files)
    }

    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: Uuid? = null,
    ) = messageFtsManager.search(keyword, sort, assistantId?.toString())

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) {
        messageFtsManager.deleteAll()
        val allIds = conversationDAO.getAllIds()
        val total = allIds.size
        allIds.forEachIndexed { index, id ->
            val entity = conversationDAO.getConversationById(id) ?: return@forEachIndexed
            val (nodes, skipped) = loadMessageNodes(entity.id)
            val conversation = conversationEntityToConversation(entity, nodes, skipped)
            messageFtsManager.indexConversation(conversation)
            onProgress(index + 1, total)
        }
    }

    /**
     * Repair the FTS5 search index when SQLite reports a malformed inverted index. Drops
     * the message_fts virtual table (frees the corrupted index pages — DELETE alone won't),
     * recreates it via the shared schema, then re-indexes every conversation. Returns the
     * number of conversations re-indexed so the Doctor can report progress.
     */
    suspend fun repairAndRebuildIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }): Int {
        messageFtsManager.dropAndRecreate()
        val allIds = conversationDAO.getAllIds()
        val total = allIds.size
        allIds.forEachIndexed { index, id ->
            val entity = conversationDAO.getConversationById(id) ?: return@forEachIndexed
            val (nodes, skipped) = loadMessageNodes(entity.id)
            val conversation = conversationEntityToConversation(entity, nodes, skipped)
            messageFtsManager.indexConversation(conversation)
            onProgress(index + 1, total)
        }
        return total
    }

    suspend fun deleteConversationOfAssistant(assistantId: Uuid) {
        getConversationsOfAssistant(assistantId).first().forEach { conversation ->
            deleteConversation(conversation)
        }
    }

    /**
     * 会话 → 实体。真实现已上移到文件顶层（[conversationToConversationEntityImpl]），
     * 这样**纯函数可被单测直接调用**（此前它是实例方法，而实例需要 Room DAO，项目又没有
     * mock 框架 → 字段漏映射这种 bug 无法被测试守住，正是此前踩过的坑）。
     */
    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity =
        conversationToConversationEntityImpl(conversation)

    /** 实体 → 会话。真实现在顶层 [conversationEntityToConversationImpl]。 */
    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>,
        skippedNodeCount: Int = 0
    ): Conversation = conversationEntityToConversationImpl(conversationEntity, messageNodes, skippedNodeCount)

    fun getPinnedConversations(sortByCreatedAt: Boolean = false): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations(sortByCreatedAt)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    suspend fun togglePinStatus(conversationId: Uuid) {
        // Single atomic UPDATE — avoids the read→write TOCTOU that existed when
        // we read isPinned with getConversationById() and then flipped it.
        conversationDAO.togglePinStatus(conversationId.toString())
    }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?) {
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        )
    }

    /** 单列更新会话标题，不触碰消息节点与预览。 */
    suspend fun updateConversationTitle(conversationId: Uuid, title: String) {
        conversationDAO.updateTitle(id = conversationId.toString(), title = title)
    }

    /** 单列更新会话置顶状态，不触碰消息节点与预览。 */
    suspend fun updateConversationPinned(conversationId: Uuid, isPinned: Boolean) {
        conversationDAO.updatePinned(id = conversationId.toString(), isPinned = isPinned)
    }

    /** 单列更新会话归档状态，不触碰消息节点与预览。 */
    suspend fun updateConversationArchived(conversationId: Uuid, isArchived: Boolean) {
        conversationDAO.updateArchived(id = conversationId.toString(), isArchived = isArchived)
    }

    fun getArchivedConversations(sortByCreatedAt: Boolean = false): Flow<List<Conversation>> {
        return conversationDAO
            .getArchivedConversations(sortByCreatedAt)
            .map { list ->
                list.map { entity -> conversationEntityToConversation(entity, emptyList()) }
            }
    }

    fun getArchivedConversationsOfAssistant(
        assistantId: Uuid,
        sortByCreatedAt: Boolean = false,
    ): Flow<List<Conversation>> {
        return conversationDAO
            .getArchivedConversationsOfAssistant(assistantId.toString(), sortByCreatedAt)
            .map { list ->
                list.map { entity -> conversationEntityToConversation(entity, emptyList()) }
            }
    }

    fun countArchivedFlow(): Flow<Int> = conversationDAO.countArchivedFlow()

    /** 单列更新会话所属助手并清空文件夹归属（文件夹按助手分组）。 */
    suspend fun updateConversationAssistantId(conversationId: Uuid, assistantId: Uuid) {
        conversationDAO.updateAssistantId(id = conversationId.toString(), assistantId = assistantId.toString())
    }

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            isArchived = entity.isArchived,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            messageNodes = emptyList(),
            folderId = entity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            isSubAgentRun = entity.isSubAgentRun,
            preview = entity.preview,
        )
    }

    private suspend fun loadMessageNodes(conversationId: String): Pair<List<MessageNode>, Int> {
        val favoriteNodeIds = favoriteDAO
            .getFavoriteNodeIdsOfConversation(conversationId)
            .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .toSet()

        return database.withTransaction {
            val nodes = mutableListOf<MessageNode>()
            var skipped = 0
            var offset = 0
            val pageSize = 64
            while (true) {
                val page = try {
                    messageNodeDAO.getNodesOfConversationPaged(conversationId, pageSize, offset)
                } catch (e: SQLiteBlobTooBigException) {
                    // 带上 conversationId 与 offset，否则「哪次会话的第几页被跳过」
                    // 在时间线里查不出来，缺失的消息页无法定位。
                    AppLog.e(TAG, "loadMessageNodes: blob too big, skipping page conv=$conversationId offset=$offset", e)
                    skipped += pageSize
                    offset += pageSize
                    continue
                } catch (e: CancellationException) {
                    // CancellationException 是 IllegalStateException 的子类，必须先重新抛出，否则取消后会在事务内无限循环
                    throw e
                } catch (e: IllegalStateException) {
                    AppLog.e(TAG, "loadMessageNodes: illegal state, skipping page conv=$conversationId offset=$offset", e)
                    skipped += pageSize
                    offset += pageSize
                    continue
                }
                if (page.isEmpty()) break
                page.forEach { entity ->
                    val messages = decodeNodeMessages(entity.id, entity.messages) ?: run { skipped += 1; return@forEach }
                    val nodeId = Uuid.parse(entity.id)
                    nodes.add(
                        MessageNode(
                            id = nodeId,
                            messages = messages,
                            selectIndex = entity.selectIndex,
                            isFavorite = favoriteNodeIds.contains(nodeId)
                        )
                    )
                }
                offset += page.size
            }
            nodes to skipped
        }
    }

    /**
     * 分批序列化和写入消息节点，仍在调用方的同一事务里：长对话整份 JSON 可能有几十 MB，
     * 不能一次全部放在内存里。代价是序列化在事务内进行、写锁持有略长，换内存有界。
     */
    private suspend fun insertMessageNodesBatched(conversationId: String, nodes: List<MessageNode>) {
        nodes.chunked(SAVE_NODES_BATCH_SIZE).forEachIndexed { batchIndex, batch ->
            messageNodeDAO.insertAll(
                buildMessageNodeEntities(
                    conversationId,
                    batch,
                    startIndex = batchIndex * SAVE_NODES_BATCH_SIZE,
                )
            )
        }
    }

    private fun buildMessageNodeEntities(
        conversationId: String,
        nodes: List<MessageNode>,
        startIndex: Int = 0,
    ): List<MessageNodeEntity> {
        // 空轮次诊断：检测写入历史的空 user 文本消息（无文本/纯空白 part 的 user 节点）
        nodes.forEach { node ->
            val hasEmptyUser =
                node.messages.any { msg ->
                    msg.role == me.rerere.ai.core.MessageRole.USER &&
                        msg.parts.isNotEmpty() &&
                        msg.parts.none { p ->
                            when (p) {
                                // 纯空白文本才算空
                                is me.rerere.ai.ui.UIMessagePart.Text -> p.text.isNotBlank()
                                // 其他 part（图片/文件/工具调用等）视为有内容，避免把带图消息误判为空
                                else -> true
                            }
                        }
                }
            if (hasEmptyUser) {
                me.rerere.rikkahub.data.log.AppLog.w(
                    "DiagEmptyMsg",
                    "空 user 节点入历史: conv=$conversationId node=${node.id} msgs=${node.messages.size}",
                )
            }
        }
        val entities = nodes.mapIndexed { index, node ->
            MessageNodeEntity(
                id = node.id.toString(),
                conversationId = conversationId,
                nodeIndex = startIndex + index,
                messages = JsonInstant.encodeToString(node.messages).replaceLoneSurrogates(),
                selectIndex = node.selectIndex
            )
        }
        return entities
    }
}

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val isArchived: Boolean = false,
    val createAt: Long,
    val updateAt: Long,
    val folderId: String = "",
    val isSubAgentRun: Boolean = false,
    val preview: String = "",
)

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
)

internal fun conversationToConversationEntityImpl(conversation: Conversation): ConversationEntity {
    require(conversation.messageNodes.none { it.messages.any { message -> message.hasBase64Part() } })
    return ConversationEntity(
        id = conversation.id.toString(),
        title = conversation.title,
        nodes = "[]",  // nodes 现在存储在单独的表中
        createAt = conversation.createAt.toEpochMilli(),
        updateAt = conversation.updateAt.toEpochMilli(),
        assistantId = conversation.assistantId.toString(),
        chatSuggestions = JsonInstant.encodeToString(conversation.chatSuggestions).replaceLoneSurrogates(),
        isPinned = conversation.isPinned,
        isArchived = conversation.isArchived,
        customSystemPrompt = conversation.customSystemPrompt ?: "",
        modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
        lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
        workspaceCwd = conversation.workspaceCwd ?: "",
        folderId = conversation.folderId?.toString() ?: "",
        toolScopeOverride = conversation.toolScopeOverride?.let { JsonInstant.encodeToString(it) } ?: "",
        workspaceIdOverride = conversation.workspaceIdOverride?.toString() ?: "",
        maxToolStepsOverride = conversation.maxToolStepsOverride ?: 0,
        isSubAgentRun = conversation.isSubAgentRun,
        // 会话级模型：空串 = 跟随所属助手（旧的空字段行沿用助手模型，行为不变）
        chatModelId = encodeChatModelId(conversation.chatModelId),
        preview = computeConversationPreview(conversation),
    )
}

internal fun conversationEntityToConversationImpl(
    conversationEntity: ConversationEntity,
    messageNodes: List<MessageNode>,
    skippedNodeCount: Int = 0
): Conversation {
    return Conversation(
        id = Uuid.parse(conversationEntity.id),
        title = conversationEntity.title,
        // 存量空 node 读到直接丢掉，越界 selectIndex 钳制到分支范围内，
        // 避免旧数据让取当前消息崩溃。
        messageNodes = messageNodes.mapNotNull { node ->
            if (node.messages.isEmpty()) {
                null
            } else {
                node.copy(selectIndex = node.selectIndex.coerceIn(0, node.messages.lastIndex))
            }
        },
        createAt = Instant.ofEpochMilli(conversationEntity.createAt),
        updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
        assistantId = Uuid.parse(conversationEntity.assistantId),
        chatSuggestions = decodeChatSuggestions(conversationEntity.id, conversationEntity.chatSuggestions),
        isPinned = conversationEntity.isPinned,
        isArchived = conversationEntity.isArchived,
        customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
        modeInjectionIds = JsonInstant.decodeFromString(conversationEntity.modeInjectionIds),
        lorebookIds = JsonInstant.decodeFromString(conversationEntity.lorebookIds),
        workspaceCwd = conversationEntity.workspaceCwd.ifEmpty { null },
        folderId = conversationEntity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
        toolScopeOverride = conversationEntity.toolScopeOverride
            .ifEmpty { null }
            ?.let { runCatching { JsonInstant.decodeFromString<List<String>>(it) }.getOrNull() },
        workspaceIdOverride = conversationEntity.workspaceIdOverride
            .ifEmpty { null }
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() },
        maxToolStepsOverride = conversationEntity.maxToolStepsOverride.takeIf { it > 0 },
        isSubAgentRun = conversationEntity.isSubAgentRun,
        chatModelId = decodeChatModelId(conversationEntity.chatModelId),
        preview = conversationEntity.preview,
        skippedNodeCount = skippedNodeCount,
    )
}

/**
 * Last-message summary stored on the conversation row for list display.
 *
 * Walks the current branch backwards for the newest user/assistant message
 * with text, strips common Markdown markers, collapses whitespace to one
 * line and caps the result at 100 characters. When no such message exists
 * (for example a light conversation loaded without nodes) the summary
 * already carried by [conversation] is kept, so a metadata-only save does
 * not wipe a stored preview.
 */
internal fun computeConversationPreview(conversation: Conversation): String {
    for (node in conversation.messageNodes.asReversed()) {
        val message = node.messages.getOrNull(node.selectIndex) ?: continue
        if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) continue
        val text = message.parts
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString(separator = "\n") { it.text }
        val summary = summarizePreviewText(text)
        if (summary.isNotEmpty()) return summary
    }
    // Light loads carry no nodes at all: keep the stored summary so a
    // metadata-only save does not wipe it. A loaded conversation whose
    // messages hold no user/assistant text (deleted, image- or tool-only)
    // has no summary anymore, so the stale preview must not survive.
    return if (conversation.messageNodes.isEmpty()) conversation.preview else ""
}

internal fun summarizePreviewText(raw: String): String {
    var text = raw
    text = text.replace(Regex("(?s)```[a-zA-Z0-9_-]*\\n?"), " ")
    text = text.replace("```", " ")
    text = text.replace(Regex("!\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
    text = text.replace(Regex("\\[([^\\]]+)\\]\\([^)]*\\)"), "$1")
    text = text.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s+"), "")
    text = text.replace(Regex("(?m)^\\s*>\\s?"), "")
    text = text.replace(Regex("(?m)^\\s*(?:[-*+]|\\d+[.)])\\s+"), "")
    text = text.replace(Regex("<[^>]+>"), " ")
    // Strip only paired emphasis markers; a lone "_" or "*" is content
    // (file names, multiplication) and must survive into the preview.
    text = text.replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
    text = text.replace(Regex("__(.+?)__"), "$1")
    text = text.replace(Regex("~~(.+?)~~"), "$1")
    text = text.replace(Regex("\\*(.+?)\\*"), "$1")
    text = text.replace(Regex("(?<!\\w)_(.+?)_(?!\\w)"), "$1")
    text = text.replace(Regex("`([^`]+)`"), "$1")
    text = text.replace(Regex("\\s+"), " ").trim()
    return text.take(100)
}

/**
 * 解码一条消息节点的 JSON；解析失败时尝试修复，仍失败则返回 null（调用方跳过该节点）。
 *
 * 旧版本写入的落单代理字符可能吞掉了 JSON 里的引号或反斜杠：先按 [splitSqliteMergedSurrogates]
 * 还原被吞掉的结构字符再试一次；仍解析失败说明该节点已无法恢复，跳过它比让整个会话打不开好。
 * 顶层函数：不依赖 Room，可被单测直接调用（与 [conversationToConversationEntityImpl] 同一做法）。
 */
internal fun decodeNodeMessages(nodeId: String, raw: String): List<UIMessage>? {
    try {
        return JsonInstant.decodeFromString<List<UIMessage>>(raw)
    } catch (e: SerializationException) {
        val repaired = raw.splitSqliteMergedSurrogates()
        if (repaired != raw) {
            try {
                return JsonInstant.decodeFromString<List<UIMessage>>(repaired).also {
                    AppLog.w(TAG, "decodeNodeMessages: repaired node $nodeId", e)
                }
            } catch (_: SerializationException) {
            }
        }
        AppLog.e(TAG, "decodeNodeMessages: skip broken node $nodeId", e)
        return null
    }
}

/**
 * Encodes [Conversation.chatModelId] for the `chat_model_id` column. `null` (no override)
 * stores as the empty string, matching the `folder_id` convention.
 */
internal fun encodeChatModelId(chatModelId: Uuid?): String = chatModelId?.toString() ?: ""

/**
 * Decodes the `chat_model_id` column back to [Conversation.chatModelId]. A blank column means
 * "no override". A malformed stored value must not throw — a corrupt row would otherwise make
 * the conversation unopenable — so it decodes to `null`.
 */
internal fun decodeChatModelId(stored: String): Uuid? =
    stored.ifEmpty { null }?.let { runCatching { Uuid.parse(it) }.getOrNull() }

/**
 * 解码会话建议列表；解析失败时回落空列表（调用方照常用空建议打开会话）。
 *
 * 旧版本写入的 chatSuggestions 行可能已坏（落单代理字符吞掉了 JSON 里的引号或反斜杠）：
 * 解析失败说明该行已无法恢复；建议由模型在下一轮重新生成，丢掉它比让整个会话打不开好。
 * 顶层函数：不依赖 Room，可被单测直接调用（与 [decodeChatModelId] 同一做法）。
 */
internal fun decodeChatSuggestions(conversationId: String, raw: String): List<String> =
    runCatching { JsonInstant.decodeFromString<List<String>>(raw) }
        .onFailure { AppLog.w(TAG, "decodeChatSuggestions: broken suggestions, fallback to empty, conv=$conversationId", it) }
        .getOrDefault(emptyList())

/** 加载跳过过消息页/损坏节点时快照不完整，保存必须拒绝全量重写节点表。 */
internal fun shouldRefuseNodeRewrite(conversation: Conversation): Boolean =
    conversation.skippedNodeCount > 0

/** 降级保存的落盘计划：[updates] 按 id 更新内容，[appends] 以新 node_index 追加。 */
internal data class PartialNodeSavePlan(
    val updates: List<MessageNodeEntity>,
    val appends: List<MessageNodeEntity>,
)

/**
 * 部分加载快照的增量落盘计划（纯函数，可单测）。
 *
 * 已落盘的节点只更新内容、沿用库里的 node_index（快照位置因跳页已错位）；
 * 新节点按快照顺序追加在库内最大 index 之后。快照里同 id 重复出现时
 * 只保留最后一份内容、沿用首次分配的位置，避免主键冲突整批失败。
 * 库里有、快照里没有的节点（被跳过的页、降级态下删掉的节点）一律不动：
 * 降级态的删除不落盘，这是保住旧数据的已知取舍。
 */
internal fun planPartialNodeSave(
    nodeEntities: List<MessageNodeEntity>,
    storedIndexes: Map<String, Int>,
): PartialNodeSavePlan {
    var nextIndex = (storedIndexes.values.maxOrNull() ?: -1) + 1
    val updates = linkedMapOf<String, MessageNodeEntity>()
    val appends = linkedMapOf<String, MessageNodeEntity>()
    nodeEntities.forEach { entity ->
        when {
            entity.id in storedIndexes ->
                updates[entity.id] = entity.copy(nodeIndex = storedIndexes.getValue(entity.id))
            entity.id in appends -> appends[entity.id] = entity.copy(nodeIndex = appends.getValue(entity.id).nodeIndex)
            else -> {
                appends[entity.id] = entity.copy(nodeIndex = nextIndex)
                nextIndex += 1
            }
        }
    }
    return PartialNodeSavePlan(updates.values.toList(), appends.values.toList())
}
