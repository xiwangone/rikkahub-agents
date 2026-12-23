package me.rerere.workspace.ssh

import com.jcraft.jsch.Channel as JschChannel
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Proxy
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory as JschSocketFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** In-flight bytes buffered between the jump channel and the target session. */
internal const val TUNNEL_MAX_QUEUED_BYTES: Int = 1024 * 1024

/**
 * 跳板隧道代理（SSH 主机与 SSH 工作区共用的唯一实现）。
 *
 * 经一个已连的跳板会话把目标 host:port 的字节流串起来；隧道没有 socket，JSch 设不了读超时，
 * 所以接收管道自带 [readTimeoutMillis] 读超时：握手时目标不回应会失败而不是挂死，连上后失联能触发 keepalive。
 * 生命周期：close() 会一并断开跳板会话。
 */
class JumpHostProxy(private val jumpSession: Session, readTimeoutMillis: Long) : Proxy {
    private val input = TunnelInputStream(readTimeoutMillis)

    @Volatile
    private var channel: JschChannel? = null

    @Volatile
    private var output: OutputStream? = null

    override fun connect(socketFactory: JschSocketFactory?, host: String, port: Int, timeout: Int) {
        val channel = try {
            jumpSession.getStreamForwarder(host, port).also {
                this.channel = it
                it.setOutputStream(input.sink)
                it.connect(timeout)
            }
        } catch (e: JSchException) {
            runCatching { this.channel?.disconnect() }
            this.channel = null
            throw JSchException("jump host could not open a tunnel to $host:$port (${e.message})", e)
        }
        output = channel.outputStream
    }

    override fun getInputStream(): InputStream = input

    override fun getOutputStream(): OutputStream = output ?: throw IOException("Tunnel is not connected")

    override fun getSocket(): Socket? = null

    override fun close() {
        channel?.disconnect()
        jumpSession.disconnect()
        input.close()
    }
}

/**
 * Bounded byte pipe with backpressure: the producer (jump channel reader
 * thread) blocks once [maxQueuedBytes] are in flight, so a fast remote
 * cannot grow the Android heap ahead of the target session's consumption.
 * Close wakes both sides.
 */
internal class TunnelInputStream(
    private val readTimeoutMillis: Long,
    private val maxQueuedBytes: Int = TUNNEL_MAX_QUEUED_BYTES,
) : InputStream() {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val notFull = lock.newCondition()
    private val chunks = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var current: ByteArray = EMPTY
    private var position = 0

    @Volatile
    private var closed = false

    val sink: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var offset = off
            var remaining = len
            while (remaining > 0) {
                val slice = minOf(remaining, CHUNK_BYTES, maxQueuedBytes)
                enqueue(b.copyOfRange(offset, offset + slice))
                offset += slice
                remaining -= slice
            }
        }

        override fun close() = this@TunnelInputStream.close()
    }

    private fun enqueue(chunk: ByteArray) {
        lock.withLock {
            while (!closed && queuedBytes + chunk.size > maxQueuedBytes) {
                notFull.await()
            }
            if (closed) throw IOException("Tunnel closed")
            chunks.addLast(chunk)
            queuedBytes += chunk.size
            notEmpty.signal()
        }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (position == current.size) {
            current = nextChunk() ?: return -1
            position = 0
        }
        val count = minOf(len, current.size - position)
        System.arraycopy(current, position, b, off, count)
        position += count
        if (position == current.size) {
            lock.withLock {
                queuedBytes -= current.size
                notFull.signalAll()
            }
        }
        return count
    }

    override fun available(): Int = lock.withLock {
        (current.size - position) + chunks.sumOf { it.size }
    }

    override fun close() {
        lock.withLock {
            closed = true
            notEmpty.signalAll()
            notFull.signalAll()
        }
    }

    private fun nextChunk(): ByteArray? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readTimeoutMillis)
        var interrupted = false
        try {
            return lock.withLock {
                var result: ByteArray? = null
                var done = false
                while (!done) {
                    val chunk = chunks.pollFirst()
                    when {
                        chunk != null -> {
                            result = chunk
                            done = true
                        }
                        closed -> done = true
                        else -> {
                            val remaining = deadline - System.nanoTime()
                            if (remaining <= 0) throw SocketTimeoutException("Read timed out")
                            try {
                                notEmpty.awaitNanos(remaining)
                            } catch (e: InterruptedException) {
                                interrupted = true
                            }
                        }
                    }
                }
                result
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private companion object {
        val EMPTY = ByteArray(0)
        const val CHUNK_BYTES = 32 * 1024
    }
}
