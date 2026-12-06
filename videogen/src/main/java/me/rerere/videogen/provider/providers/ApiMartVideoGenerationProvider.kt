package me.rerere.videogen.provider.providers

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.videogen.model.ImageRole
import me.rerere.videogen.model.VideoGenerationError
import me.rerere.videogen.model.VideoGenerationInput
import me.rerere.videogen.model.VideoGenerationOutput
import me.rerere.videogen.model.VideoGenerationRequest
import me.rerere.videogen.model.VideoGenerationStatus
import me.rerere.videogen.model.VideoGenerationTask
import me.rerere.videogen.provider.VideoGenerationProvider
import me.rerere.videogen.provider.VideoGenerationProviderSetting
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 聚合平台的视频接口（MiniMax H3 等）：`POST /videos/generations` 提交任务，
 * 再统一用 `GET /tasks/{id}` 轮询。生成方式由带了哪些字段决定：首帧 / 尾帧是
 * 图生视频，参考图、参考视频、参考音频是多模态参考，两者不能混用。
 */
class ApiMartVideoGenerationProvider(
    private val client: OkHttpClient,
) : VideoGenerationProvider<VideoGenerationProviderSetting.ApiMart> {
    override val id: String = PROVIDER_ID

    override suspend fun create(
        setting: VideoGenerationProviderSetting.ApiMart,
        request: VideoGenerationRequest,
    ): Result<VideoGenerationTask> = runCatching {
        val httpRequest = authorizedRequest(
            setting,
            "${setting.baseUrl.trimEnd('/')}/videos/generations",
        ).postJson(buildCreateBody(setting, request)).build()
        parseSubmission(client.executeJson(httpRequest, setting, id), setting.model)
    }

    override suspend fun query(
        setting: VideoGenerationProviderSetting.ApiMart,
        taskId: String,
    ): Result<VideoGenerationTask> = runCatching {
        val httpRequest = authorizedRequest(
            setting,
            "${setting.baseUrl.trimEnd('/')}/tasks/$taskId",
        ).get().build()
        parseTask(client.executeJson(httpRequest, setting, id), setting.model)
    }

    internal fun buildCreateBody(
        setting: VideoGenerationProviderSetting.ApiMart,
        request: VideoGenerationRequest,
    ): JsonObject = buildJsonObject {
        request.extraParameters.forEach { (key, value) -> put(key, value) }
        put("model", setting.model)
        request.prompt?.takeIf(String::isNotBlank)?.let { put("prompt", it) }

        // 图片角色写在 image_with_roles 里，不依赖图片数量推断首尾帧
        val images = mutableListOf<JsonObject>()
        val videos = mutableListOf<JsonPrimitive>()
        val audios = mutableListOf<JsonPrimitive>()
        request.inputs.forEach { input ->
            when (input) {
                is VideoGenerationInput.Image -> images += buildJsonObject {
                    input.extra.forEach { (key, value) -> put(key, value) }
                    put("url", input.url)
                    put(
                        "role",
                        when (input.role) {
                            ImageRole.FIRST_FRAME -> "first_frame"
                            ImageRole.LAST_FRAME -> "last_frame"
                            ImageRole.REFERENCE -> "reference_image"
                        }
                    )
                }

                is VideoGenerationInput.Video -> videos += JsonPrimitive(input.url)
                is VideoGenerationInput.Audio -> audios += JsonPrimitive(input.url)

                is VideoGenerationInput.Document,
                is VideoGenerationInput.WebPage ->
                    error("APIMart video generation does not support ${input::class.simpleName} input")

                // 原样作为 image_with_roles 的一项（url + role）
                is VideoGenerationInput.Raw -> images += JsonObject(input.extra + input.value)
            }
        }
        if (images.isNotEmpty()) put("image_with_roles", JsonArray(images))
        if (videos.isNotEmpty()) put("video_urls", JsonArray(videos))
        if (audios.isNotEmpty()) put("audio_urls", JsonArray(audios))

        request.resolution?.let { put("resolution", it) }
        request.durationSeconds?.let { put("duration", it) }
        request.aspectRatio?.let { put("aspect_ratio", it) }
        request.watermark?.let { put("watermark", it) }
        request.callbackUrl?.let { put("webhook", it) }
        require(request.generateAudio == null) { "APIMart video generation does not expose generateAudio" }
        require(request.seed == null) { "APIMart video generation does not expose seed" }
        require(request.promptEnhancement == null) {
            "APIMart video generation does not expose prompt enhancement"
        }
    }

    internal fun parseSubmission(root: JsonObject, model: String): VideoGenerationTask {
        // 提交响应的 data 是数组，每项带 task_id 和 submitted 状态
        val item = when (val data = root["data"]) {
            is JsonArray -> data.firstOrNull() as? JsonObject
            is JsonObject -> data
            else -> null
        } ?: error("APIMart response does not contain data")
        return VideoGenerationTask(
            id = item.string("task_id") ?: error("APIMart response does not contain task_id"),
            provider = id,
            model = model,
            status = mapStatus(item.string("status")),
            metadata = item,
        )
    }

    internal fun parseTask(root: JsonObject, fallbackModel: String? = null): VideoGenerationTask {
        // 查询响应的 data 是对象；结果在 result.videos[].url
        val data = root.obj("data") ?: error("APIMart response does not contain data")
        val result = data.obj("result")
        val outputs = result.urls("videos").map { url ->
            VideoGenerationOutput(url = url, mimeType = "video/mp4")
        }
        val errorObject = data.obj("error")
        return VideoGenerationTask(
            id = data.string("id") ?: error("APIMart task does not contain id"),
            provider = id,
            model = fallbackModel,
            status = mapStatus(data.string("status")),
            outputs = outputs,
            error = errorObject?.string("message")?.let {
                VideoGenerationError(errorObject.string("code") ?: errorObject.string("type"), it)
            },
            createdAtEpochSeconds = data.long("created"),
            updatedAtEpochSeconds = data.long("completed"),
            // cost、credits_cost、progress、expires_at 等都留在这里
            metadata = data,
        )
    }

    // 文档里 url 是字符串数组，这里也接受单个字符串
    private fun JsonObject?.urls(name: String): List<String> =
        (this?.get(name) as? JsonArray).orEmpty().filterIsInstance<JsonObject>().flatMap { item ->
            when (val url = item["url"]) {
                is JsonArray -> url.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                is JsonPrimitive -> listOfNotNull(url.contentOrNull)
                else -> emptyList()
            }
        }

    private fun authorizedRequest(
        setting: VideoGenerationProviderSetting.ApiMart,
        url: String,
    ): Request.Builder = Request.Builder()
        .url(url)
        .addHeader("Authorization", "Bearer ${setting.apiKey}")
        .addHeader("Content-Type", "application/json")

    private fun mapStatus(status: String?): VideoGenerationStatus = when (status?.lowercase()) {
        "submitted", "pending" -> VideoGenerationStatus.QUEUED
        "processing" -> VideoGenerationStatus.RUNNING
        "completed" -> VideoGenerationStatus.SUCCEEDED
        "failed" -> VideoGenerationStatus.FAILED
        "cancelled", "canceled" -> VideoGenerationStatus.CANCELLED
        else -> VideoGenerationStatus.UNKNOWN
    }

    private companion object {
        const val PROVIDER_ID = "apimart"
    }
}
