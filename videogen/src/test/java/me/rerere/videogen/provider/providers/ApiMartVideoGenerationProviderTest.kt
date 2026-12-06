package me.rerere.videogen.provider.providers

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.videogen.model.ImageRole
import me.rerere.videogen.model.VideoGenerationInput
import me.rerere.videogen.model.VideoGenerationRequest
import me.rerere.videogen.model.VideoGenerationStatus
import me.rerere.videogen.provider.VideoGenerationProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiMartVideoGenerationProviderTest {
    private val client = OkHttpClient()
    private val provider = ApiMartVideoGenerationProvider(client)
    private val setting = VideoGenerationProviderSetting.ApiMart(apiKey = "key")

    private fun parse(json: String): JsonObject = videoGenerationJson.parseToJsonElement(json).jsonObject

    @Test
    fun videoMapsRolesAndReferenceMedia() {
        val body = provider.buildCreateBody(
            setting,
            VideoGenerationRequest(
                prompt = "角色说话",
                inputs = listOf(
                    VideoGenerationInput.Image("https://example.com/char.png"),
                    VideoGenerationInput.Video("https://example.com/motion.mp4"),
                    VideoGenerationInput.Audio("https://example.com/voice.mp3"),
                ),
                resolution = "2K",
                durationSeconds = 6,
                aspectRatio = "16:9",
                watermark = false,
                callbackUrl = "https://example.com/hook",
            ),
        )

        assertEquals("MiniMax-H3", body["model"]!!.jsonPrimitive.content)
        assertEquals("角色说话", body["prompt"]!!.jsonPrimitive.content)
        val image = body["image_with_roles"]!!.jsonArray.single().jsonObject
        assertEquals("https://example.com/char.png", image["url"]!!.jsonPrimitive.content)
        assertEquals("reference_image", image["role"]!!.jsonPrimitive.content)
        assertEquals(
            "https://example.com/motion.mp4",
            body["video_urls"]!!.jsonArray.single().jsonPrimitive.content,
        )
        assertEquals(
            "https://example.com/voice.mp3",
            body["audio_urls"]!!.jsonArray.single().jsonPrimitive.content,
        )
        assertEquals("2K", body["resolution"]!!.jsonPrimitive.content)
        assertEquals(6, body["duration"]!!.jsonPrimitive.content.toInt())
        assertEquals("16:9", body["aspect_ratio"]!!.jsonPrimitive.content)
        assertEquals("false", body["watermark"]!!.jsonPrimitive.content)
        assertEquals("https://example.com/hook", body["webhook"]!!.jsonPrimitive.content)
    }

    @Test
    fun videoMapsFirstAndLastFrames() {
        val body = provider.buildCreateBody(
            setting,
            VideoGenerationRequest(
                inputs = listOf(
                    VideoGenerationInput.Image("https://example.com/start.png", ImageRole.FIRST_FRAME),
                    VideoGenerationInput.Image("https://example.com/end.png", ImageRole.LAST_FRAME),
                ),
            ),
        )

        val images = body["image_with_roles"]!!.jsonArray.map { it.jsonObject }
        assertEquals("first_frame", images[0]["role"]!!.jsonPrimitive.content)
        assertEquals("last_frame", images[1]["role"]!!.jsonPrimitive.content)
        assertTrue("video_urls" !in body)
        assertTrue("audio_urls" !in body)
    }

    @Test
    fun videoRejectsUnsupportedInputsAndOptions() {
        assertThrows(IllegalStateException::class.java) {
            provider.buildCreateBody(
                setting,
                VideoGenerationRequest(inputs = listOf(VideoGenerationInput.Document("https://example.com/brief.pdf"))),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.buildCreateBody(
                setting,
                VideoGenerationRequest(prompt = "x", generateAudio = true),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.buildCreateBody(setting, VideoGenerationRequest(prompt = "x", seed = 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.buildCreateBody(
                setting,
                VideoGenerationRequest(prompt = "x", promptEnhancement = true),
            )
        }
    }

    @Test
    fun parseSubmissionReadsTaskIdFromArrayAndObject() {
        val fromArray = provider.parseSubmission(
            parse("""{"data":[{"task_id":"t1","status":"submitted"}]}"""),
            "MiniMax-H3",
        )
        assertEquals("t1", fromArray.id)
        assertEquals(VideoGenerationStatus.QUEUED, fromArray.status)

        val fromObject = provider.parseSubmission(
            parse("""{"data":{"task_id":"t2","status":"processing"}}"""),
            "MiniMax-H3",
        )
        assertEquals("t2", fromObject.id)
        assertEquals(VideoGenerationStatus.RUNNING, fromObject.status)
    }

    @Test
    fun parseTaskReadsVideoOutputs() {
        val task = provider.parseTask(
            parse(
                """
                {
                  "data": {
                    "id": "t1",
                    "status": "completed",
                    "created": 1785125529,
                    "completed": 1785125946,
                    "result": {"videos": [{"url": "https://example.com/video.mp4"}]}
                  }
                }
                """.trimIndent()
            ),
            "MiniMax-H3",
        )

        assertEquals(VideoGenerationStatus.SUCCEEDED, task.status)
        assertTrue(task.isTerminal)
        assertEquals("https://example.com/video.mp4", task.outputs.single().url)
        assertEquals("video/mp4", task.outputs.single().mimeType)
        assertEquals(1785125529L, task.createdAtEpochSeconds)
        assertEquals(1785125946L, task.updatedAtEpochSeconds)
    }

    @Test
    fun parseTaskReadsArrayUrlsAndError() {
        val task = provider.parseTask(
            parse(
                """
                {
                  "data": {
                    "id": "t1",
                    "status": "failed",
                    "result": {"videos": [{"url": ["https://example.com/a.mp4", "https://example.com/b.mp4"]}]},
                    "error": {"code": "E1", "message": "boom"}
                  }
                }
                """.trimIndent()
            ),
            "MiniMax-H3",
        )

        assertEquals(VideoGenerationStatus.FAILED, task.status)
        assertEquals(2, task.outputs.size)
        assertEquals("boom", task.error?.message)
        assertEquals("E1", task.error?.code)
    }

    @Test
    fun createAndQueryHitTaskEndpoints() = runBlocking {
        val seen = mutableListOf<Request>()
        val fake = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                seen += request
                val body = when {
                    request.url.encodedPath.endsWith("/videos/generations") ->
                        """{"data":[{"task_id":"t1","status":"submitted"}]}"""
                    request.url.encodedPath.endsWith("/tasks/t1") ->
                        """{"data":{"id":"t1","status":"processing"}}"""
                    else -> error("unexpected path ${request.url}")
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val providerWithFake = ApiMartVideoGenerationProvider(fake)

        val created = providerWithFake.create(setting, VideoGenerationRequest(prompt = "x")).getOrThrow()
        assertEquals("t1", created.id)
        assertEquals(VideoGenerationStatus.QUEUED, created.status)

        val queried = providerWithFake.query(setting, "t1").getOrThrow()
        assertEquals(VideoGenerationStatus.RUNNING, queried.status)
        assertTrue(seen[0].url.encodedPath.endsWith("/videos/generations"))
        assertTrue(seen[1].url.encodedPath.endsWith("/tasks/t1"))
        assertEquals("Bearer key", seen[0].header("Authorization"))
    }
}
