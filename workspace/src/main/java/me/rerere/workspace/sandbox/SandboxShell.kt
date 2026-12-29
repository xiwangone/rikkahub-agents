package me.rerere.workspace.sandbox

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import me.rerere.workspace.ssh.TerminalShell

/** envd 里找不到目标进程（已退出或会话已回收）时抛出，与一般断网区分。 */
class EnvdNotFoundException(message: String) : Exception(message)

/**
 * 一个 PTY 进程的连接。方法都走网络，不能在主线程调用；
 * [readOutput] 阻塞读到进程退出返回退出码，连接断开时抛异常，
 * 此时进程可能还在沙箱里运行，可用 pid 重新接回。
 */
interface SandboxPty {
    val pid: Int

    fun readOutput(onOutput: (ByteArray) -> Unit): Int

    /** 每次调用是单独的请求，上一次返回后才能发下一次，否则顺序会乱。 */
    fun write(bytes: ByteArray)

    fun resize(columns: Int, rows: Int)

    /** 终止 shell，前台任务随 PTY 挂断退出。 */
    fun kill()

    /** 只断开连接，不终止 shell。 */
    fun disconnect()
}

/**
 * 云沙箱里带 PTY 的交互式 shell，供终端使用。
 *
 * 有输入或输出时经 [onActivity] 给沙箱续期（节流后调用），闲置后
 * 照常暂停，不会因为开着终端一直计费。暂停或断网会断开连接，
 * 但 shell 还在沙箱里，所以不结束终端：提示后等用户按键，再经
 * [reconnect] 唤醒沙箱接回同一个 shell；那次按键只用来重连，
 * 不发给 shell。沙箱已被重置/回收时 [reconnect] 抛
 * [SandboxLostException]，终端随之结束，不会连到新沙箱。
 */
class SandboxShell internal constructor(
    initialPty: SandboxPty,
    private val reconnect: (pid: Int) -> SandboxPty,
    private val onActivity: () -> Unit,
    columns: Int,
    rows: Int,
    private val clock: () -> Long = System::currentTimeMillis,
) : TerminalShell {
    private val pid: Int = initialPty.pid
    private val output = ChunkQueueInputStream()
    private val input = LinkedBlockingQueue<ByteArray>()
    private val exit = CompletableFuture<Int?>()

    /** 断开期间为 null。 */
    private var pty: SandboxPty? = null
    private var columns: Int = columns
    private var rows: Int = rows

    @Volatile
    override var lostReason: String? = null
        private set

    override val connectionLost: Boolean
        get() = lostReason != null

    override val inputStream: InputStream = output

    override val outputStream: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > 0) input.put(b.copyOfRange(off, off + len))
        }
    }

    init {
        attach(initialPty)
        daemon("sandbox-shell-input") { sendInput() }
    }

    override fun resize(columns: Int, rows: Int) {
        val current = synchronized(this) {
            this.columns = columns
            this.rows = rows
            pty
        }
        current?.resize(columns, rows)
    }

    override fun waitFor(): Int? = exit.get()

    /** 终止 shell。已经断开时不为此唤醒沙箱，shell 留到沙箱重置时一并回收。 */
    override fun close() {
        val current = synchronized(this) {
            finish(null)
            pty.also { pty = null }
        }
        output.close()
        runCatching { current?.kill() }
    }

    private fun finish(exitCode: Int?, reason: String? = null) {
        if (exit.isDone) return
        lostReason = reason
        exit.complete(exitCode)
        // 唤醒等待输入的线程，让它结束。
        input.put(ByteArray(0))
    }

    private fun attach(opened: SandboxPty) {
        val closed = synchronized(this) {
            if (!exit.isDone) pty = opened
            exit.isDone
        }
        if (closed) {
            runCatching { opened.kill() }
            return
        }
        daemon("sandbox-shell-output") {
            try {
                val exitCode = opened.readOutput { bytes ->
                    noteActivity()
                    output.offer(bytes)
                }
                synchronized(this) {
                    if (pty === opened) pty = null
                    // 被信号结束时退出码为负数，按无退出码处理。
                    finish(exitCode.takeIf { it >= 0 })
                }
                output.close()
            } catch (_: Exception) {
                val lost = synchronized(this) {
                    if (pty === opened) pty = null
                    !exit.isDone
                }
                if (lost) notice("Disconnected from the sandbox. Press any key to reconnect")
            }
        }
    }

    private fun sendInput() {
        while (true) {
            val first = input.take()
            if (exit.isDone) return
            val current = synchronized(this) { pty }
            if (current == null) {
                // 这次按键只用来重连，不发给 shell；期间排队的输入一并丢弃，
                // 避免重连后把断开期间敲的内容整段灌进 shell。
                input.clear()
                reconnectNow()
                continue
            }
            val chunk = ByteArrayOutputStream().apply { write(first) }
            while (chunk.size() < INPUT_CHUNK_BYTES) {
                chunk.write(input.poll() ?: break)
            }
            try {
                current.write(chunk.toByteArray())
                noteActivity()
            } catch (_: EnvdNotFoundException) {
                // shell 刚退出，由读取输出的线程处理收尾。
            } catch (_: Exception) {
                // 不重发，可能已经送达；断开连接让输出线程走重连提示。
                runCatching { current.disconnect() }
            }
        }
    }

    private fun reconnectNow() {
        notice("Reconnecting...")
        try {
            val opened = reconnect(pid)
            attach(opened)
            val (cols, rowsNow) = synchronized(this) { columns to rows }
            // 尺寸变化才会让全屏程序重绘。
            runCatching { opened.resize(cols, (rowsNow - 1).coerceAtLeast(1)) }
            runCatching { opened.resize(cols, rowsNow) }
            noteActivity(force = true)
        } catch (_: SandboxLostException) {
            end("The sandbox no longer exists")
        } catch (_: EnvdNotFoundException) {
            end("The shell is no longer running")
        } catch (e: IOException) {
            input.clear()
            notice("${e.message ?: e}. Press any key to retry")
        } catch (e: IllegalStateException) {
            input.clear()
            notice("${e.message ?: e}. Press any key to retry")
        }
    }

    private fun end(reason: String) {
        synchronized(this) { finish(null, reason) }
        output.close()
    }

    private fun notice(text: String) {
        // 终端已经关闭时写不进去，忽略即可。
        runCatching { output.offer("\r\n[$text]\r\n".toByteArray()) }
    }

    @Volatile
    private var lastActivityAtMs: Long = 0

    /** 活动续期节流：输出刷屏时不逐块回调，间隔内只报一次。 */
    private fun noteActivity(force: Boolean = false) {
        val now = clock()
        if (!force && now - lastActivityAtMs < ACTIVITY_THROTTLE_MS) return
        lastActivityAtMs = now
        runCatching { onActivity() }
    }

    private companion object {
        const val INPUT_CHUNK_BYTES = 32 * 1024
        const val ACTIVITY_THROTTLE_MS = 5_000L

        fun daemon(name: String, block: () -> Unit) {
            Thread({ block() }, name).apply { isDaemon = true }.start()
        }
    }
}

/**
 * 块队列输入流：生产者 [offer] 整块放入，读者按需取字节；
 * [close] 后读完已排队内容返回 -1。队列无界但生产者是网络读线程，
 * 终端不读时输出会在内存里累积——与 SSH 通道流的背压不同，
 * 这里靠终端会话持续读取；关闭时排队内容直接丢弃。
 */
internal class ChunkQueueInputStream : InputStream() {
    private val chunks = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var closed = false
    private var current: ByteArray = ByteArray(0)
    private var offset: Int = 0

    fun offer(bytes: ByteArray) {
        if (!closed && bytes.isNotEmpty()) chunks.put(bytes)
    }

    override fun read(): Int {
        val single = ByteArray(1)
        val count = read(single, 0, 1)
        return if (count < 0) -1 else single[0].toInt() and 0xFF
    }

    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (offset >= current.size) {
            if (closed && chunks.isEmpty()) return -1
            val next = chunks.poll(POLL_MS, TimeUnit.MILLISECONDS) ?: continue
            if (next.isEmpty()) return -1
            current = next
            offset = 0
        }
        val count = minOf(len, current.size - offset)
        current.copyInto(buffer, off, offset, offset + count)
        offset += count
        return count
    }

    override fun close() {
        closed = true
        chunks.put(ByteArray(0))
    }

    private companion object {
        const val POLL_MS = 200L
    }
}
