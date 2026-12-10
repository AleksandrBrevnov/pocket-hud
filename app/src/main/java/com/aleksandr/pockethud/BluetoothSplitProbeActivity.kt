package com.aleksandr.pockethud

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/** Isolated local experiment. Never stores or transmits speech. No system-wide hidden API writes. */
class BluetoothSplitProbeActivity : Activity() {
    private lateinit var manager: AudioManager
    private lateinit var micSpinner: Spinner
    private lateinit var outputSpinner: Spinner
    private lateinit var strategy: Spinner
    private lateinit var report: TextView
    private lateinit var start: Button
    private lateinit var refresh: Button
    private var inputs = emptyList<AudioDeviceInfo>()
    private var outputs = emptyList<AudioDeviceInfo>()
    @Volatile private var running = false
    @Volatile private var cancelled = false
    private val rate = 16000
    private val result = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        fun label(s: String) { root.addView(TextView(this).apply { text = s }) }
        label("Bluetooth → Bluetooth / USB Standard: локальный тест. Остановите перевод, подключите микрофон и наушники, уменьшите громкость. Во время записи говорите или постучите по внешнему микрофону. Запомните, слышны ли тихие сигналы до и во время записи.")
        label("Микрофон (SCO / LE)")
        micSpinner = Spinner(this).also { root.addView(it) }
        label("Отдельный выход (A2DP / LE / USB Audio)")
        outputSpinner = Spinner(this).also { root.addView(it) }
        label("Способ активации микрофона")
        strategy = Spinner(this).also {
            root.addView(it)
            it.adapter = adapter(listOf("HFP/LE: MODE_IN_COMMUNICATION + communication device", "Прямой вход: MODE_NORMAL + VOICE_RECOGNITION"))
        }
        refresh = Button(this).apply { text = "Обновить устройства"; setOnClickListener { checkPermissionsAndRefresh() } }
        root.addView(refresh)
        start = Button(this).apply { text = "Начать тест"; setOnClickListener { begin() } }
        root.addView(start)
        root.addView(Button(this).apply { text = "Остановить"; setOnClickListener { cancelled = true } })
        root.addView(Button(this).apply {
            text = "Копировать отчёт"
            setOnClickListener {
                val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clip.setPrimaryClip(ClipData.newPlainText("Bluetooth split probe", report.text))
            }
        })
        report = TextView(this).apply { textIsSelectable = true; textSize = 12f }
        root.addView(ScrollView(this).apply { addView(report) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        checkPermissionsAndRefresh()
    }

    private fun adapter(items: List<String>) = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
    private fun permissions() = listOf(Manifest.permission.RECORD_AUDIO) +
        if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()

    private fun checkPermissionsAndRefresh() {
        if (running) return
        val missing = permissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 77)
        else refreshDevices()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 77 && this.permissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) refreshDevices()
    }

    private fun btMic(d: AudioDeviceInfo) = d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || d.type == AudioDeviceInfo.TYPE_BLE_HEADSET
    private fun btMedia(d: AudioDeviceInfo) = d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || d.type == AudioDeviceInfo.TYPE_BLE_HEADSET
    private fun inputsNow() = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter(::btMic)
    private fun outputsNow() = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { btMedia(it) || it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY }
    private fun commNow() = if (Build.VERSION.SDK_INT >= 31) manager.availableCommunicationDevices.filter(::btMic) else emptyList()
    private fun address(d: AudioDeviceInfo): String = if (Build.VERSION.SDK_INT >= 28) d.address else ""
    private fun validAddress(s: String) = s.matches(Regex("[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}")) &&
        s.lowercase() !in setOf("00:00:00:00:00:00", "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff")
    private fun samePhysical(a: AudioDeviceInfo, b: AudioDeviceInfo): Boolean =
        if (validAddress(address(a)) && validAddress(address(b))) address(a).equals(address(b), true)
        else a.productName.toString().equals(b.productName.toString(), true)
    private fun resolve(expected: AudioDeviceInfo, candidates: List<AudioDeviceInfo>): AudioDeviceInfo? {
        return candidates.firstOrNull { it.id == expected.id && it.type == expected.type && samePhysical(it, expected) }
            ?: candidates.filter { it.type == expected.type && samePhysical(it, expected) }.singleOrNull()
    }

    private fun describe(d: AudioDeviceInfo?): String = d?.let {
        val type = when(it.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "SCO"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "A2DP"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "LE"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB"
            else -> it.type.toString()
        }
        it.productName.toString() + "[" + type + ",id=" + it.id + "]"
    } ?: "NONE"

    private fun refreshDevices() {
        val actual = inputsNow()
        inputs = actual + commNow().filter { sink -> actual.none { it.type == sink.type && samePhysical(it, sink) } }
        outputs = outputsNow()
        micSpinner.adapter = adapter(inputs.map(::describe))
        outputSpinner.adapter = adapter(outputs.map(::describe))
        report.text = "Входы: " + inputs.joinToString { describe(it) } + "\nВыходы: " + outputs.joinToString { describe(it) } + "\nЕсли микрофон не виден, проверьте профиль звонков Bluetooth."
    }

    private fun line(s: String) {
        result.append(s).append('\n')
        val snapshot = result.toString()
        runOnUiThread { report.text = snapshot }
    }

    private fun begin() {
        if (running || permissions().any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) return
        if (Build.VERSION.SDK_INT < 31) { report.text = "Тест предназначен для Android 12+"; return }
        if (PocketService.isServiceActive || manager.mode != AudioManager.MODE_NORMAL) {
            report.text = "Сначала остановите перевод и звонки."
            return
        }
        val mic = inputs.getOrNull(micSpinner.selectedItemPosition) ?: return
        val output = outputs.getOrNull(outputSpinner.selectedItemPosition) ?: return
        if (btMedia(output) && samePhysical(mic, output)) { report.text = "Выберите два разных физических устройства."; return }
        val direct = strategy.selectedItemPosition == 1
        cancelled = false
        running = true
        start.isEnabled = false
        refresh.isEnabled = false
        result.setLength(0)
        Thread {
            try { runProbe(mic, output, direct) }
            catch (e: Exception) { line("ERROR " + e.javaClass.simpleName + ": " + e.message) }
            finally {
                running = false
                runOnUiThread { start.isEnabled = true; refresh.isEnabled = true }
            }
        }.start()
    }

    private fun runProbe(mic: AudioDeviceInfo, output: AudioDeviceInfo, direct: Boolean) {
        line("SDK=" + Build.VERSION.SDK_INT + " model=" + Build.MODEL + " direct=" + direct)
        line("Requested input=" + describe(mic) + " output=" + describe(output))
        if (manager.mode != AudioManager.MODE_NORMAL || PocketService.isServiceActive) {
            line("ABORT: audio busy"); return
        }
        phase("BASELINE_OUT", 4000, null, null, output)
        if (cancelled || manager.mode != AudioManager.MODE_NORMAL || PocketService.isServiceActive) return
        var record: AudioRecord? = null
        var ownsMode = false
        var requestedComm = false
        try {
            if (!direct) {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                ownsMode = true
                val comm = resolve(mic, commNow())
                if (comm != null) {
                    requestedComm = manager.setCommunicationDevice(comm)
                    line("Communication request=" + requestedComm + " target=" + describe(comm))
                } else line("No matching communication sink; attempting preferred input only")
                SystemClock.sleep(1200)
                line("Communication actual=" + describe(manager.communicationDevice))
            }
            if (cancelled) return
            val wanted = resolve(mic, inputsNow()) ?: mic.takeIf { it.isSource }
            if (wanted == null) { line("NO_INPUT_ENDPOINT after activation"); return }
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0) { "AudioRecord minBuffer=" + min }
            val r = AudioRecord.Builder().setAudioSource(if (direct) MediaRecorder.AudioSource.VOICE_RECOGNITION else MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(min, 6400)).build()
            record = r
            check(r.state == AudioRecord.STATE_INITIALIZED)
            line("Input preference accepted=" + r.setPreferredDevice(wanted))
            r.startRecording()
            phase("INPUT_ONLY", 4000, r, mic, null)
            phase("SIMULTANEOUS", 12000, r, mic, output)
        } finally {
            record?.let { runCatching { it.stop() }; runCatching { it.release() } }
            if (requestedComm) runCatching { manager.clearCommunicationDevice() }
            if (ownsMode) runCatching { manager.mode = AudioManager.MODE_NORMAL }
            line("Cleanup mode=" + manager.mode)
        }
        if (!cancelled && manager.mode == AudioManager.MODE_NORMAL) {
            SystemClock.sleep(800)
            phase("RECOVERY_OUT", 4000, null, null, output)
        }
        line("END. Route/head/RMS are software evidence only. Confirm audibility and external-mic response yourself.")
    }

    private fun phase(name: String, duration: Long, record: AudioRecord?, mic: AudioDeviceInfo?, output: AudioDeviceInfo?) {
        if (cancelled) return
        line("--- " + name + " --- mode=" + manager.mode)
        line("Available inputs=" + inputsNow().joinToString { describe(it) } + " outputs=" + outputsNow().joinToString { describe(it) })
        var track: AudioTrack? = null
        try {
            if (output != null) {
                val wanted = resolve(output, outputsNow())
                if (wanted == null) line("NO_OUTPUT_ENDPOINT: trying original selection")
                val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                check(min > 0) { "AudioTrack minBuffer=" + min }
                val t = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(maxOf(min, 6400)).setTransferMode(AudioTrack.MODE_STREAM).build()
                track = t
                check(t.state == AudioTrack.STATE_INITIALIZED)
                t.setVolume(0f)
                line("Output preference accepted=" + t.setPreferredDevice(wanted ?: output))
                t.play()
            }
            val buffer = ShortArray(320)
            val signal = ShortArray(320)
            val zeros = ShortArray(320)
            val started = SystemClock.elapsedRealtime()
            var last = started
            var read = 0L
            var written = 0L
            var sum = 0.0
            var count = 0L
            var goodInput = 0L
            var goodOutput = 0L
            var goodBoth = 0L
            var priorHead = 0
            var priorGoodInput = 0L
            var priorGoodOutput = 0L
            var stableWindow = true
            var knownInputs = inputsNow()
            var knownOutputs = outputsNow()
            var readErrors = 0
            var writeErrors = 0
            while (!cancelled && SystemClock.elapsedRealtime() - started < duration) {
                val inRoute = record?.routedDevice
                val outRoute = track?.routedDevice
                val inputOK = mic != null && inRoute != null && resolve(mic, knownInputs)?.id == inRoute.id && inRoute.type == mic.type
                val outputOK = output != null && outRoute != null && resolve(output, knownOutputs)?.id == outRoute.id && outRoute.type == output.type
                if (record != null && track != null && (!inputOK || !outputOK)) stableWindow = false
                if (record != null) {
                    val n = record.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                    if (n > 0) {
                        read += n.toLong()
                        if (inputOK && record.routedDevice?.id == inRoute?.id) {
                            goodInput += n.toLong()
                            for (i in 0 until n) { val v = buffer[i].toDouble(); sum += v*v }
                            count += n.toLong()
                        }
                    } else if (n < 0) readErrors++
                }
                if (track != null) {
                    track.setVolume(if (outputOK) 1f else 0f)
                    for (i in signal.indices) {
                        val frame = written + i
                        signal[i] = if (frame % rate < rate / 5) (1800 * sin(2 * PI * 700 * frame / rate)).toInt().toShort() else 0
                    }
                    val n = track.write(if (outputOK) signal else zeros, 0, signal.size, AudioTrack.WRITE_NON_BLOCKING)
                    if (n > 0) {
                        written += n.toLong()
                        if (outputOK && track.routedDevice?.id == outRoute?.id) goodOutput += n.toLong()
                    } else if (n < 0) writeErrors++
                }
                val now = SystemClock.elapsedRealtime()
                if (now - last >= 1000) {
                    val head = track?.playbackHeadPosition ?: 0
                    val silenced = if (Build.VERSION.SDK_INT >= 29) record?.activeRecordingConfiguration?.isClientSilenced else null
                    if (stableWindow && inputOK && outputOK && goodInput > priorGoodInput && goodOutput > priorGoodOutput && head != priorHead && silenced == false) goodBoth++
                    line("t=" + (now-started) + " in=" + describe(inRoute) + " out=" + describe(outRoute) +
                        " read=" + read + " verifiedRead=" + goodInput + " written=" + written + " verifiedWrite=" + goodOutput +
                        " headDelta=" + (head-priorHead) + " rms=" + (if (count > 0) sqrt(sum/count).toInt() else 0) + " silenced=" + silenced +
                        " readErrors=" + readErrors + " writeErrors=" + writeErrors)
                    priorHead = head
                    priorGoodInput = goodInput
                    priorGoodOutput = goodOutput
                    stableWindow = true
                    knownInputs = inputsNow()
                    knownOutputs = outputsNow()
                    sum = 0.0; count = 0; last = now
                }
                SystemClock.sleep(10)
            }
            line("PHASE_RESULT " + name + " verifiedRead=" + goodInput + " verifiedWrite=" + goodOutput +
                " simultaneousRouteWindows=" + goodBoth + " cancelled=" + cancelled)
        } finally {
            track?.let { runCatching { it.setVolume(0f) }; runCatching { it.stop() }; runCatching { it.release() } }
        }
    }

    override fun onStop() {
        cancelled = true
        super.onStop()
    }
}
