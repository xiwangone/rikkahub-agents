package me.rerere.rikkahub.ui.components.ai

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import me.rerere.ai.core.ReasoningLevel
import kotlin.math.roundToInt

/**
 * 思考档位滑块的提交时机（Robolectric + Compose 测试）。
 *
 * 覆盖三点：
 * - 拖动中不提交：一次拖动跨过多档，父级只收到一次提交（松手后的最终档），
 *   而不是每跨一档就提交一次（旧行为：每档都触发助手配置 + DataStore 落库 +
 *   聊天页重组，拖动卡顿；且拖动提交的 effect 闭包是旧档位，回程会被吞掉）。
 * - 轻拖不跳回：刚过阈值就松手，提交新档一次、滑块落在新档不跳回原档。
 * - 连续改档 A→B→A：第二次改档的提交不被旧值吞掉。
 * - 快 flick：一次快拖只提交一次，且提交的是落稳后的档位（不是松手瞬间
 *   的中间值、也不是拖动中越过的中间档）。
 * - 点按提交一次：点按某档，父级只收到一次提交，档位正确、无回跳。
 *
 * 拖动期间标签静态化的判定（shouldAnimateLabel）是纯函数，见 PickerHeaderLabelTest；
 * 标签 AnimatedContent/静态分支的接线属 Compose 渲染，不在纯逻辑测试范围内。
 * 纯判定（levelToSubmit / shouldSkipSyncAwaitingParent）见 ReasoningPickerSyncTest。
 *
 * @Config(application = Application::class) 是承重的：RikkaHubApp.onCreate 里
 * startKoin，Robolectric 每个 @Test 都新建 Application，拆成多个方法时后几个
 * 在 onCreate 即抛 KoinApplicationAlreadyStartedException；且全量单测里别的
 * Robolectric 类可能已在共享沙箱里启动过 Koin，用真实 Application 会在
 * Application 创建阶段即抛错。plain Application 完全避开 Koin；
 * ReasoningPicker 不碰 Koin（无 koinInject），组合只读 stringResource，
 * 正常 manifest 提供的资源即可（同款做法见 ErrorCardPersistenceTest）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class ReasoningPickerSubmitTest {

    @get:Rule
    val composeRule = createComposeRule()

    // Slider 节点：按 ProgressBarRangeInfo 语义属性找（不依赖具体档位值）。
    // 注意 ui-test 1.12 没有 hasSetProgressAction，用属性存在性匹配。
    private fun isSlider() =
        SemanticsMatcher("has ProgressBarRangeInfo") { node ->
            node.config.contains(SemanticsProperties.ProgressBarRangeInfo)
        }

    private fun setPicker(
        initial: ReasoningLevel,
        submissions: MutableList<ReasoningLevel>,
    ) {
        var level by mutableStateOf(initial)
        composeRule.setContent {
            MaterialTheme {
                ReasoningPicker(
                    reasoningLevel = level,
                    onUpdateReasoningLevel = { newLevel ->
                        submissions += newLevel
                        level = newLevel
                    },
                )
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `drag across levels submits once with final level`() {
        val submissions = mutableListOf<ReasoningLevel>()
        setPicker(ReasoningLevel.AUTO, submissions)

        val slider = composeRule.onNode(isSlider())
        slider.fetchSemanticsNode().let { node ->
            val size = node.boundsInRoot.size
            // 从 AUTO（1/6 处）拖到 XHIGH（5/6 处），跨过 LOW、MEDIUM、HIGH 三档。
            slider.performTouchInput {
                swipe(
                    start = Offset(size.width * 1f / 6f, size.height / 2f),
                    end = Offset(size.width * 5f / 6f, size.height / 2f),
                    durationMillis = 400,
                )
            }
        }
        // 落位动画 + 外部回写去抖（300ms）都跑完。
        composeRule.mainClock.advanceTimeBy(1000)
        composeRule.waitForIdle()

        // 旧行为会提交 LOW、MEDIUM、HIGH、XHIGH（每档一次）再加松手一次；
        // 新行为只在松手提交一次最终档。
        assertEquals(listOf(ReasoningLevel.XHIGH), submissions)
    }

    @Test
    fun `drag back to original level submits it once`() {
        val submissions = mutableListOf<ReasoningLevel>()
        setPicker(ReasoningLevel.HIGH, submissions)

        val slider = composeRule.onNode(isSlider())
        slider.fetchSemanticsNode().let { node ->
            val size = node.boundsInRoot.size
            // 从 HIGH（4/6 处）拖回 LOW（2/6 处）：回程提交不能被吞掉。
            slider.performTouchInput {
                swipe(
                    start = Offset(size.width * 4f / 6f, size.height / 2f),
                    end = Offset(size.width * 2f / 6f, size.height / 2f),
                    durationMillis = 400,
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(1000)
        composeRule.waitForIdle()

        assertEquals(listOf(ReasoningLevel.LOW), submissions)
    }

    @Test
    fun `tap on a level submits once with that level`() {
        val submissions = mutableListOf<ReasoningLevel>()
        setPicker(ReasoningLevel.AUTO, submissions)

        // 点按最右端（MAX 档）。点按落档、不回跳、标签无重影属交互层行为。
        // Robolectric 里点按走不通：M3 的 onPress（点按跳档）在测试
        // 里不改 state（按下的位置不跳档），而拖动是相对量——从 AUTO
        // 起拖 0.02 宽度只走 0.12 档、落回 AUTO、无提交（down/up 与
        // 极小位移拖动两轮都没有产生提交）。这里用滑块的 SetProgress 语义
        // 动作（点按的等价物：绝对定位到某档），走同一条
        // onValueChangeFinished 提交路径，断言只提交一次最终档。
        composeRule.onNode(isSlider()).performSemanticsAction(
            SemanticsActions.SetProgress,
        ) { setProgress -> setProgress(6f) }
        composeRule.mainClock.advanceTimeBy(1000)
        composeRule.waitForIdle()

        assertEquals(listOf(ReasoningLevel.MAX), submissions)
    }

    @Test
    fun `light drag just past threshold submits new level once and stays there`() {
        val submissions = mutableListOf<ReasoningLevel>()
        setPicker(ReasoningLevel.AUTO, submissions)

        val slider = composeRule.onNode(isSlider())
        slider.fetchSemanticsNode().let { node ->
            val size = node.boundsInRoot.size
            // 从 AUTO（1/6 处）轻拖到 0.55 宽度处：刚过 LOW→MEDIUM 的中点，
            // 落稳值是 MEDIUM（3）。慢拖（400ms），无 fling 速度。
            // 位置取 MEDIUM 档带中部：指针分数到档位的映射带一点负偏移，
            // 2.75/6 处仍落在 LOW，0.55 才稳进 MEDIUM。
            slider.performTouchInput {
                swipe(
                    start = Offset(size.width * 1f / 6f, size.height / 2f),
                    end = Offset(size.width * 0.55f, size.height / 2f),
                    durationMillis = 400,
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(1000)
        composeRule.waitForIdle()

        // 只提交一次新档；且 300ms 外部回写后滑块仍在新档，没有跳回原档。
        assertEquals(listOf(ReasoningLevel.MEDIUM), submissions)
        assertEquals(ReasoningLevel.MEDIUM, settledLevel())
    }

    @Test
    fun `two consecutive drags A to B to A submit both levels`() {
        val submissions = mutableListOf<ReasoningLevel>()
        setPicker(ReasoningLevel.AUTO, submissions)

        // 第一程：AUTO → HIGH。
        composeRule.onNode(isSlider()).fetchSemanticsNode().let { node ->
            val size = node.boundsInRoot.size
            composeRule.onNode(isSlider()).performTouchInput {
                swipe(
                    start = Offset(size.width * 1f / 6f, size.height / 2f),
                    end = Offset(size.width * 4f / 6f, size.height / 2f),
                    durationMillis = 400,
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(1000)
        composeRule.waitForIdle()
        assertEquals(listOf(ReasoningLevel.HIGH), submissions)

        // 第二程：HIGH → AUTO。旧行为里第一次提交后外部回写/闭包旧值会把
        // 第二程吞掉（回程误判成回声），新行为两次都提交。
        composeRule.onNode(isSlider()).fetchSemanticsNode().let { node ->
            val size = node.boundsInRoot.size
            composeRule.onNode(isSlider()).performTouchInput {
                swipe(
                    start = Offset(size.width * 4f / 6f, size.height / 2f),
                    end = Offset(size.width * 1f / 6f, size.height / 2f),
                    durationMillis = 400,
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(1000)
        composeRule.waitForIdle()

        assertEquals(listOf(ReasoningLevel.HIGH, ReasoningLevel.AUTO), submissions)
        assertEquals(ReasoningLevel.AUTO, settledLevel())
    }

    @Test
    fun `fast flick submits once with settled level`() {
        val submissions = mutableListOf<ReasoningLevel>()
        setPicker(ReasoningLevel.AUTO, submissions)

        val slider = composeRule.onNode(isSlider())
        slider.fetchSemanticsNode().let { node ->
            val size = node.boundsInRoot.size
            // 从 AUTO（1/6 处）快速 flick 到 4.5/6 处（HIGH 与 XHIGH 中点），
            // 松手时滑块仍在 fling 落位中：提交的必须是落稳后的档位，
            // 不是松手瞬间的中间值，也不是拖动中越过的 LOW/MEDIUM/HIGH。
            slider.performTouchInput {
                swipe(
                    start = Offset(size.width * 1f / 6f, size.height / 2f),
                    end = Offset(size.width * 4.5f / 6f, size.height / 2f),
                    durationMillis = 80,
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(1500)
        composeRule.waitForIdle()

        // 落稳档由 fling 物理决定（速度足够会越过中点到 XHIGH，否则回落 HIGH），
        // 这里不断言具体是哪一档，只断言：恰好一次提交，且提交的就是落稳档。
        val settled = settledLevel()
        assertEquals(listOf(settled), submissions)
    }

    // 滑块落稳后的当前档位（语义树里的 ProgressBarRangeInfo.current 取整）。
    private fun settledLevel(): ReasoningLevel {
        val node = composeRule.onNode(isSlider()).fetchSemanticsNode()
        val current = node.config[SemanticsProperties.ProgressBarRangeInfo].current
        return ReasoningLevel.entries[current.roundToInt().coerceIn(0, ReasoningLevel.entries.size - 1)]
    }
}
