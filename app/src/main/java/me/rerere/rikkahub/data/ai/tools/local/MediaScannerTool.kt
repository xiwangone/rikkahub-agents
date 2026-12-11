package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.media.MediaScannerConnection
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.rikkahub.data.ai.tools.ToolErrors

fun mediaScannerTool(context: Context): Tool = Tool(
    name = "scan_media",
    description = """
        Notify Android's media scanner about file paths so they appear in gallery / music apps.
        Use after creating media files so they show up to other apps. On Android 10+ scoped
        storage may ignore paths your app cannot directly access; for newly created media,
        prefer writing through MediaStore when available.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("paths", buildJsonObject {
                    put("type", "array")
                    put("description", "List of absolute file paths to scan")
                    put("items", buildJsonObject { put("type", "string") })
                })
            },
            required = listOf("paths")
        )
    },
    execute = {
        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val pathsArray: JsonArray = (params["paths"] as? JsonArray)
            ?: params["paths"]?.jsonArrayOrNull
            ?: error("paths is required")
        val paths = pathsArray.mapNotNull { entry -> (entry as? JsonPrimitive)?.contentOrNull }
            .filter { p -> p.isNotEmpty() }

        if (paths.isEmpty()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "invalid_argument", message = "paths must not be empty", hint = "Check the parameter values and retry with corrected arguments.").toString()
                )
            )
        }
        val expandedPaths = paths.map { AgentWorkspace.expand(it) }
        for (p in expandedPaths) {
            PathSafetyGuard.check(p)?.let { v ->
                return@Tool listOf(
                    UIMessagePart.Text(
                        ToolErrors.envelopeFor(error = v.code, message = v.detail).toString()
                    )
                )
            }
        }

        MediaScannerConnection.scanFile(context, expandedPaths.toTypedArray(), null, null)
        val payload = buildJsonObject {
            put("success", true)
            put("scanned", paths.size)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
