package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.components.setting.bringIntoViewOnFocus

private const val TAG = "Input"

@Composable
fun <T : Number> OutlinedNumberInput(
    value: T,
    onValueChange: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    colors: TextFieldColors = OutlinedTextFieldDefaults.colors(),
) {
    var textFieldValue by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        modifier = modifier.bringIntoViewOnFocus(),
        value = textFieldValue,
        onValueChange = { newValue ->
            textFieldValue = newValue
            if (textFieldValue.isValidNumberInput()) {
                try {
                    @Suppress("UNCHECKED_CAST")
                    val newVal =
                        when (value) {
                            is Int -> newValue.toInt() as T
                            is Long -> newValue.toLong() as T
                            is Float -> newValue.toFloat() as T
                            is Double -> newValue.toDouble() as T
                            else -> throw IllegalArgumentException("Unsupported number type")
                        }
                    onValueChange(newVal)
                } catch (e: IllegalArgumentException) {
                    // toInt/toFloat/toDouble 抛 NumberFormatException（IllegalArgumentException 子类），
                    // else 分支显式抛 IllegalArgumentException，两者都被此 catch 覆盖
                    AppLog.d(TAG, "parse number input failed", e)
                }
            }
        },
        label = { Text(label, maxLines = 1, softWrap = false) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        isError = !textFieldValue.isValidNumberInput(),
        colors = colors,
    )
}

@Composable
fun <T : Number> NumberInput(
    value: T,
    onValueChange: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    colors: TextFieldColors = TextFieldDefaults.colors(),
) {
    var textFieldValue by remember(value) { mutableStateOf(value.toString()) }
    TextField(
        modifier = modifier.bringIntoViewOnFocus(),
        value = textFieldValue,
        onValueChange = { newValue ->
            textFieldValue = newValue
            if (textFieldValue.isValidNumberInput()) {
                try {
                    @Suppress("UNCHECKED_CAST")
                    val newVal =
                        when (value) {
                            is Int -> newValue.toInt() as T
                            is Long -> newValue.toLong() as T
                            is Float -> newValue.toFloat() as T
                            is Double -> newValue.toDouble() as T
                            else -> throw IllegalArgumentException("Unsupported number type")
                        }
                    onValueChange(newVal)
                } catch (e: IllegalArgumentException) {
                    // toInt/toFloat/toDouble 抛 NumberFormatException（IllegalArgumentException 子类），
                    // else 分支显式抛 IllegalArgumentException，两者都被此 catch 覆盖
                    AppLog.d(TAG, "parse number input failed", e)
                }
            }
        },
        label = { Text(label, maxLines = 1, softWrap = false) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        isError = !textFieldValue.isValidNumberInput(),
        colors = colors,
    )
}

private val NumberRegex = Regex("^[+-]?\\d+(\\.\\d+)?$")

private fun String.isValidNumberInput() = this.isNotEmpty() && NumberRegex.matches(this)
