package me.rerere.rikkahub.ui.components.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 档位文字过渡动画的判定（[shouldAnimateLabel]，纯函数）。
 *
 * 覆盖 issue #32 残留的重影项：拖动期间档位文字不播过渡动画（直接画静态文字，
 * 随滑块值即时切换），松手后才恢复 AnimatedContent 过渡。拖动中播过渡会让
 * 新旧两档文字同帧共存、旧文字溢出压到说明行，看起来就是重影。
 *
 * 纯函数只能 pin 住“拖动→静态、松手→动画”这个判定；PickerValueLabel 内部
 * AnimatedContent/静态文本的分支是 Compose 渲染，接线正确性走模拟器复验
 * （快拖多档无重影），不在这里硬测。
 */
class PickerHeaderLabelTest {

    @Test
    fun `dragging shows static label text`() {
        assertFalse(shouldAnimateLabel(isDragging = true))
    }

    @Test
    fun `idle animates label text`() {
        assertTrue(shouldAnimateLabel(isDragging = false))
    }
}
