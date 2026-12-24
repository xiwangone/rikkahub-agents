package me.rerere.rikkahub.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.repository.LightConversationEntity

@Dao
interface ConversationDAO {
    @Query("SELECT * FROM conversationentity WHERE is_archived = 0 ORDER BY is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun getAll(sortByCreatedAt: Boolean = false): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversationentity WHERE is_archived = 0 ORDER BY is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun getAllPaging(sortByCreatedAt: Boolean = false): PagingSource<Int, ConversationEntity>

    // Whole-account list for the IM home page: sub-agent runs are dispatch
    // records rather than user conversations, so they never appear here.
    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, is_archived as isArchived, create_at as createAt, update_at as updateAt, folder_id as folderId, is_sub_agent_run as isSubAgentRun, preview FROM conversationentity WHERE is_sub_agent_run = 0 AND is_archived = 0 ORDER BY is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun getAllConversationsPaging(sortByCreatedAt: Boolean = false): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId AND is_archived = 0 ORDER BY is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun getConversationsOfAssistant(assistantId: String, sortByCreatedAt: Boolean = false): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, is_archived as isArchived, create_at as createAt, update_at as updateAt, folder_id as folderId, is_sub_agent_run as isSubAgentRun, preview FROM conversationentity WHERE assistant_id = :assistantId AND is_archived = 0 ORDER BY is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun getConversationsOfAssistantPaging(assistantId: String, sortByCreatedAt: Boolean = false): PagingSource<Int, LightConversationEntity>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, is_archived as isArchived, create_at as createAt, update_at as updateAt, folder_id as folderId, is_sub_agent_run as isSubAgentRun, preview FROM conversationentity WHERE assistant_id = :assistantId AND folder_id = '' AND is_archived = 0 ORDER BY is_sub_agent_run ASC, is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun getUnfiledConversationsOfAssistantPaging(assistantId: String, sortByCreatedAt: Boolean = false): PagingSource<Int, LightConversationEntity>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, is_archived as isArchived, create_at as createAt, update_at as updateAt, folder_id as folderId, is_sub_agent_run as isSubAgentRun, preview FROM conversationentity WHERE folder_id = :folderId AND is_archived = 0 ORDER BY is_sub_agent_run ASC, is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun getConversationsOfFolderPaging(folderId: String, sortByCreatedAt: Boolean = false): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId AND is_archived = 0 ORDER BY is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC LIMIT :limit")
    suspend fun getRecentConversationsOfAssistant(assistantId: String, limit: Int, sortByCreatedAt: Boolean = false): List<ConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE is_archived = 0 AND title LIKE '%' || :searchText || '%' ORDER BY is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun searchConversations(searchText: String, sortByCreatedAt: Boolean = false): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, is_archived as isArchived, create_at as createAt, update_at as updateAt, folder_id as folderId, is_sub_agent_run as isSubAgentRun, preview FROM conversationentity WHERE is_archived = 0 AND title LIKE '%' || :searchText || '%' ORDER BY is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun searchConversationsPaging(searchText: String, sortByCreatedAt: Boolean = false): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId AND is_archived = 0 AND title LIKE '%' || :searchText || '%' ORDER BY is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun searchConversationsOfAssistant(assistantId: String, searchText: String, sortByCreatedAt: Boolean = false): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, is_archived as isArchived, create_at as createAt, update_at as updateAt, folder_id as folderId, is_sub_agent_run as isSubAgentRun, preview FROM conversationentity WHERE assistant_id = :assistantId AND is_archived = 0 AND title LIKE '%' || :searchText || '%' ORDER BY is_pinned DESC, CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun searchConversationsOfAssistantPaging(assistantId: String, searchText: String, sortByCreatedAt: Boolean = false): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE is_archived = 1 ORDER BY CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun getArchivedConversations(sortByCreatedAt: Boolean = false): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId AND is_archived = 1 ORDER BY CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun getArchivedConversationsOfAssistant(assistantId: String, sortByCreatedAt: Boolean = false): Flow<List<ConversationEntity>>

    @Query("SELECT COUNT(*) FROM conversationentity WHERE is_archived = 1")
    fun countArchivedFlow(): Flow<Int>

    @Query("SELECT * FROM conversationentity WHERE id = :id")
    fun getConversationFlowById(id: String): Flow<ConversationEntity?>

    @Query("SELECT id FROM conversationentity")
    suspend fun getAllIds(): List<String>

    @Query("SELECT id FROM conversationentity WHERE is_sub_agent_run = 0 ORDER BY update_at DESC, id ASC LIMIT 1")
    suspend fun getMostRecentlyUpdatedConversationId(): String?

    @Query("SELECT * FROM conversationentity WHERE id = :id")
    suspend fun getConversationById(id: String): ConversationEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM conversationentity WHERE id = :id)")
    suspend fun existsById(id: String): Boolean

    @Insert
    suspend fun insert(conversation: ConversationEntity)

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Delete
    suspend fun delete(conversation: ConversationEntity)

    @Query("DELETE FROM conversationentity")
    suspend fun deleteAll()

    @Query("SELECT * FROM conversationentity WHERE is_pinned = 1 AND is_archived = 0 ORDER BY CASE WHEN :sortByCreatedAt THEN create_at ELSE update_at END DESC, id ASC")
    fun getPinnedConversations(sortByCreatedAt: Boolean = false): Flow<List<ConversationEntity>>

    /** Toggle is_pinned atomically in a single UPDATE — avoids read→write TOCTOU. */
    @Query("UPDATE conversationentity SET is_pinned = NOT is_pinned WHERE id = :id")
    suspend fun togglePinStatus(id: String): Int

    @Query("UPDATE conversationentity SET folder_id = :folderId WHERE id = :id")
    suspend fun updateFolderId(id: String, folderId: String): Int

    @Query("UPDATE conversationentity SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: String, title: String): Int

    @Query("UPDATE conversationentity SET is_pinned = :isPinned WHERE id = :id")
    suspend fun updatePinned(id: String, isPinned: Boolean): Int

    @Query("UPDATE conversationentity SET is_archived = :isArchived WHERE id = :id")
    suspend fun updateArchived(id: String, isArchived: Boolean): Int

    @Query("UPDATE conversationentity SET assistant_id = :assistantId, folder_id = '' WHERE id = :id")
    suspend fun updateAssistantId(id: String, assistantId: String): Int

    @Query("UPDATE conversationentity SET folder_id = '' WHERE folder_id = :folderId")
    suspend fun clearFolder(folderId: String): Int

    @Query("SELECT COUNT(*) FROM conversationentity")
    suspend fun countAll(): Int
    @Query("SELECT assistant_id AS assistantId, COUNT(*) AS count FROM conversationentity GROUP BY assistant_id")
    suspend fun countByAssistant(): List<AssistantConversationCount>

    @Query(
        "SELECT strftime('%Y-%m-%d', create_at/1000, 'unixepoch', 'localtime') AS day, " +
            "COUNT(*) AS count " +
            "FROM conversationentity " +
            "WHERE create_at >= :startMillis " +
            "GROUP BY day"
    )
    suspend fun getConversationCountPerDay(startMillis: Long): List<ConversationDayCount>
}

data class ConversationDayCount(val day: String, val count: Int)
data class AssistantConversationCount(val assistantId: String, val count: Int)
