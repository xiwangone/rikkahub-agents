package me.rerere.ai.provider.providers.openai

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 生图响应形状畸形降级到友好报错，不抛裸转型类名原文。 */
class OpenRouterImageFollowupTest {

    private fun errorMessage(block: () -> Unit): String {
        try {
            block()
        } catch (e: IllegalStateException) {
            return e.message ?: ""
        }
        fail("expected IllegalStateException")
        return ""
    }

    @Test
    fun `malformed choices shape gives friendly error`() {
        val message = errorMessage {
            parseOpenRouterChatCompletionsImageResponse("""{"choices":null}""")
        }
        assertTrue(message.contains("No choices"))
    }

    @Test
    fun `non json body gives friendly error`() {
        val message = errorMessage {
            parseOpenRouterChatCompletionsImageResponse("not json")
        }
        assertTrue(message.contains("No choices"))
    }

    @Test
    fun `array content text is extracted into friendly error`() {
        val message = errorMessage {
            parseOpenRouterChatCompletionsImageResponse(
                """{"choices":[{"message":{"images":[],"content":[{"type":"text","text":"cannot draw"}]}}]}"""
            )
        }
        assertTrue(message.contains("No image returned"))
        assertTrue(message.contains("cannot draw"))
    }

    @Test
    fun `malformed images entries are skipped`() {
        val message = errorMessage {
            parseOpenRouterChatCompletionsImageResponse(
                """{"choices":[{"message":{"images":[123,{"image_url":null}],"content":"nope"}}]}"""
            )
        }
        assertTrue(message.contains("No image returned"))
        assertTrue(message.contains("nope"))
    }

    @Test
    fun `dedicated images malformed data gives friendly error`() {
        val message = errorMessage {
            parseOpenRouterImagesResponse("""{"data":{}}""")
        }
        assertTrue(message.contains("No data"))
    }

    @Test
    fun `dedicated images malformed entries are skipped`() {
        val message = errorMessage {
            parseOpenRouterImagesResponse("""{"data":[123,{"b64_json":456}]}""")
        }
        assertTrue(message.contains("No image returned"))
    }
}
