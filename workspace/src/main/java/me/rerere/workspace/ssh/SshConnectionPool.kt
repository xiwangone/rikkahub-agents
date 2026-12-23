package me.rerere.workspace.ssh

import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import me.rerere.common.log.AppLogger

/**
 * 按工作区复用 SSH 连接; 配置变化或连接断开时重新连接。
 *
 * 空闲超过 [idleTimeoutMillis] 且没有进行中操作 (包括打开着的 [SshShell]) 的连接会被关闭,
 * 下次使用时再重连, 避免连接和 keepalive 在 App 存活期间一直挂着。
 *
 * 清理任务持有连接池本身, 不再使用时必须调用 [close] 停止调度线程并关闭所有连接。
 */
@Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
// 先捕获再判类型（isInterruption / SshChannelOpenException）才能决定重试还是上抛，
// 拆成多个 catch 块会把同一段清理逻辑重复多遍。
class SshConnectionPool(
    private val idleTimeoutMillis: Long = DEFAULT_IDLE_TIMEOUT_MS,
    sweepIntervalMillis: Long = DEFAULT_SWEEP_INTERVAL_MS,
    /** Idle connections kept; actively used connections may exceed this briefly. */
    private val maxIdleConnections: Int = DEFAULT_MAX_IDLE_CONNECTIONS,
    /** 打开 channel 并等待请求回应的超时 */
    private val channelTimeoutMillis: Int = SshConnection.DEFAULT_CHANNEL_TIMEOUT_MS,
) : Closeable {
    private val connections = ConcurrentHashMap<String, PooledConnection>()

    /** 已摘出连接池、等最后一次使用释放后关闭的连接（见 [retire]）。 */
    private val pendingClose = ConcurrentHashMap.newKeySet<PooledConnection>()

    // 按工作区串行化建连; 可中断地等待, 前一个建连卡住时被取消的调用方能及时返回
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    // 按工作区串行化“校验后再修改”的文件操作; 与上面的连接登记锁分开,
    // 长时间写入/导入/复制期间不挡同工作区的读、命令、终端, 也不挡空闲回收
    private val mutationLocks = ConcurrentHashMap<String, ReentrantLock>()

    // 关闭与新连接登记共用这把锁: close() 在锁内标记关闭并取走已登记的连接,
    // 登记前在锁内检查 closed, 关闭期间才建好的连接会自行释放, 不会遗留在已关闭的池里
    private val sweepIntervalMs = sweepIntervalMillis
    private val lifecycleLock = Any()

    @Volatile
    private var closed = false
    private var sweeper: java.util.concurrent.ScheduledExecutorService? = null

    private fun ensureSweeperLocked() {
        if (closed || sweeper != null) return
        val exec = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "ssh-idle-sweeper").apply { isDaemon = true }
        }
        exec.scheduleWithFixedDelay(
            // 定时任务抛异常后不会再被调度, 这里吞掉异常保证后续还能清理
            { runCatching { closeIdle() } },
            sweepIntervalMs,
            sweepIntervalMs,
            TimeUnit.MILLISECONDS,
        )
        sweeper = exec
    }

    /** 用一条临时连接测试配置, 不进入连接池 */
    fun probe(config: SshConnectionConfig, includeHostProbe: Boolean = true): SshProbeResult =
        SshConnection.probe(config, includeHostProbe)

    /**
     * 将“校验远端路径后再修改”的文件 API 操作按工作区串行化。
     * 使用单独的按工作区变更锁，不复用连接登记锁：只让写操作之间互斥，
     * block 内的 pool.use 照常短暂获取登记锁，不会长时间占住它。
     */
    internal fun <T> withWorkspaceMutationLock(id: String, block: () -> T): T {
        while (true) {
            val lock = mutationLocks.computeIfAbsent(id) { ReentrantLock() }
            lock.lockInterruptibly()
            // The sweeper may have retired this lock object while we waited;
            // only proceed under the lock currently registered for the id.
            if (mutationLocks[id] !== lock) {
                lock.unlock()
                continue
            }
            try {
                return block()
            } finally {
                lock.unlock()
            }
        }
    }

    fun close(id: String) {
        withIdLock(id) {
            val pooled = connections.remove(id) ?: return@withIdLock
            retire(pooled)
        }
    }

    /** 停止空闲清理并关闭所有连接, 之后连接池不能再使用 */
    override fun close() {
        // 不等正在建立的连接, 它们登记时会看到 closed
        var activeSweeper: java.util.concurrent.ScheduledExecutorService? = null
        val remaining = synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            activeSweeper = sweeper
            sweeper = null
            connections.values.toList().also { connections.clear() }
        }
        activeSweeper?.shutdownNow()
        remaining.forEach { it.connection.close() }
        pendingClose.forEach { it.connection.close() }
        pendingClose.clear()
    }

    /**
     * 在 [id] 对应的连接上执行 [block]。连接已断开时重连并重试一次:
     * [retry] 为 true 表示操作可重复执行; 否则只在请求尚未发出 (打开 channel 失败) 时重试。
     */
    internal fun <T> use(
        id: String,
        config: SshConnectionConfig,
        retry: Boolean,
        block: (SshConnection) -> T,
    ): T {
        val pooled = acquire(id, config)
        return try {
            block(pooled.connection)
        } catch (e: Exception) {
            if (e.isInterruption()) throw e
            val channelFailed = e is SshChannelOpenException
            if (pooled.connection.isConnected && !channelFailed) throw e
            evict(id, pooled)
            if (!retry && !channelFailed) throw e
            // 连接已断/打不开 channel 时重连重试一次：记一条 w，否则「这次命令/操作
            // 其实是第二次建连才成功」在时间线里看不出来。
            AppLogger.w(TAG, "use: retrying after connection/channel failure (id=$id)", e)
            val retried = acquire(id, config)
            try {
                block(retried.connection)
            } finally {
                release(retried)
            }
        } finally {
            release(pooled)
        }
    }

    /**
     * 在 [id] 对应的连接上打开交互式 shell, shell 关闭前一直占用这条连接。
     * 只在 channel 没打开 (请求尚未发出) 时重连重试一次。
     */
    internal fun openShell(
        id: String,
        config: SshConnectionConfig,
        open: (SshConnection, onClose: () -> Unit) -> SshShell,
    ): SshShell {
        val pooled = acquire(id, config)
        // onClose 走池级 release(pooled)：退役中的连接在最后一次使用结束时立即关闭；
        // 直接传 pooled::release 只减引用计数，退役连接要等 sweeper 巡检才关。
        return try {
            open(pooled.connection) { release(pooled) }
        } catch (e: Exception) {
            pooled.release()
            if (e.isInterruption()) throw e
            val channelFailed = e is SshChannelOpenException
            if (pooled.connection.isConnected && !channelFailed) throw e
            evict(id, pooled)
            if (!channelFailed) throw e
            // shell channel 没打开时重连重试一次：记一条 w，否则「这次 shell 其实是
            // 第二次建连才打开」在时间线里看不出来。
            AppLogger.w(TAG, "openShell: retrying after channel failure (id=$id)", e)
            val retried = acquire(id, config)
            try {
                open(retried.connection) { release(retried) }
            } catch (retryError: Exception) {
                retried.release()
                throw retryError
            }
        }
    }

    /** 连接池里 [id] 是否有可用连接, 供测试观察空闲断开 */
    internal fun isConnected(id: String): Boolean = connections[id]?.connection?.isConnected == true

    // 在锁内登记使用, 清理线程同样持锁检查, 保证拿到手的连接不会被当成空闲关掉
    private fun acquire(id: String, config: SshConnectionConfig): PooledConnection {
        val lock = acquireIdLock(id)
        try {
            check(!closed) { "SSH connection pool is closed" }
            connections[id]?.let { existing ->
                if (existing.connection.config == config && existing.connection.isConnected) {
                    existing.retain()
                    return existing
                }
                // 配置变化：有进行中操作时不断开旧连接，等最后一次使用释放时再关，
                // 否则正在跑的操作会被中途断开
                connections.remove(id)
                retire(existing)
            }
            trimIdleConnections(keepId = id)
            // 被取消时放弃等待, 之后建好的连接直接关掉
            val connection = awaitInterruptibly(
                step = { SshConnection.open(config, channelTimeoutMillis) },
                onAbandoned = { it.close() },
            )
            val pooled = PooledConnection(connection).also { it.retain() }
            synchronized(lifecycleLock) {
                if (!closed) {
                    connections[id] = pooled
                    ensureSweeperLocked()
                    return pooled
                }
            }
            pooled.connection.close()
            throw IllegalStateException("SSH connection pool is closed")
        } finally {
            lock.unlock()
        }
    }

    private fun evict(id: String, pooled: PooledConnection) {
        withIdLock(id) {
            connections.remove(id, pooled)
        }
        // 与 retire() 同口径：有进行中操作时不断开，等最后一次使用释放时再关
        // （见 release），否则并发在同一连接上的操作会被连带掐断。
        retire(pooled)
    }

    /**
     * 退役一条连接：无人使用时立即关闭，有进行中操作时先摘出连接池、
     * 等最后一次使用释放时再关闭（见 [release]），不中途断开进行中的操作。
     */
    private fun retire(pooled: PooledConnection) {
        if (pooled.activeUsesCount() == 0) {
            pooled.connection.close()
        } else {
            pendingClose.add(pooled)
        }
    }

    /** 一次使用结束：无人使用且已退役的连接在这里关闭。 */
    private fun release(pooled: PooledConnection) {
        pooled.release()
        if (pooled.activeUsesCount() == 0 && pendingClose.remove(pooled)) {
            pooled.connection.close()
        }
    }

    private fun closeIdle() {
        val now = System.nanoTime()
        connections.forEach { (id, pooled) ->
            withIdLock(id) {
                if (connections[id] === pooled && pooled.isIdle(now, idleTimeoutMillis)) {
                    connections.remove(id)
                    pooled.connection.close()
                }
            }
        }
        trimIdleConnections(keepId = null)
        // Retire lock objects for ids with no connection and no waiter, so
        // per-workspace locks do not accumulate for deleted workspaces.
        // Holders re-check registration after acquiring (see acquireIdLock),
        // so retiring here cannot split mutual exclusion.
        locks.entries.removeIf { (id, lock) ->
            !connections.containsKey(id) && !lock.isLocked && !lock.hasQueuedThreads()
        }
        mutationLocks.entries.removeIf { (_, lock) ->
            !lock.isLocked && !lock.hasQueuedThreads()
        }
        pendingClose.removeIf { pooled ->
            if (pooled.activeUsesCount() == 0) {
                pooled.connection.close()
                true
            } else {
                false
            }
        }
        synchronized(lifecycleLock) {
            if (connections.isEmpty() && pendingClose.isEmpty()) {
                sweeper?.shutdown()
                sweeper = null
            }
        }
    }

    private fun lockOf(id: String): ReentrantLock = locks.computeIfAbsent(id) { ReentrantLock() }

    /** Lock the currently registered lock for [id], retrying if it was retired while waiting. */
    private fun acquireIdLock(id: String): ReentrantLock {
        while (true) {
            val lock = lockOf(id)
            lock.lockInterruptibly()
            if (locks[id] === lock) return lock
            lock.unlock()
        }
    }

    private inline fun <T> withIdLock(id: String, block: () -> T): T {
        val lock = acquireIdLock(id)
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    /** Close least-recently-used idle connections beyond the idle cap. */
    private fun trimIdleConnections(keepId: String?) {
        val idle = connections.entries
            .filter { it.key != keepId && it.value.activeUsesCount() == 0 }
            .sortedBy { it.value.lastUsedAtNanos() }
        var excess = idle.size - maxIdleConnections
        for ((id, pooled) in idle) {
            if (excess <= 0) break
            if (connections.remove(id, pooled)) {
                pooled.connection.close()
                excess--
            }
        }
    }

    private class PooledConnection(val connection: SshConnection) {
        private val activeUses = AtomicInteger()

        @Volatile
        private var lastUsedAt = System.nanoTime()

        fun retain() {
            activeUses.incrementAndGet()
        }

        fun release() {
            lastUsedAt = System.nanoTime()
            activeUses.decrementAndGet()
        }

        fun activeUsesCount(): Int = activeUses.get()

        fun lastUsedAtNanos(): Long = lastUsedAt

        fun isIdle(now: Long, timeoutMillis: Long): Boolean =
            activeUses.get() == 0 && now - lastUsedAt >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    }

    private companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 5 * 60_000L
        const val DEFAULT_MAX_IDLE_CONNECTIONS = 16
        const val DEFAULT_SWEEP_INTERVAL_MS = 30_000L
        const val TAG = "SshConnectionPool"
    }
}
