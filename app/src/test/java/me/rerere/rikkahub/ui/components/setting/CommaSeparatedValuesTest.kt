package me.rerere.rikkahub.ui.components.setting

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 逗号分隔列表解析：切分、去每项首尾空白、去掉空项。
 *
 * 根因：工具白名单与 ASR 热词字段的值由解析后的列表反推出来，逐键解析时刚打出
 * 的逗号就被吃掉，多个词根本输不进去。修法是输入框用本地草稿显示原文、失焦
 * 提交时再调它解析；这里只测解析本身，草稿行为由 DeferredTextFieldTest 覆盖。
 */
class CommaSeparatedValuesTest {

    @Test
    fun `splits on comma and trims each item`() {
        assertEquals(listOf("a", "b"), parseCommaSeparatedValues("a, b"))
        assertEquals(listOf("a", "b"), parseCommaSeparatedValues("  a  ,  b  "))
        assertEquals(listOf("a", "b"), parseCommaSeparatedValues("a,b"))
    }

    @Test
    fun `splits on newline by default and drops empty items`() {
        assertEquals(listOf("a", "b", "c"), parseCommaSeparatedValues("a, b\nc"))
        assertEquals(listOf("a", "b"), parseCommaSeparatedValues("a,,b"))
        assertEquals(listOf("a"), parseCommaSeparatedValues("a, "))
        assertEquals(emptyList<String>(), parseCommaSeparatedValues(""))
        assertEquals(emptyList<String>(), parseCommaSeparatedValues(" , \n "))
    }

    @Test
    fun `custom delimiters keep the old split behavior`() {
        // ASR 热词只按逗号切：换行不是分隔符，语义与改动前一致。
        assertEquals(listOf("a\nb"), parseCommaSeparatedValues("a\nb", charArrayOf(',')))
        assertEquals(listOf("a", "b"), parseCommaSeparatedValues("a,b", charArrayOf(',')))
    }
}
