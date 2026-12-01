package com.aleksandr.pockethud

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSummaryApiTest {
    @Test
    fun sendsRecognizedDialogueAndReadsDelayedGeminiResponse() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBodyDelay(200, TimeUnit.MILLISECONDS).setBody(
                """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"thought":true,"text":"hidden"},{"text":"Summary"}]}}]}"""
            ))
            val results = LinkedBlockingQueue<AudioSummaryResult>()
            val api = AudioSummaryApi(baseUrl = server.url("/").toString().trimEnd('/'))
            api.requestTextSummary("IT: Buongiorno\nRU: Добрый день", "test-key") { results.add(it) }
            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("POST", request.method)
            assertEquals("/v1beta/models/gemini-3.8-flash:generateContent", request.path)
            assertEquals("test-key", request.getHeader("x-goog-api-key"))
            val payload = JSONObject(request.body.readUtf8())
            assertEquals(setOf("contents"), payload.keySet())
            val part = payload.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
            assertEquals(setOf("text"), part.keySet())
            assertTrue(part.getString("text").contains("IT: Buongiorno\nRU: Добрый день"))
            assertEquals(AudioSummaryResult.Success("Summary"), results.poll(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun reportsQuotaErrorWithoutReturningAnEmptySummary() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"code":429}}"""))
            val results = LinkedBlockingQueue<AudioSummaryResult>()
            val api = AudioSummaryApi(baseUrl = server.url("/").toString().trimEnd('/'))
            api.requestTextSummary("IT: Buongiorno", "test-key") { results.add(it) }
            val error = results.poll(5, TimeUnit.SECONDS) as AudioSummaryResult.Error
            assertTrue(error.userMessage.contains("429"))
            assertEquals(1, server.requestCount)
        }
    }
}
