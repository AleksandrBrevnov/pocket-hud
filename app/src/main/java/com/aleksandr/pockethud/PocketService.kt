package com.aleksandr.pockethud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class MicSource {
    SMARTPHONE, // 📱 Встроенный микрофон смартфона (AudioSource.VOICE_RECOGNITION, Hardware AGC)
    BLUETOOTH,  // 🎧 Микрофон гарнитуры (VOICE_COMMUNICATION, Bluetooth SCO)
    SOUNDCORE_D3200,
    USB_C,
    SOUNDCORE_SCO;

    internal val usesBluetoothInput: Boolean
        get() = this == BLUETOOTH || this == SOUNDCORE_SCO

    internal val usesExternalAndroidInput: Boolean
        get() = usesBluetoothInput || this == USB_C

    fun resolveEngine(requested: TranslationEngine): TranslationEngine =
        if (this == SOUNDCORE_D3200 || this == USB_C || this == SOUNDCORE_SCO)
            TranslationEngine.LIVE_WEBSOCKET else requested
}

enum class TranslationEngine {
    CASCADED_REST,     // Вариант А: Continuous SpeechRecognizer (it-IT) + REST Flash + TTS (по умолчанию)
    LIVE_WEBSOCKET     // Вариант Б: Gemini Live WebSocket
}

internal class LiveInputEpoch(external: Boolean) {
    private val routeChanges = AtomicLong(0L)
    private var primingPcmVersion: Long? = null
    @Volatile private var drainedVersion: Long? = if (external) null else 0L
    @Volatile var retired = false
        private set
    val routeVersion: Long get() = routeChanges.get()
    val ready: Boolean get() = drainedVersion != null
    val canPublish: Boolean get() = !retired && drainedVersion == routeVersion

    fun noteRouteChange(): Boolean {
        routeChanges.incrementAndGet()
        return ready
    }

    @Synchronized
    fun observeDrain(samples: Int, version: Long) {
        if (retired || ready || version != routeVersion) return
        if (samples > 0) primingPcmVersion = version
        if (samples == 0 && primingPcmVersion == version) drainedVersion = version
    }

    @Synchronized
    fun retire(): Boolean {
        if (retired) return false
        retired = true
        return true
    }

    @Synchronized
    fun <T> withPcm(action: () -> T): T? = if (canPublish) action() else null
}

internal class LiveInputSignalWatchdog(startedAt: Long) {
    private var lastSignalAt = startedAt
    var hasSignal = false
        private set

    fun observe(peak: Int, now: Long): Boolean {
        if (peak != 0) {
            hasSignal = true
            lastSignalAt = now
        }
        return now - lastSignalAt >= 5_000L
    }
}

private val dialogueTurnIdCounter = AtomicLong(0L)

fun updateDialogueTurnIdCounter(maxId: Long) {
    var cur = dialogueTurnIdCounter.get()
    while (maxId >= cur) {
        if (dialogueTurnIdCounter.compareAndSet(cur, maxId + 1)) {
            break
        }
        cur = dialogueTurnIdCounter.get()
    }
}

data class DialogueTurn(
    val id: Long = dialogueTurnIdCounter.incrementAndGet(),
    var italianText: String = "",
    var russianText: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    var lastActivityTime: Long = System.currentTimeMillis(),
    var isFinalized: Boolean = false
)

/**
 * Потоковый очиститель тегов Gemini Live.
 * Буферизирует неполные теги на стыках WebSocket чанков (например, "<no " и "speech>{pause}"),
 * гарантируя 100% удаление служебных маркеров из вывода UI и уведомлений часов.
 */
class StreamingTagCleaner {
    private val buffer = StringBuilder()
    private var inThought = false

    @Synchronized
    fun clean(chunk: String): String {
        if (chunk.isEmpty()) return ""
        buffer.append(chunk)

        val output = StringBuilder()
        var i = 0
        val len = buffer.length

        while (i < len) {
            if (inThought) {
                val closeIdx = buffer.indexOf("</thought>", i, ignoreCase = true)
                if (closeIdx != -1) {
                    inThought = false
                    i = closeIdx + 10 // length of "</thought>"
                } else {
                    val keepLen = minOf(buffer.length - i, 12)
                    val remaining = buffer.substring(buffer.length - keepLen)
                    buffer.setLength(0)
                    buffer.append(remaining)
                    return sanitizeText(output.toString())
                }
            } else {
                val ch = buffer[i]
                if (ch == '<') {
                    if (buffer.startsWith("<thought>", i, ignoreCase = true) || buffer.startsWith("<thought", i, ignoreCase = true)) {
                        val closeBracket = buffer.indexOf('>', i)
                        if (closeBracket != -1) {
                            inThought = true
                            i = closeBracket + 1
                            continue
                        } else {
                            break
                        }
                    }

                    val closeBracket = buffer.indexOf('>', i)
                    if (closeBracket != -1) {
                        i = closeBracket + 1
                        continue
                    } else {
                        // Если тег не закрыт в пределах 60 символов, это не тег, а обычный символ '<'
                        if (buffer.length - i > 60) {
                            output.append(ch)
                            i++
                            continue
                        }
                        break
                    }
                } else if (ch == '{') {
                    val closeBrace = buffer.indexOf('}', i)
                    if (closeBrace != -1) {
                        i = closeBrace + 1
                        continue
                    } else {
                        // Если фигурная скобка не закрыта в пределах 30 символов, это не тег
                        if (buffer.length - i > 30) {
                            output.append(ch)
                            i++
                            continue
                        }
                        break
                    }
                } else {
                    output.append(ch)
                    i++
                }
            }
        }

        if (i < buffer.length) {
            val tail = buffer.substring(i)
            buffer.setLength(0)
            if (tail.length < 500) {
                buffer.append(tail)
            }
        } else {
            buffer.setLength(0)
        }

        return sanitizeText(output.toString())
    }

    private fun sanitizeText(str: String): String {
        var s = str.replace("<no speech detected>", "", ignoreCase = true)
        s = s.replace("<no speech>", "", ignoreCase = true)
        s = s.replace(Regex("""\s+"""), " ")
        return s.trim()
    }

    @Synchronized
    fun reset() {
        buffer.setLength(0)
        inThought = false
    }
}

class PocketService : Service() {

    // Потокобезопасный интерфейс слушателей PocketService
    interface PocketServiceListener {
        fun onStatusChanged(status: String) {}
        fun onTextReceived(text: String) {}
    }

    private val tag = "PocketHUD"
    private val TAG = "PocketHUD"
    @Volatile private var isRunning = false
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var webSocket: WebSocket? = null
    private data class ConfirmedAudioDevice(val id: Int, val key: String) {
        fun matches(device: AudioDeviceInfo): Boolean = id == device.id && key == device.liveRouteKey()
    }

    private fun AudioDeviceInfo.confirmedDevice() = ConfirmedAudioDevice(id, liveRouteKey())

    private class LiveAndroidInput(
        val record: AudioRecord, val source: MicSource, val expectedDevice: ConfirmedAudioDevice?
    ) {
        val epoch = LiveInputEpoch(source.usesExternalAndroidInput)
    }

    private inner class LiveAudioOutput(
        val track: AudioTrack,
        val selection: LiveOutputSelection,
        val usage: Int,
        preferred: AudioDeviceInfo?
    ) {
        @Volatile var expectedDevice = preferred?.confirmedDevice()
        val expectedId get() = expectedDevice?.id
        val playback = LiveOutputPlayback(track, ::muteAndFlushLiveTrack, {
            check(it.setVolume(1f) == AudioTrack.SUCCESS) { "Could not unmute the AudioTrack" }
        }, ::releaseLiveTrack)
        lateinit var worker: Thread
        var speedBoosted = false
    }

    @Volatile private var liveAndroidInput: LiveAndroidInput? = null
    @Volatile private var liveAudioOutput: LiveAudioOutput? = null
    @Volatile private var activeEngine = TranslationEngine.CASCADED_REST
    private val audioRecord get() = liveAndroidInput?.record

    // Аппаратные эффекты Android DSP
    private var hwAgc: AutomaticGainControl? = null
    private var hwNs: NoiseSuppressor? = null
    private var benchmarkAec: AcousticEchoCanceler? = null

    // Флаг готовности WebSocket сессии к приему аудио (защита от отправки до setupComplete)
    private val liveSocketGate = LiveSocketGate<WebSocket>()
    @Volatile private var isSetupComplete = false
        set(value) {
            field = value
            if (!value) liveSocketGate.pause()
        }
    @Volatile private var liveArchive: PcmArchive? = null
    private var archiveSegment = 0

    // Таймер Watchdog для ожидания setupComplete от Google Live (защита от зависания сессии)
    private var setupWatchdogRunnable: Runnable? = null

    // Задача отложенного переподключения при ротации сессии (code=1000)
    private var sessionRotationRunnable: Runnable? = null

    // Задача отложенного переподключения при сбое сети
    private var reconnectRunnable: Runnable? = null

    // Флаг ожидания завершения фразы перед ротацией (Speech-Aware Graceful Rotation)
    @Volatile private var isRotationPending = false

    // Активная карточка диалога (Single Active Card) и стриминг перевода
    @Volatile private var activeDialogueTurn: DialogueTurn? = null
    @Volatile private var activeTranslationTurnId: Long? = null

    // Очереди и байты для Audio Latency Drift Catch-Up (24 кГц 16-бит mono = 48000 байт/сек)
    private val audioPlaybackChunksEnqueued = AtomicLong(0L)
    private val audioPlaybackBytesEnqueued = AtomicLong(0L)
    private val audioPlaybackChunksWritten = AtomicLong(0L)
    private val audioPlaybackBytesWritten = AtomicLong(0L)
    private val audioPlaybackWriteErrors = AtomicLong(0L)
    private val audioPlaybackSilentChunks = AtomicLong(0L)
    @Volatile private var audioPlaybackLastWriteResult = 0
    @Volatile private var audioPlaybackLastPcmPeak = 0
    @Volatile private var forceSpeakerOutput = false

    // Задача отложенного закрытия при сигнале goAway
    private var goAwayRunnable: Runnable? = null

    // Потоковые очистители неполных тегов
    private val inputTagCleaner = StreamingTagCleaner()
    private val outputTagCleaner = StreamingTagCleaner()

    // Флаг ожидания перевода для зафиксированной входной речи (для детекции TRANSLATION_EMPTY)
    @Volatile private var hasPendingTranslation = false
    @Volatile private var currentTurnInputSpeech: String? = null

    // Потоки
    private var recordThread: Thread? = null
    private var sendThread: Thread? = null
    @Volatile private var liveBenchmark: LiveAudioBenchmark? = null
    private var benchmarkReplayThread: Thread? = null
    private data class BenchmarkDialogueState(
        val turns: List<DialogueTurn>, val italian: String, val russian: String, val diagnostics: String
    )
    private var benchmarkPreviousDialogue: BenchmarkDialogueState? = null

    // Очереди: захват микрофона и воспроизведение аудио
    private data class LiveInputChunk(val source: MicSource, val pcm: ByteArray, val capture: LiveAndroidInput?, val sequence: Long, val queuedAtMs: Long)

    private val audioSendQueue = LinkedBlockingQueue<LiveInputChunk>(60)
    // Service-lifetime counters. An accepted WebSocket send is not a server ACK.
    private val livePcmSequence = AtomicLong(0L)
    private val livePcmOfferedBytes = AtomicLong(0L)
    private val livePcmOverflowBytes = AtomicLong(0L)
    private val livePcmClearedBytes = AtomicLong(0L)
    private val livePcmNotSentBytes = AtomicLong(0L)
    private val livePcmAcceptedBytes = AtomicLong(0L)
    private val livePcmRejectedChunks = AtomicLong(0L)
    private val livePcmMaxQueueDelayMs = AtomicLong(0L)

    private fun clearLivePcmQueue() {
        val discarded = ArrayList<LiveInputChunk>()
        audioSendQueue.drainTo(discarded)
        for (chunk in discarded) livePcmClearedBytes.addAndGet(chunk.pcm.size.toLong())
    }

    private fun livePcmDiagnostics(): String =
        "offeredBytes=${livePcmOfferedBytes.get()} acceptedBytes=${livePcmAcceptedBytes.get()} " +
            "overflowBytes=${livePcmOverflowBytes.get()} clearedBytes=${livePcmClearedBytes.get()} " +
            "notSentBytes=${livePcmNotSentBytes.get()} rejectedChunks=${livePcmRejectedChunks.get()} " +
            "lastSequence=${livePcmSequence.get()} maxQueueDelayMs=${livePcmMaxQueueDelayMs.get()} " +
            "queuedChunks=${audioSendQueue.size}"
    @Volatile private var foregroundSource = MicSource.SMARTPHONE
    @Volatile private var d3200Epoch = 0
    private var d3200Attempt = -1
    private var d3200Input: D3200BleInput? = null
    private val d3200PcmSent = AtomicLong(0L)
    private val d3200PcmDropped = AtomicLong(0L)
    @Volatile private var d3200Status = ""

    // Телеметрия и сводка диагностики (Volatile для потокобезопасности между потоками mic, send, okhttp и UI)
    @Volatile private var chunksSent = 0L
    @Volatile private var bytesSent = 0L
    @Volatile private var micPeakAmplitude = 0 // 0..100%
    @Volatile private var sessionMaxAmplitude = 0
    @Volatile private var lastAudioReadResult = 0
    @Volatile private var audioReadErrors = 0L
    @Volatile private var serverMessagesReceived = 0L
    @Volatile private var serverAudioChunksReceived = 0L
    @Volatile private var serverTextChunksReceived = 0L
    @Volatile private var lastServerText = ""
    @Volatile private var lastRecognizedInput = ""
    @Volatile private var lastError: String? = null
    @Volatile private var connectionState = "DISCONNECTED"
    @Volatile private var activeAudioSource = "NONE"
    @Volatile private var serviceStartTime = 0L
    private val recentTranslations = StringBuilder()

    // Состояние переподключения и троттлинга
    @Volatile private var activeApiKey: String = ""
    @Volatile private var reconnectAttempts = 0
    private val maxReconnectAttempts = 5
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioRoutingThread = HandlerThread("PocketHUD-AudioRouting")
    private lateinit var audioRoutingHandler: Handler

    // Строгий троттлинг обновлений уведомлений для часов Xiaomi Watch 2 (Wear OS 5):
    // не чаще 1 раза в 2.5–3.0 секунды или на границах предложений (. ! ?)
    @Volatile private var lastNotificationTime = 0L
    @Volatile private var pendingNotificationLatest: String? = null
    @Volatile private var pendingNotificationHistory: String? = null
    @Volatile private var lastPostedSubtitleText: String = ""
    @Volatile private var lastPostedSubtitleHistory: String = ""
    private val notificationFlushRunnable = Runnable { flushPendingNotification() }
    private val simulIdleRunnable = Runnable { finalizeCurrentTurn() }

    // Option A: Continuous Speech Recognition & REST Translation & TTS
    private var speechRecognizer: SpeechRecognizer? = null
    private var recognizerIntent: Intent? = null
    @Volatile private var isRecognitionPaused = false
    @Volatile private var isAsrStarting = false
    @Volatile private var isAsrListening = false
    @Volatile private var consecutiveSpeechErrors = 0
    @Volatile private var lastSpeechRecognitionError = 0

    // Debounce & Phrase Merging (Anti-Fragmentation)
    private val speechDebounceHandler = Handler(Looper.getMainLooper())
    private var pendingDebounceRunnable: Runnable? = null
    private val pendingPhraseBuilder = StringBuilder()
    private var pendingPhraseTurnId: Long? = null
    private var lastSpeechArrivalTime = 0L

    private var tts: TextToSpeech? = null
    @Volatile private var isTtsInitialized = false
    @Volatile private var isTtsSpeaking = false
    private val ttsWatchdogRunnable = Runnable {
        if (isTtsSpeaking) {
            Log.w(tag, "TTS Watchdog: сброс зависшего флага isTtsSpeaking")
            isTtsSpeaking = false
            if (isRunning && selectedEngine == TranslationEngine.CASCADED_REST) {
                if (isRecognitionPaused) {
                    resumeRecognition()
                } else if (!isAsrListening && !isAsrStarting) {
                    startListeningSafe()
                }
            }
        }
    }

    @Volatile private var activeRestModel: String = "gemini-3.5-flash-lite"
    private val spokenTurnIds = java.util.Collections.synchronizedSet(HashSet<Long>())

    private val restHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val logDateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    companion object {
        const val TAG = "PocketHUD"
        const val CHANNEL_SERVICE_ID = "pocket_hud_service_v2"
        const val CHANNEL_SUBTITLES_ID = "pocket_hud_subtitles_v2"
        const val NOTIFICATION_ID = 1001
        const val SUBTITLE_NOTIFICATION_ID = 1002
        const val SIMUL_IDLE_DELAY_MS = 3500L

        const val EXTRA_API_KEY = "extra_api_key"
        const val EXTRA_IS_MUTED = "extra_is_muted"
        const val EXTRA_MIC_SOURCE = "extra_mic_source"
        const val EXTRA_TRANSLATION_ENGINE = "extra_translation_engine"
        const val EXTRA_REST_MODEL = "extra_rest_model"
        const val EXTRA_TTS_MODE = "extra_tts_mode"

        // Wear OS / Xiaomi Watch 2 Companion Control Actions
        const val ACTION_TOGGLE_MUTE = "com.aleksandr.pockethud.ACTION_TOGGLE_MUTE"
        const val ACTION_SWITCH_MIC = "com.aleksandr.pockethud.ACTION_SWITCH_MIC"
        const val ACTION_CLEAR_SUBTITLES = "com.aleksandr.pockethud.ACTION_CLEAR_SUBTITLES"
        const val ACTION_STOP_SERVICE = "com.aleksandr.pockethud.ACTION_STOP_SERVICE"
        const val ACTION_SWITCH_ENGINE = "com.aleksandr.pockethud.ACTION_SWITCH_ENGINE"
        const val ACTION_SWITCH_TTS_MODE = "com.aleksandr.pockethud.ACTION_SWITCH_TTS_MODE"

        val REST_FLASH_MODELS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash",
            "gemini-flash-latest"
        )

        @Volatile
        var isServiceActive = false

        @Volatile
        var selectedEngine: TranslationEngine = TranslationEngine.CASCADED_REST
            set(value) {
                if (field == value) return
                val allowed = selectedMicSource.resolveEngine(value)
                if (field == allowed) return
                field = allowed
                currentInstance?.applyEngineChange(allowed)
            }

        @Volatile
        var selectedRestModel: String = "gemini-3.5-flash-lite"
            set(value) {
                field = value
                currentInstance?.applyRestModelChange(value)
            }

        @Volatile
        var isAudioMuted: Boolean = false
            set(value) {
                field = value
                currentInstance?.applyMuteState(value)
            }

        @Volatile
        var selectedMicSource: MicSource = MicSource.SMARTPHONE
            set(value) {
                if (field == value) return
                field = value
                selectedEngine = value.resolveEngine(selectedEngine)
                currentInstance?.applyMicSourceChange(value)
            }

        @Volatile
        internal var selectedLiveOutput = LiveOutputSelection()
            set(value) {
                if (field == value) return
                field = value
                currentInstance?.applyLiveOutputChange(value)
            }

        internal fun confirmLiveMicSelection(source: MicSource) {
            currentInstance?.confirmAndroidInputSelection(source)
        }

        internal fun stopLiveBenchmark(runId: String) {
            val service = currentInstance ?: return
            val benchmark = service.liveBenchmark ?: return
            if (benchmark.id != runId) return
            service.mainHandler.post {
                if (service.liveBenchmark === benchmark) {
                    benchmark.outcome = "automation_cancelled"
                    service.stopSelf()
                }
            }
        }

        @Volatile
        var selectedTtsMode: TtsMode = TtsMode.GIST_ONLY
            set(value) {
                field = value
                currentInstance?.applyTtsModeChange(value)
            }

        // Потокобезопасный реестр слушателей PocketService
        private val listeners = java.util.concurrent.CopyOnWriteArrayList<PocketServiceListener>()

        fun addListener(listener: PocketServiceListener) {
            if (!listeners.contains(listener)) {
                listeners.add(listener)
            }
        }

        fun removeListener(listener: PocketServiceListener) {
            listeners.remove(listener)
        }

        fun notifyStatusChanged(status: String) {
            onStatusChanged?.invoke(status)
            for (listener in listeners) {
                try {
                    listener.onStatusChanged(status)
                } catch (e: Throwable) {
                    Log.e(TAG, "Error in listener onStatusChanged: ${e.message}")
                }
            }
        }

        fun notifyTextReceived(text: String) {
            onTextReceived?.invoke(text)
            for (listener in listeners) {
                try {
                    listener.onTextReceived(text)
                } catch (e: Throwable) {
                    Log.e(TAG, "Error in listener onTextReceived: ${e.message}")
                }
            }
        }

        // Коллбэки в UI (Volatile для потокобезопасности: устанавливаются в UI-потоке, вызываются из OkHttp)
        @Volatile var onStatusChanged: ((String) -> Unit)? = null
        @Volatile var onTextReceived: ((String) -> Unit)? = null
        @Volatile var onInputTextReceived: ((String) -> Unit)? = null
        @Volatile var onDialogueTurnUpdated: ((turnIndex: Int, turn: DialogueTurn, isNew: Boolean) -> Unit)? = null
        @Volatile var onTelemetryUpdated: ((micAmp: Int, chunks: Long, responses: Long) -> Unit)? = null
        @Volatile var onMuteStateChanged: ((Boolean) -> Unit)? = null
        @Volatile var onMicSourceChanged: ((MicSource) -> Unit)? = null
        @Volatile var onEngineChanged: ((TranslationEngine) -> Unit)? = null
        @Volatile var onRestModelChanged: ((String) -> Unit)? = null
        @Volatile var onTtsModeChanged: ((TtsMode) -> Unit)? = null

        // Диалог текущей сессии (Google Translate Conversation Mode)
        private val sessionDialogueTurns = ArrayList<DialogueTurn>()

        fun getSessionDialogueTurns(): List<DialogueTurn> {
            synchronized(sessionDialogueTurns) {
                return sessionDialogueTurns.map { it.copy() }
            }
        }

        fun clearDialogueTurns(context: Context? = null) {
            if (context != null) {
                // Перед очисткой экрана архивируем сессию в историю, чтобы ничего не потерялось
                synchronized(sessionDialogueTurns) {
                    DialogueHistoryManager.saveSession(context, sessionDialogueTurns)
                }
            }
            synchronized(sessionDialogueTurns) {
                sessionDialogueTurns.clear()
            }
            context?.let { DialogueHistoryManager.clearCurrentSessionCache(it) }
            currentInstance?.clearActiveDialogueTurn()
        }

        fun restoreDialogueTurns(turns: List<DialogueTurn>) {
            synchronized(sessionDialogueTurns) {
                sessionDialogueTurns.clear()
                sessionDialogueTurns.addAll(turns)
                val maxId = turns.maxOfOrNull { it.id } ?: 0L
                updateDialogueTurnIdCounter(maxId)
            }
            synchronized(sessionItalianBuilder) {
                sessionItalianBuilder.setLength(0)
                for (t in turns) {
                    if (t.italianText.isNotBlank()) appendToSessionBuilder(sessionItalianBuilder, t.italianText)
                }
            }
            synchronized(sessionRussianBuilder) {
                sessionRussianBuilder.setLength(0)
                for (t in turns) {
                    if (t.russianText.isNotBlank()) appendToSessionBuilder(sessionRussianBuilder, t.russianText)
                }
            }
            currentInstance?.clearActiveDialogueTurn()
        }

        // Буферы текущей активной сессии для восстановления в UI при разблокировке экрана
        private const val MAX_SESSION_BUILDER_LENGTH = 30000
        private val sessionItalianBuilder = StringBuilder()
        private val sessionRussianBuilder = StringBuilder()

        fun getSessionItalianText(): String = synchronized(sessionItalianBuilder) { sessionItalianBuilder.toString() }
        fun getSessionRussianText(): String = synchronized(sessionRussianBuilder) { sessionRussianBuilder.toString() }
        fun clearSessionTexts() {
            synchronized(sessionItalianBuilder) { sessionItalianBuilder.setLength(0) }
            synchronized(sessionRussianBuilder) { sessionRussianBuilder.setLength(0) }
            synchronized(sessionDialogueTurns) { sessionDialogueTurns.clear() }
        }
        fun clearItalianSessionText() {
            synchronized(sessionItalianBuilder) { sessionItalianBuilder.setLength(0) }
        }
        fun clearRussianSessionText() {
            synchronized(sessionRussianBuilder) { sessionRussianBuilder.setLength(0) }
        }

        fun appendToSessionBuilder(builder: StringBuilder, text: String) {
            synchronized(builder) {
                if (builder.isNotEmpty() && !builder.endsWith(" ") && !text.startsWith(" ")) {
                    builder.append(" ")
                }
                builder.append(text)
                if (builder.length > MAX_SESSION_BUILDER_LENGTH) {
                    val cutIndex = builder.indexOf(" ", builder.length - 20000)
                    if (cutIndex != -1) {
                        builder.delete(0, cutIndex + 1)
                    } else {
                        builder.delete(0, builder.length - 20000)
                    }
                }
            }
        }

        @Volatile
        var currentInstance: PocketService? = null

        @Volatile
        var lastDiagnosticSnapshot: String = ""

        fun getLogFile(context: Context): File {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            return File(dir, "pocket_hud_session.log")
        }

        fun getD3200LogFile(context: Context): File {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            return File(dir, "pockethud-soundcore.log")
        }

        fun getDiagnosticSummary(): String {
            val inst = currentInstance
            if (inst != null) {
                val snapshot = inst.buildDiagnosticSnapshot()
                lastDiagnosticSnapshot = snapshot
                return snapshot
            }
            if (lastDiagnosticSnapshot.isNotBlank()) {
                return lastDiagnosticSnapshot
            }
            return "=== POCKET HUD СВОДКА ДИАГНОСТИКИ ===\nВерсия: v1.0.46\nСтатус: СЕРВИС ОСТАНОВЛЕН (Сессия ещё не запускалась)\nДвижок: $selectedEngine (REST модель: $selectedRestModel)\nРежим микрофона: $selectedMicSource\nРежим звука: ${if (isAudioMuted) "🔇 ВЫКЛЮЧЕН" else "🔊 ВКЛЮЧЕН"}\n======================================"
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioRoutingThread.start()
        audioRoutingHandler = Handler(audioRoutingThread.looper)
        currentInstance = this
        getSystemService(AudioManager::class.java)?.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        createNotificationChannels()
        logEvent("SERVICE_CREATE")
        try {
            LocalTranslateManager.initialize(this)
        } catch (e: Exception) {
            Log.w(tag, "Ошибка инициализации LocalTranslateManager: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action != null) {
            if (!isRunning && action != ACTION_STOP_SERVICE) {
                stopSelf()
                return START_NOT_STICKY
            }
            when (action) {
                ACTION_TOGGLE_MUTE -> {
                    isAudioMuted = !isAudioMuted
                    triggerWearHapticFeedback()
                    logEvent("WEAR_ACTION_TOGGLE_MUTE", "(isMuted=$isAudioMuted)")
                    onMuteStateChanged?.invoke(isAudioMuted)
                    return START_STICKY
                }
                ACTION_SWITCH_MIC -> {
                    val nextSource = if (selectedMicSource == MicSource.SMARTPHONE) MicSource.BLUETOOTH else MicSource.SMARTPHONE
                    triggerWearHapticFeedback()
                    logEvent("WEAR_ACTION_SWITCH_MIC", "(nextSource=$nextSource)")
                    selectedMicSource = nextSource
                    onMicSourceChanged?.invoke(nextSource)
                    return START_STICKY
                }
                ACTION_SWITCH_ENGINE -> {
                    val nextEngine = if (selectedEngine == TranslationEngine.CASCADED_REST) {
                        TranslationEngine.LIVE_WEBSOCKET
                    } else {
                        TranslationEngine.CASCADED_REST
                    }
                    triggerWearHapticFeedback()
                    logEvent("WEAR_ACTION_SWITCH_ENGINE", "(nextEngine=$nextEngine)")
                    selectedEngine = nextEngine
                    onEngineChanged?.invoke(selectedEngine)
                    return START_STICKY
                }
                ACTION_SWITCH_TTS_MODE -> {
                    val nextMode = when (selectedTtsMode) {
                        TtsMode.GIST_ONLY -> TtsMode.FULL_PHRASE
                        TtsMode.FULL_PHRASE -> TtsMode.MUTED
                        TtsMode.MUTED -> TtsMode.GIST_ONLY
                    }
                    triggerWearHapticFeedback()
                    logEvent("WEAR_ACTION_SWITCH_TTS_MODE", "(nextMode=$nextMode)")
                    selectedTtsMode = nextMode
                    onTtsModeChanged?.invoke(nextMode)
                    return START_STICKY
                }
                ACTION_CLEAR_SUBTITLES -> {
                    triggerWearHapticFeedback()
                    logEvent("WEAR_ACTION_CLEAR_SUBTITLES")
                    finalizeCurrentTurn()
                    mainHandler.removeCallbacks(notificationFlushRunnable)
                    pendingNotificationLatest = null
                    pendingNotificationHistory = null
                    recentTranslations.setLength(0)
                    lastPostedSubtitleText = "🧹 Экран очищен"
                    lastPostedSubtitleHistory = "Субтитры очищены. Ожидание новой реплики собеседника..."
                    updateOngoingNotification(
                        lastPostedSubtitleText,
                        lastPostedSubtitleHistory
                    )
                    return START_STICKY
                }
                ACTION_STOP_SERVICE -> {
                    logD3200("stop_service_intent reason=wearable_action")
                    triggerWearHapticFeedback()
                    logEvent("WEAR_ACTION_STOP_SERVICE")
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }

        val apiKey = intent?.getStringExtra(EXTRA_API_KEY) ?: ""
        if (apiKey.isBlank()) {
            if (isRunning) {
                return START_STICKY
            }
            notifyStatusChanged("🔴 Ошибка: API ключ пуст")
            stopSelf()
            return START_NOT_STICKY
        }
        val benchmarkRequested = intent?.hasExtra(LiveAudioBenchmark.EXTRA_RUN_ID) == true
        if (isRunning && (benchmarkRequested || liveBenchmark != null)) return START_NOT_STICKY
        if (benchmarkRequested && intent != null) {
            try {
                liveBenchmark = LiveAudioBenchmark.open(this, intent)
                benchmarkPreviousDialogue = BenchmarkDialogueState(
                    getSessionDialogueTurns(), getSessionItalianText(), getSessionRussianText(), lastDiagnosticSnapshot
                )
            } catch (error: Exception) {
                val id = intent.getStringExtra(LiveAudioBenchmark.EXTRA_RUN_ID)
                    ?.takeIf(LiveAudioBenchmark::validRunId) ?: "invalid"
                Log.e(LiveAudioBenchmark.TAG, "LIVE_BENCH_REJECTED id=$id reason=${error.javaClass.simpleName}")
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val startMuted = intent?.getBooleanExtra(EXTRA_IS_MUTED, isAudioMuted) ?: isAudioMuted
        isAudioMuted = startMuted
        selectedLiveOutput = LiveOutputSelection.load(this)

        val micExtra = intent?.getStringExtra(EXTRA_MIC_SOURCE)
        if (micExtra != null) {
            selectedMicSource = try {
                MicSource.valueOf(micExtra)
            } catch (e: Exception) {
                MicSource.BLUETOOTH
            }
        }

        val engineExtra = intent?.getStringExtra(EXTRA_TRANSLATION_ENGINE)
        if (engineExtra != null) {
            selectedEngine = try {
                TranslationEngine.valueOf(engineExtra)
            } catch (e: Exception) {
                TranslationEngine.CASCADED_REST
            }
        }

        val restModelExtra = intent?.getStringExtra(EXTRA_REST_MODEL)
        val validRestModel = if (!restModelExtra.isNullOrBlank() && restModelExtra in REST_FLASH_MODELS) {
            restModelExtra
        } else {
            "gemini-3.5-flash-lite"
        }
        selectedRestModel = validRestModel
        activeRestModel = validRestModel

        val ttsModeExtra = intent?.getStringExtra(EXTRA_TTS_MODE)
        if (ttsModeExtra != null) {
            selectedTtsMode = try {
                TtsMode.valueOf(ttsModeExtra)
            } catch (e: Exception) {
                TtsMode.GIST_ONLY
            }
        }

        if (isRunning) return START_STICKY
        activeApiKey = apiKey
        reconnectAttempts = 0
        currentInstance = this
        clearSessionTexts()
        serviceStartTime = System.currentTimeMillis()
        forceSpeakerOutput = false
        privateOutputRequired = false
        connectionState = "STARTING"

        logEvent("SERVICE_START", "(version=${installedAppVersion()}, engine=$selectedEngine, mic=$selectedMicSource, isAudioMuted=$isAudioMuted)")

        val notification = buildNotification("Карманный суфлёр активен (экран можно выключить)")
        try {
            promoteForMicSource(notification, selectedMicSource)
        } catch (e: Exception) {
            Log.e(tag, "Ошибка запуска startForeground (Android 14 FGS restriction): ${e.message}", e)
            logEvent("START_FOREGROUND_EXCEPTION", "${e.message}")
            isServiceActive = false
            notifyStatusChanged("🔴 Ошибка запуска в фоне (Android 14). Откройте экран приложения.")
            try {
                val actIntent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(actIntent)
            } catch (actEx: Exception) {
                Log.e(tag, "Не удалось открыть MainActivity при ошибке FGS: ${actEx.message}")
            }
            stopSelf()
            return START_NOT_STICKY
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketHUD::WakeLock").apply {
            acquire(24 * 60 * 60 * 1000L)
        }

        isRunning = true
        isServiceActive = true
        liveBenchmark?.let { benchmark ->
            scheduleBenchmark(benchmark, 30_000L) {
                if (!benchmark.started) {
                    benchmark.outcome = "capture_not_started"
                    stopSelf()
                }
            }
        }

        // Only Live archives its existing PCM stream; no independent microphone recorder.
        foregroundSource = selectedMicSource
        activeEngine = selectedEngine
        logEvent("AUDIO_ARCHIVE_POLICY", "live=shared_pcm_wav, cascaded=not_recorded, soundcore=device_recording")

        if (activeEngine == TranslationEngine.CASCADED_REST) {
            // Немедленно выводим карточку субтитров для часов Xiaomi Watch 2 (Wear OS 5)
            updateOngoingNotification(
                "⚡ Подключение...",
                "PocketHUD v1.0.46 активен (Каскадный ASR + REST Flash). Слушаю итальянскую речь..."
            )
            notifyStatusChanged("⚡ Каскадный режим активен (ASR + REST Flash)")
            setupAudioRouting()
            initTts()
            initSpeechRecognizer()
            startListeningSafe()
        } else {
            // Немедленно выводим карточку субтитров для часов Xiaomi Watch 2 (Wear OS 5)
            updateOngoingNotification(
                "🔵 Подключение...",
                "PocketHUD v1.0.46 активен. Ожидание подключения к Gemini Live API..."
            )
            setupAudioRouting()
            notifyStatusChanged("🔵 Подключение к Google Gemini Live API...")
            initAudioOutput()
            connectWebSocket(apiKey)
        }

        return START_NOT_STICKY
    }

    @Synchronized
    fun logEvent(event: String, details: String = "") {
        liveBenchmark?.let { benchmark ->
            if (event in LiveAudioBenchmark.DIAGNOSTIC_EVENTS) {
                benchmark.note("diagnostic", "name" to event, "details" to details)
            }
        }
        try {
            val timestamp = logDateFormat.format(Date())
            val line = if (details.isBlank()) "[$timestamp] $event\n" else "[$timestamp] $event $details\n"
            val benchmark = liveBenchmark
            val file = benchmark?.let { File(it.directory, "service.log") } ?: getLogFile(this)

            // Защита от переполнения: ротация при размере > 3 МБ
            if (file.exists() && file.length() > 3 * 1024 * 1024L) {
                val oldFile = File(file.parentFile, if (benchmark == null) "pocket_hud_session.old.log" else "service.old.log")
                if (oldFile.exists()) oldFile.delete()
                file.renameTo(oldFile)
            }

            file.appendText(line, Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(tag, "Ошибка записи лога: ${e.message}")
        }
    }

    fun applyMuteState(muted: Boolean) {
        logEvent("MUTE_STATE_CHANGED", "(isMuted=$muted)")
        if (activeEngine == TranslationEngine.CASCADED_REST) {
            if (muted) {
                try {
                    tts?.stop()
                } catch (e: Exception) {}
                isTtsSpeaking = false
                resumeRecognition()
            }
        } else {
            val output = liveAudioOutput
            if (muted && output != null) resetLivePlayback(output)
        }

        // Обновляем текст постоянного сервиса при переключении звука
        try {
            val nm = getSystemService(NotificationManager::class.java)
            val modeStr = if (muted) "Карманный суфлёр (🔇 Режим только субтитров)" else "Карманный суфлёр (🔊 Звук в наушник)"
            val updatedFg = buildNotification(modeStr)
            nm?.notify(NOTIFICATION_ID, updatedFg)
            if (lastPostedSubtitleText.isNotBlank()) {
                updateOngoingNotification(lastPostedSubtitleText, lastPostedSubtitleHistory)
            }
        } catch (e: Exception) {
            Log.w(tag, "Ошибка обновления уведомления при смене mute: ${e.message}")
        }
    }

    private fun promoteForMicSource(notification: Notification, source: MicSource) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                if (source == MicSource.SOUNDCORE_D3200) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    fun applyMicSourceChange(newSource: MicSource) {
        if (!isRunning) return
        mainHandler.post {
            if (!isRunning || selectedMicSource != newSource || foregroundSource == newSource) return@post
            val previous = foregroundSource
            try {
                promoteForMicSource(buildNotification("Карманный суфлёр активен"), newSource)
            } catch (error: SecurityException) {
                logEvent("MIC_FGS_PERMISSION", error.javaClass.simpleName)
                selectedMicSource = previous
                onMicSourceChanged?.invoke(previous)
                notifyStatusChanged("Проверь разрешения микрофона и Bluetooth")
                return@post
            }
            foregroundSource = newSource
            liveInputDeviceKey = null
            inputCommunicationDeviceKey = null
            logEvent("MIC_SOURCE_CHANGE", "from=$previous to=$newSource")
            forceSpeakerOutput = false
            if (activeEngine == TranslationEngine.CASCADED_REST) {
                setupAudioRouting()
                restartSpeechRecognizer()
            } else {
                stopD3200("microphone_source_change")
                stopAndroidCapture()
                clearLivePcmQueue()
                if (newSource == MicSource.SOUNDCORE_D3200) stopLiveArchive()
                stopLiveOutput()
                setupAudioRouting()
                outputRecoveryAttempts = 0
                initAudioOutput()
                if (isSetupComplete) startRecording()
            }
            if (lastPostedSubtitleText.isNotBlank()) {
                updateOngoingNotification(lastPostedSubtitleText, lastPostedSubtitleHistory)
            }
        }
    }

    private fun applyLiveOutputChange(selection: LiveOutputSelection) {
        mainHandler.post {
            if (!isLiveEngineActive() || selectedLiveOutput != selection ||
                liveAudioOutput?.selection == selection) return@post
            logEvent("LIVE_OUTPUT_SELECTION", selection.route.name)
            stopLiveOutput()
            forceSpeakerOutput = false
            outputRecoveryAttempts = 0
            initAudioOutput()
        }
    }

    private fun confirmAndroidInputSelection(source: MicSource) {
        mainHandler.post {
            if (!isLiveEngineActive() || !source.usesExternalAndroidInput ||
                selectedMicSource != source || foregroundSource != source) return@post
            stopAndroidCapture()
            liveInputDeviceKey = null
            inputCommunicationDeviceKey = null
            setupAudioRouting()
            refreshLiveOutputRoute()
            startRecording()
        }
    }

    @Synchronized
    private fun logD3200(event: String) {
        try {
            val time = logDateFormat.format(Date())
            val file = liveBenchmark?.let { File(it.directory, "d3200.log") } ?: getD3200LogFile(this)
            file.appendText("[$time] $event\n", Charsets.UTF_8)
        } catch (error: java.io.IOException) {
            Log.w(tag, "Не удалось записать диагностику D3200", error)
        }
    }

    private fun installedAppVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull() ?: "unknown"

    private fun startD3200() {
        if (d3200Input != null || d3200Attempt == d3200Epoch) return
        val epoch = d3200Epoch
        d3200Attempt = epoch
        d3200PcmSent.set(0)
        d3200PcmDropped.set(0)
        logD3200("--- START PocketHUD ${installedAppVersion()} ---")
        activeAudioSource = "Soundcore Work BLE"
        d3200Input = D3200BleInput(applicationContext, { status ->
            if (d3200Epoch == epoch && isRunning) {
                d3200Status = status
                notifyStatusChanged("📡 Soundcore Work · $status")
            }
        }, { bytes ->
            d3200Epoch == epoch && offerLivePcm(MicSource.SOUNDCORE_D3200, bytes)
        }, {
            mainHandler.post {
                d3200Input = null
                logD3200("closed pcmSentToGemini=${d3200PcmSent.get()} queueDrops=${d3200PcmDropped.get()}")
                if (d3200Epoch != epoch && selectedMicSource == MicSource.SOUNDCORE_D3200) startRecording()
            }
        }, ::logD3200).also { it.start() }
    }

    private fun stopD3200(reason: String) {
        val active = d3200Input != null
        logD3200("stop_d3200_requested reason=$reason epoch=$d3200Epoch active=$active " +
            "running=$isRunning engine=$selectedEngine mic=$selectedMicSource " +
            "socket=$connectionState setup=$isSetupComplete")
        d3200Epoch++
        d3200Input?.stop()
    }

    private fun stopAndroidCapture() {
        val thread = recordThread
        val input = liveAndroidInput
        val capture = input?.record
        recordThread = null
        if (input != null) {
            synchronized(input.epoch) {
                input.epoch.retire()
                liveAndroidInput = null
                clearLivePcmQueue()
            }
            if (input.source.usesExternalAndroidInput) {
                capture?.removeOnRoutingChangedListener(liveInputRoutingListener)
            }
        }
        thread?.interrupt()
        runCatching { capture?.stop() }.onFailure { Log.w(tag, "Ошибка остановки AudioRecord", it) }
        try {
            thread?.join(500)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        releaseHardwareEffects()
        runCatching { capture?.release() }.onFailure { Log.w(tag, "Ошибка освобождения AudioRecord", it) }
    }

    private fun stopLiveOutput() {
        val output = liveAudioOutput ?: return
        liveAudioOutput = null
        output.playback.close()
        output.worker.interrupt()
    }

    private fun muteAndFlushLiveTrack(track: AudioTrack) {
        runCatching { track.setVolume(0f) }.onFailure { Log.w(tag, "Ошибка отключения AudioTrack", it) }
        runCatching { track.pause() }.onFailure { Log.w(tag, "Ошибка паузы AudioTrack", it) }
        runCatching { track.flush() }.onFailure { Log.w(tag, "Ошибка очистки AudioTrack", it) }
    }

    private fun releaseLiveTrack(track: AudioTrack) {
        runCatching { track.removeOnRoutingChangedListener(liveOutputRoutingListener) }
            .onFailure { Log.w(tag, "Ошибка отключения AudioRouting", it) }
        runCatching { track.stop() }.onFailure { Log.w(tag, "Ошибка остановки AudioTrack", it) }
        runCatching { track.release() }.onFailure { Log.w(tag, "Ошибка освобождения AudioTrack", it) }
    }

    private fun triggerFailureHaptic() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vibratorManager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                val vibrator = vibratorManager?.defaultVibrator
                vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 200, 100, 200), -1))
            } else {
                @Suppress("DEPRECATION")
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                @Suppress("DEPRECATION")
                vibrator?.vibrate(longArrayOf(0, 200, 100, 200), -1)
            }
        } catch (e: Exception) {
            Log.w(tag, "Не удалось выполнить виброотклик: ${e.message}")
        }
    }

    private fun triggerWearHapticFeedback() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v?.vibrate(35)
                }
            }
        } catch (e: Exception) {
            // Ignore haptic errors
        }
    }

    private fun cleanServerTags(raw: String): String {
        return outputTagCleaner.clean(raw)
    }

    private val ABBREVIATIONS = setOf(
        "sig.", "dott.", "prof.", "ing.", "avv.", "ecc.", "etc.", "e.g.", "i.e.",
        "т.д.", "т.п.", "г.", "руб.", "ул.", "д.", "кв.", "стр.", "корп."
    )

    private fun isSentenceEnding(text: String): Boolean {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return false
        val s = trimmed.trimEnd('"', '\'', '»', '«', ')', ']', '}', '”', '’')
        if (s.isEmpty()) return false

        // Многоточие (...) или знак эллипсиса (…) — это пауза размышления / заминка, а не завершение мысли
        if (s.endsWith("...") || s.endsWith("…")) return false

        // Проверка на частые аббревиатуры в итальянском и русском
        val lastWord = s.substringAfterLast(' ').lowercase()
        if (lastWord in ABBREVIATIONS) return false

        // Проверка: внутренняя точка в числе (например "1." перед цифрой)
        if (s.endsWith('.') && s.length >= 2 && s[s.length - 2].isDigit()) {
            val wordBefore = s.substringAfterLast(' ')
            if (wordBefore.dropLast(1).all { it.isDigit() }) return false
        }

        return s.endsWith('.') || s.endsWith('!') || s.endsWith('?')
    }

    private fun isContinuation(text: String): Boolean {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return false
        val s = trimmed.trimEnd('"', '\'', '»', '«', ')', ']', '}', '”', '’')
        return s.endsWith(',') || s.endsWith(';') || s.endsWith(':') || s.endsWith('-') || s.endsWith('—')
    }

    private fun appendWithPunctuationAwareSpace(existing: String, addition: String): String {
        val trimmedAdd = addition.trim()
        if (trimmedAdd.isEmpty()) return existing
        if (existing.isBlank()) return trimmedAdd

        val startsWithPunctuation = trimmedAdd[0] in listOf('.', ',', '!', '?', ';', ':', '…', ')', ']', '}', '»', '"', '\'', '”', '’')
        val endsWithOpeningQuoteOrBracket = existing.lastOrNull() in listOf('(', '[', '{', '«', '"', '“', '‘')

        return if (existing.endsWith(" ") || startsWithPunctuation || endsWithOpeningQuoteOrBracket) {
            existing + trimmedAdd
        } else {
            "$existing $trimmedAdd"
        }
    }

    private fun isPrefixExpansion(longer: String, shorter: String): Boolean {
        val l = longer.trim()
        val s = shorter.trim()
        if (s.isEmpty() || l.isEmpty()) return false
        if (l.equals(s, ignoreCase = true)) return true
        if (l.length > s.length && l.startsWith(s, ignoreCase = true)) {
            val nextChar = l[s.length]
            if (nextChar.isWhitespace() || nextChar in ",.;:!?'\"-…") return true
        }
        val sNorm = s.trimEnd('.', ',', ';', ':', '!', '?', '\'', '"', '-', '…')
        if (sNorm.isNotEmpty() && l.length > sNorm.length && l.startsWith(sNorm, ignoreCase = true)) {
            val nextChar = l[sNorm.length]
            if (nextChar.isWhitespace() || nextChar in ",.;:!?'\"-…") return true
        }
        return false
    }

    private fun splitSentences(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        val rawParts = trimmed.split(Regex("(?<=[.?!])\\s+"))
        if (rawParts.size <= 1) return listOf(trimmed)

        val sentences = mutableListOf<String>()
        val current = StringBuilder()
        for (part in rawParts) {
            if (current.isEmpty()) {
                current.append(part)
            } else {
                current.append(" ").append(part)
            }
            val currentStr = current.toString()
            if (isSentenceEnding(currentStr)) {
                sentences.add(currentStr)
                current.setLength(0)
            }
        }
        if (current.isNotEmpty()) {
            sentences.add(current.toString())
        }
        return sentences
    }

    private fun scheduleNotificationUpdate(latestText: String, fullHistory: String) {
        pendingNotificationLatest = latestText
        pendingNotificationHistory = fullHistory

        val now = System.currentTimeMillis()
        val elapsed = now - lastNotificationTime

        val isSentenceBoundary = isSentenceEnding(latestText)

        // Строгий троттлинг для Xiaomi Watch 2: на границе фразы обновляем не ранее чем через 2.0 сек
        if (isSentenceBoundary && elapsed >= 2000L) {
            mainHandler.removeCallbacks(notificationFlushRunnable)
            flushPendingNotification()
        } else {
            // При непрерывном потоке слов обновляем не чаще 1 раза в 2.8 сек
            val targetDelay = if (isSentenceBoundary) {
                maxOf(2000L - elapsed, 300L)
            } else {
                maxOf(2800L - elapsed, 2000L)
            }
            mainHandler.removeCallbacks(notificationFlushRunnable)
            mainHandler.postDelayed(notificationFlushRunnable, targetDelay)
        }
    }

    private fun flushPendingNotification() {
        val latest = pendingNotificationLatest ?: return
        val history = pendingNotificationHistory ?: latest

        // Защита от повторного вызова notify() при идентичном тексте (исключает сброс скролла на часах)
        if (latest == lastPostedSubtitleText && history == lastPostedSubtitleHistory) {
            return
        }

        lastNotificationTime = System.currentTimeMillis()
        lastPostedSubtitleText = latest
        lastPostedSubtitleHistory = history

        updateOngoingNotification(latest, history)
    }

    fun clearActiveDialogueTurn() {
        activeDialogueTurn = null
    }

    private fun finalizeCurrentTurn() {
        mainHandler.removeCallbacks(simulIdleRunnable)
        activeTranslationTurnId = null
        activeDialogueTurn = null
        synchronized(sessionDialogueTurns) {
            for (i in 0 until sessionDialogueTurns.size) {
                val turn = sessionDialogueTurns[i]
                if (!turn.isFinalized) {
                    turn.isFinalized = true
                    // Idle timer finalization preserves original speech timestamp to prevent zombie resurrection
                    if (turn.russianText.isBlank()) {
                        val origPrompt = turn.italianText.ifBlank { null }
                            ?: currentTurnInputSpeech
                            ?: if (lastRecognizedInput.isBlank()) "..." else lastRecognizedInput
                        logEvent("TRANSLATION_EMPTY", "ORIG=\"$origPrompt\"")
                        Log.d(tag, "Речь зафиксирована ($origPrompt), но перевод не сгенерирован (TRANSLATION_EMPTY)")
                    }
                    val turnCopy = turn.copy()
                    onDialogueTurnUpdated?.invoke(i, turnCopy, false)
                }
            }
            hasPendingTranslation = false
            currentTurnInputSpeech = null

            persistLiveDialogue(archive = true)
        }

        if (isRotationPending) {
            Log.d(tag, "Пауза в речи (idle timer), выполняется запланированная ротация goAway...")
            goAwayRunnable?.let { mainHandler.removeCallbacks(it) }
            goAwayRunnable = null
            isRotationPending = false
            val currentWs = webSocket
            if (isRunning && currentWs != null) {
                try {
                    isSetupComplete = false
                    currentWs.close(1000, "Clean session rotation")
                } catch (e: Exception) {
                    currentWs.cancel()
                }
            }
        }
    }

    private fun recordInputSpeech(cleanedInput: String) {
        Log.d(tag, "Распознана речь (IT/EN): $cleanedInput")
        logEvent("INPUT_SPEECH:", "\"$cleanedInput\"")
        appendToSessionBuilder(sessionItalianBuilder, cleanedInput)
        onInputTextReceived?.invoke(cleanedInput)
        mainHandler.removeCallbacks(simulIdleRunnable)
        mainHandler.postDelayed(simulIdleRunnable, SIMUL_IDLE_DELAY_MS)

        // Обновление диалога в режиме Google Translate Conversation (Single Active Card / Speaker Turn):
        // Речь накапливается в активной карточке, авторская пунктуация сохраняется.
        synchronized(sessionDialogueTurns) {
            val now = System.currentTimeMillis()

            // Мягкий перенос карточки (Soft Wrap) происходит только при комфортном объеме текста:
            // turn.italianText.length >= 200 && isSentenceEnding(turn.italianText) && !isContinuation(turn.italianText)
            val currentActive = activeDialogueTurn
            if (currentActive != null && currentActive.italianText.length >= 200 &&
                isSentenceEnding(currentActive.italianText) && !isContinuation(currentActive.italianText)) {
                currentActive.isFinalized = true
                currentActive.lastActivityTime = now
                val idx = sessionDialogueTurns.indexOf(currentActive)
                if (idx != -1) {
                    onDialogueTurnUpdated?.invoke(idx, currentActive.copy(), false)
                }
                if (activeTranslationTurnId == currentActive.id) {
                    activeTranslationTurnId = null
                }
                activeDialogueTurn = null
            }

            val lastTurn = activeDialogueTurn
            if (lastTurn != null) {
                val currentText = lastTurn.italianText.trim()
                val inputTrim = cleanedInput.trim()
                lastTurn.italianText = when {
                    currentText.isEmpty() -> cleanedInput
                    isPrefixExpansion(inputTrim, currentText) -> cleanedInput
                    isPrefixExpansion(currentText, inputTrim) -> lastTurn.italianText
                    else -> appendWithPunctuationAwareSpace(lastTurn.italianText, cleanedInput)
                }
                lastTurn.lastActivityTime = now
                lastRecognizedInput = lastTurn.italianText
                currentTurnInputSpeech = lastTurn.italianText
                hasPendingTranslation = true
                val idx = sessionDialogueTurns.indexOf(lastTurn)
                if (idx != -1) {
                    val turnCopy = lastTurn.copy()
                    onDialogueTurnUpdated?.invoke(idx, turnCopy, false)
                }
            } else {
                for (i in 0 until sessionDialogueTurns.size) {
                    val turn = sessionDialogueTurns[i]
                    if (!turn.isFinalized && turn.russianText.isNotBlank()) {
                        if (isSentenceEnding(turn.russianText) &&
                            !isContinuation(turn.russianText) &&
                            !isContinuation(turn.italianText)) {
                            turn.isFinalized = true
                            val prevCopy = turn.copy()
                            onDialogueTurnUpdated?.invoke(i, prevCopy, false)
                        }
                    }
                }
                val newTurn = DialogueTurn(
                    italianText = cleanedInput,
                    russianText = "",
                    timestamp = now,
                    lastActivityTime = now,
                    isFinalized = false
                )
                lastRecognizedInput = cleanedInput
                currentTurnInputSpeech = cleanedInput
                hasPendingTranslation = true
                sessionDialogueTurns.add(newTurn)
                if (sessionDialogueTurns.size > 200) {
                    sessionDialogueTurns.removeAt(0)
                }
                activeDialogueTurn = newTurn
                val idx = sessionDialogueTurns.size - 1
                val turnCopy = newTurn.copy()
                onDialogueTurnUpdated?.invoke(idx, turnCopy, true)
            }
            persistLiveDialogue()
        }
    }

    private fun recordTranslationOutput(cleanedText: String) {
        serverTextChunksReceived++
        lastServerText = cleanedText
        hasPendingTranslation = false
        currentTurnInputSpeech = null

        // Обновление диалога в режиме Google Translate Conversation
        val currentSentence: String
        var targetTurnIdx = -1
        synchronized(sessionDialogueTurns) {
            var targetTurn: DialogueTurn? = null

            // 1. Если есть активная карточка в процессе стриминга — продолжаем направлять чанки в неё
            if (activeTranslationTurnId != null) {
                targetTurn = sessionDialogueTurns.find { it.id == activeTranslationTurnId && !it.isFinalized }
                if (targetTurn == null) {
                    activeTranslationTurnId = null
                }
            }

            // 2. Если активной карточки нет, ищем подходящую по приоритетам:
            if (targetTurn == null) {
                val nowTime = System.currentTimeMillis()
                // Приоритет 1: Активная карточка речи, которая уже находится в процессе стриминга перевода (перевод ещё не завершен)
                var targetIdx = sessionDialogueTurns.indexOfFirst {
                    it.italianText.isNotBlank() && it.russianText.isNotBlank() && !it.isFinalized &&
                    (!isSentenceEnding(it.russianText) || isContinuation(it.russianText))
                }
                // Приоритет 2: Самая ранняя (FIFO) нефинализированная карточка речи, ожидающая перевод
                if (targetIdx == -1) {
                    targetIdx = sessionDialogueTurns.indexOfFirst {
                        it.italianText.isNotBlank() && it.russianText.isBlank() && !it.isFinalized
                    }
                }
                // Приоритет 3: Активная диалоговая карточка (Single Active Card)
                val curActive = activeDialogueTurn
                if (targetIdx == -1 && curActive != null && !curActive.isFinalized) {
                    targetIdx = sessionDialogueTurns.indexOf(curActive)
                }
                // Приоритет 4: Любая последняя нефинализированная карточка
                if (targetIdx == -1) {
                    targetIdx = sessionDialogueTurns.indexOfLast { !it.isFinalized }
                }

                if (targetIdx != -1) {
                    targetTurn = sessionDialogueTurns[targetIdx]
                }
            }

            if (targetTurn != null) {
                val targetIdx = sessionDialogueTurns.indexOf(targetTurn)
                targetTurnIdx = targetIdx

                // Защита Priority 1: если карточка была финализирована таймером тишины (задержанный перевод),
                // сохраняем isFinalized = true, предотвращая её захват последующими переводами чужих реплик
                val wasFinalized = targetTurn.isFinalized
                if (!wasFinalized) {
                    targetTurn.isFinalized = false
                }
                targetTurn.russianText = appendWithPunctuationAwareSpace(targetTurn.russianText, cleanedText)
                targetTurn.lastActivityTime = System.currentTimeMillis()

                val isEnding = isSentenceEnding(targetTurn.russianText) && !isContinuation(targetTurn.russianText)
                if (isEnding) {
                    activeTranslationTurnId = null
                    val nextWaitingTurnExists = sessionDialogueTurns.any {
                        it !== targetTurn && it.italianText.isNotBlank() && it.russianText.isBlank()
                    }
                    if (nextWaitingTurnExists && !isContinuation(targetTurn.italianText)) {
                        targetTurn.isFinalized = true
                    }
                } else {
                    activeTranslationTurnId = targetTurn.id
                }

                val turnCopy = targetTurn.copy()
                onDialogueTurnUpdated?.invoke(targetIdx, turnCopy, false)
                currentSentence = targetTurn.russianText
            } else {
                val now = System.currentTimeMillis()
                val isEnding = isSentenceEnding(cleanedText) && !isContinuation(cleanedText)
                val newTurn = DialogueTurn(
                    italianText = "",
                    russianText = cleanedText,
                    timestamp = now,
                    lastActivityTime = now,
                    isFinalized = false
                )
                sessionDialogueTurns.add(newTurn)
                if (sessionDialogueTurns.size > 200) {
                    sessionDialogueTurns.removeAt(0)
                }
                val idx = sessionDialogueTurns.size - 1
                targetTurnIdx = idx
                if (isEnding) {
                    activeTranslationTurnId = null
                } else {
                    activeTranslationTurnId = newTurn.id
                }
                val turnCopy = newTurn.copy()
                onDialogueTurnUpdated?.invoke(idx, turnCopy, true)
                currentSentence = cleanedText
            }
        }

        val origPrompt = synchronized(sessionDialogueTurns) {
            if (targetTurnIdx in sessionDialogueTurns.indices) {
                sessionDialogueTurns[targetTurnIdx].italianText.ifBlank { null }
            } else {
                sessionDialogueTurns.findLast { it.italianText.isNotBlank() }?.italianText?.ifBlank { null }
            }
        } ?: if (lastRecognizedInput.isBlank()) "..." else lastRecognizedInput
        logEvent("TRANSLATION:", "ORIG=\"$origPrompt\" -> RU=\"$lastServerText\"")

        recentTranslations.append(cleanedText).append(" ")
        if (recentTranslations.length > 800) {
            val cutIndex = recentTranslations.indexOf(". ", recentTranslations.length - 450)
            if (cutIndex != -1) {
                recentTranslations.delete(0, cutIndex + 2)
            } else {
                recentTranslations.delete(0, recentTranslations.length - 450)
            }
        }

        appendToSessionBuilder(sessionRussianBuilder, cleanedText)
        notifyTextReceived(cleanedText)
        persistLiveDialogue()

        scheduleNotificationUpdate(currentSentence, recentTranslations.toString().trim())
    }

    private fun persistLiveDialogue(archive: Boolean = false) {
        if (liveBenchmark != null) return
        synchronized(sessionDialogueTurns) {
            try {
                DialogueHistoryManager.saveCurrentSessionCache(this, sessionDialogueTurns)
                if (archive) DialogueHistoryManager.saveSession(this, sessionDialogueTurns, isAutoArchive = true)
            } catch (_: Exception) {
                // Continue live streaming if the normal dialogue storage is unavailable.
            }
        }
    }

    // AudioManager's preferences are requests. The capture/playback threads check the actual routes.
    @Volatile private var splitBluetoothMedia = false
    @Volatile private var privateOutputRequired = false
    private var inputRecoveryAttempts = 0
    private var inputRecoveryPending = false
    private var inputRecoveryExhausted = false
    private var inputRoutingGeneration = 0L
    private var liveInputDeviceKey: String? = null
    private var inputCommunicationDeviceKey: String? = null
    @Volatile private var soundcoreCaptureOnly = false
    private var boundLiveOutputSelection = LiveOutputSelection()
    private var liveOutputDeviceKey: String? = null
    private var outputRecoveryAttempts = 0

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            onLiveAudioDevicesChanged(addedDevices)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val removedHeadphones = removedDevices.any(::isPrivateOutput)
            val output = liveAudioOutput
            val selectedOutputRemoved = removedDevices.any { it.isSink && it.id == output?.expectedId }
            val affectedOutput = output?.takeIf {
                selectedOutputRemoved ||
                    (it.selection.route == LiveOutputRoute.AUTOMATIC && requiresHeadphones() && removedHeadphones)
            }
            affectedOutput?.playback?.noteRouteChange()
            removedDevices.forEach { it.invalidateLiveRouteKey() }
            affectedOutput?.let { affected ->
                affected.playback.finishRouteChange {
                    if (selectedOutputRemoved) affected.expectedDevice = null
                }
            }
            if (activeEngine == TranslationEngine.CASCADED_REST && requiresHeadphones() &&
                removedHeadphones && !isEarphoneConnected()) tts?.stop()
            onLiveAudioDevicesChanged(removedDevices)
        }
    }

    private val liveOutputRoutingListener = AudioRouting.OnRoutingChangedListener { routing ->
        val output = liveAudioOutput
        if (output != null && routing === output.track) {
            output.playback.noteRouteChange()
            output.playback.finishRouteChange()
        }
    }

    private val liveInputRoutingListener = AudioRouting.OnRoutingChangedListener { routing ->
        val input = liveAndroidInput
        if (input != null && routing === input.record && input.epoch.noteRouteChange()) {
            // A callback can report A -> fallback -> A after the route has already returned to A.
            requestLiveInputRecovery(input, "routing_changed")
        }
    }

    private fun isLiveEngineActive(): Boolean =
        isRunning && activeEngine == TranslationEngine.LIVE_WEBSOCKET && selectedEngine == activeEngine

    private fun onLiveAudioDevicesChanged(devices: Array<out AudioDeviceInfo>) {
        if (!isLiveEngineActive()) return
        if (devices.any { it.isSink }) {
            outputRecoveryAttempts = 0
            refreshLiveOutputRoute()
        }
        val mic = selectedMicSource
        if (foregroundSource != mic || !mic.usesExternalAndroidInput) return
        val inputInventoryChanged = devices.any {
            if (mic == MicSource.USB_C) it.isSource && isUsbAudioType(it.type)
            else isBluetoothMicrophoneType(it.type)
        }
        if (!inputInventoryChanged || inputRecoveryPending || inputRecoveryExhausted) return
        val manager = getSystemService(AudioManager::class.java) ?: return
        val candidate = preferredLiveInput(manager, mic)
        val input = liveAndroidInput
        if (input != null && (input.epoch.retired ||
                (candidate != null && input.expectedDevice?.matches(candidate) == true))) return

        stopAndroidCapture()
        setupAudioRouting(keepInputSelection = true)
        refreshLiveOutputRoute()
        startRecording()
    }

    private fun refreshLiveOutputRoute() {
        if (!isLiveEngineActive() || foregroundSource != selectedMicSource) return
        val output = liveAudioOutput
        if (output == null || output.usage != liveOutputUsage() || output.selection != selectedLiveOutput) {
            stopLiveOutput()
            initAudioOutput()
        } else {
            updateLiveOutputPreference()
        }
    }

    private fun updateLiveOutputPreference() {
        val output = liveAudioOutput ?: return
        val selection = output.selection
        if (selection != selectedLiveOutput || forceSpeakerOutput) return
        val manager = getSystemService(AudioManager::class.java) ?: return
        val selected = preferredLiveOutput(manager, selection)
        val exact = selection.route != LiveOutputRoute.AUTOMATIC || splitBluetoothMedia
        if (selection.route == LiveOutputRoute.AUTOMATIC && selected?.let(::isPrivateOutput) == true) {
            privateOutputRequired = true
        }
        val accepted = output.playback.withTrack { track ->
            val expected = selected?.takeIf { exact }?.confirmedDevice()
            val newPreference = track.preferredDevice?.id != selected?.id
            if (output.expectedDevice != expected || newPreference) output.playback.invalidate()
            output.expectedDevice = expected
            if (newPreference) track.setPreferredDevice(selected) else null
        }
        if (accepted != null) logLiveOutputPreference(selected, accepted)
    }

    private fun logLiveOutputPreference(output: AudioDeviceInfo?, accepted: Boolean) {
        logEvent("LIVE_OUTPUT_PREFERRED", "device=${describeAudioDevice(output)} accepted=$accepted")
    }

    private fun requiresHeadphones(): Boolean = privateOutputRequired || selectedMicSource != MicSource.SMARTPHONE

    private fun isPrivateOutput(device: AudioDeviceInfo): Boolean =
        device.isSink && !isSoundcoreWork(device) && device.type in PRIVATE_AUDIO_OUTPUT_TYPES

    private fun isLiveTranslationRouteAllowed(output: LiveAudioOutput, route: AudioDeviceInfo?): Boolean {
        val selection = output.selection
        if (liveAudioOutput !== output || foregroundSource != selectedMicSource ||
            !isLiveEngineActive() || selection != selectedLiveOutput) return false
        if (selection.route != LiveOutputRoute.AUTOMATIC) {
            val supported = route?.isSink == true && selection.route.supports(route.type) &&
                output.expectedDevice?.matches(route) == true
            return canWriteLiveTranslation(true, output.expectedId, route?.id, supported)
        }
        val privateRoute = route?.let(::isPrivateOutput) == true &&
            (!splitBluetoothMedia || output.expectedDevice?.matches(route) == true)
        return canWriteLiveTranslation(
            requiresHeadphones(), output.expectedId, route?.id, privateRoute,
            matchExpectedDevice = splitBluetoothMedia
        )
    }

    private fun preferredLiveInput(manager: AudioManager, mic: MicSource): AudioDeviceInfo? {
        val inputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { device ->
            device.isSource && when (mic) {
                MicSource.USB_C -> isUsbAudioType(device.type)
                MicSource.SOUNDCORE_SCO ->
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && isSoundcoreWork(device)
                MicSource.BLUETOOTH -> isBluetoothMicrophoneType(device.type) &&
                    (!soundcoreCaptureOnly || isSoundcoreWork(device))
                else -> device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
            }
        }
        val key = liveInputDeviceKey
        if (mic == MicSource.BLUETOOTH && key == null && !soundcoreCaptureOnly) {
            return inputs.firstOrNull(::isSoundcoreWork) ?: inputs.firstOrNull()
        }
        if (mic == MicSource.SMARTPHONE) return inputs.firstOrNull()
        return selectLiveRouteDevice(inputs, key, AudioDeviceInfo::liveRouteKey)
    }

    private fun isLiveExternalInputAllowed(input: LiveAndroidInput, route: AudioDeviceInfo?): Boolean =
        liveAndroidInput === input && input.source == selectedMicSource && route?.isSource == true &&
            input.expectedDevice?.matches(route) == true &&
            canUseLiveExternalInput(input.source, input.expectedDevice.id, route.id, route.type) &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                input.record.activeRecordingConfiguration?.isClientSilenced != true)

    private fun isSoundcoreWork(device: AudioDeviceInfo): Boolean =
        device.productName.toString().contains("soundcore", ignoreCase = true) &&
            device.productName.toString().contains("work", ignoreCase = true)

    private fun mediaBluetoothOutputs(manager: AudioManager): List<AudioDeviceInfo> =
        manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
            it.isSink && !isSoundcoreWork(it) &&
                (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_HEARING_AID)
        }
    private fun mediaBluetoothOutput(manager: AudioManager): AudioDeviceInfo? =
        mediaBluetoothOutputs(manager).let { devices ->
            devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP } ?: devices.firstOrNull()
        }

    private fun describeAudioDevice(device: AudioDeviceInfo?): String =
        device?.let { "${it.productName}(type=${it.type},id=${it.id})" } ?: "NONE"

    private fun phoneSpeaker(manager: AudioManager): AudioDeviceInfo? =
        manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

    private fun preferredLiveOutput(manager: AudioManager, selection: LiveOutputSelection): AudioDeviceInfo? {
        if (forceSpeakerOutput || selection.route == LiveOutputRoute.SPEAKER) return phoneSpeaker(manager)
        if (boundLiveOutputSelection != selection) {
            boundLiveOutputSelection = selection
            liveOutputDeviceKey = null
        }
        if (selection.route == LiveOutputRoute.AUTOMATIC) {
            if (selectedMicSource.usesBluetoothInput && !splitBluetoothMedia) return null
            if (!splitBluetoothMedia) return mediaBluetoothOutput(manager)
            val key = liveOutputDeviceKey
            val preferred = if (key == null) mediaBluetoothOutput(manager)
                else selectLiveRouteDevice(mediaBluetoothOutputs(manager), key, AudioDeviceInfo::liveRouteKey)
            if (preferred != null) liveOutputDeviceKey = preferred.liveRouteKey()
            return preferred
        }
        val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.isSink && selection.route.supports(it.type) }
        val preferred = selectLiveRouteDevice(devices, selection.deviceKey ?: liveOutputDeviceKey, AudioDeviceInfo::liveRouteKey)
        if (preferred != null) liveOutputDeviceKey = preferred.liveRouteKey()
        return preferred
    }

    private fun liveOutputUsage(): Int =
        if (selectedMicSource.usesBluetoothInput && selectedLiveOutput.route == LiveOutputRoute.AUTOMATIC &&
            !splitBluetoothMedia && !forceSpeakerOutput)
            AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA

    private fun setupAudioRouting(keepInputSelection: Boolean = false) {
        val playback = liveAudioOutput?.playback
        playback?.suspendForRouting()
        try {
            configureAudioRouting(keepInputSelection)
        } finally {
            playback?.resumeAfterRouting()
        }
    }

    private fun configureAudioRouting(keepInputSelection: Boolean) {
        inputRoutingGeneration++
        if (!keepInputSelection) {
            inputRecoveryAttempts = 0
            inputRecoveryPending = false
            inputRecoveryExhausted = false
            splitBluetoothMedia = false
            soundcoreCaptureOnly = false
        }
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return

            if (selectedMicSource.usesBluetoothInput) {
                // HFP devices may not be exposed by AudioManager until communication
                // mode is active. Enter the mode before enumerating devices.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    audioManager.clearCommunicationDevice()
                    logEvent("BT_COMMUNICATION_PREPARE", "mode=${audioManager.mode}")
                }
                val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                val soundcoreInput = inputs.firstOrNull { it.isSource && isSoundcoreDictationInput(it.productName, it.type) }
                val mediaOutput = mediaBluetoothOutput(audioManager)
                val live = activeEngine == TranslationEngine.LIVE_WEBSOCKET
                soundcoreCaptureOnly = live && (soundcoreCaptureOnly ||
                    selectedMicSource == MicSource.SOUNDCORE_SCO || soundcoreInput != null)
                logEvent("BT_ROUTE_INVENTORY", "inputs=${inputs.joinToString { describeAudioDevice(it) }}; outputs=${outputs.joinToString { describeAudioDevice(it) }}")
                var selectedDeviceName = "DEFAULT_COMMUNICATION"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val devices = audioManager.availableCommunicationDevices
                    val bluetoothSinks = devices.filter {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_HEARING_AID
                    }
                    val soundcoreSink = bluetoothSinks.firstOrNull {
                        isSoundcoreWork(it) && (selectedMicSource != MicSource.SOUNDCORE_SCO ||
                            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
                    }
                    soundcoreCaptureOnly = live && (soundcoreCaptureOnly || soundcoreSink != null)
                    val mediaName = mediaOutput?.productName?.toString()
                    val distinctInput = inputs.any {
                        it.isSource && isBluetoothMicrophoneType(it.type) &&
                            !it.productName.toString().equals(mediaName, ignoreCase = true)
                    }
                    val distinctSink = bluetoothSinks.any {
                        !it.productName.toString().equals(mediaName, ignoreCase = true)
                    }
                    // Preserve ordinary single-headset behavior when the input and
                    // media sink belong to the same device. Test split routing for
                    // a distinct mic or an input-only device with no call sink.
                    splitBluetoothMedia = live &&
                        (splitBluetoothMedia || soundcoreCaptureOnly || (mediaOutput != null &&
                            (distinctInput || distinctSink || bluetoothSinks.isEmpty())))
                    val key = liveInputDeviceKey
                    val btDevice = when {
                        live && key != null -> {
                            selectLiveRouteDevice(bluetoothSinks, key, AudioDeviceInfo::liveRouteKey)
                                ?: inputCommunicationDeviceKey?.takeIf { inputs.any { it.liveRouteKey() == key } }
                                    ?.let { selectLiveRouteDevice(bluetoothSinks, it, AudioDeviceInfo::liveRouteKey) }
                        }
                        soundcoreCaptureOnly -> soundcoreSink
                        else -> soundcoreSink ?: bluetoothSinks.firstOrNull()
                    }
                    logEvent("BT_COMMUNICATION_DEVICES", devices.joinToString { describeAudioDevice(it) })
                    if (btDevice != null) {
                        val accepted = audioManager.setCommunicationDevice(btDevice)
                        if (live && accepted) inputCommunicationDeviceKey = btDevice.liveRouteKey()
                        selectedDeviceName = describeAudioDevice(btDevice)
                        logEvent("BT_COMMUNICATION_REQUEST", "device=$selectedDeviceName accepted=$accepted")
                    } else if (soundcoreCaptureOnly) {
                        logEvent("SOUNDCORE_HFP_MISSING", "input=${describeAudioDevice(soundcoreInput)}")
                    } else if (splitBluetoothMedia) {
                        // Input-only device may not appear in the sink-only communication API.
                        audioManager.mode = AudioManager.MODE_NORMAL
                        selectedDeviceName = "DIRECT_INPUT_PREFERENCE"
                    } else {
                        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    }
                } else {
                    splitBluetoothMedia = splitBluetoothMedia || soundcoreCaptureOnly
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    audioManager.isSpeakerphoneOn = false
                    @Suppress("DEPRECATION")
                    audioManager.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = true
                    selectedDeviceName = "Bluetooth SCO (Legacy)"
                }
                logEvent("AUDIO_ROUTING_SETUP", "BLUETOOTH: $selectedDeviceName splitMedia=$splitBluetoothMedia mode=${audioManager.mode} media=${describeAudioDevice(mediaOutput)}")
            } else {
                // USB and phone capture use normal mode without requesting SCO.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    audioManager.clearCommunicationDevice()
                } else {
                    @Suppress("DEPRECATION")
                    if (audioManager.isBluetoothScoOn) {
                        audioManager.stopBluetoothSco()
                        audioManager.isBluetoothScoOn = false
                    }
                }
                audioManager.mode = AudioManager.MODE_NORMAL
                audioManager.isSpeakerphoneOn = false
                logEvent("AUDIO_ROUTING_SETUP", "$selectedMicSource (MODE_NORMAL)")
            }
        } catch (e: Exception) {
            Log.w(tag, "Предупреждение при настройке аудиомаршрутизации: ${e.message}")
            logEvent("AUDIO_ROUTING_WARN", "${e.message}")
        }
    }

    private fun restoreAudioRouting() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                if (audioManager.isBluetoothScoOn) {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                }
            }
            audioManager.mode = AudioManager.MODE_NORMAL
            logEvent("AUDIO_ROUTING_RESTORED")
        } catch (e: Exception) {
            Log.w(tag, "Ошибка восстановления аудиомаршрутизации: ${e.message}")
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return

            // Канал 1: Фоновая служба
            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE_ID,
                "Pocket HUD — Фоновый сервис",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Статус фоновой работы переводчика PocketHUD"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(serviceChannel)

            // Канал 2: Субтитры для экрана и часов (Xiaomi Watch 2, Wear OS 5)
            val subtitlesChannel = NotificationChannel(
                CHANNEL_SUBTITLES_ID,
                "Pocket HUD — Субтитры (Часы и Экран)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Трансляция живого перевода на часы Xiaomi Watch 2 (Wear OS 5)"
                setShowBadge(true)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 150)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(subtitlesChannel)
        }
    }

    private data class NotificationActionsBundle(
        val muteAction: NotificationCompat.Action,
        val switchMicAction: NotificationCompat.Action,
        val clearAction: NotificationCompat.Action,
        val stopAction: NotificationCompat.Action
    )

    private fun createNotificationActions(): NotificationActionsBundle {
        val muteIntent = Intent(this, PocketService::class.java).apply { action = ACTION_TOGGLE_MUTE }
        val mutePendingIntent = PendingIntent.getService(
            this,
            101,
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val muteTitle = if (isAudioMuted) "🎙️ Включить" else "🔇 Заглушить"
        val muteAction = NotificationCompat.Action.Builder(
            if (isAudioMuted) android.R.drawable.ic_lock_silent_mode_off else android.R.drawable.ic_lock_silent_mode,
            muteTitle,
            mutePendingIntent
        ).build()

        val switchMicIntent = Intent(this, PocketService::class.java).apply { action = ACTION_SWITCH_MIC }
        val switchMicPendingIntent = PendingIntent.getService(
            this,
            102,
            switchMicIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val micTitle = if (selectedMicSource == MicSource.SMARTPHONE) "🎧 Гарнитура" else "📱 Смартфон"
        val switchMicAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_btn_speak_now,
            micTitle,
            switchMicPendingIntent
        ).build()

        val clearIntent = Intent(this, PocketService::class.java).apply { action = ACTION_CLEAR_SUBTITLES }
        val clearPendingIntent = PendingIntent.getService(
            this,
            103,
            clearIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val clearAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_delete,
            "🧹 Очистить",
            clearPendingIntent
        ).build()

        val stopIntent = Intent(this, PocketService::class.java).apply { action = ACTION_STOP_SERVICE }
        val stopPendingIntent = PendingIntent.getService(
            this,
            104,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            "⏹️ Стоп",
            stopPendingIntent
        ).build()

        return NotificationActionsBundle(muteAction, switchMicAction, clearAction, stopAction)
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val actions = createNotificationActions()

        val wearableExtender = NotificationCompat.WearableExtender()
            .setContentIntentAvailableOffline(false)
            .setHintShowBackgroundOnly(false)
            .setBridgeTag("pockethud_wear")
            .addAction(actions.muteAction)
            .addAction(actions.switchMicAction)
            .addAction(actions.stopAction)

        return NotificationCompat.Builder(this, CHANNEL_SERVICE_ID)
            .setContentTitle("PocketHUD — Ушной суфлёр v1.0.46")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(false)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .addAction(actions.muteAction)
            .addAction(actions.switchMicAction)
            .addAction(actions.stopAction)
            .extend(wearableExtender)
            .build()
    }

    private fun updateOngoingNotification(latestText: String, fullHistory: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return

        lastPostedSubtitleText = latestText
        lastPostedSubtitleHistory = fullHistory

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val actions = createNotificationActions()

        val wearableExtender = NotificationCompat.WearableExtender()
            .setContentIntentAvailableOffline(false)
            .setHintShowBackgroundOnly(false)
            .setBridgeTag("pockethud_wear")
            .addAction(actions.muteAction)
            .addAction(actions.switchMicAction)
            .addAction(actions.clearAction)
            .addAction(actions.stopAction)

        // 1. Обновляем статус постоянного сервиса
        val micStatus = when (selectedMicSource) {
            MicSource.SMARTPHONE -> "📱 Смартфон"
            MicSource.BLUETOOTH -> "🎧 Гарнитура"
            MicSource.SOUNDCORE_D3200 -> "📡 Soundcore Work BLE"
            MicSource.SOUNDCORE_SCO -> "Soundcore Work Bluetooth"
            MicSource.USB_C -> "Микрофон USB-C"
        }
        val fgTitle = if (isAudioMuted) "PocketHUD — MUTE" else "PocketHUD — Перевод ($micStatus)"
        val fgNotification = NotificationCompat.Builder(this, CHANNEL_SERVICE_ID)
            .setContentTitle(fgTitle)
            .setContentText(latestText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(false)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .addAction(actions.muteAction)
            .addAction(actions.switchMicAction)
            .addAction(actions.stopAction)
            .extend(wearableExtender)
            .build()
        nm.notify(NOTIFICATION_ID, fgNotification)

        // 2. Карточка субтитров для часов Xiaomi Watch 2 (Wear OS 5)
        // setOngoing(false) критично: Wear OS 5 и Mi Fitness скрывают ongoing карточки из карусели!
        val watchTitle = if (isAudioMuted) "PocketHUD [🔇 MUTE]" else "PocketHUD [🎙️ $micStatus]"
        val watchBody = if (fullHistory.isNotBlank()) fullHistory else latestText
        val subtitleNotification = NotificationCompat.Builder(this, CHANNEL_SUBTITLES_ID)
            .setContentTitle(watchTitle)
            .setContentText(latestText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(watchBody))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(false) // КРИТИЧНО для Wear OS 5!
            .setOnlyAlertOnce(true) // Без повторной вибрации при каждом слове
            .setLocalOnly(false) // Разрешено зеркалирование на часы
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(actions.muteAction)
            .addAction(actions.switchMicAction)
            .addAction(actions.clearAction)
            .addAction(actions.stopAction)
            .extend(wearableExtender)
            .build()
        nm.notify(SUBTITLE_NOTIFICATION_ID, subtitleNotification)
    }

    fun buildDiagnosticSnapshot(): String {
        val uptimeSec = if (serviceStartTime > 0) (System.currentTimeMillis() - serviceStartTime) / 1000 else 0
        val mm = uptimeSec / 60
        val ss = uptimeSec % 60
        val logFile = getLogFile(this)
        val playback = liveAudioOutput?.playback
        val qBytes = playback?.pendingBytes ?: 0
        return buildString {
            appendLine("=== POCKET HUD СВОДКА ДИАГНОСТИКИ ===")
            appendLine("Версия: v1.0.46")
            appendLine("Время работы: %02d:%02d".format(mm, ss))
            appendLine("--- ДВИЖОК ПЕРЕВОДА ---")
            appendLine("Активный движок: ${selectedEngine.name}")
            if (selectedEngine == TranslationEngine.CASCADED_REST) {
                appendLine("Модель REST Flash: $activeRestModel (резерв: ${REST_FLASH_MODELS.joinToString(", ")})")
                appendLine("TTS активен: $isTtsInitialized (воспроизведение: $isTtsSpeaking)")
                appendLine("ASR распознавание: ${if (isRecognitionPaused) "ПАУЗА (TTS)" else "СЛУШАЕТ it-IT"} (ошибок: $consecutiveSpeechErrors)")
            }
            appendLine("Статус сокета: $connectionState")
            appendLine("Сессионная ротация (Resumption): отключена (нативный Live Translate)")
            appendLine("Модель: ${LiveTranslateReference.MODEL_NAME}")
            appendLine("Режим микрофона: $selectedMicSource")
            if (d3200Status.isNotEmpty()) appendLine("Soundcore Work: $d3200Status")
            appendLine("Hardware DSP: AGC=${hwAgc?.enabled ?: false}, NS=${hwNs?.enabled ?: false}")
            appendLine("Режим звука: ${if (isAudioMuted) "🔇 ВЫКЛЮЧЕН (Только субтитры)" else "🔊 ВКЛЮЧЕН (Голос в наушник)"}")
            appendLine("Источник микрофона: $activeAudioSource (16 кГц Mono PCM16)")
            appendLine("Языки распознавания: Live Translate -> RU")
            appendLine("Попыток переподключения: $reconnectAttempts/$maxReconnectAttempts")
            appendLine("--- ОЧЕРЕДИ АУДИО ---")
            appendLine("Очередь отправки mic (SendQueue): ${audioSendQueue.size} чанков")
            appendLine("Live PCM: ${livePcmDiagnostics()}")
            appendLine("Очередь вывода (PlaybackQueue): ${playback?.pendingChunks ?: 0} чанков ($qBytes байт, ~${"%.2f".format(Locale.US, qBytes / 48000.0)}с)")
            appendLine("--- МИКРОФОН ---")
            appendLine("Текущая громкость: $micPeakAmplitude% (Макс за сессию: $sessionMaxAmplitude%)")
            appendLine("Последний read результат: $lastAudioReadResult")
            appendLine("Ошибок чтения mic: $audioReadErrors")
            appendLine("Отправлено чанков: $chunksSent ($bytesSent байт)")
            appendLine("--- GEMINI LIVE СЕРВЕР ---")
            appendLine("Сообщений получено: $serverMessagesReceived")
            appendLine("Аудио-чанков Gemini: $serverAudioChunksReceived")
            appendLine("Текстовых чанков Gemini: $serverTextChunksReceived")
            appendLine("Аудиочанков в очередь: ${audioPlaybackChunksEnqueued.get()}")
            appendLine("Байт аудио в очереди за сессию: ${audioPlaybackBytesEnqueued.get()}")
            appendLine("Успешно записано чанков: ${audioPlaybackChunksWritten.get()}")
            appendLine("Успешно записано байт: ${audioPlaybackBytesWritten.get()}")
            appendLine("Ошибок AudioTrack.write: ${audioPlaybackWriteErrors.get()}")
            appendLine("Последний PCM peak: $audioPlaybackLastPcmPeak; нулевых чанков: ${audioPlaybackSilentChunks.get()}")
            appendLine("Резервный вывод через динамик: $forceSpeakerOutput")
            appendLine("Последний распознанный (IT/EN): ${if (lastRecognizedInput.isBlank()) "нет" else "\"$lastRecognizedInput\""}")
            appendLine("Последний текст RU: ${if (lastServerText.isBlank()) "нет" else "\"$lastServerText\""}")
            appendLine("--- WEAR OS 5 & ЛОГИ ---")
            appendLine("Канал часов: $CHANNEL_SUBTITLES_ID (IMPORTANCE_HIGH)")
            appendLine("Файл логов: ${logFile.absolutePath} (${logFile.length()} байт)")
            appendLine("--- ОШИБКИ ---")
            appendLine("Последняя ошибка: ${lastError ?: "нет"}")
            appendLine("======================================")
        }
    }

    private fun initAudioOutput() {
        if (!isLiveEngineActive() || foregroundSource != selectedMicSource) return
        val selection = selectedLiveOutput
        val usage = liveOutputUsage()
        val current = liveAudioOutput
        if (current != null) {
            if (current.selection == selection && current.usage == usage) {
                updateLiveOutputPreference()
                return
            }
            stopLiveOutput()
        }

        val sampleRate = 24000
        val minBufferSize = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = if (minBufferSize <= 0) 8192 else minBufferSize * 2
        val manager = getSystemService(AudioManager::class.java)
        var candidate: AudioTrack? = null
        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            candidate = track
            check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack state=${track.state}" }
            check(track.setVolume(0f) == AudioTrack.SUCCESS) { "Could not mute the new AudioTrack" }

            val preferred = manager?.let { preferredLiveOutput(it, selection) }
            val exact = selection.route != LiveOutputRoute.AUTOMATIC || splitBluetoothMedia
            if (preferred != null) {
                if (selection.route == LiveOutputRoute.AUTOMATIC && isPrivateOutput(preferred)) {
                    privateOutputRequired = true
                }
                logLiveOutputPreference(preferred, track.setPreferredDevice(preferred))
            } else if (forceSpeakerOutput) {
                logEvent("SPEAKER_FALLBACK_DEVICE_MISSING")
            } else if (exact) {
                logEvent("LIVE_OUTPUT_WAITING", selection.route.name)
                if (isSetupComplete && !isAudioMuted) notifyStatusChanged(liveOutputWaitingMessage(selection))
            }

            track.addOnRoutingChangedListener(liveOutputRoutingListener, audioRoutingHandler)
            if (!isAudioMuted) track.play()

            val volumeStream = if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION)
                AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
            logEvent(
                "AUDIOTRACK_INIT",
                "state=${track.state} playState=${track.playState} usage=$usage " +
                    "sampleRate=$sampleRate buffer=$bufferSize muted=$isAudioMuted " +
                    "volume=${manager?.getStreamVolume(volumeStream)}/${manager?.getStreamMaxVolume(volumeStream)} " +
                    "route=${describeAudioDevice(track.routedDevice)} speakerFallback=$forceSpeakerOutput"
            )
            val output = LiveAudioOutput(track, selection, usage, preferred?.takeIf { exact })
            output.worker = Thread({ runLivePlayback(output) }, "PocketHUD-AudioPlayback")
            liveAudioOutput = output
            output.worker.start()
        } catch (error: Exception) {
            if (candidate != null && liveAudioOutput?.track === candidate) stopLiveOutput()
            else candidate?.let(::releaseLiveTrack)
            lastError = "AudioTrack init: ${error.message}"
            Log.e(tag, "Ошибка инициализации AudioTrack", error)
            logEvent("AUDIOTRACK_INIT_ERROR", "${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private data class LiveOutputRouteCheck(
        val route: AudioDeviceInfo?, val canWrite: Boolean, val error: String? = null
    )

    private fun runLivePlayback(output: LiveAudioOutput) {
        val playback = output.playback
        var lastOutputRoute: String? = null
        var waitingForRoute = false
        var lastHealthLogAt = 0L
        var stallWatchdog = PlaybackStallWatchdog()
        val silence = ByteArray(960)

        while (isRunning && liveAudioOutput === output && !Thread.currentThread().isInterrupted) {
            try {
                val chunk = playback.poll() ?: continue
                val routeCheck = playback.withChunk(chunk) { track ->
                    if (isAudioMuted || !isLiveEngineActive() || liveAudioOutput !== output ||
                        output.selection != selectedLiveOutput || foregroundSource != selectedMicSource) {
                        return@withChunk null
                    }
                    val state = track.state
                    if (state != AudioTrack.STATE_INITIALIZED) {
                        return@withChunk LiveOutputRouteCheck(null, false, "track_state=$state")
                    }
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                    val route = track.routedDevice
                    if (isLiveTranslationRouteAllowed(output, route)) {
                        LiveOutputRouteCheck(route, true)
                    } else {
                        playback.invalidateIfConfirmed()
                        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                        val primed = track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
                        LiveOutputRouteCheck(route, false, if (primed < 0) "AudioTrack silence write=$primed" else null)
                    }
                } ?: continue
                if (routeCheck.error != null) {
                    requestAudioOutputRecovery(output, routeCheck.error)
                    break
                }

                val routeDescription = describeAudioDevice(routeCheck.route)
                if (routeDescription != lastOutputRoute) {
                    lastOutputRoute = routeDescription
                    logEvent(
                        "BT_OUTPUT_ACTUAL",
                        "device=$routeDescription usage=${output.usage} " +
                            "expectedId=${output.expectedId} speakerFallback=$forceSpeakerOutput"
                    )
                }
                if (!routeCheck.canWrite) {
                    if (!waitingForRoute) {
                        waitingForRoute = true
                        stallWatchdog = PlaybackStallWatchdog()
                        mainHandler.post {
                            if (isLiveEngineActive() && liveAudioOutput === output && !isAudioMuted) {
                                updateLiveOutputPreference()
                                notifyStatusChanged(liveOutputWaitingMessage(output.selection))
                            }
                        }
                    }
                    continue
                }

                updateLivePlaybackSpeed(output, chunk)
                val written = writePcmChunk(output, chunk) ?: continue
                if (written <= 0) {
                    requestAudioOutputRecovery(output, "AudioTrack.write returned $written")
                    break
                }
                if (waitingForRoute) {
                    waitingForRoute = false
                    mainHandler.post {
                        val label = playback.withChunk(chunk) { track ->
                            val route = track.routedDevice
                            if (!isAudioMuted && isLiveTranslationRouteAllowed(output, route))
                                route?.productName ?: "системный маршрут" else null
                        }
                        if (label != null) notifyStatusChanged("Аудиовыход подтверждён: $label.")
                    }
                }
                audioPlaybackChunksWritten.incrementAndGet()
                audioPlaybackBytesWritten.addAndGet(written.toLong())
                if (written != chunk.pcm.size) {
                    logEvent("AUDIOTRACK_PARTIAL_WRITE", "written=$written expected=${chunk.pcm.size}")
                }

                val now = SystemClock.elapsedRealtime()
                val playbackHead = playback.withChunk(chunk) { it.playbackHeadPosition } ?: continue
                liveBenchmark?.let { benchmark ->
                    val underruns = playback.withChunk(chunk) { it.underrunCount }
                    benchmark.note(
                        "playback_write", "bytes" to written, "expected_bytes" to chunk.pcm.size,
                        "playback_head" to playbackHead, "underruns" to underruns,
                        "route" to routeDescription, "pending_bytes" to playback.pendingBytes,
                        "peak" to pcm16Peak(chunk.pcm, written)
                    )
                }
                if (stallWatchdog.onWrite(now, playbackHead, written)) {
                    requestAudioOutputRecovery(
                        output, "playback_head_stalled head=$playbackHead bytesWritten=${audioPlaybackBytesWritten.get()}"
                    )
                    break
                }
                if (now - lastHealthLogAt >= 5000L) {
                    lastHealthLogAt = now
                    val trackState = playback.withChunk(chunk) { track ->
                        "state=${track.state} playState=${track.playState} head=$playbackHead underruns=${track.underrunCount}"
                    } ?: continue
                    logEvent(
                        "AUDIOTRACK_PLAYBACK_HEALTH",
                        "enqueued=${audioPlaybackChunksEnqueued.get()} written=${audioPlaybackChunksWritten.get()} " +
                            "bytesWritten=${audioPlaybackBytesWritten.get()} writeErrors=${audioPlaybackWriteErrors.get()} " +
                            "lastWrite=$audioPlaybackLastWriteResult pcmPeak=$audioPlaybackLastPcmPeak " +
                            "$trackState route=$routeDescription expectedId=${output.expectedId} " +
                            "queue=${playback.pendingChunks} queuedBytes=${playback.pendingBytes} speakerFallback=$forceSpeakerOutput"
                    )
                }
            } catch (_: InterruptedException) {
                break
            } catch (error: Exception) {
                Log.e(tag, "Ошибка воспроизведения аудио", error)
                requestAudioOutputRecovery(output, "exception=${error.javaClass.simpleName}")
                break
            }
        }
    }

    private fun updateLivePlaybackSpeed(output: LiveAudioOutput, chunk: LiveOutputPlayback.Chunk) {
        val queuedBytes = output.playback.pendingBytes
        val speed = output.playback.withChunk(chunk) { track ->
            val desired = when {
                !output.speedBoosted && queuedBytes > 120_000 -> 1.15f
                output.speedBoosted && queuedBytes < 38_400 -> 1.0f
                else -> return@withChunk null
            }
            runCatching {
                track.playbackParams = track.playbackParams.setSpeed(desired)
                output.speedBoosted = desired > 1f
                desired
            }.onFailure { Log.w(tag, "Ошибка изменения скорости AudioTrack", it) }.getOrNull()
        } ?: return
        val event = if (speed > 1f) "LATENCY_CATCHUP_ENGAGED" else "LATENCY_CATCHUP_NORMALIZED"
        logEvent(event, "queuedBytes=$queuedBytes speed=$speed")
    }

    private fun resetLivePlayback(output: LiveAudioOutput): LiveOutputPlayback.Generation? = output.playback.withTrack { track ->
        if (output.speedBoosted) {
            runCatching { track.playbackParams = track.playbackParams.setSpeed(1f) }
                .onSuccess { output.speedBoosted = false }
                .onFailure { Log.w(tag, "Ошибка восстановления скорости AudioTrack", it) }
        }
        output.playback.invalidate()
        output.playback.generationForEnqueue()
    }

    private fun liveOutputWaitingMessage(selection: LiveOutputSelection): String {
        val route = selection.route
        val label = if (route == LiveOutputRoute.AUTOMATIC) "наушники" else route.label
        val reselect = if (route == LiveOutputRoute.USB || route == LiveOutputRoute.BLUETOOTH_MEDIA)
            " Если устройство переподключено, выбери его снова." else ""
        return "Выход «$label» не подтверждён. Перевод доступен текстом.$reselect"
    }

    private fun writePcmChunk(output: LiveAudioOutput, chunk: LiveOutputPlayback.Chunk): Int? {
        var offset = 0
        var zeroWriteAttempts = 0
        while (offset < chunk.pcm.size && !Thread.currentThread().isInterrupted) {
            val result = output.playback.write(
                chunk, offset,
                allowed = { !isAudioMuted && isLiveTranslationRouteAllowed(output, it.routedDevice) },
                write = { track, pcm, start, size -> track.write(pcm, start, size, AudioTrack.WRITE_NON_BLOCKING) }
            ) ?: return offset.takeIf { it > 0 }
            audioPlaybackLastWriteResult = result
            if (result > 0) {
                offset += result
                zeroWriteAttempts = 0
            } else if (result == 0 && zeroWriteAttempts++ < 40) {
                Thread.sleep(10)
            } else {
                audioPlaybackWriteErrors.incrementAndGet()
                logEvent("AUDIOTRACK_WRITE_ERROR", "result=$result offset=$offset total=${chunk.pcm.size}")
                return result
            }
        }
        return offset.takeIf { it > 0 }
    }

    private fun requestAudioOutputRecovery(output: LiveAudioOutput, reason: String) {
        if (output.playback.withTrack { output.playback.disable() } == null) return
        val privateRoute = requiresHeadphones() || output.selection.route != LiveOutputRoute.AUTOMATIC
        logEvent(if (privateRoute) "PRIVATE_AUDIO_OUTPUT_FAILED" else "AUDIO_OUTPUT_RECOVERY_REQUEST", reason)
        mainHandler.post {
            if (!isLiveEngineActive() || liveAudioOutput !== output || output.selection != selectedLiveOutput) return@post
            stopLiveOutput()
            if (privateRoute) {
                if (outputRecoveryAttempts < 2) {
                    outputRecoveryAttempts++
                    initAudioOutput()
                } else {
                    notifyStatusChanged("Сбой аудиовыхода. Переподключи устройство. Перевод доступен текстом.")
                }
            } else if (forceSpeakerOutput) {
                lastError = "AudioTrack failed after speaker fallback: $reason"
                logEvent("AUDIO_OUTPUT_RECOVERY_FAILED", "speakerFallback=true reason=$reason")
                notifyStatusChanged("🔴 Не удалось воспроизвести звук даже через динамик телефона.")
            } else {
                forceSpeakerOutput = true
                logEvent("AUDIO_OUTPUT_FALLBACK_REQUEST", "reason=$reason")
                initAudioOutput()
                if (liveAudioOutput == null) {
                    lastError = "AudioTrack recovery failed: $reason"
                    logEvent("AUDIO_OUTPUT_RECOVERY_FAILED", "reason=$reason")
                    notifyStatusChanged("🔴 Не удалось перезапустить аудиовывод. Проверьте громкость и перезапустите перевод.")
                } else {
                    notifyStatusChanged("🔊 Сбой Bluetooth-вывода. Запрошен резервный маршрут через динамик телефона.")
                }
            }
        }
    }

    private fun pcm16Peak(bytes: ByteArray, size: Int = bytes.size): Int {
        var peak = 0
        var index = 0
        val limit = minOf(bytes.size, size)
        while (index + 1 < limit) {
            val sample = ((bytes[index + 1].toInt() shl 8) or (bytes[index].toInt() and 0xFF)).toShort().toInt()
            peak = maxOf(peak, kotlin.math.abs(sample))
            index += 2
        }
        return peak
    }

    private fun connectWebSocket(apiKey: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { connectWebSocket(apiKey) }
            return
        }
        if (!isRunning) return
        if (selectedEngine != TranslationEngine.LIVE_WEBSOCKET) {
            Log.d(TAG, "connectWebSocket skipped: engine is $selectedEngine")
            return
        }
        sessionRotationRunnable?.let { mainHandler.removeCallbacks(it) }
        sessionRotationRunnable = null
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
        connectionState = if (reconnectAttempts > 0) "RECONNECTING ($reconnectAttempts)" else "CONNECTING"
        logEvent("WEBSOCKET_CONNECTING", "(attempt=$reconnectAttempts)")

        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder().url(url).build()

        val generation = liveSocketGate.begin()
        isSetupComplete = false
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                mainHandler.post {
                    if (!isRunning || selectedEngine != TranslationEngine.LIVE_WEBSOCKET ||
                        !liveSocketGate.bind(generation, ws)) {
                        try { ws.close(1000, "Engine is not LIVE_WEBSOCKET") } catch (e: Exception) {}
                        return@post
                    }
                    Log.d(tag, "WebSocket открыт. Отправка Setup...")
                    isSetupComplete = false
                    connectionState = "OPEN (Sending Setup)"
                    logEvent("WEBSOCKET_OPEN")
                    notifyStatusChanged("🔵 WebSocket соединён. Инициализация Gemini Live Translate...")
                    sendSetup(ws)
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                mainHandler.post {
                    if (!liveSocketGate.isCurrent(generation, ws) || !isRunning || selectedEngine != TranslationEngine.LIVE_WEBSOCKET) return@post
                    handleServerMessage(text, generation, ws)
                }
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                onMessage(ws, bytes.utf8())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                mainHandler.post {
                    if (!liveSocketGate.isGeneration(generation) || selectedEngine != TranslationEngine.LIVE_WEBSOCKET) {
                        Log.d(tag, "Игнорирование onFailure для устаревшего сокета: ${t.message}")
                        return@post
                    }
                    isSetupComplete = false
                    setupWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                    setupWatchdogRunnable = null
                    hasPendingTranslation = false
                    currentTurnInputSpeech = null
                    activeTranslationTurnId = null
                    isRotationPending = false
                    sessionRotationRunnable?.let { mainHandler.removeCallbacks(it) }
                    sessionRotationRunnable = null
                    reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
                    reconnectRunnable = null
                    mainHandler.removeCallbacks(simulIdleRunnable)
                    goAwayRunnable?.let { mainHandler.removeCallbacks(it) }
                    goAwayRunnable = null
                    val httpCode = response?.code ?: run {
                        val msg = t.message ?: ""
                        val m = Regex("""\b(400|401|403)\b""").find(msg)
                        m?.value?.toIntOrNull()
                    }
                    logD3200("gemini_ws_failure httpCode=${httpCode ?: "unknown"} running=$isRunning")
                    if (httpCode == 400 || httpCode == 401 || httpCode == 403) {
                        val errorLabel = if (httpCode == 400) {
                            "Некорректный запрос (HTTP 400)"
                        } else {
                            "Ошибка авторизации (HTTP $httpCode): проверьте API ключ"
                        }
                        connectionState = "FATAL_ERROR ($httpCode)"
                        lastError = "Фатальная ошибка HTTP $httpCode: ${t.message}"
                        logEvent("HTTP_ERROR_FATAL", "code=$httpCode, msg=${t.message}")
                        notifyStatusChanged("🔴 $errorLabel")
                        isRunning = false
                        isServiceActive = false
                        try {
                            audioRecord?.stop()
                        } catch (e: Exception) {
                            Log.w(tag, "Ошибка остановки audioRecord: ${e.message}")
                        }
                        triggerFailureHaptic()
                        try {
                            val nm = getSystemService(NotificationManager::class.java)
                            val fatalFg = buildNotification("🔴 $errorLabel")
                            nm?.notify(NOTIFICATION_ID, fatalFg)
                        } catch (e: Exception) {
                            Log.w(tag, "Ошибка обновления уведомления: ${e.message}")
                        }
                        stopSelf()
                        return@post
                    }
                    handleConnectionDrop("Сбой сети: ${t.message}")
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                mainHandler.post {
                    if (!liveSocketGate.isCurrent(generation, ws)) return@post
                    Log.d(tag, "WebSocket закрывается ($code: $reason)")
                    isSetupComplete = false
                    setupWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                    setupWatchdogRunnable = null
                    try {
                        ws.close(code, reason)
                    } catch (e: Exception) {}
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                mainHandler.post {
                    if (!liveSocketGate.isCurrent(generation, ws)) {
                        Log.d(tag, "Игнорирование onClosed для устаревшего сокета ($code: $reason)")
                        return@post
                    }
                    Log.d(tag, "WebSocket закрыт ($code: $reason)")
                    logD3200("gemini_ws_closed code=$code running=$isRunning")
                    isSetupComplete = false
                    setupWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                    setupWatchdogRunnable = null
                    hasPendingTranslation = false
                    currentTurnInputSpeech = null
                    activeTranslationTurnId = null
                    isRotationPending = false
                    sessionRotationRunnable?.let { mainHandler.removeCallbacks(it) }
                    sessionRotationRunnable = null
                    reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
                    reconnectRunnable = null
                    goAwayRunnable?.let { mainHandler.removeCallbacks(it) }
                    goAwayRunnable = null
                    mainHandler.removeCallbacks(simulIdleRunnable)

                    // Ghost Reconnect Guard: If selected engine is not LIVE_WEBSOCKET, DO NOT schedule websocket reconnection
                    if (selectedEngine != TranslationEngine.LIVE_WEBSOCKET) {
                        Log.d(TAG, "onClosed skipped reconnect: engine is $selectedEngine")
                        connectionState = "CLOSED ($code: $reason)"
                        webSocket = null
                        return@post
                    }

                    if (isRunning) {
                        if (code == 1000) {
                            // Google 10-15 min Session Rotation: DO NOT call stopSelf()!
                            connectionState = "RECONNECTING (Rotation)"
                            activeTranslationTurnId = null
                            webSocket = null
                            clearLivePcmQueue()
                            logEvent("SESSION_ROTATION_RECONNECT", "code=$code, reason=$reason")
                            notifyStatusChanged("🔄 Ротация сессии Google (15 мин). Мгновенное возобновление...")
                            val rotationTask = Runnable {
                                sessionRotationRunnable = null
                                if (isRunning && activeApiKey.isNotBlank() && selectedEngine == TranslationEngine.LIVE_WEBSOCKET) {
                                    clearLivePcmQueue()
                                    connectWebSocket(activeApiKey)
                                }
                            }
                            sessionRotationRunnable = rotationTask
                            // Выдерживаем паузу 1.5с для освобождения сессии и квоты бэкендом Google Live
                            mainHandler.postDelayed(rotationTask, 1500L)
                        } else {
                            handleConnectionDrop("Сервер закрыл сокет ($code: $reason)")
                        }
                    } else {
                        connectionState = "CLOSED ($code: $reason)"
                        logEvent("WEBSOCKET_CLOSED", "code=$code, reason=$reason")
                        notifyStatusChanged("⚪ Суфлёр остановлен.")
                        stopSelf()
                    }
                }
            }
        })
    }

    private fun handleConnectionDrop(reason: String) {
        if (!isRunning) return
        // Ghost Reconnect Guard: if selected engine is not LIVE_WEBSOCKET, DO NOT call stopSelf()
        if (selectedEngine != TranslationEngine.LIVE_WEBSOCKET) {
            Log.d(TAG, "handleConnectionDrop skipped stopSelf: engine is $selectedEngine ($reason)")
            isSetupComplete = false
            setupWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
            setupWatchdogRunnable = null
            sessionRotationRunnable?.let { mainHandler.removeCallbacks(it) }
            sessionRotationRunnable = null
            reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
            reconnectRunnable = null
            goAwayRunnable?.let { mainHandler.removeCallbacks(it) }
            goAwayRunnable = null
            mainHandler.removeCallbacks(simulIdleRunnable)
            webSocket = null
            return
        }
        isSetupComplete = false
        setupWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        setupWatchdogRunnable = null
        hasPendingTranslation = false
        currentTurnInputSpeech = null
        activeTranslationTurnId = null
        isRotationPending = false
        sessionRotationRunnable?.let { mainHandler.removeCallbacks(it) }
        sessionRotationRunnable = null
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
        mainHandler.removeCallbacks(simulIdleRunnable)
        goAwayRunnable?.let { mainHandler.removeCallbacks(it) }
        goAwayRunnable = null
        clearLivePcmQueue()
        Log.e(tag, "Потеря соединения: $reason")
        logEvent("CONNECTION_DROP", reason)
        triggerFailureHaptic()

        if (reconnectAttempts < maxReconnectAttempts && isRunning) {
            reconnectAttempts++
            val delaySec = minOf(reconnectAttempts * 2, 8)
            connectionState = "RECONNECTING ($reconnectAttempts/$maxReconnectAttempts in ${delaySec}s)"
            notifyStatusChanged("🟠 Связь прервана ($reason). Авто-переподключение через ${delaySec}с ($reconnectAttempts/$maxReconnectAttempts)...")

            reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
            val reconTask = Runnable {
                reconnectRunnable = null
                if (isRunning && activeApiKey.isNotBlank() && selectedEngine == TranslationEngine.LIVE_WEBSOCKET) {
                    try {
                        webSocket?.cancel()
                    } catch (e: Exception) {}
                    webSocket = null
                    connectWebSocket(activeApiKey)
                }
            }
            reconnectRunnable = reconTask
            mainHandler.postDelayed(reconTask, delaySec * 1000L)
        } else {
            connectionState = "FAILED (Max reconnects reached)"
            lastError = "Связь потеряна: $reason"
            logEvent("RECONNECT_FAILED_FINAL")
            notifyStatusChanged("🔴 Соединение разорвано: $reason")
            stopSelf()
        }
    }

    private fun sendSetup(ws: WebSocket) {
        clearLivePcmQueue()
        val setupJson = LiveTranslateReference.buildSetup()
        val benchmark = liveBenchmark
        if (benchmark != null && benchmark.profile != "baseline") {
            val setup = setupJson.getJSONObject("setup")
            val instruction = benchmark.instruction
            if (instruction == null) {
                setup.remove("systemInstruction")
            } else {
                setup.put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", instruction))))
            }
        }
        val enqueued = ws.send(setupJson.toString())
        logEvent("SETUP_SENT", "model=${LiveTranslateReference.MODEL_NAME}, target=${LiveTranslateReference.TARGET_LANGUAGE_CODE}, echoTargetLanguage=false")
        if (!enqueued) {
            Log.e(tag, "Ошибка отправки Setup: ws.send вернул false!")
            logEvent("SETUP_SEND_FAILED")
            handleConnectionDrop("Сбой отправки Setup в сокет")
            return
        }

        // Запуск Watchdog таймера на случай зависания Google при инициализации сессии (5 сек)
        setupWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        val watchdog = Runnable {
            if (isRunning && !isSetupComplete && webSocket === ws) {
                Log.w(tag, "Setup Complete Watchdog: ответ setupComplete не получен в течение 5с. Переподключение...")
                logEvent("SETUP_TIMEOUT", "Waited 5s for setupComplete")
                webSocket = null
                try {
                    ws.cancel()
                } catch (e: Exception) {}
                handleConnectionDrop("Таймаут инициализации Gemini Live (setupComplete не получен)")
            }
        }
        setupWatchdogRunnable = watchdog
        mainHandler.postDelayed(watchdog, 5000L)
    }

    private fun handleServerMessage(jsonText: String, generation: Long, source: WebSocket) {
        if (!isLiveEngineActive()) {
            Log.d(TAG, "handleServerMessage skipped: engine is $selectedEngine")
            return
        }
        val output = liveAudioOutput
        var playbackGeneration = output?.playback?.generationForEnqueue()
        try {
            serverMessagesReceived++
            val root = JSONObject(jsonText)

            // 1. Сигнал ротации goAway от сервера Google Live
            if (root.has("goAway")) {
                val goAwayObj = root.optJSONObject("goAway")
                val timeLeft = goAwayObj?.optString("timeLeft", "") ?: ""
                liveBenchmark?.note("go_away", "time_left" to timeLeft)
                logEvent("SERVER_GO_AWAY", "timeLeft=$timeLeft")
                Log.w(tag, "Получен сигнал goAway от Google Live (timeLeft=$timeLeft). Планирование чистой ротации...")
                val currentWs = webSocket
                isRotationPending = true
                goAwayRunnable?.let { mainHandler.removeCallbacks(it) }

                fun performGracefulClose() {
                    if (isRunning && webSocket === currentWs) {
                        try {
                            isSetupComplete = false
                            currentWs?.close(1000, "Clean session rotation")
                        } catch (e: Exception) {
                            currentWs?.cancel()
                        }
                    }
                }

                if (activeTranslationTurnId != null || hasPendingTranslation) {
                    val runnable = Runnable { performGracefulClose() }
                    goAwayRunnable = runnable
                    mainHandler.postDelayed(runnable, 8000L)
                } else {
                    val runnable = Runnable { performGracefulClose() }
                    goAwayRunnable = runnable
                    mainHandler.postDelayed(runnable, 2000L)
                }
            }

            // 3. Подтверждение готовности setupComplete
            if (root.has("setupComplete")) {
                if (!liveSocketGate.markReady(generation, source)) return
                setupWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                setupWatchdogRunnable = null
                isSetupComplete = true
                Log.d(tag, "Setup завершён! Запуск микрофона...")
                connectionState = "READY (Streaming)"
                if (reconnectAttempts > 0) {
                    logEvent("RECONNECT_SUCCESS", "attempts=$reconnectAttempts")
                    reconnectAttempts = 0
                }
                logEvent("SETUP_COMPLETE", "(model=${LiveTranslateReference.MODEL_NAME}, mic=$activeAudioSource)")
                liveBenchmark?.note("setup_complete", "generation" to generation)
                notifyStatusChanged("🟢 Соединение с Gemini Live активно.")
                updateOngoingNotification(
                    "🟢 Gemini Live подключён",
                    "Перевод итальянской и английской речи на русский"
                )
                mainHandler.post {
                    if (!isLiveEngineActive() || !liveSocketGate.isCurrent(generation, source)) return@post
                    val current = liveAudioOutput
                    val selection = current?.selection ?: selectedLiveOutput
                    if (!isAudioMuted && current?.expectedId == null &&
                        (selection.route != LiveOutputRoute.AUTOMATIC || splitBluetoothMedia)) {
                        notifyStatusChanged(liveOutputWaitingMessage(selection))
                    }
                    startRecording()
                }
                return
            }

            // 3.1 Обработка серверных ошибок Google Live
            if (root.has("error")) {
                val errObj = root.optJSONObject("error")
                val code = errObj?.optInt("code", 0) ?: 0
                liveBenchmark?.note("server_error", "code" to code)
                val msg = errObj?.optString("message", "") ?: errObj?.toString() ?: "Unknown error"
                val errText = "Ошибка сервера Google Live ($code): $msg"
                lastError = errText
                isSetupComplete = false
                mainHandler.removeCallbacks(simulIdleRunnable)
                logEvent("SERVER_ERROR", "code=$code, message=$msg")
                notifyStatusChanged("🔴 $errText")
                Log.e(tag, errText)
                triggerFailureHaptic()
                try {
                    webSocket?.cancel()
                } catch (e: Exception) {}
                webSocket = null
                if (code == 400 || code == 401 || code == 403) {
                    // Неисправимая ошибка (неверный запрос или доступ запрещён) — полная остановка
                    isRunning = false
                    isServiceActive = false
                    try {
                        audioRecord?.stop()
                    } catch (e: Exception) {}
                    updateOngoingNotification("🔴 Ошибка $code", errText)
                    stopSelf()
                } else {
                    // Восстановимая ошибка (429 rate limit, 5xx) — переподключение
                    handleConnectionDrop(errText)
                }
                return
            }

            val serverContent = root.optJSONObject("serverContent")
            if (!LiveTranslateReference.hasContentEvent(root)) {
                return
            }

            // Мгновенный Barge-in: сбрасываем звук при прерывании
            if (serverContent?.optBoolean("interrupted", false) == true || root.optBoolean("interrupted", false)) {
                liveBenchmark?.note("interrupted")
                hasPendingTranslation = false
                currentTurnInputSpeech = null
                activeTranslationTurnId = null
                activeDialogueTurn = null
                playbackGeneration = output?.let(::resetLivePlayback)
                mainHandler.removeCallbacks(simulIdleRunnable)
                finalizeCurrentTurn()
            }

            // 4. Распознанная речь (inputAudioTranscription / inputTranscription / interimInputTranscription / userTurn)
            val inputObj = serverContent?.optJSONObject("inputTranscription")
                ?: serverContent?.optJSONObject("inputAudioTranscription")
                ?: serverContent?.optJSONObject("interimInputTranscription")
                ?: root.optJSONObject("inputTranscription")
                ?: root.optJSONObject("inputAudioTranscription")
                ?: root.optJSONObject("interimInputTranscription")
            var inputText = inputObj?.optString("text", "") ?: ""

            // Fallback на userTurn при наличии
            if (inputText.isEmpty() && serverContent != null) {
                val userTurn = serverContent.optJSONObject("userTurn")
                val userParts = userTurn?.optJSONArray("parts")
                if (userParts != null) {
                    val sb = StringBuilder()
                    for (i in 0 until userParts.length()) {
                        val pt = userParts.getJSONObject(i).optString("text", "")
                        if (pt.isNotEmpty()) sb.append(pt)
                    }
                    inputText = sb.toString()
                }
            }

            if (inputText.isNotEmpty()) {
                liveBenchmark?.note("input_transcription", "text" to inputText, "finished" to inputObj?.optBoolean("finished"))
                val cleanedInput = inputTagCleaner.clean(inputText)
                if (cleanedInput.isNotEmpty()) {
                    recordInputSpeech(cleanedInput)
                }
            }

            // 5. Субтитры перевода (outputTranscription)
            val outputText = LiveTranslateReference.outputText(serverContent ?: root)
                .ifEmpty { LiveTranslateReference.outputText(root) }
            val outputObj = serverContent?.optJSONObject("outputTranscription")
                ?: root.optJSONObject("outputTranscription")
            val isFinished = outputObj?.optBoolean("finished", false) == true ||
                             serverContent?.optBoolean("finished", false) == true ||
                             root.optBoolean("finished", false)

            var translationReceived = false

            if (outputText.isNotEmpty()) {
                liveBenchmark?.note("output_transcription", "text" to outputText, "finished" to isFinished)
                val cleanedOutput = cleanServerTags(outputText)
                if (cleanedOutput.isNotEmpty()) {
                    recordTranslationOutput(cleanedOutput)
                    translationReceived = true
                }
            }

            // 6. Аудио PCM из modelTurn.parts
            val modelTurn = serverContent?.optJSONObject("modelTurn") ?: root.optJSONObject("modelTurn")
            if (modelTurn != null) {
                val parts = modelTurn.optJSONArray("parts")
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val part = parts.getJSONObject(i)
                        val inlineData = part.optJSONObject("inlineData")
                        if (inlineData != null) {
                            val base64Pcm = inlineData.optString("data", "")
                            if (base64Pcm.isNotEmpty()) {
                                serverAudioChunksReceived++
                                val benchmark = liveBenchmark
                                val debugPcm = benchmark?.let {
                                    Base64.decode(base64Pcm, Base64.DEFAULT).also { pcm ->
                                        it.receivedAudio(pcm, inlineData.optString("mimeType"), pcm16Peak(pcm))
                                    }
                                }
                                val ticket = playbackGeneration
                                if (!isAudioMuted && output != null && ticket != null && liveAudioOutput === output) {
                                    val pcmBytes = debugPcm ?: Base64.decode(base64Pcm, Base64.DEFAULT)
                                    if (output.playback.enqueue(ticket, pcmBytes)) {
                                        val peak = pcm16Peak(pcmBytes)
                                        audioPlaybackLastPcmPeak = peak
                                        if (peak == 0) audioPlaybackSilentChunks.incrementAndGet()
                                        audioPlaybackChunksEnqueued.incrementAndGet()
                                        audioPlaybackBytesEnqueued.addAndGet(pcmBytes.size.toLong())
                                        val count = audioPlaybackChunksEnqueued.get()
                                        if (count == 1L || count % 50L == 0L) {
                                            logEvent(
                                                "SERVER_AUDIO_ENQUEUED",
                                                "chunks=$count bytes=${audioPlaybackBytesEnqueued.get()} " +
                                                    "chunkBytes=${pcmBytes.size} pcmPeak=$peak silentChunks=${audioPlaybackSilentChunks.get()}"
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Управление скользящим таймером бездействия при получении чанков перевода
            if (translationReceived) {
                mainHandler.removeCallbacks(simulIdleRunnable)
                mainHandler.postDelayed(simulIdleRunnable, SIMUL_IDLE_DELAY_MS)
            }

            // 7. Проверка завершения хода (turnComplete / finished) и финализация карточки
            val turnComplete = isFinished ||
                               serverContent?.optBoolean("turnComplete", false) == true ||
                               root.optBoolean("turnComplete", false) ||
                               (modelTurn?.optBoolean("turnComplete", false) == true)
            if (turnComplete) {
                liveBenchmark?.note("turn_complete")
                activeTranslationTurnId = null
                synchronized(sessionDialogueTurns) {
                    for (i in 0 until sessionDialogueTurns.size) {
                        val turn = sessionDialogueTurns[i]
                        // Финализируем ход только если перевод уже получен и грамматически завершен (. ! ?)
                        // Если русский перевод ещё пуст (в полёте по сети), КАТЕГОРИЧЕСКИ НЕЛЬЗЯ финализировать!
                        if (!turn.isFinalized && turn.russianText.isNotBlank()) {
                            val isEnding = isSentenceEnding(turn.russianText) &&
                                !isContinuation(turn.russianText) &&
                                !isContinuation(turn.italianText)
                            if (isEnding) {
                                turn.isFinalized = true
                                turn.lastActivityTime = System.currentTimeMillis()
                                val turnCopy = turn.copy()
                                onDialogueTurnUpdated?.invoke(i, turnCopy, false)
                            }
                        }
                    }
                }
                if (isRotationPending) {
                    Log.d(tag, "Ход завершён, выполняется запланированная ротация goAway...")
                    goAwayRunnable?.let { mainHandler.removeCallbacks(it) }
                    goAwayRunnable = null
                    isRotationPending = false
                    val currentWs = webSocket
                    if (isRunning && currentWs != null) {
                        try {
                            isSetupComplete = false
                            currentWs.close(1000, "Clean session rotation")
                        } catch (e: Exception) {
                            currentWs.cancel()
                        }
                    }
                }
            }

            onTelemetryUpdated?.invoke(micPeakAmplitude, chunksSent, serverTextChunksReceived + serverAudioChunksReceived)
        } catch (e: Exception) {
            Log.e(tag, "Ошибка парсинга: ${e.message}")
            lastError = "Парсинг ответа: ${e.message}"
            logEvent("PARSE_ERROR", "${e.message}")
        }
    }

    private fun attachHardwareEffects(sessionId: Int, skipNoiseSuppressor: Boolean = false) {
        releaseHardwareEffects()
        try {
            if (AutomaticGainControl.isAvailable()) {
                hwAgc = AutomaticGainControl.create(sessionId)?.apply {
                    enabled = true
                    Log.d(tag, "Hardware AutomaticGainControl активирован (sessionId=$sessionId)")
                    logEvent("HW_AGC_ENABLED", "sessionId=$sessionId")
                }
            } else {
                logEvent("HW_AGC_UNAVAILABLE")
            }
        } catch (e: Exception) {
            Log.w(tag, "Ошибка активации HW AGC: ${e.message}")
        }

        if (skipNoiseSuppressor) {
            logEvent("HW_NS_SKIPPED", "VOICE_RECOGNITION active (room mic speech preserved)")
            Log.d(tag, "NoiseSuppressor пропущен для VOICE_RECOGNITION (сохранение дальней речи)")
            return
        }

        try {
            if (NoiseSuppressor.isAvailable()) {
                hwNs = NoiseSuppressor.create(sessionId)?.apply {
                    enabled = true
                    Log.d(tag, "Hardware NoiseSuppressor активирован (sessionId=$sessionId)")
                    logEvent("HW_NS_ENABLED", "sessionId=$sessionId")
                }
            } else {
                logEvent("HW_NS_UNAVAILABLE")
            }
        } catch (e: Exception) {
            Log.w(tag, "Ошибка активации HW NS: ${e.message}")
        }
    }

    private fun attachBenchmarkEffect(benchmark: LiveAudioBenchmark, sessionId: Int) {
        releaseHardwareEffects()
        val mode = benchmark.effects
        val effect = try {
            when (mode) {
                "ns" -> NoiseSuppressor.create(sessionId).also { hwNs = it }
                "agc" -> AutomaticGainControl.create(sessionId).also { hwAgc = it }
                "aec" -> AcousticEchoCanceler.create(sessionId).also { benchmarkAec = it }
                else -> null
            }
        } catch (_: RuntimeException) {
            null
        }
        val enabled = try {
            effect != null && effect.setEnabled(true) == android.media.audiofx.AudioEffect.SUCCESS && effect.enabled
        } catch (_: RuntimeException) {
            false
        }
        benchmark.note("capture_effects", "mode" to mode, "available" to (effect != null), "enabled" to enabled)
    }

    private fun releaseHardwareEffects() {
        try {
            benchmarkAec?.release()
        } catch (_: RuntimeException) {
        }
        benchmarkAec = null
        try {
            hwAgc?.release()
        } catch (e: Exception) {}
        hwAgc = null
        try {
            hwNs?.release()
        } catch (e: Exception) {}
        hwNs = null
    }

    private fun createAudioRecord(
        sampleRate: Int, bufferSize: Int, preferredInput: AudioDeviceInfo?
    ): Pair<AudioRecord?, String> {
        val sources = if (selectedMicSource == MicSource.USB_C) {
            listOf(
                Pair(MediaRecorder.AudioSource.VOICE_RECOGNITION, "VOICE_RECOGNITION (USB-C)"),
                Pair(MediaRecorder.AudioSource.MIC, "MIC (USB-C)")
            )
        } else if (soundcoreCaptureOnly) {
            listOf(Pair(MediaRecorder.AudioSource.VOICE_COMMUNICATION, "VOICE_COMMUNICATION (Soundcore HFP)"))
        } else if (selectedMicSource == MicSource.SMARTPHONE) {
            listOf(
                Pair(MediaRecorder.AudioSource.CAMCORDER, "CAMCORDER (Направленный микрофон / Audio Zoom)"),
                Pair(MediaRecorder.AudioSource.VOICE_RECOGNITION, "VOICE_RECOGNITION (Распознавание речи)"),
                Pair(MediaRecorder.AudioSource.MIC, "MIC (Встроенный микрофон смартфона)"),
                Pair(MediaRecorder.AudioSource.DEFAULT, "DEFAULT")
            )
        } else {
            listOf(
                Pair(MediaRecorder.AudioSource.VOICE_COMMUNICATION, "VOICE_COMMUNICATION (Гарнитура/Bluetooth SCO)"),
                Pair(MediaRecorder.AudioSource.CAMCORDER, "CAMCORDER (Направленный микрофон)"),
                Pair(MediaRecorder.AudioSource.VOICE_RECOGNITION, "VOICE_RECOGNITION (Распознавание речи)"),
                Pair(MediaRecorder.AudioSource.MIC, "MIC (Стандартный микрофон)"),
                Pair(MediaRecorder.AudioSource.DEFAULT, "DEFAULT")
            )
        }

        val benchmark = liveBenchmark
        val sourceOverride = benchmark?.audioSource
        if (sourceOverride == MediaRecorder.AudioSource.UNPROCESSED &&
            getSystemService(AudioManager::class.java)?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) != "true") {
            benchmark?.note("capture_source_unavailable", "source" to sourceOverride)
            return Pair(null, "UNPROCESSED_UNAVAILABLE")
        }
        val candidates = if (sourceOverride == null) sources else listOf(Pair(sourceOverride, "benchmark_$sourceOverride"))
        for ((source, name) in candidates) {
            try {
                val record = AudioRecord(
                    source,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    Log.d(tag, "AudioRecord инициализирован с источником: $name")
                    if (preferredInput != null) {
                        try {
                            val accepted = record.setPreferredDevice(preferredInput)
                            logEvent("LIVE_INPUT_PREFERRED", "device=${describeAudioDevice(preferredInput)} accepted=$accepted")
                        } catch (e: Exception) {
                            Log.w(tag, "Ошибка setPreferredDevice: ${e.message}")
                        }
                    }
                    val skipNs = (source == MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    if (benchmark != null && benchmark.effects != "stock") {
                        attachBenchmarkEffect(benchmark, record.audioSessionId)
                    } else {
                        attachHardwareEffects(record.audioSessionId, skipNoiseSuppressor = skipNs)
                        benchmark?.note(
                            "capture_effects", "mode" to "stock", "agc" to (hwAgc?.enabled == true),
                            "ns" to (hwNs?.enabled == true)
                        )
                    }
                    benchmark?.note(
                        "capture_source", "requested_source" to source, "audio_source" to record.audioSource,
                        "sample_rate" to record.sampleRate,
                        "channel_count" to record.channelCount
                    )
                    return Pair(record, name)
                } else {
                    record.release()
                }
            } catch (e: Exception) {
                Log.w(tag, "Не удалось инициализировать AudioRecord с $name: ${e.message}")
            }
        }
        return Pair(null, "FAILED")
    }

    private fun startLiveArchive() {
        if (liveArchive != null) return
        try {
            archiveSegment++
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val id = "${timestamp}_${archiveSegment}_${java.util.UUID.randomUUID().toString().take(8)}"
            val directory = liveBenchmark?.directory ?: AudioRecordingManager.getRecordsDir(this)
            liveArchive = PcmArchive(directory, id, singleRecording = true, onFailure = { reason ->
                mainHandler.post {
                    logEvent("PCM_ARCHIVE_ERROR", reason)
                    notifyStatusChanged("⚠️ Запись аудио неполная: $reason")
                }
            })
            logEvent("PCM_ARCHIVE_START", "session=$id, format=wav_pcm16_16000_mono, source=shared_live_mic")
        } catch (e: Exception) {
            logEvent("PCM_ARCHIVE_ERROR", "${e.message}")
            notifyStatusChanged("⚠️ Не удалось начать запись аудио: ${e.message}")
        }
    }

    private fun stopLiveArchive() {
        val archive = liveArchive ?: return
        liveArchive = null
        val finalized = archive.close()
        logEvent("PCM_ARCHIVE_STOP", "finalized=$finalized, bytes=${archive.bytesWritten}, file=${archive.currentFile?.absolutePath}, error=${archive.failure}")
        liveBenchmark?.note(
            "capture_archive", "finalized" to finalized, "bytes" to archive.bytesWritten,
            "file" to archive.currentFile?.name, "error" to archive.failure
        )
    }

    private data class ExternalInputRead(
        val count: Int, val route: AudioDeviceInfo?, val routeValid: Boolean, val canPublish: Boolean
    )

    private fun readExternalPcm(input: LiveAndroidInput, buffer: ShortArray): ExternalInputRead? =
        synchronized(input.epoch) {
            if (liveAndroidInput !== input || input.epoch.retired) return@synchronized null
            val record = input.record
            val version = input.epoch.routeVersion
            val before = record.routedDevice
            val beforeMatched = before != null && input.expectedDevice?.matches(before) == true
            val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
            val after = record.routedDevice
            val allowed = beforeMatched && isLiveExternalInputAllowed(input, after)
            val canPublish = allowed && input.epoch.canPublish
            if (input.epoch.ready && !canPublish) {
                val reason = if (input.epoch.canPublish) "route_mismatch" else "routing_changed"
                requestLiveInputRecovery(input, reason)
            } else if (allowed) {
                // A zero-length nonblocking read drains all PCM already in this recorder.
                input.epoch.observeDrain(read, version)
            }
            ExternalInputRead(read, after, allowed, canPublish)
        }

    private fun <T> withLiveInputPcm(input: LiveAndroidInput, action: () -> T): T? =
        input.epoch.withPcm {
            if (!isLiveEngineActive() || liveAndroidInput !== input || selectedMicSource != input.source) {
                return@withPcm null
            }
            if (input.source.usesExternalAndroidInput && !isLiveExternalInputAllowed(input, input.record.routedDevice)) {
                requestLiveInputRecovery(input, "route_mismatch")
                return@withPcm null
            }
            if (input.epoch.canPublish) action() else null
        }

    private fun startRecordThread(input: LiveAndroidInput, soundcoreProbe: SoundcoreCaptureProbe?) {
        val record = input.record
        val source = input.source
        val external = source.usesExternalAndroidInput
        recordThread = Thread {
            val shortBuffer = ShortArray(1600)
            var lastInputRoute: String? = null
            val health = soundcoreProbe?.let { SoundcorePcmHealth() }
            var windowStart = SystemClock.elapsedRealtime()
            var lastValidReadAt = windowStart
            var signalWatchdog: LiveInputSignalWatchdog? = null
            var inputConfirmed = false

            while (isRunning && liveAndroidInput === input && !input.epoch.retired &&
                !Thread.currentThread().isInterrupted) {
                try {
                    if (!isLiveEngineActive() || selectedMicSource != source) {
                        Thread.sleep(20)
                        continue
                    }
                    val externalRead = if (external) readExternalPcm(input, shortBuffer) ?: break else null
                    val read = externalRead?.count ?: record.read(shortBuffer, 0, shortBuffer.size)
                    if (liveAndroidInput !== input || input.epoch.retired || Thread.currentThread().isInterrupted) break
                    lastAudioReadResult = read
                    if (read > 0) liveBenchmark?.capturedBytes?.addAndGet(2L * read)
                    val now = SystemClock.elapsedRealtime()
                    if (externalRead != null) {
                        val description = describeAudioDevice(externalRead.route)
                        if (description != lastInputRoute) {
                            lastInputRoute = description
                            logEvent("LIVE_INPUT_ACTUAL", "device=$description expectedId=${input.expectedDevice?.id}")
                        }
                        if (read < 0 || now - lastValidReadAt >= 4_000L) {
                            requestLiveInputRecovery(input, "read=$read validPCM=false")
                            continue
                        }
                        if (!externalRead.canPublish) {
                            micPeakAmplitude = 0
                            if (read <= 0 || !externalRead.routeValid) Thread.sleep(20)
                            continue
                        }
                        if (read > 0) lastValidReadAt = now
                    }
                    if (read < 0) {
                        audioReadErrors++
                        lastError = "AudioRecord.read ошибка: $read"
                        logEvent("MIC_READ_ERROR", "readResult=$read")
                        liveArchive?.markIncomplete("Microphone read failed: $read")
                        break
                    }
                    if (read == 0) {
                        Thread.sleep(20)
                        continue
                    }

                    var peak = 0
                    for (i in 0 until read) peak = maxOf(peak, kotlin.math.abs(shortBuffer[i].toInt()))
                    if (health != null) {
                        health.add(shortBuffer, read)
                        val watchdog = signalWatchdog ?: LiveInputSignalWatchdog(now).also { signalWatchdog = it }
                        val allZero = watchdog.observe(peak, now)
                        if (now - windowStart >= 5_000L || allZero) {
                            logEvent("SOUNDCORE_PCM_HEALTH", "samples=${health.samples} zero=${health.zeroSamples} peak=${health.peak} rms=${health.rms}")
                            health.reset()
                            windowStart = now
                        }
                        if (allZero) {
                            requestLiveInputRecovery(input, "all_zero_pcm")
                            continue
                        }
                        if (!watchdog.hasSignal) continue
                    }
                    val pcm = LiveTranslateReference.encodePcm(shortBuffer, read)
                    val published = withLiveInputPcm(input) {
                        liveArchive?.offer(pcm)
                        offerLivePcm(source, pcm, input)
                        true
                    } ?: false
                    if (!published) continue

                    micPeakAmplitude = ((peak * 100) / 32767).coerceIn(0, 100)
                    sessionMaxAmplitude = maxOf(sessionMaxAmplitude, micPeakAmplitude)
                    if (externalRead != null) {
                        soundcoreProbe?.observeRead(read, input.expectedDevice?.id, externalRead.route?.id)
                        if (!inputConfirmed) {
                            inputConfirmed = true
                            mainHandler.post {
                                val label = withLiveInputPcm(input) { externalRead.route?.productName }
                                if (label != null) notifyStatusChanged("Микрофон подтверждён: $label.")
                            }
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (error: Exception) {
                    Log.e(tag, "Ошибка в потоке записи", error)
                    lastError = "Поток записи: ${error.message}"
                    logEvent("RECORD_THREAD_ERROR", "${error.message}")
                    if (isRunning && liveAndroidInput === input && !input.epoch.retired) {
                        if (external) requestLiveInputRecovery(input, "exception=${error.javaClass.simpleName}")
                        else liveArchive?.markIncomplete("Microphone capture failed: ${error.message}")
                    }
                    break
                }
            }
        }
        recordThread?.start()
    }

    @Synchronized
    private fun offerLivePcm(mic: MicSource, pcm: ByteArray, capture: LiveAndroidInput? = null): Boolean {
        if (!isLiveEngineActive() || selectedMicSource != mic ||
            (capture != null && liveAndroidInput !== capture)) {
            livePcmRejectedChunks.incrementAndGet()
            return false
        }
        val chunk = LiveInputChunk(mic, pcm, capture, livePcmSequence.incrementAndGet(), SystemClock.elapsedRealtime())
        livePcmOfferedBytes.addAndGet(pcm.size.toLong())
        if (audioSendQueue.offer(chunk)) return true
        val dropped = audioSendQueue.poll()
        if (dropped != null) {
            livePcmOverflowBytes.addAndGet(dropped.pcm.size.toLong())
            if (dropped.source == MicSource.SOUNDCORE_D3200) {
                val count = d3200PcmDropped.incrementAndGet()
                if (count == 1L || count % 250L == 0L) logD3200("queue_overflow dropped=$count")
            }
        }
        val queued = audioSendQueue.offer(chunk)
        if (!queued) livePcmOverflowBytes.addAndGet(pcm.size.toLong())
        return queued
    }

    private fun startRecording() {
        val source = selectedMicSource
        if (!isLiveEngineActive() || !isSetupComplete || source != foregroundSource) return
        val benchmark = liveBenchmark
        if (benchmark?.wav != null) {
            if (sendThread == null) startAudioSender()
            if (!benchmark.started) startBenchmarkWav(benchmark, source)
            return
        }
        if (source == MicSource.SOUNDCORE_D3200) {
            startD3200()
        } else if (audioRecord?.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            if (source.usesExternalAndroidInput && (inputRecoveryPending || inputRecoveryExhausted)) return
            if (liveAndroidInput != null) stopAndroidCapture()
            if (!startAndroidInput()) return
        }
        if (sendThread == null) startAudioSender()
        if (benchmark != null && !benchmark.started) startBenchmarkMicrophone(benchmark)
    }

    private fun scheduleBenchmark(benchmark: LiveAudioBenchmark, delayMs: Long, callback: () -> Unit) {
        mainHandler.postAtTime({
            if (isRunning && liveBenchmark === benchmark) callback()
        }, benchmark, SystemClock.uptimeMillis() + delayMs)
    }

    private fun startBenchmarkWav(benchmark: LiveAudioBenchmark, source: MicSource) {
        val wav = checkNotNull(benchmark.wav)
        val info = checkNotNull(benchmark.wavInfo)
        benchmark.started = true
        activeAudioSource = "DEBUG_WAV"
        startLiveArchive()
        Log.i(LiveAudioBenchmark.TAG, "LIVE_BENCH_READY id=${benchmark.id} mode=wav")
        benchmarkReplayThread = Thread({
            try {
                benchmark.note("input_begin", "bytes" to info.dataSize, "sample_rate" to info.sampleRate)
                val sha256 = LiveBenchmarkReplay.send(
                    wav, info, benchmark.chunkMs, benchmark.tailMs,
                    SystemClock::elapsedRealtimeNanos, TimeUnit.NANOSECONDS::sleep
                ) { pcm ->
                    if (!isLiveEngineActive() || Thread.currentThread().isInterrupted) throw InterruptedException()
                    benchmark.capturedBytes.addAndGet(pcm.size.toLong())
                    liveArchive?.offer(pcm)
                    offerLivePcm(source, pcm)
                }
                benchmark.note("input_replay_end", "pcm_sha256" to sha256.joinToString("") { "%02x".format(it) })
                scheduleBenchmark(benchmark, 1000L) {
                    benchmark.outcome = "observation_elapsed"
                    stopSelf()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (error: Exception) {
                benchmark.note("replay_error", "type" to error.javaClass.simpleName)
                scheduleBenchmark(benchmark, 0L) {
                    benchmark.outcome = "replay_error"
                    stopSelf()
                }
            }
        }, "PocketHUD-BenchmarkReplay").apply { start() }
    }

    private fun startBenchmarkMicrophone(benchmark: LiveAudioBenchmark) {
        benchmark.started = true
        Log.i(LiveAudioBenchmark.TAG, "LIVE_BENCH_READY id=${benchmark.id} mode=microphone")
        scheduleBenchmark(benchmark, 3000L) {
            val now = SystemClock.elapsedRealtime()
            benchmark.note("input_begin", "planned_playback_ms" to benchmark.playbackMs)
            Log.i(LiveAudioBenchmark.TAG, "LIVE_BENCH_INPUT_BEGIN id=${benchmark.id} elapsed_ms=$now")
        }
        scheduleBenchmark(benchmark, 4000L + benchmark.playbackMs + benchmark.tailMs) {
            benchmark.outcome = "observation_elapsed"
            stopSelf()
        }
    }

    private fun finishBenchmark(benchmark: LiveAudioBenchmark) {
        val turns = JSONArray()
        synchronized(sessionDialogueTurns) {
            for (turn in sessionDialogueTurns) {
                turns.put(JSONObject().put("italian", turn.italianText)
                    .put("russian", turn.russianText).put("finalized", turn.isFinalized))
            }
        }
        benchmark.finish(
            JSONObject().put("model", LiveTranslateReference.MODEL_NAME)
                .put("source_bytes", benchmark.wavInfo?.dataSize ?: JSONObject.NULL)
                .put("captured_bytes", benchmark.capturedBytes.get())
                .put("offered_bytes", livePcmOfferedBytes.get())
                .put("ws_accepted_bytes", livePcmAcceptedBytes.get())
                .put("overflow_bytes", livePcmOverflowBytes.get())
                .put("cleared_bytes", livePcmClearedBytes.get())
                .put("not_sent_bytes", livePcmNotSentBytes.get())
                .put("rejected_chunks", livePcmRejectedChunks.get())
                .put("max_queue_delay_ms", livePcmMaxQueueDelayMs.get())
                .put("queued_chunks", audioSendQueue.size)
                .put("server_messages", serverMessagesReceived)
                .put("playback_enqueued_bytes", audioPlaybackBytesEnqueued.get())
                .put("playback_written_bytes", audioPlaybackBytesWritten.get())
                .put("playback_write_errors", audioPlaybackWriteErrors.get())
                .put("speaker_fallback", forceSpeakerOutput)
                .put("dialogue_turns", turns)
        )
        benchmarkPreviousDialogue?.let { previous ->
            synchronized(sessionDialogueTurns) {
                sessionDialogueTurns.clear()
                sessionDialogueTurns.addAll(previous.turns)
            }
            synchronized(sessionItalianBuilder) {
                sessionItalianBuilder.setLength(0)
                sessionItalianBuilder.append(previous.italian)
            }
            synchronized(sessionRussianBuilder) {
                sessionRussianBuilder.setLength(0)
                sessionRussianBuilder.append(previous.russian)
            }
            lastDiagnosticSnapshot = previous.diagnostics
        }
        benchmarkPreviousDialogue = null
        liveBenchmark = null
    }

    private fun startAndroidInput(): Boolean {
        val mic = selectedMicSource
        val manager = getSystemService(AudioManager::class.java)
        val preferred = manager?.let { preferredLiveInput(it, mic) }
        val expected = preferred?.takeIf { mic.usesExternalAndroidInput }?.confirmedDevice()
        if (mic.usesExternalAndroidInput) {
            if (expected == null) {
                logEvent("LIVE_INPUT_WAITING", "source=$mic")
                notifyStatusChanged(liveInputWaitingMessage(mic, reselect = liveInputDeviceKey != null))
                return false
            }
            liveInputDeviceKey = expected.key
            notifyStatusChanged(liveInputWaitingMessage(mic))
        }
        val sampleRate = 16000
        val minBufferSize = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        // Буфер не менее 2 секунд (64 КБ), чтобы гарантировать отсутствие переполнения
        val bufferSize = maxOf(minBufferSize * 4, sampleRate * 2 * 2)

        val (record, sourceName) = createAudioRecord(sampleRate, bufferSize, preferred)
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            val err = "🔴 Ошибка: микрофон недоступен ни в одном режиме"
            lastError = err
            logEvent("MIC_INIT_FAILED")
            notifyStatusChanged(err)
            if (!mic.usesExternalAndroidInput) stopSelf()
            return false
        }

        val input = LiveAndroidInput(record, mic, expected)
        liveAndroidInput = input
        activeAudioSource = sourceName
        logEvent("RECORDING_START", "source=$activeAudioSource, bufferSize=$bufferSize")

        try {
            if (mic.usesExternalAndroidInput) {
                record.addOnRoutingChangedListener(liveInputRoutingListener, audioRoutingHandler)
            }
            record.startRecording()
        } catch (e: Exception) {
            val err = "🔴 Ошибка старта микрофона: ${e.message}"
            lastError = err
            logEvent("MIC_START_ERROR", "${e.message}")
            notifyStatusChanged(err)
            stopAndroidCapture()
            if (!mic.usesExternalAndroidInput) stopSelf()
            return false
        }

        startLiveArchive()
        val soundcoreProbe = if (preferred?.let(::isSoundcoreWork) == true) SoundcoreCaptureProbe() else null
        if (mic.usesBluetoothInput) {
            mainHandler.postDelayed({
                if (isLiveEngineActive() && liveAndroidInput === input && !input.epoch.retired &&
                    selectedMicSource == mic) {
                    val communication = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                        manager?.communicationDevice else null
                    val routedInput = record.routedDevice
                    val routedOutput = liveAudioOutput?.playback?.withTrack { it.routedDevice }
                    val verifiedSamples = soundcoreProbe?.verifiedSamples
                    logEvent("BT_ROUTE_SNAPSHOT", "input=${describeAudioDevice(routedInput)}; output=${describeAudioDevice(routedOutput)}; communication=${describeAudioDevice(communication)}; mode=${manager?.mode}; splitMedia=$splitBluetoothMedia; soundcoreSamples=$verifiedSamples")
                    if (verifiedSamples != null && (verifiedSamples == 0L ||
                            !isSoundcoreDictationRoute(input.expectedDevice?.id, routedInput?.id))) {
                        logEvent("SOUNDCORE_SCO_INPUT_UNAVAILABLE", "input=${describeAudioDevice(routedInput)} samples=$verifiedSamples")
                    }
                }
            }, if (soundcoreProbe != null) 2500L else 2000L)
        }
        // Поток 1: Неблокирующий захват PCM звука с микрофона в audioSendQueue
        startRecordThread(input, soundcoreProbe)
        return true
    }

    private fun liveInputWaitingMessage(mic: MicSource, reselect: Boolean = false): String {
        val label = when (mic) {
            MicSource.USB_C -> "USB-C"
            MicSource.SOUNDCORE_SCO -> "Soundcore Work"
            else -> "Bluetooth"
        }
        val instruction = if (reselect) " Выбери этот источник ещё раз." else ""
        return "Ожидаю микрофон $label. Запись приостановлена.$instruction"
    }

    private fun requestLiveInputRecovery(input: LiveAndroidInput, reason: String) {
        val mic = input.source
        synchronized(input.epoch) {
            if (!isLiveEngineActive() || liveAndroidInput !== input ||
                selectedMicSource != mic || !input.epoch.retire()) return
            clearLivePcmQueue()
        }
        mainHandler.post {
            if (!isRunning || liveAndroidInput !== input) return@post
            val reconfigure = reason != "routing_changed" ||
                !isLiveExternalInputAllowed(input, input.record.routedDevice)
            stopAndroidCapture()
            if (!isLiveEngineActive() || selectedMicSource != mic) return@post
            if (inputRecoveryAttempts >= 2) {
                inputRecoveryExhausted = true
                logEvent("LIVE_INPUT_RECOVERY_EXHAUSTED", "source=$mic reason=$reason")
                notifyStatusChanged(liveInputWaitingMessage(mic, reselect = true))
                return@post
            }
            inputRecoveryAttempts++
            inputRecoveryPending = true
            logEvent("LIVE_INPUT_RECOVERY", "source=$mic attempt=$inputRecoveryAttempts reason=$reason")
            notifyStatusChanged(liveInputWaitingMessage(mic))
            if (reconfigure) {
                setupAudioRouting(keepInputSelection = true)
                refreshLiveOutputRoute()
            }
            val generation = ++inputRoutingGeneration
            mainHandler.postDelayed({
                if (inputRoutingGeneration == generation) {
                    inputRecoveryPending = false
                    if (liveAndroidInput == null && selectedMicSource == mic) startRecording()
                }
            }, 750L)
        }
    }

    private fun startAudioSender() {
        sendThread = Thread {
            var lastTelemetryEmit = 0L
            var lastLogStreamEmit = 0L

            while (isRunning && !Thread.currentThread().isInterrupted) {
                try {
                    // Защита: не отправляем аудио в сокет, пока сервер не прислал setupComplete.
                    // Удерживаем чанки в audioSendQueue до подтверждения готовности сессии.
                    if (!isSetupComplete) {
                        try {
                            Thread.sleep(40)
                        } catch (e: InterruptedException) {
                            break
                        }
                        continue
                    }

                    val chunk = audioSendQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue

                    if (chunk.source != selectedMicSource) {
                        livePcmNotSentBytes.addAndGet(chunk.pcm.size.toLong())
                        continue
                    }
                    val delay = SystemClock.elapsedRealtime() - chunk.queuedAtMs
                    livePcmMaxQueueDelayMs.updateAndGet { previous -> maxOf(previous, delay) }
                    var acceptedBySocket = false
                    try {
                        val base64Data = Base64.encodeToString(chunk.pcm, Base64.NO_WRAP)
                        val payload = JSONObject().apply {
                            put("realtimeInput", JSONObject().apply {
                                put("audio", JSONObject().apply {
                                    put("mimeType", "audio/pcm;rate=16000")
                                    put("data", base64Data)
                                })
                            })
                        }.toString()
                        liveSocketGate.send { ws ->
                            if (!isLiveEngineActive() || chunk.source != selectedMicSource) return@send false
                            val capture = chunk.capture
                            val accepted = if (capture == null) {
                                ws.send(payload)
                            } else {
                                withLiveInputPcm(capture) { ws.send(payload) } ?: return@send false
                            }
                            if (accepted) {
                                acceptedBySocket = true
                                livePcmAcceptedBytes.addAndGet(chunk.pcm.size.toLong())
                                liveBenchmark?.note(
                                    "ws_accepted", "sequence" to chunk.sequence,
                                    "bytes" to chunk.pcm.size, "queue_delay_ms" to delay
                                )
                                chunksSent++
                                bytesSent += chunk.pcm.size
                                if (chunk.source == MicSource.SOUNDCORE_D3200) {
                                    val count = d3200PcmSent.incrementAndGet()
                                    if (count == 1L || count % 250L == 0L) logD3200("pcm_sent_to_gemini count=$count")
                                }
                            } else {
                                isSetupComplete = false
                                mainHandler.post {
                                    if (webSocket === ws && isRunning) handleConnectionDrop("Отправка аудио отклонена сокетом")
                                }
                            }
                            accepted
                        }
                    } finally {
                        if (!acceptedBySocket) livePcmNotSentBytes.addAndGet(chunk.pcm.size.toLong())
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastTelemetryEmit > 300) {
                        lastTelemetryEmit = now
                        onTelemetryUpdated?.invoke(
                            micPeakAmplitude,
                            chunksSent,
                            serverTextChunksReceived + serverAudioChunksReceived
                        )
                    }

                    // Периодический лог стриминга каждые 15 сек
                    if (now - lastLogStreamEmit > 15000) {
                        lastLogStreamEmit = now
                        logEvent(
                            "CHUNK_STREAMING",
                            "(chunks=$chunksSent, mic_peak=$micPeakAmplitude%) ${livePcmDiagnostics()}"
                        )
                    }
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.e(tag, "Ошибка в потоке отправки аудио: ${e.message}")
                    lastError = "Поток отправки: ${e.message}"
                    logEvent("SEND_THREAD_ERROR", "${e.message}")
                }
            }
        }
        sendThread?.start()
    }

    fun applyEngineChange(newEngine: TranslationEngine) {
        logEvent("ENGINE_SWITCH_REQUESTED", "newEngine=$newEngine")
        if (!isRunning) return

        mainHandler.post {
            if (!isRunning || selectedEngine != newEngine) return@post
            if (activeEngine == newEngine) {
                if (newEngine == TranslationEngine.LIVE_WEBSOCKET) startRecording()
                return@post
            }
            activeEngine = newEngine
            if (newEngine == TranslationEngine.CASCADED_REST) stopLiveOutput()
            liveSocketGate.begin()
            if (newEngine == TranslationEngine.CASCADED_REST) {
                // Shut down WebSocket Live components
                try {
                    sessionRotationRunnable?.let { mainHandler.removeCallbacks(it) }
                    sessionRotationRunnable = null
                    setupWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                    setupWatchdogRunnable = null
                    goAwayRunnable?.let { mainHandler.removeCallbacks(it) }
                    goAwayRunnable = null
                    reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
                    reconnectRunnable = null
                    mainHandler.removeCallbacks(simulIdleRunnable)
                    webSocket?.close(1000, "Switching to Cascaded REST")
                } catch (e: Exception) {
                    webSocket?.cancel()
                }
                webSocket = null
                isSetupComplete = false
                isRotationPending = false

                stopD3200("translation_engine_change")
                stopAndroidCapture()
                sendThread?.interrupt()
                sendThread = null
                stopLiveArchive()
                clearLivePcmQueue()

                // Start Cascaded REST components
                setupAudioRouting()
                initTts()
                initSpeechRecognizer()
                startListeningSafe()
                val statusMsg = "⚡ Каскадный режим активен (ASR + REST Flash)"
                notifyStatusChanged(statusMsg)
                updateOngoingNotification(
                    "⚡ Каскадный ASR+REST",
                    "PocketHUD v1.0.46: переключено на каскадный перевод (ASR + REST Flash)"
                )
            } else {
                // Shut down Cascaded REST components
                mainHandler.removeCallbacks(ttsWatchdogRunnable)
                try {
                    speechRecognizer?.stopListening()
                    speechRecognizer?.destroy()
                } catch (e: Exception) {}
                speechRecognizer = null

                try {
                    tts?.stop()
                } catch (e: Exception) {}
                isTtsSpeaking = false
                isRecognitionPaused = false

                // Start WebSocket Live components
                forceSpeakerOutput = false
                outputRecoveryAttempts = 0
                setupAudioRouting()
                initAudioOutput()
                val statusMsg = "🔵 Подключение к Google Gemini Live API..."
                notifyStatusChanged(statusMsg)
                updateOngoingNotification(
                    "🔵 Gemini Live WS",
                    "PocketHUD v1.0.46: переключено на Gemini Live WebSocket..."
                )
                connectWebSocket(activeApiKey)
            }
            onEngineChanged?.invoke(newEngine)
        }
    }

    fun applyRestModelChange(newModel: String) {
        logEvent("REST_MODEL_CHANGED", "newModel=$newModel")
        activeRestModel = newModel
        onRestModelChanged?.invoke(newModel)
    }

    fun applyTtsModeChange(newMode: TtsMode) {
        logEvent("TTS_MODE_CHANGED", "newMode=$newMode")
        onTtsModeChanged?.invoke(newMode)
    }

    fun isEarphoneConnected(): Boolean {
        return SmartTtsController.isEarphoneConnected(this)
    }

    private fun initTts() {
        if (tts != null) return
        try {
            tts = TextToSpeech(applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val result = tts?.setLanguage(Locale("ru", "RU"))
                    if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                        Log.w(tag, "Русский язык TTS не поддерживается или отсутствуют данные")
                        logEvent("TTS_LANG_UNSUPPORTED", "lang=ru-RU")
                    } else {
                        isTtsInitialized = true
                        tts?.setSpeechRate(1.1f)
                        tts?.setPitch(1.0f)
                        logEvent("TTS_INITIALIZED", "lang=ru-RU, rate=1.1")
                    }
                } else {
                    Log.w(tag, "Ошибка инициализации TextToSpeech: статус $status")
                    logEvent("TTS_INIT_FAILED", "status=$status")
                }
            }

            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    isTtsSpeaking = true
                    mainHandler.removeCallbacks(ttsWatchdogRunnable)
                    mainHandler.postDelayed(ttsWatchdogRunnable, 12000L)
                }

                override fun onDone(utteranceId: String?) {
                    isTtsSpeaking = false
                    mainHandler.removeCallbacks(ttsWatchdogRunnable)
                    mainHandler.postDelayed({
                        if (isRunning && selectedEngine == TranslationEngine.CASCADED_REST && !isTtsSpeaking) {
                            if (isRecognitionPaused) {
                                resumeRecognition()
                            } else if (!isAsrListening && !isAsrStarting) {
                                startListeningSafe()
                            }
                        }
                    }, 150L)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    isTtsSpeaking = false
                    mainHandler.removeCallbacks(ttsWatchdogRunnable)
                    mainHandler.post {
                        if (isRunning && selectedEngine == TranslationEngine.CASCADED_REST) {
                            if (isRecognitionPaused) {
                                resumeRecognition()
                            } else if (!isAsrListening && !isAsrStarting) {
                                startListeningSafe()
                            }
                        }
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    isTtsSpeaking = false
                    mainHandler.removeCallbacks(ttsWatchdogRunnable)
                    mainHandler.post {
                        if (isRunning && selectedEngine == TranslationEngine.CASCADED_REST) {
                            if (isRecognitionPaused) {
                                resumeRecognition()
                            } else if (!isAsrListening && !isAsrStarting) {
                                startListeningSafe()
                            }
                        }
                    }
                }
            })
        } catch (e: Exception) {
            Log.e(tag, "Исключение TextToSpeech: ${e.message}")
            logEvent("TTS_EXCEPTION", "${e.message}")
        }
    }

    private fun speakTts(russianText: String) {
        if (isAudioMuted || selectedTtsMode == TtsMode.MUTED || !isTtsInitialized || tts == null || russianText.isBlank()) return

        val earphoneConnected = isEarphoneConnected()
        if (earphoneConnected) privateOutputRequired = true
        if (requiresHeadphones() && !earphoneConnected) return
        val speechText = if (selectedTtsMode == TtsMode.GIST_ONLY) {
            SmartTtsController.extractGist(russianText)
        } else {
            russianText
        }

        val cleanSpeech = sanitizeTtsSpeech(speechText)
        if (cleanSpeech.isBlank()) return

        isTtsSpeaking = true

        // Устранение ослепления микрофона (R01, G01):
        // Если звук идет в наушники (earphoneConnected), НЕ вызываем pauseRecognition()!
        // SpeechRecognizer продолжает непрерывно слушать речь собеседника во время озвучки.
        if (!earphoneConnected) {
            pauseRecognition()
        } else {
            logEvent("TTS_SPEAK_CONTINUOUS_MIC", "Наушники подключены: микрофон НЕ глушится")
        }

        val utteranceId = "pockethud_tts_${System.currentTimeMillis()}"
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        val result = tts?.speak(cleanSpeech, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        logEvent("TTS_SPEAK", "utteranceId=$utteranceId, res=$result, earphone=$earphoneConnected, mode=$selectedTtsMode, text=\"$cleanSpeech\"")
        if (result != TextToSpeech.SUCCESS) {
            Log.w(tag, "tts.speak вернул код ошибки: $result, сброс состояния")
            isTtsSpeaking = false
            mainHandler.removeCallbacks(ttsWatchdogRunnable)
            if (!earphoneConnected) {
                resumeRecognition()
            } else if (!isAsrListening && !isAsrStarting) {
                startListeningSafe()
            }
        }
    }

    private fun sanitizeTtsSpeech(raw: String): String {
        return raw.replace(Regex("[«»\"'*\\[\\]{}()]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun initSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            val err = "🔴 Ошибка: SpeechRecognizer недоступен на данном устройстве"
            logEvent("SPEECH_RECOGNIZER_UNAVAILABLE")
            notifyStatusChanged(err)
            return
        }

        try {
            speechRecognizer?.destroy()
        } catch (e: Exception) {}

        recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "it-IT")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "it-IT")
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, "it-IT")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
        }

        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isAsrStarting = false
                    isAsrListening = true
                    consecutiveSpeechErrors = 0
                    notifyStatusChanged("⚡ Слушаю итальянскую речь (Каскадный ASR)...")
                }

                override fun onBeginningOfSpeech() {
                    isAsrListening = true
                    logEvent("ASR_SPEECH_START")
                }

                override fun onRmsChanged(rmsdB: Float) {
                    val amp = ((rmsdB + 2f) * 8.33f).toInt().coerceIn(0, 100)
                    micPeakAmplitude = amp
                    onTelemetryUpdated?.invoke(amp, chunksSent, serverTextChunksReceived)
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    isAsrListening = false
                    logEvent("ASR_SPEECH_END")
                }

                override fun onError(error: Int) {
                    isAsrStarting = false
                    isAsrListening = false
                    lastSpeechRecognitionError = error
                    val errName = when (error) {
                        SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO"
                        SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
                        SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK"
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
                        SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH"
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
                        SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
                        else -> "ERROR_$error"
                    }
                    if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        consecutiveSpeechErrors++
                    } else {
                        consecutiveSpeechErrors = 0
                    }
                    logEvent("ASR_ERROR", "code=$error, name=$errName, repeats=$consecutiveSpeechErrors")

                    // Flush any pending phrase so words are not lost on error
                    flushPendingPhrase()

                    if (isRunning && selectedEngine == TranslationEngine.CASCADED_REST && !isTtsSpeaking) {
                        val delayMs = when {
                            consecutiveSpeechErrors > 5 -> 1000L
                            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT -> 300L
                            else -> 50L
                        }
                        mainHandler.postDelayed({
                            startListeningSafe()
                        }, delayMs)
                    }
                }

                override fun onResults(results: Bundle?) {
                    isAsrStarting = false
                    isAsrListening = false
                    consecutiveSpeechErrors = 0
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val rawText = matches?.firstOrNull()?.trim()
                    if (!rawText.isNullOrBlank()) {
                        logEvent("ASR_FINAL_SPEECH", "\"$rawText\"")
                        handleSpeechResultWithDebounce(rawText)
                    }
                    if (isRunning && selectedEngine == TranslationEngine.CASCADED_REST && !isTtsSpeaking) {
                        mainHandler.postDelayed({
                            startListeningSafe()
                        }, 50L)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val partialText = matches?.firstOrNull()?.trim()
                    if (!partialText.isNullOrBlank()) {
                        val displayPartial = if (pendingPhraseBuilder.isNotEmpty()) {
                            "${pendingPhraseBuilder.toString().trim()} $partialText"
                        } else {
                            partialText
                        }
                        updateInterimSpeech(displayPartial)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
    }

    private fun handleSpeechResultWithDebounce(newChunk: String) {
        val now = System.currentTimeMillis()
        val isFirst = pendingPhraseBuilder.isEmpty()
        val timeSinceLast = now - lastSpeechArrivalTime
        lastSpeechArrivalTime = now

        // If pause since last speech is large (> 2500 ms), flush previous phrase first
        if (!isFirst && timeSinceLast > 2500L) {
            flushPendingPhrase()
        }

        if (pendingPhraseBuilder.isEmpty()) {
            pendingPhraseBuilder.append(newChunk)
            val turnId = commitFinalizedSpeech(newChunk)
            pendingPhraseTurnId = turnId
        } else {
            pendingPhraseBuilder.append(" ").append(newChunk)
            val mergedText = pendingPhraseBuilder.toString()
            pendingPhraseTurnId?.let { tid ->
                updateCommittedSpeech(tid, mergedText)
            }
        }

        // Cancel previous pending flush
        pendingDebounceRunnable?.let { speechDebounceHandler.removeCallbacks(it) }

        val currentMerged = pendingPhraseBuilder.toString().trim()
        val endsWithSentenceStop = currentMerged.endsWith(".") ||
                                   currentMerged.endsWith("?") ||
                                   currentMerged.endsWith("!") ||
                                   currentMerged.endsWith("...")
        val wordCount = currentMerged.split(Regex("\\s+")).size

        // If strong punctuation or complete phrase (>= 10 words), flush immediately
        if (endsWithSentenceStop || wordCount >= 10) {
            flushPendingPhrase()
        } else {
            // Otherwise wait 1200 ms for continuing clauses before translating
            val runnable = Runnable {
                flushPendingPhrase()
            }
            pendingDebounceRunnable = runnable
            speechDebounceHandler.postDelayed(runnable, 1200L)
        }
    }

    private fun flushPendingPhrase() {
        pendingDebounceRunnable?.let { speechDebounceHandler.removeCallbacks(it) }
        pendingDebounceRunnable = null
        val fullPhrase = pendingPhraseBuilder.toString().trim()
        val turnId = pendingPhraseTurnId
        pendingPhraseBuilder.clear()
        pendingPhraseTurnId = null

        if (fullPhrase.isNotBlank() && turnId != null) {
            logEvent("ASR_PHRASE_FLUSHED", "turnId=$turnId, phrase=\"$fullPhrase\"")

            // Track 1 (Edge ML Kit On-Device <80ms): мгновенный шепот сути в ухо и драфт на экран
            LocalTranslateManager.translate(
                fullPhrase,
                onResult = { draft ->
                    mainHandler.post {
                        deliverEdgeDraftTranslation(draft, turnId)
                    }
                },
                onError = { err ->
                    Log.w(tag, "Локальный ML Kit перевод не удался: ${err.message}")
                }
            )

            // Track 2 (Cloud Gemini REST ~450ms): контекстная полировка текста
            requestRestTranslation(fullPhrase, turnId)
        }
    }

    private fun updateCommittedSpeech(turnId: Long, updatedItalianText: String) {
        lastRecognizedInput = updatedItalianText
        onInputTextReceived?.invoke(updatedItalianText)
        synchronized(sessionDialogueTurns) {
            val turn = sessionDialogueTurns.find { it.id == turnId }
            if (turn != null) {
                turn.italianText = updatedItalianText
                turn.lastActivityTime = System.currentTimeMillis()
                val idx = sessionDialogueTurns.indexOf(turn)
                if (idx != -1) {
                    onDialogueTurnUpdated?.invoke(idx, turn.copy(), false)
                }
            }
            try {
                DialogueHistoryManager.saveCurrentSessionCache(this@PocketService, sessionDialogueTurns)
            } catch (e: Exception) {}
        }
        scheduleNotificationUpdate(
            "🗣️ $updatedItalianText",
            if (lastPostedSubtitleHistory.isNotBlank()) lastPostedSubtitleHistory else updatedItalianText
        )
    }

    private fun startListeningSafe() {
        if (!isRunning || selectedEngine != TranslationEngine.CASCADED_REST || isTtsSpeaking || isRecognitionPaused) {
            return
        }
        mainHandler.post {
            if (!isRunning || selectedEngine != TranslationEngine.CASCADED_REST || isTtsSpeaking || isRecognitionPaused) {
                return@post
            }
            if (isAsrStarting || isAsrListening) {
                return@post
            }
            isAsrStarting = true
            try {
                if (speechRecognizer == null) {
                    initSpeechRecognizer()
                }
                val intent = recognizerIntent ?: Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "it-IT")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
                }
                speechRecognizer?.startListening(intent)
                logEvent("ASR_LISTENING_START", "lang=it-IT")
            } catch (e: Exception) {
                isAsrStarting = false
                isAsrListening = false
                Log.w(tag, "Ошибка startListening: ${e.message}")
                logEvent("ASR_START_EXCEPTION", "${e.message}")
                mainHandler.postDelayed({
                    if (isRunning && selectedEngine == TranslationEngine.CASCADED_REST && !isTtsSpeaking) {
                        try {
                            speechRecognizer?.cancel()
                        } catch (ex: Exception) {}
                        startListeningSafe()
                    }
                }, 400L)
            }
        }
    }

    private fun pauseRecognition() {
        isRecognitionPaused = true
        mainHandler.post {
            isAsrStarting = false
            isAsrListening = false
            try {
                speechRecognizer?.stopListening()
                logEvent("ASR_PAUSED")
            } catch (e: Exception) {
                Log.w(tag, "Ошибка pauseRecognition: ${e.message}")
            }
        }
    }

    private fun resumeRecognition() {
        isRecognitionPaused = false
        logEvent("ASR_RESUMED")
        if (isRunning && selectedEngine == TranslationEngine.CASCADED_REST && !isTtsSpeaking) {
            startListeningSafe()
        }
    }

    private fun restartSpeechRecognizer() {
        mainHandler.post {
            isAsrStarting = false
            isAsrListening = false
            try {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
                speechRecognizer = null
            } catch (e: Exception) {}
            if (isRunning && selectedEngine == TranslationEngine.CASCADED_REST && !isTtsSpeaking) {
                initSpeechRecognizer()
                startListeningSafe()
            }
        }
    }

    private fun updateInterimSpeech(interim: String) {
        onInputTextReceived?.invoke(interim)
        synchronized(sessionDialogueTurns) {
            val now = System.currentTimeMillis()
            val curTurn = activeDialogueTurn
            if (curTurn != null && !curTurn.isFinalized) {
                curTurn.italianText = interim
                curTurn.lastActivityTime = now
                val idx = sessionDialogueTurns.indexOf(curTurn)
                if (idx != -1) {
                    onDialogueTurnUpdated?.invoke(idx, curTurn.copy(), false)
                }
            } else {
                val newTurn = DialogueTurn(
                    italianText = interim,
                    russianText = "",
                    timestamp = now,
                    lastActivityTime = now,
                    isFinalized = false
                )
                sessionDialogueTurns.add(newTurn)
                if (sessionDialogueTurns.size > 200) {
                    sessionDialogueTurns.removeAt(0)
                }
                activeDialogueTurn = newTurn
                val idx = sessionDialogueTurns.size - 1
                onDialogueTurnUpdated?.invoke(idx, newTurn.copy(), true)
            }
            try {
                DialogueHistoryManager.saveCurrentSessionCache(this@PocketService, sessionDialogueTurns)
            } catch (e: Exception) {
            }
        }
        scheduleNotificationUpdate(
            "🗣️ $interim",
            if (lastPostedSubtitleHistory.isNotBlank()) lastPostedSubtitleHistory else interim
        )
    }

    private fun commitFinalizedSpeech(finalText: String): Long {
        lastRecognizedInput = finalText
        appendToSessionBuilder(sessionItalianBuilder, finalText)
        onInputTextReceived?.invoke(finalText)

        synchronized(sessionDialogueTurns) {
            val now = System.currentTimeMillis()
            val curTurn = activeDialogueTurn
            val targetTurn = if (curTurn != null && !curTurn.isFinalized) {
                curTurn.italianText = finalText
                curTurn.lastActivityTime = now
                val idx = sessionDialogueTurns.indexOf(curTurn)
                if (idx != -1) {
                    onDialogueTurnUpdated?.invoke(idx, curTurn.copy(), false)
                }
                curTurn
            } else {
                val newTurn = DialogueTurn(
                    italianText = finalText,
                    russianText = "",
                    timestamp = now,
                    lastActivityTime = now,
                    isFinalized = false
                )
                sessionDialogueTurns.add(newTurn)
                if (sessionDialogueTurns.size > 200) {
                    sessionDialogueTurns.removeAt(0)
                }
                val idx = sessionDialogueTurns.size - 1
                onDialogueTurnUpdated?.invoke(idx, newTurn.copy(), true)
                newTurn
            }
            activeDialogueTurn = null
            try {
                DialogueHistoryManager.saveCurrentSessionCache(this@PocketService, sessionDialogueTurns)
            } catch (e: Exception) {}
            return targetTurn.id
        }
    }

    private fun requestRestTranslation(italianText: String, turnId: Long) {
        if (activeApiKey.isBlank()) {
            logEvent("REST_TRANSLATE_NO_KEY")
            return
        }

        logEvent("REST_TRANSLATE_REQUEST", "model=$activeRestModel, turnId=$turnId, text=\"$italianText\"")

        // Build candidate list prioritizing the currently active/selected model
        val candidateModels = ArrayList<String>().apply {
            add(activeRestModel)
            for (m in REST_FLASH_MODELS) {
                if (m != activeRestModel) {
                    add(m)
                }
            }
        }

        fun executeTranslationCall(modelIndex: Int, retryCount: Int = 0) {
            if (modelIndex >= candidateModels.size) {
                logEvent("REST_TRANSLATE_ALL_MODELS_FAILED", "turnId=$turnId, text=\"$italianText\"")
                mainHandler.post {
                    synchronized(sessionDialogueTurns) {
                        val turn = sessionDialogueTurns.find { it.id == turnId }
                        if (turn != null && !turn.isFinalized) {
                            turn.isFinalized = true
                            val idx = sessionDialogueTurns.indexOf(turn)
                            if (idx != -1) {
                                onDialogueTurnUpdated?.invoke(idx, turn.copy(), false)
                            }
                        }
                    }
                }
                return
            }

            val candidateModel = candidateModels[modelIndex]
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$candidateModel:generateContent?key=$activeApiKey"

            // Build sliding context window from previous finalized turns (excluding current turn)
            val contextTurns = synchronized(sessionDialogueTurns) {
                sessionDialogueTurns.filter { it.isFinalized && it.italianText.isNotBlank() && it.id != turnId }
                    .takeLast(2)
            }

            val rules = "Translate Italian speech to natural Russian.\n" +
                "Rules:\n" +
                "1. Return ONLY the Russian translation. No quotes, no preamble, no explanations.\n" +
                "2. Keep everyday spoken conversational tone (Rome context).\n" +
                "3. Format prices and numbers naturally (e.g. 'due e cinquanta' -> 'два пятьдесят (2.50€)').\n" +
                "4. Understand Roman conversational markers ('allora', 'prego', 'senta', 'dica')."

            val promptText = if (contextTurns.isNotEmpty()) {
                val contextStr = contextTurns.joinToString("\n") { turn ->
                    val cleanRu = turn.russianText.replace(Regex("^\\[(⚡|✨)\\]\\s*"), "")
                    "IT: ${turn.italianText} -> RU: $cleanRu"
                }
                "$rules\n\nRecent dialogue context:\n$contextStr\n\nTranslate:\n$italianText"
            } else {
                "$rules\n\nTranslate:\n$italianText"
            }

            val jsonPayload = JSONObject().apply {
                put("contents", JSONArray().apply {
                    put(JSONObject().apply {
                        put("parts", JSONArray().apply {
                            put(JSONObject().apply {
                                put("text", promptText)
                            })
                        })
                    })
                })
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.3)
                    put("maxOutputTokens", 256)
                    if (candidateModel == "gemini-3.8-flash" || candidateModel.startsWith("gemini-3") || candidateModel.contains("thinking")) {
                        put("thinkingConfig", JSONObject().apply {
                            put("thinkingLevel", "low")
                            put("includeThoughts", false)
                        })
                    }
                })
            }

            val mediaType = "application/json; charset=utf-8".toMediaType()
            val body = jsonPayload.toString().toRequestBody(mediaType)
            val req = Request.Builder().url(url).post(body).build()

            restHttpClient.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    Log.e(tag, "REST translation network error with model $candidateModel: ${e.message}")
                    logEvent("REST_TRANSLATE_FAIL", "model=$candidateModel, err=${e.message}")
                    val isTimeout = e is java.net.SocketTimeoutException || e.message?.contains("timeout", ignoreCase = true) == true
                    if (isTimeout && retryCount < 1) {
                        Log.w(tag, "Timeout with model $candidateModel, retrying in 600ms (retry ${retryCount + 1}/1)...")
                        logEvent("REST_TRANSLATE_RETRY", "model=$candidateModel, reason=timeout")
                        mainHandler.postDelayed({
                            executeTranslationCall(modelIndex, retryCount + 1)
                        }, 600L)
                    } else {
                        executeTranslationCall(modelIndex + 1, 0)
                    }
                }

                override fun onResponse(call: okhttp3.Call, response: Response) {
                    response.use { resp ->
                        val respCode = resp.code
                        val respString = resp.body?.string() ?: ""

                        if (respCode == 200) {
                            var parsedTranslation = ""
                            try {
                                val root = JSONObject(respString)
                                val candidates = root.optJSONArray("candidates")
                                if (candidates != null && candidates.length() > 0) {
                                    val cand = candidates.getJSONObject(0)
                                    val content = cand.optJSONObject("content")
                                    val parts = content?.optJSONArray("parts")
                                    if (parts != null && parts.length() > 0) {
                                        val sb = StringBuilder()
                                        for (i in 0 until parts.length()) {
                                            val partObj = parts.optJSONObject(i) ?: continue
                                            if (partObj.optBoolean("thought", false)) {
                                                continue
                                            }
                                            val partText = partObj.optString("text", "")
                                            if (partText.isNotEmpty()) {
                                                if (sb.isNotEmpty()) sb.append(" ")
                                                sb.append(partText)
                                            }
                                        }
                                        var rawText = sb.toString().trim()
                                        if (rawText.isBlank()) {
                                            rawText = parts.getJSONObject(parts.length() - 1).optString("text", "").trim()
                                        }
                                        parsedTranslation = sanitizeRestTranslation(rawText)
                                    }
                                }
                            } catch (e: Exception) {
                                Log.e(tag, "Ошибка парсинга ответа REST перевода: ${e.message}")
                            }

                            if (parsedTranslation.isNotBlank()) {
                                if (activeRestModel != candidateModel) {
                                    activeRestModel = candidateModel
                                    mainHandler.post {
                                        onRestModelChanged?.invoke(candidateModel)
                                    }
                                }
                                mainHandler.post {
                                    deliverRestTranslation(parsedTranslation, turnId)
                                }
                                return
                            } else {
                                logEvent("REST_TRANSLATE_EMPTY_RESPONSE", "model=$candidateModel")
                                executeTranslationCall(modelIndex + 1, 0)
                                return
                            }
                        } else if (respCode == 503 && retryCount < 1) {
                            Log.w(tag, "Модель $candidateModel вернула HTTP 503, повтор через 600 мс (retry ${retryCount + 1}/1)...")
                            logEvent("REST_TRANSLATE_RETRY", "model=$candidateModel, reason=http_503")
                            mainHandler.postDelayed({
                                executeTranslationCall(modelIndex, retryCount + 1)
                            }, 600L)
                            return
                        } else if (respCode == 404 || respCode == 400) {
                            Log.w(tag, "Модель $candidateModel вернула HTTP $respCode, fallback на следующую модель...")
                            logEvent("REST_MODEL_NOT_FOUND", "model=$candidateModel, http=$respCode")
                            executeTranslationCall(modelIndex + 1, 0)
                            return
                        } else {
                            Log.w(tag, "REST translation HTTP error: $respCode")
                            logEvent("REST_TRANSLATE_HTTP_ERROR", "model=$candidateModel, code=$respCode")
                            executeTranslationCall(modelIndex + 1, 0)
                            return
                        }
                    }
                }
            })
        }

        executeTranslationCall(0, 0)
    }

    private fun deliverEdgeDraftTranslation(russianDraft: String, turnId: Long) {
        if (russianDraft.isBlank()) return
        Log.d(tag, "Доставлен Edge ML Kit перевод: $russianDraft (turnId=$turnId)")
        val draftWithBadge = "[⚡] $russianDraft"

        synchronized(sessionDialogueTurns) {
            val targetTurn = sessionDialogueTurns.find { it.id == turnId }
            if (targetTurn != null) {
                if (!targetTurn.isFinalized) {
                    targetTurn.russianText = draftWithBadge
                    targetTurn.lastActivityTime = System.currentTimeMillis()
                    val idx = sessionDialogueTurns.indexOf(targetTurn)
                    if (idx != -1) {
                        onDialogueTurnUpdated?.invoke(idx, targetTurn.copy(), false)
                    }
                }
            } else {
                val newTurn = DialogueTurn(
                    id = turnId,
                    italianText = lastRecognizedInput,
                    russianText = draftWithBadge,
                    timestamp = System.currentTimeMillis(),
                    lastActivityTime = System.currentTimeMillis(),
                    isFinalized = false
                )
                sessionDialogueTurns.add(newTurn)
                if (sessionDialogueTurns.size > 200) {
                    sessionDialogueTurns.removeAt(0)
                }
                val idx = sessionDialogueTurns.size - 1
                onDialogueTurnUpdated?.invoke(idx, newTurn.copy(), true)
            }
            try {
                DialogueHistoryManager.saveCurrentSessionCache(this@PocketService, sessionDialogueTurns)
            } catch (e: Exception) {}
            Unit
        }

        notifyTextReceived(draftWithBadge)
        scheduleNotificationUpdate(draftWithBadge, recentTranslations.toString().trim())

        spokenTurnIds.add(turnId)
        if (!isAudioMuted && isTtsInitialized && russianDraft.isNotBlank()) {
            speakTts(russianDraft)
        }
    }

    private fun deliverRestTranslation(russianTranslation: String, turnId: Long) {
        Log.d(tag, "Доставлен REST перевод: $russianTranslation (turnId=$turnId)")
        serverTextChunksReceived++
        lastServerText = russianTranslation

        val formattedTranslation = "[✨] $russianTranslation"
        val origItalian: String
        synchronized(sessionDialogueTurns) {
            var targetTurn = sessionDialogueTurns.find { it.id == turnId }
            if (targetTurn == null) {
                targetTurn = sessionDialogueTurns.findLast { it.russianText.isBlank() || it.russianText.startsWith("[⚡]") }
            }

            if (targetTurn != null) {
                targetTurn.russianText = formattedTranslation
                targetTurn.isFinalized = true
                targetTurn.lastActivityTime = System.currentTimeMillis()
                origItalian = targetTurn.italianText.ifBlank { lastRecognizedInput }
                val idx = sessionDialogueTurns.indexOf(targetTurn)
                if (idx != -1) {
                    onDialogueTurnUpdated?.invoke(idx, targetTurn.copy(), false)
                }
            } else {
                origItalian = lastRecognizedInput
                val newTurn = DialogueTurn(
                    id = turnId,
                    italianText = origItalian,
                    russianText = formattedTranslation,
                    timestamp = System.currentTimeMillis(),
                    lastActivityTime = System.currentTimeMillis(),
                    isFinalized = true
                )
                sessionDialogueTurns.add(newTurn)
                if (sessionDialogueTurns.size > 200) {
                    sessionDialogueTurns.removeAt(0)
                }
                val idx = sessionDialogueTurns.size - 1
                onDialogueTurnUpdated?.invoke(idx, newTurn.copy(), true)
            }
            if (activeDialogueTurn?.id == turnId) {
                activeDialogueTurn = null
            }
            try {
                DialogueHistoryManager.saveCurrentSessionCache(this@PocketService, sessionDialogueTurns)
            } catch (e: Exception) {}
        }

        logEvent("TRANSLATION:", "ORIG=\"$origItalian\" -> RU=\"$russianTranslation\"")
        recentTranslations.append(russianTranslation).append(" ")
        if (recentTranslations.length > 800) {
            val cutIndex = recentTranslations.indexOf(". ", recentTranslations.length - 450)
            if (cutIndex != -1) {
                recentTranslations.delete(0, cutIndex + 2)
            } else {
                recentTranslations.delete(0, recentTranslations.length - 450)
            }
        }
        appendToSessionBuilder(sessionRussianBuilder, russianTranslation)
        notifyTextReceived(formattedTranslation)

        scheduleNotificationUpdate(formattedTranslation, recentTranslations.toString().trim())

        val alreadySpokenInGist = spokenTurnIds.contains(turnId) && selectedTtsMode == TtsMode.GIST_ONLY
        if (!isAudioMuted && isTtsInitialized && russianTranslation.isNotBlank() && !alreadySpokenInGist) {
            speakTts(russianTranslation)
        }
    }

    fun sanitizeRestTranslation(raw: String): String {
        var text = raw.trim()
        text = text.replace(Regex("<thought>[\\s\\S]*?</thought>", RegexOption.IGNORE_CASE), "").trim()
        text = text.removeSurrounding("\"").removeSurrounding("«", "»").trim()
        if (text.startsWith("Перевод:", ignoreCase = true)) {
            text = text.substring("Перевод:".length).trim()
        }
        if (text.startsWith("**Перевод:**", ignoreCase = true)) {
            text = text.substring("**Перевод:**".length).trim()
        }
        return text.trim()
    }

    override fun onDestroy() {
        val wasRunning = isRunning
        isRunning = false
        val benchmark = liveBenchmark
        if (benchmark != null) mainHandler.removeCallbacksAndMessages(benchmark)
        benchmarkReplayThread?.interrupt()
        stopLiveOutput()
        logD3200("service_on_destroy engine=$selectedEngine mic=$selectedMicSource state=$connectionState running=$wasRunning")
        getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(audioDeviceCallback)
        stopD3200("service_destroy")
        isServiceActive = false
        isSetupComplete = false
        liveSocketGate.begin()
        connectionState = "STOPPED"

        val uptimeSec = if (serviceStartTime > 0) (System.currentTimeMillis() - serviceStartTime) / 1000 else 0
        val totalResp = serverAudioChunksReceived + serverTextChunksReceived
        logEvent(
            "SERVICE_STOP",
            "(uptime=${uptimeSec}s, total_chunks=$chunksSent, total_resp=$totalResp, " +
                "server_audio=$serverAudioChunksReceived, server_text=$serverTextChunksReceived, " +
                "playback_enqueued=${audioPlaybackChunksEnqueued.get()}, playback_written=${audioPlaybackChunksWritten.get()}, " +
                "playback_bytes=${audioPlaybackBytesWritten.get()}, write_errors=${audioPlaybackWriteErrors.get()}, " +
                "silent_pcm=${audioPlaybackSilentChunks.get()}, last_pcm_peak=$audioPlaybackLastPcmPeak, " +
                "speaker_fallback=$forceSpeakerOutput)"
        )

        mainHandler.removeCallbacks(ttsWatchdogRunnable)
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.destroy()
            speechRecognizer = null
        } catch (e: Exception) {}
        try {
            tts?.stop()
            tts?.shutdown()
            tts = null
        } catch (e: Exception) {}
        isTtsInitialized = false
        isTtsSpeaking = false
        isRecognitionPaused = false

        // Сохраняем полный финальный снимок диагностики перед обнулением instance
        lastDiagnosticSnapshot = buildDiagnosticSnapshot()

        // Автоматически архивируем завершённую сессию диалога в постоянную историю
        if (benchmark == null) {
            try {
                DialogueHistoryManager.saveSession(this, sessionDialogueTurns)
            } catch (e: Exception) {
                Log.e(tag, "Ошибка архивации диалога при остановке сервиса: ${e.message}", e)
            }
        }

        inputTagCleaner.reset()
        outputTagCleaner.reset()
        hasPendingTranslation = false
        currentTurnInputSpeech = null
        activeTranslationTurnId = null
        activeDialogueTurn = null

        goAwayRunnable?.let { mainHandler.removeCallbacks(it) }
        goAwayRunnable = null
        setupWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        setupWatchdogRunnable = null
        sessionRotationRunnable?.let { mainHandler.removeCallbacks(it) }
        sessionRotationRunnable = null
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
        isRotationPending = false
        mainHandler.removeCallbacks(simulIdleRunnable)

        clearLivePcmQueue()
        val sender = sendThread
        sender?.interrupt()
        if (benchmark != null && sender != null) {
            sender.join(200)
            if (sender.isAlive) benchmark.note("sender_still_active_at_snapshot")
        }
        sendThread = null

        stopAndroidCapture()
        restoreAudioRouting()
        stopLiveArchive()
        if (benchmark != null) finishBenchmark(benchmark)
        audioRoutingThread.quitSafely()

        webSocket?.close(1000, "Service stopped")
        webSocket = null

        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null

        mainHandler.removeCallbacks(notificationFlushRunnable)
        val nm = getSystemService(NotificationManager::class.java)
        nm?.cancel(SUBTITLE_NOTIFICATION_ID)
        nm?.cancel(NOTIFICATION_ID)
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }

        try {
            LocalTranslateManager.close()
        } catch (e: Exception) {}
        notifyStatusChanged("⚪ Суфлёр остановлен.")
        currentInstance = null
        super.onDestroy()
    }
}
