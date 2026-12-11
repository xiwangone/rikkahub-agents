package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.provider.Settings
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optInt
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext

fun getBrightnessTool(context: Context): Tool = Tool(
    name = "get_brightness",
    description = """
        Get the device's current screen brightness (0-255) and whether automatic
        brightness mode is enabled.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(properties = buildJsonObject { })
    },
    execute = {
        val cr = context.contentResolver
        val value = try {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS)
        } catch (_: Settings.SettingNotFoundException) {
            128
        }
        val isAuto = try {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE) ==
                Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        } catch (_: Settings.SettingNotFoundException) {
            false
        }
        val payload = buildJsonObject {
            put("value", value)
            put("is_auto_mode", isAuto)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun setBrightnessTool(
    context: Context,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "set_brightness",
    description = """
        Set the device's screen brightness (1-255). Values below 1 are clamped to 1
        because 0 produces no visible change on most Android builds. Requires
        WRITE_SETTINGS permission.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("value", buildJsonObject {
                    put("type", "integer")
                    put("description", "Target brightness, 1-255 (1 = lowest visible)")
                })
            },
            required = listOf("value")
        )
    },
    execute = {
        wakeScreenIfNeeded(context)
        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val raw = params.optInt("value")
            ?: error("value is required")
        if (!PermissionHelper.hasWriteSettings(context)) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "invalid_argument", message = "WRITE_SETTINGS not granted", hint = "Check the parameter values and retry with corrected arguments.").toString()
                )
            )
        }
        val clamped = raw.coerceIn(1, 255)
        val payload = try {
            val cr = context.contentResolver
            Settings.System.putInt(
                cr,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, clamped)
            buildJsonObject {
                put("success", true)
                put("value", clamped)
            }
        } catch (_: SecurityException) {
            ToolErrors.envelopeFor(error = "invalid_argument", message = "WRITE_SETTINGS not granted", hint = "Check the parameter values and retry with corrected arguments.")
        }
        streamer.streamIfHeadless(invocationContext, "SetBrightness $clamped")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
