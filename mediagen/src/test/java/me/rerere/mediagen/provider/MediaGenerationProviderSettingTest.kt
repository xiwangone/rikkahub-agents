package me.rerere.mediagen.provider

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.provider.MediaGenerationCustomHeader
import me.rerere.mediagen.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaGenerationProviderSettingTest {
    @Test
    fun settingKeepsImageAndVideoModelsThroughSerialization() {
        val setting: MediaGenerationProviderSetting = MediaGenerationProviderSetting.Volcengine(
            apiKey = "key",
            models = listOf(
                MediaGenerationModel(modelId = "doubao-seedance-2-0-260128", kind = MediaKind.VIDEO),
                MediaGenerationModel(modelId = "doubao-seedream-5-0", kind = MediaKind.IMAGE, displayName = "Seedream"),
            ),
        )

        val encoded = Json.encodeToString(MediaGenerationProviderSetting.serializer(), setting)
        val decoded = Json.decodeFromString(MediaGenerationProviderSetting.serializer(), encoded)

        assertEquals(setting, decoded)
        assertEquals(listOf(MediaKind.VIDEO, MediaKind.IMAGE), decoded.models.map { it.kind })
        // supportedKinds 描述的是适配器，不随配置保存
        assertFalse("supportedKinds" in Json.parseToJsonElement(encoded).jsonObject)
    }

    @Test
    fun customHeadersSurviveSerializationRoundTrip() {
        val setting: MediaGenerationProviderSetting = MediaGenerationProviderSetting.OpenAI(
            customHeaders = listOf(
                MediaGenerationCustomHeader("X-Tenant", "acme"),
                MediaGenerationCustomHeader("Authorization", "Bearer custom"),
            ),
        )

        val encoded = Json.encodeToString(MediaGenerationProviderSetting.serializer(), setting)
        val decoded = Json.decodeFromString(MediaGenerationProviderSetting.serializer(), encoded)

        assertEquals(setting, decoded)
        assertEquals(
            listOf("X-Tenant", "Authorization"),
            decoded.customHeaders.map { it.name },
        )
    }

    @Test
    fun customHeadersDefaultToEmptyForOldStoredJson() {
        val oldJson = """{"type":"openai","id":"00000000-0000-0000-0000-000000000000","name":"OpenAI","apiKey":"sk-test","baseUrl":"https://api.openai.com/v1","models":[]}"""

        val decoded = Json.decodeFromString(MediaGenerationProviderSetting.serializer(), oldJson)

        assertEquals(emptyList<MediaGenerationCustomHeader>(), decoded.customHeaders)
    }

    @Test
    fun copyProviderReplacesCustomHeadersAndKeepsOthers() {
        val setting = MediaGenerationProviderSetting.OpenAI(apiKey = "sk-test")
        val headers = listOf(MediaGenerationCustomHeader("X-Tenant", "acme"))

        val copy = setting.copyProvider(customHeaders = headers)

        assertEquals(headers, copy.customHeaders)
        assertEquals("sk-test", copy.apiKey)
        assertEquals(setting.id, copy.id)
        assertEquals(setting.models, copy.models)
    }

    @Test
    fun downloadHeadersSendCustomHeadersOnlyToSameOrigin() {
        val setting = MediaGenerationProviderSetting.OpenAI(
            apiKey = "sk-test",
            customHeaders = listOf(MediaGenerationCustomHeader("X-Tenant", "acme")),
        )

        assertEquals(
            mapOf("Authorization" to "Bearer sk-test", "X-Tenant" to "acme"),
            setting.downloadHeaders("https://api.openai.com/v1/videos/abc/content"),
        )
        assertEquals(
            emptyMap<String, String>(),
            setting.downloadHeaders("https://cdn.example.com/out.mp4"),
        )
    }

    @Test
    fun downloadHeadersCustomAuthorizationOverridesBearer() {
        val setting = MediaGenerationProviderSetting.OpenAI(
            apiKey = "sk-test",
            customHeaders = listOf(MediaGenerationCustomHeader("Authorization", "Bearer custom")),
        )

        assertEquals(
            mapOf("Authorization" to "Bearer custom"),
            setting.downloadHeaders("https://api.openai.com/v1/videos/abc/content"),
        )
    }

    @Test
    fun downloadHeadersCustomAuthorizationOverridesBearerIgnoringCase() {
        // 自定义头写成小写 authorization 时也要替换内置 Bearer，而不是发出两个 Authorization
        val custom = listOf(MediaGenerationCustomHeader("authorization", "Bearer custom"))
        val settings = listOf(
            MediaGenerationProviderSetting.OpenAI(apiKey = "sk-test", customHeaders = custom) to
                "https://api.openai.com/v1/videos/abc/content",
            MediaGenerationProviderSetting.MiniMax(apiKey = "sk-test", customHeaders = custom) to
                "https://api.minimaxi.com/v2/files/abc",
            MediaGenerationProviderSetting.OpenRouter(apiKey = "sk-test", customHeaders = custom) to
                "https://openrouter.ai/api/v1/videos/abc/content",
        )

        for ((setting, url) in settings) {
            assertEquals(
                setting.name,
                mapOf("authorization" to "Bearer custom"),
                setting.downloadHeaders(url),
            )
        }
    }

    @Test
    fun copyProviderReplacesModelsAndKeepsCredentials() {
        val setting = MediaGenerationProviderSetting.OpenAI(apiKey = "sk-test")
        val models = setting.models + MediaGenerationModel(modelId = "gpt-image-1", kind = MediaKind.IMAGE)

        val copy = setting.copyProvider(name = "中转", models = models)

        assertTrue(copy is MediaGenerationProviderSetting.OpenAI)
        assertEquals(setting.id, copy.id)
        assertEquals("sk-test", copy.apiKey)
        assertEquals("中转", copy.name)
        assertEquals(listOf("gpt-image-2", "sora-2", "sora-2-pro", "gpt-image-1"), copy.models.map { it.modelId })
    }

    @Test
    fun copyProviderReplacesCredentialsAndKeepsVendorFields() {
        val setting = MediaGenerationProviderSetting.Aliyun(apiKey = "old", workspaceId = "ws-1")

        val copy = setting.copyProvider(apiKey = "new", baseUrl = "https://dashscope.aliyuncs.com/api/v1")

        assertEquals("new", copy.apiKey)
        assertEquals("https://dashscope.aliyuncs.com/api/v1", copy.baseUrl)
        assertEquals("ws-1", (copy as MediaGenerationProviderSetting.Aliyun).workspaceId)
        assertEquals(setting.models, copy.models)
    }

    @Test
    fun aliyunDefaultsIncludeHappywanVideoModel() {
        val defaults = MediaGenerationProviderSetting.Aliyun()

        assertEquals(
            listOf("wan2.7-image-pro", "wan3.0-video", "happywan"),
            defaults.models.map { it.modelId },
        )
        assertEquals(MediaKind.VIDEO, defaults.models.last().kind)
    }
}
