package me.rerere.rikkahub.data.chatgpt

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.supportsBuiltInSearch
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGPTProviderTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun provider(): ChatGPTProvider {
        val store = object : ChatGPTAccountStore {
            override fun read() = ChatGPTAccountState()

            override fun write(state: ChatGPTAccountState) = true
        }
        return ChatGPTProvider(
            client = OkHttpClient(),
            repository = ChatGPTAccountRepository(
                store = store,
                client = OkHttpClient(),
                json = json,
            ),
            json = json,
        )
    }

    @Test
    fun `chatgpt supports built in search and codex does not`() {
        assertTrue(ProviderSetting.ChatGPT().supportsBuiltInSearch)
        assertEquals(false, ProviderSetting.Codex().supportsBuiltInSearch)
    }

    @Test
    fun `image generation is not offered on this line`() = runBlocking {
        val failure = runCatching {
            provider().generateImage(
                ProviderSetting.ChatGPT(),
                ImageGenerationParams(model = Model(modelId = "gpt-x"), prompt = "cat"),
            ).toList()
        }
        assertTrue(failure.isFailure)
    }

    @Test
    fun `list models without sign-in fails with a clear error`() = runBlocking {
        val failure = runCatching {
            provider().listModels(ProviderSetting.ChatGPT())
        }
        assertTrue(failure.isFailure)
        assertEquals(
            "No ChatGPT account is signed in",
            failure.exceptionOrNull()?.message,
        )
    }
}
