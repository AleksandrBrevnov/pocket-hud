package com.aleksandr.pockethud

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

/** Private evidence for an explicitly started debug session. No raw WebSocket envelopes or secrets. */
internal class LiveAudioBenchmark private constructor(
    val id: String,
    val directory: File,
    val wav: File?,
    val wavInfo: WavInfo?,
    val playbackMs: Long,
    val tailMs: Int,
    val chunkMs: Int,
    val profile: String,
    val instruction: String?,
    val effects: String,
    val audioSource: Int?
) {
    val originMs = SystemClock.elapsedRealtime()
    val capturedBytes = AtomicLong()
    var started = false // main thread
    @Volatile var outcome = "stopped_before_observation_end"
    private val events = File(directory, "events.jsonl").bufferedWriter()
    private val translation = RandomAccessFile(File(directory, "translation.wav"), "rw").apply {
        write(WavAudioClip.pcmHeader(0L, sampleRate = 24000))
    }
    private var audioBytes = 0L
    private var firstAudioMs: Long? = null
    private var lastAudioMs: Long? = null
    private var firstPlaybackMs: Long? = null
    private var lastPlaybackMs: Long? = null
    private var firstSignalMs: Long? = null
    private var lastSignalMs: Long? = null
    private var firstTrackSignalMs: Long? = null
    private var lastTrackSignalMs: Long? = null
    private var signalBytes = 0L
    private var startedInputMs: Long? = null
    private var evidenceFailed = false
    private var closed = false

    @Synchronized
    fun note(event: String, vararg fields: Pair<String, Any?>) {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        if (event == "input_begin") startedInputMs = now
        if (event == "playback_write") {
            if (firstPlaybackMs == null) firstPlaybackMs = now
            lastPlaybackMs = now
            val peak = fields.firstOrNull { it.first == "peak" }?.second as? Int ?: 0
            if (peak >= SIGNAL_PEAK) {
                if (firstTrackSignalMs == null) firstTrackSignalMs = now
                lastTrackSignalMs = now
            }
        }
        writeEvent(now, event, fields)
    }

    @Synchronized
    fun receivedAudio(data: ByteArray, mime: String, peak: Int) {
        if (closed || evidenceFailed) return
        val now = SystemClock.elapsedRealtime()
        if (data.size % 2 != 0 || !OUTPUT_MIME.matches(mime)) {
            writeEvent(now, "unsupported_audio", arrayOf("bytes" to data.size, "mime" to mime))
            return
        }
        try {
            translation.write(data)
            if (firstAudioMs == null) firstAudioMs = now
            lastAudioMs = now
            audioBytes += data.size
            if (peak >= SIGNAL_PEAK) {
                if (firstSignalMs == null) firstSignalMs = now
                lastSignalMs = now
                signalBytes += data.size
            }
        } catch (_: IOException) {
            evidenceFailed = true
        }
        writeEvent(now, "server_audio", arrayOf("bytes" to data.size, "peak" to peak))
    }

    private fun writeEvent(now: Long, event: String, fields: Array<out Pair<String, Any?>>) {
        if (evidenceFailed) return
        val json = JSONObject().put("event", event).put("elapsed_ms", now).put("run_ms", now - originMs)
        val input = startedInputMs
        if (input != null) json.put("input_ms", now - input)
        for ((key, value) in fields) json.put(key, value ?: JSONObject.NULL)
        try {
            events.appendLine(json.toString())
        } catch (_: IOException) {
            evidenceFailed = true
        }
    }

    @Synchronized
    fun finish(summary: JSONObject) {
        if (closed) return
        closed = true
        try {
            translation.use {
                it.seek(0)
                it.write(WavAudioClip.pcmHeader(audioBytes, sampleRate = 24000))
            }
        } catch (_: IOException) {
            evidenceFailed = true
        }
        try {
            events.close()
        } catch (_: IOException) {
            evidenceFailed = true
        }
        val inputStart = startedInputMs
        fun sinceInput(value: Long?): Any = if (inputStart != null && value != null) value - inputStart else JSONObject.NULL
        summary.put("status", outcome)
            .put("evidence_failed", evidenceFailed)
            .put("mode", if (wav == null) "microphone" else "wav")
            .put("profile", profile)
            .put("chunk_ms", if (wav == null) JSONObject.NULL else chunkMs)
            .put("effects", effects)
            .put("audio_source_override", audioSource ?: JSONObject.NULL)
            .put("input_begin_elapsed_ms", inputStart ?: JSONObject.NULL)
            .put("tail_ms", tailMs)
            .put("server_audio_bytes", audioBytes)
            .put("signal_pcm_peak_threshold", SIGNAL_PEAK)
            .put("server_signal_bytes", signalBytes)
            .put("first_server_audio_ms", sinceInput(firstAudioMs))
            .put("last_server_audio_ms", sinceInput(lastAudioMs))
            .put("first_server_signal_ms", sinceInput(firstSignalMs))
            .put("last_server_signal_ms", sinceInput(lastSignalMs))
            .put("first_track_write_ms", sinceInput(firstPlaybackMs))
            .put("last_track_write_ms", sinceInput(lastPlaybackMs))
            .put("first_track_signal_ms", sinceInput(firstTrackSignalMs))
            .put("last_track_signal_ms", sinceInput(lastTrackSignalMs))
        try {
            File(directory, "metrics.json").writeText(summary.toString(2))
            Log.i(TAG, "LIVE_BENCH_DONE id=$id status=$outcome evidence_failed=$evidenceFailed")
        } catch (_: IOException) {
            Log.e(TAG, "LIVE_BENCH_WRITE_FAILED id=$id")
        }
    }

    companion object {
        const val TAG = "PocketLiveBenchmark"
        const val EXTRA_RUN_ID = "com.aleksandr.pockethud.debug.LIVE_BENCH_ID"
        private val RUN_ID = Regex("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}")
        private val OUTPUT_MIME = Regex("(?:audio/pcm(?:;rate=24000)?)?")
        private const val MAX_RUN_MS = 1_200_000L
        // A peak above -42 dBFS flags nontrivial signal. Sample contents still require listening/ASR.
        private const val SIGNAL_PEAK = 256
        val DIAGNOSTIC_EVENTS = setOf(
            "RECORDING_START", "LIVE_INPUT_ACTUAL", "LIVE_INPUT_WAITING", "LIVE_INPUT_RECOVERY",
            "LIVE_INPUT_RECOVERY_EXHAUSTED", "BT_ROUTE_SNAPSHOT", "SOUNDCORE_PCM_HEALTH",
            "BT_OUTPUT_ACTUAL", "AUDIOTRACK_PLAYBACK_HEALTH", "AUDIOTRACK_WRITE_ERROR",
            "AUDIOTRACK_PARTIAL_WRITE", "WEBSOCKET_CONNECTING", "WEBSOCKET_OPEN",
            "RECONNECT_SUCCESS", "SETUP_TIMEOUT"
        )
        val SOURCES = mapOf(
            "recognition" to MediaRecorder.AudioSource.VOICE_RECOGNITION,
            "communication" to MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            "microphone" to MediaRecorder.AudioSource.MIC,
            "camcorder" to MediaRecorder.AudioSource.CAMCORDER,
            "unprocessed" to MediaRecorder.AudioSource.UNPROCESSED
        )

        fun validRunId(value: String): Boolean = RUN_ID.matches(value)

        fun open(context: Context, intent: Intent): LiveAudioBenchmark {
            check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
            val id = intent.getStringExtra(EXTRA_RUN_ID).orEmpty()
            require(validRunId(id)) { "invalid_run_id" }
            val root = File(context.filesDir, "live-bench")
            val mode = intent.getStringExtra("mode") ?: "wav"
            require(mode == "wav" || mode == "microphone") { "invalid_mode" }
            val wav = if (mode == "wav") File(root, "input.wav") else null
            val info = wav?.let(WavAudioClip::parseHeader)
            val playback = info?.dataSize?.div(32L)?.plus(1L) ?: intent.getIntExtra("playback_ms", 0).toLong()
            require(playback in 1L..MAX_RUN_MS) { "invalid_playback_duration" }
            val tail = intent.getIntExtra("tail_ms", 8000)
            require(tail in 0..30_000) { "invalid_tail" }
            val chunk = intent.getIntExtra("chunk_ms", 100)
            require(chunk == 20 || chunk == 40 || chunk == 60 || chunk == 100) { "invalid_chunk" }
            val profile = intent.getStringExtra("profile") ?: "baseline"
            val instruction = when (profile) {
                "baseline", "minimal" -> null
                "short" -> LiveTranslateReference.SHORT_TRANSLATION_CONTEXT
                "custom" -> File(root, "instruction.txt").let {
                    require(it.length() in 1L..8192L) { "invalid_custom_instruction" }
                    it.readText().trim().also { value -> require(value.isNotEmpty()) { "empty_custom_instruction" } }
                }
                else -> throw IllegalArgumentException("invalid_profile")
            }
            val effects = intent.getStringExtra("effects") ?: "stock"
            require(effects in setOf("stock", "raw", "ns", "agc", "aec")) { "invalid_effects" }
            val source = intent.getStringExtra("source") ?: "stock"
            val sourceOverride = if (source == "stock") null else requireNotNull(SOURCES[source]) { "invalid_source" }
            val mic = MicSource.valueOf(intent.getStringExtra(PocketService.EXTRA_MIC_SOURCE).orEmpty())
            require(wav != null || mic != MicSource.SOUNDCORE_D3200) { "use_Soundcore_SCO_for_microphone_benchmark" }
            val directory = File(root, id)
            check(root.isDirectory || root.mkdirs()) { "benchmark_storage_unavailable" }
            check(directory.mkdir()) { "run_id_already_used_or_storage_unavailable" }
            return LiveAudioBenchmark(id, directory, wav, info, playback, tail, chunk, profile, instruction, effects, sourceOverride)
        }
    }
}
