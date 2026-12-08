package me.rerere.rikkahub.data.sync

/**
 * 加密备份包结构损坏：在 GCM 校验之前就能判定与口令无关的问题
 * （魔数/版本/包头/分块长度/截断/尾部多余数据、KDF 迭代次数超限）。
 *
 * 与口令错误区分开：GCM tag 校验失败时，口令错与密文损坏在密码学上不可区分，
 * 仍用普通 [IllegalArgumentException]（"wrong password or corrupted data"）；
 * 本异常只用于结构上已能断定"文件坏了、换口令也没用"的情况，调用方应直接报
 * "文件损坏"，而不是弹口令重输框让用户反复试口令。
 */
class BackupCorruptException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)
