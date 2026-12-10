package com.aleksandr.pockethud

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.truesample.usbaudio.UsbAudioOutput
import com.truesample.usbaudio.ResampleQuality
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/** Local synthetic-tone experiment, not a production TTS backend. No speech or USB identifiers are uploaded. */
class UsbDirectProbeActivity : Activity() {
    private lateinit var audio: AudioManager
    private lateinit var usb: UsbManager
    private lateinit var mic: Spinner
    private lateinit var dac: Spinner
    private lateinit var strategy: Spinner
    private lateinit var report: TextView
    private lateinit var start: Button
    private lateinit var refresh: Button
    private var mics = emptyList<AudioDeviceInfo>()
    private var dacs = emptyList<UsbDevice>()
    private var permissionReceiver: BroadcastReceiver? = null
    @Volatile private var running = false
    @Volatile private var cancelled = false
    @Volatile private var writerError: String? = null
    private val queued = AtomicLong()
    private val log = StringBuilder()
    private val rate = 16000
    private val permissionAction get() = packageName + ".USB_DIRECT_PROBE_PERMISSION"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        fun label(s: String) { root.addView(TextView(this).apply { text = s }) }
        label("Direct USB: локальный тест SCO + USB Audio без AudioTrack. Остановите перевод, звонки и музыку. Подключите цифровые USB-C наушники/ЦАП или USB Bluetooth-передатчик. Уменьшите громкость. Сигнал очень тихий. Не используйте другие USB-аудиоприложения одновременно.")
        label("Bluetooth-микрофон (D3200, SCO)")
        mic = Spinner(this).also { root.addView(it) }
        label("USB Audio устройство")
        dac = Spinner(this).also { root.addView(it) }
        label("Активация SCO")
        strategy = Spinner(this).also { root.addView(it); it.adapter = adapter(listOf("MODE_IN_COMMUNICATION", "MODE_NORMAL + VOICE_RECOGNITION")) }
        refresh = Button(this).apply { text = "Обновить устройства"; setOnClickListener { checkPermissions() } }
        start = Button(this).apply { text = "Начать тест / разрешение USB"; setOnClickListener { begin() } }
        root.addView(refresh); root.addView(start)
        root.addView(Button(this).apply { text = "Остановить"; setOnClickListener { cancelled = true } })
        root.addView(Button(this).apply {
            text = "Копировать отчёт"
            setOnClickListener { (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("USB direct probe", report.text)) }
        })
        report = TextView(this).apply { textIsSelectable = true; textSize = 12f }
        root.addView(ScrollView(this).apply { addView(report) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        checkPermissions()
    }

    private fun adapter(items: List<String>) = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
    private fun required() = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT)
    private fun checkPermissions() {
        if (running) return
        if (Build.VERSION.SDK_INT < 31) { report.text = "Требуется Android 12+"; start.isEnabled = false; return }
        val missing = required().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 78) else refreshDevices()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 78 && required().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) refreshDevices()
    }

    private fun inputsNow() = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    private fun commNow() = if (Build.VERSION.SDK_INT >= 31) audio.availableCommunicationDevices.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } else emptyList()
    private fun addr(d: AudioDeviceInfo) = if (Build.VERSION.SDK_INT >= 28) d.address else ""
    private fun valid(s: String) = s.matches(Regex("[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}")) && s.lowercase() !in setOf("00:00:00:00:00:00","02:00:00:00:00:00","ff:ff:ff:ff:ff:ff")
    private fun same(a: AudioDeviceInfo, b: AudioDeviceInfo): Boolean =
        if (valid(addr(a)) && valid(addr(b))) addr(a).equals(addr(b), true)
        else a.productName.toString().equals(b.productName.toString(), true)
    private fun resolve(expected: AudioDeviceInfo, candidates: List<AudioDeviceInfo>): AudioDeviceInfo? =
        candidates.firstOrNull { it.id == expected.id && same(it, expected) }
            ?: candidates.filter { same(it, expected) }.singleOrNull()
    private fun describe(d: AudioDeviceInfo?) = d?.let { "${it.productName}[type=${it.type},id=${it.id}]" } ?: "NONE"
    private fun describe(d: UsbDevice) = "${d.productName ?: "USB Audio"} VID=${d.vendorId.toString(16)} PID=${d.productId.toString(16)}"

    private fun refreshDevices() {
        val inputs = inputsNow()
        mics = inputs + commNow().filter { c -> inputs.none { same(it,c) } }
        dacs = usb.deviceList.values.filter { UsbAudioOutput.isUsbAudioOutput(it) }.sortedBy { it.deviceId }
        mic.adapter = adapter(mics.map { describe(it) })
        dac.adapter = adapter(dacs.map { describe(it) })
        report.text = "SCO: " + mics.joinToString { describe(it) } + "\nUSB: " + dacs.joinToString { describe(it) } +
            "\nПодключите D3200 с профилем звонков и одно USB Audio устройство. Не нужен root."
    }

    private fun askUsb(device: UsbDevice) {
        clearPermissionReceiver()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != permissionAction) return
                clearPermissionReceiver()
                report.text = if (usb.hasPermission(device)) "USB разрешение получено. Нажмите Начать тест." else "USB разрешение отклонено или устройство отключено."
            }
        }
        permissionReceiver = receiver
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, IntentFilter(permissionAction), Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, IntentFilter(permissionAction))
        val pending = PendingIntent.getBroadcast(this, 79, Intent(permissionAction).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        usb.requestPermission(device, pending)
    }

    private fun clearPermissionReceiver() {
        permissionReceiver?.let { runCatching { unregisterReceiver(it) } }
        permissionReceiver = null
    }

    private fun line(s: String) {
        log.append(s).append('\n')
        val snapshot = log.toString()
        runOnUiThread { report.text = snapshot }
    }

    private fun begin() {
        if (running || Build.VERSION.SDK_INT < 31 || required().any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) return
        if (PocketService.isServiceActive || audio.mode != AudioManager.MODE_NORMAL) { report.text = "Остановите перевод и звонки."; return }
        val wantedMic = mics.getOrNull(mic.selectedItemPosition) ?: run { report.text = "Нет выбранного SCO микрофона."; return }
        val wantedUsb = dacs.getOrNull(dac.selectedItemPosition) ?: run { report.text = "Нет выбранного USB Audio устройства."; return }
        if (!usb.deviceList.values.any { it.deviceId == wantedUsb.deviceId }) { refreshDevices(); return }
        if (!usb.hasPermission(wantedUsb)) { askUsb(wantedUsb); return }
        val normalMode = strategy.selectedItemPosition == 1
        running = true; cancelled = false; writerError = null; queued.set(0); log.setLength(0)
        start.isEnabled = false; refresh.isEnabled = false
        Thread {
            try { runProbe(wantedMic, wantedUsb, normalMode) }
            catch (e: Exception) { line("ERROR ${e.javaClass.simpleName}: ${e.message}") }
            catch (e: LinkageError) { line("NATIVE_LOAD_ERROR ${e.javaClass.simpleName}: ${e.message}") }
            finally { running = false; runOnUiThread { start.isEnabled = true; refresh.isEnabled = true } }
        }.start()
    }

    private fun runProbe(wantedMic: AudioDeviceInfo, wantedUsb: UsbDevice, normalMode: Boolean) {
        line("DIRECT_USB sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} input=${describe(wantedMic)} output=${describe(wantedUsb)} modeNormal=$normalMode")
        if (PocketService.isServiceActive || audio.mode != AudioManager.MODE_NORMAL || cancelled) return
        val output = UsbAudioOutput.open(usb, wantedUsb)
        var writer: Thread? = null
        var record: AudioRecord? = null
        var ownsMode = false
        var ownsComm = false
        try {
            // Prefer a native 48/44.1 kHz stereo or mono PCM mode; avoid unnecessary resampling.
            val supported = output.outputModes.filter { it.channels in 1..2 && it.sampleRate in 8000..96000 && it.bitsPerSample >= 16 }
            val chosen = supported.minWithOrNull(compareBy({ when (it.sampleRate) { 48000 -> 0; 44100 -> 1; 16000 -> 2; else -> 3 } }, { if (it.channels == 2) 0 else 1 }, { it.bitsPerSample }))
                ?: error("No supported USB PCM mode for probe")
            line("USB formats=${supported.size} chosen=${chosen.sampleRate}Hz ${chosen.channels}ch ${chosen.bitsPerSample}bit")
            if (cancelled) return
            val stream = output.start(chosen.sampleRate, 16, chosen.channels, ResampleQuality.FAST, chosen)
            line("USB started outputRate=${stream.outputRate} deviceRate=${stream.deviceRate} resampled=${stream.resampled}")
            val playback = Thread {
                try {
                    val n = chosen.sampleRate / 50
                    val buffer = ByteBuffer.allocateDirect(n * chosen.channels * 4).order(ByteOrder.LITTLE_ENDIAN)
                    var pos = 0L
                    while (!cancelled) {
                        buffer.clear()
                        for (i in 0 until n) {
                            val t = (pos + i) % chosen.sampleRate
                            // Quiet -36 dBFS tone, fade in/out. Int16 left-justified into int32.
                            val on = chosen.sampleRate / 5
                            val ramp = maxOf(1, chosen.sampleRate / 100)
                            val gain = if (t < on) minOf(1.0, t.toDouble()/ramp, (on-t).toDouble()/ramp) else 0.0
                            val value = (500 * gain * sin(2 * PI * 700 * (pos+i) / chosen.sampleRate)).toInt() shl 16
                            repeat(chosen.channels) { buffer.putInt(value) }
                        }
                        buffer.flip()
                        val nWritten = output.write(buffer, n)
                        if (nWritten != n) { if (!cancelled) writerError = "USB write returned $nWritten/$n"; break }
                        queued.addAndGet(nWritten.toLong())
                        pos += nWritten.toLong()
                    }
                } catch (e: Exception) { writerError = e.javaClass.simpleName + ": " + e.message }
                catch (e: LinkageError) { writerError = e.javaClass.simpleName }
            }
            writer = playback
            playback.start()
            phase("BASELINE_DIRECT", 4000, output, null, null)
            if (cancelled || writerError != null || audio.mode != AudioManager.MODE_NORMAL || PocketService.isServiceActive) return
            if (!normalMode) {
                val comm = resolve(wantedMic, commNow()) ?: error("No matching SCO communication endpoint; try MODE_NORMAL")
                audio.mode = AudioManager.MODE_IN_COMMUNICATION; ownsMode = true
                ownsComm = audio.setCommunicationDevice(comm)
                line("Communication request=$ownsComm target=${describe(comm)}")
                check(ownsComm) { "SCO communication request refused" }
                SystemClock.sleep(1200)
                line("Communication actual=${describe(audio.communicationDevice)}")
            }
            if (cancelled) return
            val endpoint = resolve(wantedMic, inputsNow()) ?: error("No matching SCO capture endpoint")
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0) { "AudioRecord minBuffer=$min" }
            val r = AudioRecord.Builder().setAudioSource(if (normalMode) MediaRecorder.AudioSource.VOICE_RECOGNITION else MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(min,6400)).build()
            record = r
            check(r.state == AudioRecord.STATE_INITIALIZED)
            line("Input preference=${r.setPreferredDevice(endpoint)}")
            r.startRecording()
            phase("SIMULTANEOUS_DIRECT", 12000, output, r, wantedMic)
            runCatching { r.stop() }; r.release(); record = null
            if (ownsComm) { audio.clearCommunicationDevice(); ownsComm = false }
            if (ownsMode) { audio.mode = AudioManager.MODE_NORMAL; ownsMode = false }
            if (!cancelled && writerError == null) phase("RECOVERY_DIRECT", 4000, output, null, null)
            line("END: verify the quiet tone was audible and D3200 responded to speech/taps during SIMULTANEOUS_DIRECT. USB framesSent means packet payload prepared, not proof of audibility.")
        } finally {
            cancelled = true
            record?.let { runCatching { it.stop() }; runCatching { it.release() } }
            if (ownsComm) runCatching { audio.clearCommunicationDevice() }
            if (ownsMode) runCatching { audio.mode = AudioManager.MODE_NORMAL }
            runCatching { output.stop() }.onFailure { line("USB stop failure: ${it.javaClass.simpleName}") }
            // Never close native state while a writer may still be using it.
            writer?.join(3000)
            if (writer?.isAlive == true) { line("USB writer still stopping; deferred close until it exits"); writer.join() }
            runCatching { output.close() }.onFailure { line("USB close failure: ${it.javaClass.simpleName}") }
            line("Cleanup mode=${audio.mode}; writerError=${writerError ?: "none"}. If Android USB audio does not return, unplug/replug.")
        }
    }

    private fun phase(name: String, ms: Long, output: UsbAudioOutput, record: AudioRecord?, expected: AudioDeviceInfo?) {
        line("--- $name --- mode=${audio.mode}")
        val started = SystemClock.elapsedRealtime()
        var last = started
        var previous = output.stats()
        var priorQueued = queued.get()
        var totalVerified = 0L
        var windows = 0
        var goodSamples = 0L
        var rmsSum = 0.0
        var readErrors = 0
        var stable = true
        var candidates = inputsNow()
        val samples = ShortArray(320)
        while (!cancelled && writerError == null && SystemClock.elapsedRealtime()-started < ms) {
            val route = record?.routedDevice
            val expectedId = expected?.let { resolve(it,candidates)?.id }
            val routeOk = route != null && route.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && expectedId == route.id
            if (record != null) {
                val n = record.read(samples,0,samples.size,AudioRecord.READ_NON_BLOCKING)
                if (!routeOk || record.routedDevice?.id != route?.id) stable = false
                else if (n > 0) {
                    goodSamples += n.toLong()
                    for (i in 0 until n) { val v = samples[i].toDouble(); rmsSum += v*v }
                }
                if (n < 0) { readErrors++; stable = false }
            }
            val now = SystemClock.elapsedRealtime()
            if (now-last >= 1000) {
                val stat = output.stats()
                val silenced = if (Build.VERSION.SDK_INT >= 29) record?.activeRecordingConfiguration?.isClientSilenced else null
                val delta = stat.framesSent-previous.framesSent
                val errors = stat.transferErrors-previous.transferErrors
                val queuedDelta = queued.get()-priorQueued
                if (record != null && stable && routeOk && goodSamples>0 && silenced==false && delta>0 && queuedDelta>0 && errors==0L && !stat.disconnected) windows++
                totalVerified += goodSamples
                line("t=${now-started} in=${describe(route)} verifiedRead=$goodSamples rms=${if(goodSamples>0)sqrt(rmsSum/goodSamples).toInt() else 0} silenced=$silenced usbPreparedDelta=$delta queuedDelta=$queuedDelta transferErrorsDelta=$errors underrunsDelta=${stat.underruns-previous.underruns} disconnected=${stat.disconnected} readErrors=$readErrors")
                if (stat.disconnected) { writerError = "USB disconnected"; break }
                previous=stat; priorQueued=queued.get(); goodSamples=0; rmsSum=0.0; stable=true; candidates=inputsNow(); last=now
            }
            SystemClock.sleep(10)
        }
        line("PHASE_RESULT $name verifiedRead=$totalVerified simultaneousSoftwareWindows=$windows cancelled=$cancelled writerError=${writerError ?: "none"}")
    }

    override fun onStop() { cancelled = true; super.onStop() }
    override fun onDestroy() { cancelled = true; clearPermissionReceiver(); super.onDestroy() }
}
