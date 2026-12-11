package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 取消收尾投递的回归测试。
 *
 * 背景：generateText 曾用 flow{} 构建，producer 在内部取消后于 NonCancellable 子协程里
 * 调用 emitter.emit(最终消息)，被 SafeCollector 判 "Emission from another coroutine"
 * 抛无 cause 链 ISE，收尾事件丢失（消息停在未闭合形状）。日志中的真实路径是 agent 流
 * 内部取消（网络 reset 等）而 collect 端仍活跃，故这里模拟 producer 内部抛取消。
 * 修复改为 channelFlow{} + ProducerScope.send（经 FlowCollector 适配），send 不受
 * SafeCollector 的协程校验，最终消息能到达 collector。
 */
class CancellationFinalizeDeliveryTest {

    @Test
    fun `flow 内部取消后 NonCancellable emit 失败（bug 机理）`() = runTest {
        val outcome = CompletableDeferred<String>()
        val f = flow<Int> {
            try {
                emit(1)
                throw CancellationException("agent internal cancel")
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    try {
                        emit(2)
                        outcome.complete("delivered")
                    } catch (e: CancellationException) {
                        // 取消必须继续传播，不由宽 catch 当成普通失败吞掉；先记
                        // 录探针结果再重抛，否则 outcome 永远不完成、await 会挂住。
                        outcome.complete("failed:CancellationException")
                        throw e
                    } catch (t: Throwable) {
                        outcome.complete("failed:${t::class.simpleName}")
                    }
                }
                throw e
            }
        }
        val seen = mutableListOf<Int>()
        val job = launch {
            try {
                f.collect { seen += it }
            } catch (_: CancellationException) {
                // producer 重新抛出的取消，collect 端预期
            }
        }
        job.join()
        // flow{} + NonCancellable emit：SafeCollector 判跨协程抛 ISE，收尾值丢失。
        // 若某天 coroutines 改了语义让它成功，此断言提醒重新评估是否仍需 channelFlow。
        assertEquals("failed:IllegalStateException", outcome.await())
        assertEquals(listOf(1), seen)
    }

    @Test
    fun `channelFlow 内部取消后 send 仍投递最终值（修复契约）`() = runTest {
        val outcome = CompletableDeferred<String>()
        val f = channelFlow<Int> {
            // 与 generateText 一致的 FlowCollector→send 适配
            val emitter = object : FlowCollector<Int> {
                override suspend fun emit(value: Int) = send(value)
            }
            try {
                emitter.emit(1)
                throw CancellationException("agent internal cancel")
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    try {
                        emitter.emit(2)
                        outcome.complete("delivered")
                    } catch (e: CancellationException) {
                        // 取消必须继续传播，不由宽 catch 当成普通失败吞掉；先记
                        // 录探针结果再重抛，否则 outcome 永远不完成、await 会挂住。
                        outcome.complete("failed:CancellationException")
                        throw e
                    } catch (t: Throwable) {
                        outcome.complete("failed:${t::class.simpleName}")
                    }
                }
                throw e
            }
        }
        val seen = mutableListOf<Int>()
        val job = launch {
            try {
                f.collect { seen += it }
            } catch (_: CancellationException) {
                // producer 重新抛出的取消，collect 端预期
            }
        }
        job.join()
        assertEquals("delivered", outcome.await())
        assertEquals(listOf(1, 2), seen)
        assertTrue("收尾值必须到达 collector", seen.contains(2))
    }
}
