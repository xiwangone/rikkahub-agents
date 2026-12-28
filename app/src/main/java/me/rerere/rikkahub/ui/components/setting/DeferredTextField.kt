package me.rerere.rikkahub.ui.components.setting

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import me.rerere.rikkahub.ui.theme.UiSpacing

/**
 * 延迟写回的输入框：与 [SettingTextField] 同形签名，但只在失焦或离开页面时把值写回。
 *
 * 适用场景：输入框的值直接取自设置（DataStore 回流），逐键写库会让回流的旧值把刚
 * 输入的字符顶回来（快速连删时尤其明显）。本组件用本地草稿即时响应输入，外部值
 * 只在未聚焦且草稿与上次同步值一致时才同步进来；失焦时提交一次，离开页面时兜底
 * 提交未写回的改动。
 *
 * [onCommit] 返回是否接受提交：接受则草稿保留为提交后的值；拒绝（如非法输入）
 * 则草稿立即回退到外部值。[transform] 在提交前对草稿做规整（如去首尾空白）。
 * [inputFilter] 在输入时即时过滤草稿（如只留数字），不影响提交。
 */
@Composable
fun DeferredTextField(
    value: String,
    onCommit: (String) -> Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    shape: Shape = RoundedCornerShape(UiSpacing.cornerField),
    colors: TextFieldColors = OutlinedTextFieldDefaults.colors(),
    transform: (String) -> String = { it },
    inputFilter: (String) -> String = { it },
    textStyle: TextStyle = LocalTextStyle.current,
) {
    var draft by remember { mutableStateOf(value) }
    var lastSynced by remember { mutableStateOf(value) }
    var focused by remember { mutableStateOf(false) }
    val latestCommit by rememberUpdatedState(onCommit)
    val latestTransform by rememberUpdatedState(transform)
    val latestInputFilter by rememberUpdatedState(inputFilter)
    val latestValue by rememberUpdatedState(value)

    // 未聚焦时跟随外部值变化（切换配置、他处改设置）。草稿与上次同步值一致才跟随，
    // 避免把正在输入或刚提交待回流的草稿顶掉。
    if (!focused && draft == lastSynced && value != lastSynced) {
        draft = value
        lastSynced = value
    }

    fun commit() {
        val final = latestTransform(draft)
        if (final == latestValue) return
        if (latestCommit(final)) {
            draft = final
            lastSynced = final
        } else {
            draft = latestValue
            lastSynced = latestValue
        }
    }

    DisposableEffect(Unit) {
        onDispose { commit() }
    }

    OutlinedTextField(
        value = draft,
        onValueChange = { draft = latestInputFilter(it) },
        modifier = modifier
            .bringIntoViewOnFocus()
            .onFocusChanged { state ->
                if (focused && !state.isFocused) commit()
                focused = state.isFocused
            },
        enabled = enabled,
        readOnly = readOnly,
        label = label,
        placeholder = placeholder,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        supportingText = supportingText,
        isError = isError,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        maxLines = maxLines,
        minLines = minLines,
        shape = shape,
        colors = colors,
        textStyle = textStyle,
    )
}
