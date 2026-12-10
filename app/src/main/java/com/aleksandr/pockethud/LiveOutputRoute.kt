package com.aleksandr.pockethud

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Build
import java.util.Locale
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal val PRIVATE_AUDIO_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET
)

internal fun canWriteLiveTranslation(
    routeRequired: Boolean,
    expectedId: Int?,
    routedId: Int?,
    supportedRoute: Boolean,
    matchExpectedDevice: Boolean = true
): Boolean = !routeRequired ||
    (supportedRoute && routedId != null && (!matchExpectedDevice || expectedId == routedId))

internal enum class LiveOutputRoute(val label: String) {
    AUTOMATIC("Авто"),
    BLUETOOTH_MEDIA("Bluetooth-наушники"),
    USB("USB-C выход"),
    SPEAKER("Динамик телефона");

    fun supports(type: Int): Boolean = when (this) {
        AUTOMATIC -> type in PRIVATE_AUDIO_OUTPUT_TYPES
        BLUETOOTH_MEDIA -> type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        USB -> isUsbAudioType(type)
        SPEAKER -> type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    }
}

internal data class LiveOutputSelection(
    val route: LiveOutputRoute = LiveOutputRoute.AUTOMATIC,
    val deviceKey: String? = null
) {
    fun save(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(ROUTE_KEY, route.name)
            .putString(DEVICE_KEY, deviceKey)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "pocket_hud_prefs"
        private const val ROUTE_KEY = "live_output_route"
        private const val DEVICE_KEY = "live_output_device"

        fun load(context: Context): LiveOutputSelection {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedRoute = prefs.getString(ROUTE_KEY, null)
            val route = LiveOutputRoute.entries.firstOrNull { it.name == savedRoute }
                ?: LiveOutputRoute.AUTOMATIC
            return LiveOutputSelection(route, prefs.getString(DEVICE_KEY, null))
        }
    }
}

internal fun isUsbAudioType(type: Int?): Boolean =
    type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET

internal fun isBluetoothMicrophoneType(type: Int?): Boolean =
    type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET

internal fun canUseLiveExternalInput(
    source: MicSource, expectedId: Int?, routedId: Int?, routedType: Int?
): Boolean {
    val supported = when (source) {
        MicSource.USB_C -> isUsbAudioType(routedType)
        MicSource.SOUNDCORE_SCO -> routedType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        MicSource.BLUETOOTH -> isBluetoothMicrophoneType(routedType)
        else -> false
    }
    return supported && expectedId != null && expectedId == routedId
}

private val hardwareAddressPattern = Regex("[0-9A-F]{2}(:[0-9A-F]{2}){5}")

internal class LiveRouteDeviceKeys {
    private val attachments = mutableMapOf<Int, String>()

    @Synchronized
    fun key(type: Int, id: Int, address: String): String {
        val bluetooth = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            isBluetoothMicrophoneType(type) || type == AudioDeviceInfo.TYPE_HEARING_AID
        val mac = address.uppercase(Locale.ROOT)
        if (bluetooth && hardwareAddressPattern.matches(mac) &&
            mac != "02:00:00:00:00:00" && mac != "00:00:00:00:00:00" && mac != "FF:FF:FF:FF:FF:FF") {
            return "$type:$mac"
        }
        return attachments.getOrPut(id) { "$type:attached:${UUID.randomUUID()}" }
    }

    @Synchronized
    fun removed(id: Int) {
        attachments.remove(id)
    }
}

private val liveRouteDeviceKeys = LiveRouteDeviceKeys()

internal fun AudioDeviceInfo.liveRouteKey(): String = liveRouteDeviceKeys.key(
    type, id, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) address else ""
)

internal fun AudioDeviceInfo.invalidateLiveRouteKey() = liveRouteDeviceKeys.removed(id)

internal fun <T> selectLiveRouteDevice(devices: List<T>, key: String?, deviceKey: (T) -> String): T? =
    if (key == null) devices.singleOrNull() else devices.singleOrNull { deviceKey(it) == key }

/** Owns one native track and all PCM waiting to be written to it. */
internal class LiveOutputPlayback<T : Any>(
    private val track: T,
    private val muteAndFlush: (T) -> Unit,
    private val unmute: (T) -> Unit,
    private val releaseTrack: (T) -> Unit,
    private val maxQueuedBytes: Int = 192_000
) {
    class Generation
    data class Chunk(val pcm: ByteArray, val generation: Generation)

    private val queue = LinkedBlockingQueue<Chunk>(64)
    private val routeChanges = AtomicLong()
    private var handledRouteChanges = 0L
    private var generation = Generation()
    private var queuedBytes = 0
    private var inFlight: Chunk? = null
    private var trackFramesWritten = 0L
    private var audioEndFrame = 0L
    private var accepting = true
    private var routing = false
    private var released = false
    private var confirmed = false

    val pendingChunks: Int get() = queue.size
    val pendingBytes: Int @Synchronized get() = queuedBytes

    fun noteRouteChange() {
        routeChanges.incrementAndGet()
    }

    @Synchronized
    fun finishRouteChange(updateRoute: () -> Unit = {}) {
        try {
            if (!accepting) return
            updateRoute()
            if (confirmed) invalidate() else clearQueuedPcm()
        } finally {
            handledRouteChanges++
        }
    }

    @Synchronized
    fun generationForEnqueue(): Generation? = generation.takeIf { accepting && !routing }

    @Synchronized
    fun enqueue(generation: Generation, pcm: ByteArray): Boolean {
        if (!accepting || routing || generation !== this.generation || pcm.isEmpty() || pcm.size % 2 != 0 ||
            pcm.size > maxQueuedBytes - queuedBytes || !queue.offer(Chunk(pcm, generation))) return false
        queuedBytes += pcm.size
        return true
    }

    fun poll(): Chunk? {
        val chunk = queue.poll(100, TimeUnit.MILLISECONDS) ?: return null
        return synchronized(this) {
            if (!accepting || routing || chunk.generation !== generation) return@synchronized null
            queuedBytes -= chunk.pcm.size
            inFlight = chunk
            chunk
        }
    }

    @Synchronized
    fun finishChunk(chunk: Chunk) {
        if (inFlight === chunk) inFlight = null
    }

    @Synchronized
    fun recordPrimingWrite(bytes: Int) {
        trackFramesWritten += bytes.coerceAtLeast(0) / 2
    }

    @Synchronized
    fun isDrained(playbackHead: (T) -> Int): Boolean =
        !accepting || (queuedBytes == 0 && inFlight == null &&
            (audioEndFrame == 0L || ((playbackHead(track).toLong() - audioEndFrame) and 0xffffffffL) < 0x80000000L))

    @Synchronized
    fun <R> withTrack(action: (T) -> R): R? = if (accepting) action(track) else null

    @Synchronized
    fun <R> withChunk(chunk: Chunk, action: (T) -> R): R? =
        if (!routing && routeChanges.get() == handledRouteChanges && chunk.generation === generation) {
            withTrack(action)
        } else null

    @Synchronized
    fun write(
        chunk: Chunk, offset: Int, allowed: (T) -> Boolean, write: (T, ByteArray, Int, Int) -> Int
    ): Int? = withChunk(chunk) { currentTrack ->
        val routeVersion = routeChanges.get()
        if (routeVersion != handledRouteChanges) return@withChunk null
        if (!allowed(currentTrack) || routeVersion != routeChanges.get()) {
            invalidateIfConfirmed()
            return@withChunk null
        }
        if (!confirmed) {
            unmute(currentTrack)
            confirmed = true
        }
        val length = minOf(960, chunk.pcm.size - offset)
        if (routeVersion != routeChanges.get()) {
            invalidateIfConfirmed()
            return@withChunk null
        }
        write(currentTrack, chunk.pcm, offset, length).also { bytes ->
            if (bytes > 0) {
                trackFramesWritten += bytes / 2
                audioEndFrame = trackFramesWritten
            }
        }
    }

    @Synchronized
    fun invalidateIfConfirmed() {
        if (confirmed) invalidate()
    }

    @Synchronized
    fun invalidate() {
        if (!accepting) return
        clearQueuedPcm()
        confirmed = false
        muteAndFlush(track)
        trackFramesWritten = 0L
        audioEndFrame = 0L
    }

    private fun clearQueuedPcm() {
        generation = Generation()
        queue.clear()
        queuedBytes = 0
        inFlight = null
    }

    @Synchronized
    fun suspendForRouting() {
        invalidate()
        routing = true
    }

    @Synchronized
    fun resumeAfterRouting() {
        routing = false
    }

    @Synchronized
    fun disable() {
        if (!accepting) return
        invalidate()
        accepting = false
    }

    @Synchronized
    fun close() {
        if (released) return
        disable()
        released = true
        releaseTrack(track)
    }
}
