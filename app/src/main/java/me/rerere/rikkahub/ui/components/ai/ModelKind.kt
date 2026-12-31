package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.BubbleChat
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Mic01
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.hugeicons.stroke.Route01
import me.rerere.hugeicons.stroke.Translate
import me.rerere.hugeicons.stroke.Video01
import me.rerere.hugeicons.stroke.Voice
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.utils.toDp

/**
 * 模型种类：列表徽标与按种类筛选共用一份判定。
 * [ModelType] 只有对话/图像/视频/嵌入四类，语音 Live、转写、语音合成、音乐、翻译、机器人、决策等
 * 专用模型在类型上仍是对话，只能结合名字令牌区分；令牌按各家通用命名收（不绑单一提供商）；判定顺序先专用后通用，
 * 避免 translate-live/transcribe-live 被语音吞掉、flash-tts 被对话吞掉、flash-image 被对话吞掉。
 */
enum class ModelKind {
    CHAT,
    IMAGE,
    VIDEO,
    LIVE_VOICE,
    MUSIC,
    EMBEDDING,
    TRANSLATION,
    ROBOTICS,
    DECISION,
    TRANSCRIPTION,
    TTS,
}

private val EMBEDDING_NAME = Regex(
    "(?:^|[/\\-_.:])(bge|embed|embedding|embeddings|rerank|reranker|m3e|gte)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)
private val DECISION_NAME = Regex(
    "(?:^|[/\\-_.:])(decision|decisions|decider|decide|jev|openjev|systemone|system-one)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)
private val MUSIC_NAME = Regex(
    "(?:^|[/\\-_.:])(lyria|music|musicgen|suno|udio|song|yue)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)
private val TRANSLATION_NAME = Regex(
    "(?:^|[/\\-_.:])(translate|translation|translator)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)
private val ROBOTICS_NAME = Regex(
    "(?:^|[/\\-_.:])(robotics|robot|embodied)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)
private val TRANSCRIPTION_NAME = Regex(
    "(?:^|[/\\-_.:])(transcribe|transcription|whisper|asr|stt|speech-to-text|speech-recognition|speech-recognizer|sensevoice|funasr|paraformer|conformer)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)
private val TTS_NAME = Regex(
    "(?:^|[/\\-_.:])(tts|text-to-speech|cosyvoice|elevenlabs|bark|kokoro|xtts|indextts|f5-tts|fish-speech|speech)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)
private val LIVE_VOICE_NAME = Regex(
    "(?:^|[/\\-_.:])(live|realtime|native-audio|voice|audio|duplex)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)
private val IMAGE_NAME = Regex(
    "(?:^|[/\\-_.:])(nano-banana|imagen|image|flux|dall-?e|midjourney|stable-diffusion|sdxl|sd3|cogview|jimeng|kolors|z-image|moss-image|seedream|wanx|ideogram|recraft|seededit)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)
private val VIDEO_NAME = Regex(
    "(?:^|[/\\-_.:])(veo|sora|video|kling|seedance|vidu|hailuo|cogvideo|pixverse|runway|pika|luma|wan-video)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)

/** 按已登记的类型/输出模态与模型名字令牌判定种类；认不出时按对话处理。 */
fun Model.modelKind(): ModelKind {
    val name = modelId
    return when {
        // Embedding remains the strongest signal; otherwise declared image/video output
        // must win over suggestive name tokens (for example a video model named "image").
        type == ModelType.EMBEDDING -> ModelKind.EMBEDDING
        type == ModelType.IMAGE -> ModelKind.IMAGE
        type == ModelType.VIDEO -> ModelKind.VIDEO
        Modality.IMAGE in outputModalities -> ModelKind.IMAGE
        Modality.VIDEO in outputModalities -> ModelKind.VIDEO
        EMBEDDING_NAME.containsMatchIn(name) -> ModelKind.EMBEDDING
        DECISION_NAME.containsMatchIn(name) -> ModelKind.DECISION
        MUSIC_NAME.containsMatchIn(name) -> ModelKind.MUSIC
        TRANSLATION_NAME.containsMatchIn(name) -> ModelKind.TRANSLATION
        ROBOTICS_NAME.containsMatchIn(name) -> ModelKind.ROBOTICS
        TRANSCRIPTION_NAME.containsMatchIn(name) -> ModelKind.TRANSCRIPTION
        TTS_NAME.containsMatchIn(name) -> ModelKind.TTS
        LIVE_VOICE_NAME.containsMatchIn(name) -> ModelKind.LIVE_VOICE
        VIDEO_NAME.containsMatchIn(name) -> ModelKind.VIDEO
        IMAGE_NAME.containsMatchIn(name) -> ModelKind.IMAGE
        else -> ModelKind.CHAT
    }
}

@Composable
fun ModelKind.kindLabel(): String = stringResource(
    when (this) {
        ModelKind.CHAT -> R.string.setting_provider_page_chat_model
        ModelKind.IMAGE -> R.string.setting_provider_page_image_model
        ModelKind.VIDEO -> R.string.setting_provider_page_video_model
        ModelKind.LIVE_VOICE -> R.string.setting_provider_page_live_voice_model
        ModelKind.MUSIC -> R.string.setting_provider_page_music_model
        ModelKind.EMBEDDING -> R.string.setting_provider_page_embedding_model
        ModelKind.TRANSLATION -> R.string.setting_provider_page_translation_model
        ModelKind.ROBOTICS -> R.string.setting_provider_page_robotics_model
        ModelKind.DECISION -> R.string.setting_provider_page_decision_model
        ModelKind.TRANSCRIPTION -> R.string.setting_provider_page_transcription_model
        ModelKind.TTS -> R.string.setting_provider_page_tts_model
    },
)

/** 种类图标：行内徽标与顶部筛选芯片共用一份，图标语义与种类一一对应。 */
fun ModelKind.kindIcon(): ImageVector =
    when (this) {
        ModelKind.CHAT -> HugeIcons.BubbleChat
        ModelKind.IMAGE -> HugeIcons.Image02
        ModelKind.VIDEO -> HugeIcons.Video01
        ModelKind.LIVE_VOICE -> HugeIcons.Mic01
        ModelKind.MUSIC -> HugeIcons.MusicNote03
        ModelKind.EMBEDDING -> HugeIcons.Connect
        ModelKind.TRANSLATION -> HugeIcons.Translate
        ModelKind.ROBOTICS -> HugeIcons.Robot01
        ModelKind.DECISION -> HugeIcons.Route01
        ModelKind.TRANSCRIPTION -> HugeIcons.Voice
        ModelKind.TTS -> HugeIcons.VolumeHigh
    }

/**
 * 种类徽标：纯图标，与模态/能力徽标同尺寸同排版；对话用默认色，专用种类用信息色，
 * 一眼分开能聊的和专用的。种类名走 contentDescription，读屏仍能读出。
 */
@Composable
fun ModelKindTag(model: Model) {
    val kind = model.modelKind()
    Tag(type = if (kind == ModelKind.CHAT) TagType.DEFAULT else TagType.INFO) {
        Icon(
            imageVector = kind.kindIcon(),
            contentDescription = kind.kindLabel(),
            tint = LocalTextStyle.current.color,
            modifier = Modifier.size(LocalTextStyle.current.lineHeight.toDp()),
        )
    }
}

/** Keep the reset-to-all chip reachable if a remembered category vanishes after refresh. */
internal fun shouldShowModelKindFilter(kindCounts: Map<ModelKind, Int>, selectedKind: ModelKind?): Boolean =
    kindCounts.size > 1 || selectedKind != null
