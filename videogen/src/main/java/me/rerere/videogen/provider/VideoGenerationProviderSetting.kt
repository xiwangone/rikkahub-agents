package me.rerere.videogen.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 用户配置的单个请求头：名与值都按原样发送。 */
@Serializable
data class VideoGenerationCustomHeader(
    val name: String,
    val value: String,
)

@Serializable
sealed class VideoGenerationProviderSetting {
    abstract val apiKey: String
    abstract val baseUrl: String
    abstract val model: String

    // 用户配置的请求头，同名时覆盖内置请求头（包括 Authorization）。
    abstract val customHeaders: List<VideoGenerationCustomHeader>

    @Serializable
    @SerialName("aliyun")
    data class Aliyun(
        override val apiKey: String = "",
        override val baseUrl: String = "https://dashscope.aliyuncs.com/api/v1",
        override val model: String = "wan3.0-video",
        override val customHeaders: List<VideoGenerationCustomHeader> = emptyList(),
    ) : VideoGenerationProviderSetting()

    @Serializable
    @SerialName("volcengine")
    data class Volcengine(
        override val apiKey: String = "",
        override val baseUrl: String = "https://ark.cn-beijing.volces.com/api/v3",
        override val model: String = "doubao-seedance-2-0-260128",
        override val customHeaders: List<VideoGenerationCustomHeader> = emptyList(),
    ) : VideoGenerationProviderSetting()

    @Serializable
    @SerialName("minimax")
    data class MiniMax(
        override val apiKey: String = "",
        override val baseUrl: String = "https://api.minimaxi.com/v2",
        override val model: String = "MiniMax-H3",
        override val customHeaders: List<VideoGenerationCustomHeader> = emptyList(),
    ) : VideoGenerationProviderSetting()

    /** 聚合平台：视频是异步任务，提交后得到任务 ID，再用统一的任务接口轮询。 */
    @Serializable
    @SerialName("apimart")
    data class ApiMart(
        override val apiKey: String = "",
        override val baseUrl: String = "https://api.apimart.ai/v1",
        override val model: String = "MiniMax-H3",
        override val customHeaders: List<VideoGenerationCustomHeader> = emptyList(),
    ) : VideoGenerationProviderSetting()
}
