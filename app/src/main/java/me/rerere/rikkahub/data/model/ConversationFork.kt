package me.rerere.rikkahub.data.model

import kotlin.uuid.Uuid

private fun Conversation.indexOfMessageNode(messageId: Uuid): Int =
    messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }

/** 节点当前选中的消息；存量空节点或越界下标时回落到最后一条，没有消息时为 null。 */
private fun MessageNode.selectedMessage() =
    messages.getOrNull(selectIndex) ?: messages.lastOrNull()

/** 到第 [nodeIndex] 个节点（含）为止最近的压缩检查点的下标，没有时返回 -1。 */
private fun Conversation.lastCheckpointIndexUpTo(nodeIndex: Int): Int {
    if (nodeIndex < 0) return -1
    return messageNodes.take(nodeIndex + 1)
        .indexOfLast { it.selectedMessage()?.isContextCheckpoint == true }
}

/** 在 [messageId] 处创建分支时，最近的压缩检查点之前还有没有可以不带的消息。 */
internal fun Conversation.canForkFromCheckpoint(messageId: Uuid): Boolean =
    lastCheckpointIndexUpTo(indexOfMessageNode(messageId)) > 0

/**
 * 在 [messageId] 处创建分支时要复制的节点下标范围（含两端），没有这条消息时返回 null。
 *
 * [fromLastCheckpoint] 为 true 时改从这条消息之前最近的压缩检查点（含）开始，
 * 没有检查点时仍从开头开始。检查点之前的消息本来就不发给模型，
 * 不带它们不影响新会话的上下文。
 */
internal fun Conversation.forkNodeRange(messageId: Uuid, fromLastCheckpoint: Boolean): IntRange? {
    val nodeIndex = indexOfMessageNode(messageId)
    if (nodeIndex == -1) return null
    val startIndex = if (fromLastCheckpoint) {
        lastCheckpointIndexUpTo(nodeIndex).coerceAtLeast(0)
    } else {
        0
    }
    return startIndex..nodeIndex
}
