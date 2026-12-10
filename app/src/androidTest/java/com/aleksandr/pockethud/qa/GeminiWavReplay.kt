package com.aleksandr.pockethud.qa

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS

private const val BYTES_PER_MILLISECOND = 32
private const val MODEL = "models/gemini-4-live-translate"
private const val SETUP_TIMEOUT_MS = 20_000L
private const val FINAL_OBSERVATION_MS = 1_000L
private val JOB_NAME = Regex("gemini_ab_[a-f0-9]{32}")

/** Runs only from the Android test APK. The configured API key stays in the target process. */
class GeminiWavReplay : Instrumentation() {
    private var jobName = ""

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        jobName = arguments?.getString("job").orEmpty()
        start()
    }

    override fun onStart() {
        if (!JOB_NAME.matches(jobName)) {
            finish(Activity.RESULT_CANCELED, Bundle())
            return
        }
        val folder = File(targetContext.filesDir, jobName)
        val metrics = JSONObject().put("status", "incomplete")
        try {
            File(folder, "events.jsonl").bufferedWriter(Charsets.UTF_8).use { events ->
                replay(folder, events, metrics)
            }
        } catch (failure: Exception) {
            // HTTP and WebSocket exceptions may contain a request URL with the key.
            metrics.put("failure", failure.javaClass.simpleName)
            metrics.put("status", "incomplete")
        }
        File(folder, "device.json").writeText(metrics.toString(), Charsets.UTF_8)
        finish(Activity.RESULT_OK, Bundle().apply { putString("status", metrics.optString("status")) })
    }

    private fun replay(folder: File, events: BufferedWriter, metrics: JSONObject) {
        val config = JSONObject(File(folder, "request.json").readText(Charsets.UTF_8))
        val pcm = File(folder, "input.pcm").readBytes()
        require(pcm.isNotEmpty() && pcm.size % 2 == 0)
        val digest = MessageDigest.getInstance("SHA-256").digest(pcm)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        metrics.put("input_sha256", digest)
        require(digest == config.getString("input_sha256"))

        val chunkMs = config.getInt("chunk_ms")
        val tailMs = config.getInt("tail_ms")
        require(chunkMs in setOf(20, 40, 60, 100) && tailMs in 0..60_000)
        val setup = config.getJSONObject("envelope")
        validateSetup(setup)

        val apiKey = targetContext.getSharedPreferences("pocket_hud_prefs", Context.MODE_PRIVATE)
            .getString("api_key", null)?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            metrics.put("failure", "target_api_key_missing")
            return
        }
        val request = Request.Builder().url(HttpUrl.Builder()
            .scheme("https")
            .host("generativelanguage.googleapis.com")
            .addPathSegment("ws")
            .addPathSegment("google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")
            .addQueryParameter("key", apiKey)
            .build()).build()
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(SETUP_TIMEOUT_MS, MILLISECONDS)
            .writeTimeout(SETUP_TIMEOUT_MS, MILLISECONDS)
            .build()
        try {
            val reply = ReplayListener(setup.toString(), events, apiKey)
            val socket = client.newWebSocket(request, reply)
            try {
                if (reply.awaitSetup()) {
                    stream(socket, reply, pcm, chunkMs * BYTES_PER_MILLISECOND, tailMs, metrics)
                }
            } finally {
                reply.close(socket)
            }
            reply.completeMetrics(metrics)
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private fun validateSetup(envelope: JSONObject) {
        require(envelope.keys().asSequence().toSet() == setOf("setup"))
        val setup = envelope.getJSONObject("setup")
        require(setup.keys().asSequence().all { it in setOf(
            "model", "generationConfig", "inputAudioTranscription", "outputAudioTranscription", "systemInstruction"
        ) })
        require(setup.getString("model") == MODEL)
        require(setup.getJSONObject("inputAudioTranscription").length() == 0)
        require(setup.getJSONObject("outputAudioTranscription").length() == 0)
        val generation = setup.getJSONObject("generationConfig")
        val modalities = generation.getJSONArray("responseModalities")
        require(generation.length() == 2 && modalities.length() == 1 && modalities.getString(0) == "AUDIO")
        val translation = generation.getJSONObject("translationConfig")
        require(translation.length() == 2)
        require(translation.getString("targetLanguageCode") == "ru")
        require(translation.get("echoTargetLanguage") == false)
        val instruction = setup.optJSONObject("systemInstruction")
        if (setup.has("systemInstruction")) {
            requireNotNull(instruction)
            val parts = instruction.getJSONArray("parts")
            require(parts.length() == 1 && instruction.length() == 1)
            val part = parts.getJSONObject(0)
            require(part.length() == 1 && part.getString("text").length in 1..1_024)
        }
    }

    private fun stream(
        socket: WebSocket,
        reply: ReplayListener,
        pcm: ByteArray,
        step: Int,
        tailMs: Int,
        metrics: JSONObject,
    ) {
        val stream = pcm.copyOf(pcm.size + tailMs * BYTES_PER_MILLISECOND)
        val start = SystemClock.elapsedRealtimeNanos()
        reply.startAt(start)
        var offset = 0
        var enqueued = 0
        var maxSocketQueue = 0L
        var maxLateness = 0.0
        while (offset < stream.size) {
            val length = minOf(step, stream.size - offset)
            val due = start + (offset + length) * 1_000_000L / BYTES_PER_MILLISECOND
            if (reply.stoppedBy(due)) break
            maxLateness = maxOf(maxLateness, (SystemClock.elapsedRealtimeNanos() - due) / 1_000_000.0)
            val data = Base64.encodeToString(stream, offset, length, Base64.NO_WRAP)
            val audio = JSONObject().put("mimeType", "audio/pcm;rate=16000").put("data", data)
            val message = JSONObject().put("realtimeInput", JSONObject().put("audio", audio))
            if (!socket.send(message.toString())) {
                reply.fail("audio_send_rejected")
                break
            }
            offset += length
            enqueued++
            maxSocketQueue = maxOf(maxSocketQueue, socket.queueSize())
        }
        metrics.put("sent_bytes", minOf(offset, pcm.size))
        metrics.put("chunks_enqueued", enqueued)
        metrics.put("max_socket_queue_bytes", maxSocketQueue)
        metrics.put("max_send_lateness_ms", maxLateness)
        if (offset == stream.size &&
            !reply.stoppedBy(SystemClock.elapsedRealtimeNanos() + FINAL_OBSERVATION_MS * 1_000_000L)) {
            metrics.put("status", "observation_complete")
        }
    }
}
private class ReplayListener(
    private val setupJson: String,
    private val events: BufferedWriter,
    private val secret: String,
) : WebSocketListener() {
    private val setupResolved = CountDownLatch(1)
    private val terminal = CountDownLatch(1)
    private val socketClosed = CountDownLatch(1)
    @Volatile private var setupComplete = false
    @Volatile private var localClose = false
    @Volatile private var startNs = 0L
    private var failure: String? = null

    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (!webSocket.send(setupJson)) fail("setup_send_rejected")
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        receive(text)
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        receive(bytes.utf8())
    }

    @Synchronized
    private fun receive(text: String) {
        if (localClose) return
        val packet = try {
            JSONObject(text)
        } catch (_: org.json.JSONException) {
            fail("invalid_server_json")
            return
        }
        val error = packet.optJSONObject("error")
        if (error != null) {
            fail("server_error_" + error.optInt("code", 0))
            return
        }
        if (packet.has("setupComplete")) {
            setupComplete = true
            setupResolved.countDown()
            return
        }
        packet.optJSONObject("sessionResumptionUpdate")?.remove("newHandle")
        val elapsed = if (startNs == 0L) 0.0 else (SystemClock.elapsedRealtimeNanos() - startNs) / 1e9
        val record = JSONObject().put("t_s", elapsed).put("event", packet)
        try {
            events.write(record.toString().replace(secret, "[REDACTED]"))
            events.newLine()
        } catch (_: java.io.IOException) {
            fail("event_write_failed")
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        if (!localClose) fail("websocket_closed_$code")
        webSocket.close(1000, null)
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        if (!localClose) fail("websocket_closed_$code")
        socketClosed.countDown()
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        if (!localClose) fail(response?.let { "websocket_http_${it.code}" } ?: "websocket_connection_failure")
        socketClosed.countDown()
    }

    fun awaitSetup(): Boolean {
        if (!setupResolved.await(SETUP_TIMEOUT_MS, MILLISECONDS)) fail("setup_complete_timeout")
        return setupComplete && terminal.count > 0L
    }

    fun startAt(timeNs: Long) {
        startNs = timeNs
    }

    fun stoppedBy(deadlineNs: Long): Boolean {
        val waitNs = (deadlineNs - SystemClock.elapsedRealtimeNanos()).coerceAtLeast(0L)
        return terminal.await(waitNs, java.util.concurrent.TimeUnit.NANOSECONDS)
    }

    @Synchronized
    fun fail(reason: String) {
        if (failure == null) failure = reason
        setupResolved.countDown()
        terminal.countDown()
    }

    fun close(socket: WebSocket) {
        synchronized(this) { localClose = true }
        try {
            if (socket.close(1000, null)) socketClosed.await(1_000, MILLISECONDS)
        } finally {
            socket.cancel()
        }
    }

    @Synchronized
    fun completeMetrics(metrics: JSONObject) {
        metrics.put("setup_complete", setupComplete)
        failure?.let {
            metrics.put("failure", it)
            metrics.put("status", "incomplete")
        }
    }
}
