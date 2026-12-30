package me.rerere.rikkahub.ui.components.ai

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import org.junit.Assert.assertEquals
import org.junit.Test

/** 模型种类判定：各提供商通用名字令牌 + 已登记类型/模态，不绑单一厂商。 */
class ModelKindTest {

    private fun kind(id: String, type: ModelType = ModelType.CHAT) =
        Model(modelId = id, type = type).modelKind()

    @Test
    fun chatModelsStayChat() {
        assertEquals(ModelKind.CHAT, kind("models/gemini-3.8-flash"))
        assertEquals(ModelKind.CHAT, kind("gpt-5.2"))
        assertEquals(ModelKind.CHAT, kind("claude-sonnet-4-5"))
        assertEquals(ModelKind.CHAT, kind("deepseek-v3.2"))
        assertEquals(ModelKind.CHAT, kind("qwen3-max"))
        assertEquals(ModelKind.CHAT, kind("models/gemma-4-27b"))
        assertEquals(ModelKind.CHAT, kind("models/gemini-2.5-computer-use-preview-10-2025"))
        assertEquals(ModelKind.CHAT, kind("models/deep-research-max-preview-04-2026"))
    }

    @Test
    fun imageModelsAcrossProviders() {
        assertEquals(ModelKind.IMAGE, kind("models/nano-banana-pro-preview"))
        assertEquals(ModelKind.IMAGE, kind("models/gemini-3.1-flash-image-preview"))
        assertEquals(ModelKind.IMAGE, kind("gpt-image-1"))
        assertEquals(ModelKind.IMAGE, kind("dall-e-3"))
        assertEquals(ModelKind.IMAGE, kind("doubao-seedream-4-0"))
        assertEquals(ModelKind.IMAGE, kind("wanx2.1-t2i-turbo"))
        assertEquals(ModelKind.IMAGE, kind("cogview-4"))
        assertEquals(ModelKind.IMAGE, kind("kolors"))
        assertEquals(ModelKind.IMAGE, kind("flux-pro-1.1"))
        assertEquals(ModelKind.IMAGE, kind("qwen-image-plus"))
    }

    @Test
    fun liveVoiceMusicVideoTranslationRobotics() {
        assertEquals(ModelKind.LIVE_VOICE, kind("models/gemini-3.8-live"))
        assertEquals(ModelKind.LIVE_VOICE, kind("gpt-4o-realtime-preview"))
        assertEquals(ModelKind.TRANSCRIPTION, kind("whisper-1"))
        assertEquals(ModelKind.TTS, kind("cosyvoice-v2"))
        assertEquals(ModelKind.MUSIC, kind("models/lyria-3-pro-preview"))
        assertEquals(ModelKind.MUSIC, kind("minimax-music-2.0"))
        assertEquals(ModelKind.VIDEO, kind("models/veo-3.1-generate-preview"))
        assertEquals(ModelKind.VIDEO, kind("sora-2"))
        assertEquals(ModelKind.VIDEO, kind("doubao-seedance-1-0"))
        assertEquals(ModelKind.VIDEO, kind("kling-v2-1"))
        assertEquals(ModelKind.TRANSLATION, kind("models/gemini-3.5-translate-live"))
        assertEquals(ModelKind.TRANSLATION, kind("hunyuan-translation"))
        assertEquals(ModelKind.ROBOTICS, kind("models/gemini-robotics-er-1.5-preview"))
    }

    @Test
    fun decisionTranscriptionAndTts() {
        assertEquals(ModelKind.DECISION, kind("models/gemini-decision-1"))
        assertEquals(ModelKind.DECISION, kind("models/gemini-decision-2"))
        assertEquals(ModelKind.DECISION, kind("jev-1.14.0"))
        assertEquals(ModelKind.DECISION, kind("openjev-flash-9b"))
        assertEquals(ModelKind.DECISION, kind("perplexity-decider-v1.2"))
        assertEquals(ModelKind.DECISION, kind("gpt-6-luna-decisions"))
        assertEquals(ModelKind.DECISION, kind("microsoft-decision-1.1"))
        assertEquals(ModelKind.DECISION, kind("typesafe-systemone"))
        assertEquals(ModelKind.DECISION, kind("intern-decision-4b"))
        assertEquals(ModelKind.DECISION, kind("mercury-decide"))
        // 转写与语音合成从语音 Live 里拆出，transcribe-live 不被 live 吞
        assertEquals(ModelKind.TRANSCRIPTION, kind("models/gemini-3.5-transcribe"))
        assertEquals(ModelKind.TRANSCRIPTION, kind("models/gemini-3.5-transcribe-live"))
        assertEquals(ModelKind.TRANSCRIPTION, kind("speech-recognition"))
        assertEquals(ModelKind.TRANSCRIPTION, kind("speech-recognition-live"))
        assertEquals(ModelKind.TRANSCRIPTION, kind("models/gemini-transcribe-1"))
        assertEquals(ModelKind.TRANSCRIPTION, kind("gpt-4o-mini-transcribe"))
        assertEquals(ModelKind.TRANSCRIPTION, kind("sensevoice-small"))
        assertEquals(ModelKind.TRANSCRIPTION, kind("paraformer-v2"))
        assertEquals(ModelKind.TTS, kind("models/gemini-2.5-flash-preview-tts"))
        assertEquals(ModelKind.TTS, kind("models/gemini-3.8-flash-lite-tts"))
        assertEquals(ModelKind.TTS, kind("gpt-4o-mini-tts"))
        assertEquals(ModelKind.TTS, kind("qwen3-tts-flash"))
        assertEquals(ModelKind.TTS, kind("speech-02-hd"))
        assertEquals(ModelKind.TTS, kind("speech"))
        assertEquals(ModelKind.TTS, kind("kokoro-82m"))
        // 实时语音仍是语音 Live
        assertEquals(ModelKind.LIVE_VOICE, kind("models/gemini-3.8-live"))
        assertEquals(ModelKind.LIVE_VOICE, kind("models/gemini-2.5-flash-native-audio-latest"))
        assertEquals(ModelKind.LIVE_VOICE, kind("models/gemini-live-duplex-1"))
    }

    @Test
    fun embeddingAndRegisteredTypeWin() {
        assertEquals(ModelKind.EMBEDDING, kind("models/gemini-embedding-2-preview"))
        assertEquals(ModelKind.EMBEDDING, kind("text-embedding-3-large"))
        assertEquals(ModelKind.EMBEDDING, kind("bge-m3"))
        assertEquals(ModelKind.EMBEDDING, kind("jina-embeddings-v3"))
        // 已登记类型优先于名字：名字像对话但登记为图像/视频/嵌入时按登记走
        assertEquals(ModelKind.IMAGE, kind("custom-model", ModelType.IMAGE))
        assertEquals(ModelKind.VIDEO, kind("custom-model", ModelType.VIDEO))
        assertEquals(ModelKind.EMBEDDING, kind("custom-model", ModelType.EMBEDDING))
        // Explicit IMAGE/VIDEO metadata must beat contradictory name tokens, while the
        // default CHAT type still permits the familiar name-based specialization.
        assertEquals(ModelKind.VIDEO, kind("gpt-image-video", ModelType.VIDEO))
        assertEquals(ModelKind.IMAGE, kind("sora-image", ModelType.IMAGE))
        assertEquals(ModelKind.IMAGE, kind("text-embedding-image", ModelType.IMAGE))
        assertEquals(ModelKind.EMBEDDING, kind("sora-image", ModelType.EMBEDDING))
        // 输出模态登记为图像/视频同样生效
        assertEquals(
            ModelKind.IMAGE,
            Model(modelId = "custom", outputModalities = listOf(Modality.IMAGE)).modelKind(),
        )
        assertEquals(
            ModelKind.VIDEO,
            Model(modelId = "custom", outputModalities = listOf(Modality.VIDEO)).modelKind(),
        )
        assertEquals(
            ModelKind.VIDEO,
            Model(modelId = "gpt-image-video", outputModalities = listOf(Modality.VIDEO)).modelKind(),
        )
        assertEquals(
            ModelKind.IMAGE,
            Model(modelId = "text-embedding-image", outputModalities = listOf(Modality.IMAGE)).modelKind(),
        )
        assertEquals(
            ModelKind.IMAGE,
            Model(modelId = "sora-image", outputModalities = listOf(Modality.IMAGE)).modelKind(),
        )
        // CHAT remains the permissive/default case and can still be specialized by names.
        assertEquals(ModelKind.IMAGE, kind("gpt-image-1", ModelType.CHAT))
    }
}

class ModelKindFilterVisibilityTest {
    @Test
    fun activeFilterKeepsAllChipReachableWhenItsCategoryDisappears() {
        val onlyChatRemains = mapOf(ModelKind.CHAT to 2)
        assertEquals(false, shouldShowModelKindFilter(onlyChatRemains, null))
        assertEquals(true, shouldShowModelKindFilter(onlyChatRemains, ModelKind.IMAGE))
        assertEquals(true, shouldShowModelKindFilter(onlyChatRemains, ModelKind.CHAT))
    }
}
