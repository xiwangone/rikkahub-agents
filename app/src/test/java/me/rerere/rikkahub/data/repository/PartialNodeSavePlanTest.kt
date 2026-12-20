package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 部分加载快照的增量落盘计划：已有节点只更新内容、新节点追加在库内
 * 最大 node_index 之后，库里有而快照里没有的节点一律不动（不全删）。
 */
class PartialNodeSavePlanTest {

    private fun node(id: String, index: Int, messages: String = "[]") = MessageNodeEntity(
        id = id,
        conversationId = "conv-1",
        nodeIndex = index,
        messages = messages,
        selectIndex = 0,
    )

    @Test
    fun storedNodesUpdateByIdAndNewNodesAppendAfterMaxIndex() {
        // 快照位置因跳页错位：已有节点 a/b 的快照 index 是 0/1，库里实际在 5/70。
        val plan = planPartialNodeSave(
            nodeEntities = listOf(node("a", 0, "[a2]"), node("b", 1), node("new-1", 2), node("new-2", 3)),
            storedIndexes = mapOf("a" to 5, "b" to 70, "skipped-page-node" to 40),
        )
        assertEquals(listOf("a" to 5, "b" to 70), plan.updates.map { it.id to it.nodeIndex })
        assertEquals("[a2]", plan.updates.first().messages)
        // 新节点追加在库内最大 index 之后，不占用被跳过节点的位置。
        assertEquals(listOf("new-1" to 71, "new-2" to 72), plan.appends.map { it.id to it.nodeIndex })
    }

    @Test
    fun emptyStoreAppendsFromZero() {
        val plan = planPartialNodeSave(
            nodeEntities = listOf(node("n1", 9), node("n2", 10)),
            storedIndexes = emptyMap(),
        )
        assertTrue(plan.updates.isEmpty())
        assertEquals(listOf(0, 1), plan.appends.map { it.nodeIndex })
    }

    @Test
    fun duplicateIdsInSnapshotKeepLastContentAndFirstPosition() {
        val plan = planPartialNodeSave(
            nodeEntities = listOf(node("dup", 0, "[first]"), node("dup", 1, "[last]"), node("a", 2, "[a]")),
            storedIndexes = mapOf("a" to 3),
        )
        assertEquals(1, plan.appends.size)
        assertEquals(4, plan.appends.single().nodeIndex)
        assertEquals("[last]", plan.appends.single().messages)
        assertEquals(listOf("a"), plan.updates.map { it.id })
    }

    @Test
    fun snapshotMissingStoredNodesPlansNoDeletion() {
        // 降级态删除不落盘：计划里只有更新/追加，没有任何删除动作，
        // 库里被跳过或被删掉的节点保持原样。
        val plan = planPartialNodeSave(
            nodeEntities = listOf(node("kept", 0)),
            storedIndexes = mapOf("kept" to 0, "deleted-in-ui" to 1, "skipped" to 2),
        )
        assertEquals(listOf("kept"), plan.updates.map { it.id })
        assertTrue(plan.appends.isEmpty())
    }
}
