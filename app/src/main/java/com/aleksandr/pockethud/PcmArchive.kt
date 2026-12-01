package com.aleksandr.pockethud

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Bounded, asynchronous PCM16/16kHz/mono archive. Does not open a microphone. */
class PcmArchive(
    private val directory: File,
    private val sessionId: String,
    capacity: Int = 200,
    private val maxDataBytes: Int = 16000 * 2 * 600,
    private val beforeWrite: () -> Unit = {},
    private val onFailure: (String) -> Unit = {},
    private val startedAtMillis: Long = System.currentTimeMillis(),
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val singleRecording: Boolean = false
) {
    private companion object {
        val publicationLock = Any()
    }

    private val partTimestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.US)
        .withZone(zoneId)
    private val queue = LinkedBlockingQueue<ByteArray>(capacity)
    private val stateLock = Any()
    @Volatile private var accepting = true
    @Volatile var failure: String? = null
        private set
    @Volatile var bytesWritten = 0L
        private set
    @Volatile var currentFile: File? = null
        private set

    init {
        require(maxDataBytes > 0 && maxDataBytes % 2 == 0)
        require(sessionId.matches(Regex("[A-Za-z0-9_-]+")))
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create audio directory" }
    }

    private val worker = Thread({ writeLoop() }, "PocketHUD-archive").apply { start() }

    fun offer(pcm: ByteArray): Boolean {
        require(pcm.size % 2 == 0) { "PCM16 requires complete samples" }
        if (pcm.isEmpty()) return true
        var overflow = false
        synchronized(stateLock) {
            if (!accepting) return false
            if (queue.offer(pcm.copyOf())) return true
            failure = "Archive queue full; recording is incomplete"
            accepting = false
            overflow = true
        }
        if (overflow) onFailure(failure!!)
        return false
    }

    /** Returns false if storage is still blocked; caller must not claim finalization. */
    fun close(): Boolean {
        synchronized(stateLock) { accepting = false }
        worker.join(2000)
        return !worker.isAlive
    }

    fun markIncomplete(reason: String) {
        synchronized(stateLock) {
            if (failure != null) return
            failure = reason
            accepting = false
        }
        onFailure(reason)
    }

    private fun writeLoop() {
        var output: RandomAccessFile? = null
        var part: File? = null
        var size = 0L
        var index = 0
        val dataLimit = if (singleRecording) WavAudioClip.MAX_PCM_BYTES else maxDataBytes.toLong()
        fun finalizePart() {
            val out = output ?: return
            writeHeader(out, size)
            out.fd.sync()
            out.close()
            output = null
            val source = part!!
            val suffix = if (failure == null) ".wav" else ".wav.incomplete"
            if (singleRecording && failure == null) synchronized(publicationLock) {
                val name = RecordingConversationExport.recordingName(startedAtMillis, size, zoneId)
                var sequence = 1
                while (true) {
                    val target = File(directory, if (sequence == 1) name else "${name.removeSuffix(".wav")} ($sequence).wav")
                    try {
                        Files.move(source.toPath(), target.toPath())
                        currentFile = target
                        break
                    } catch (_: FileAlreadyExistsException) {
                        sequence++
                    }
                }
            } else {
                val target = File(directory, source.name.removeSuffix(".wav.part") + suffix)
                Files.move(source.toPath(), target.toPath())
                currentFile = target
            }
        }
        try {
            recording@ while (accepting || queue.isNotEmpty()) {
                val pcm = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                beforeWrite()
                var offset = 0
                while (offset < pcm.size) {
                    if (output == null) {
                        if (directory.usableSpace < 16L * 1024 * 1024) throw IOException("Not enough space for audio")
                        index++
                        val partStart = Instant.ofEpochMilli(startedAtMillis + bytesWritten * 1000L / 32000L)
                        val timestamp = partTimestamp.format(partStart)
                        part = File(directory, "record_${timestamp}_${sessionId}_${index.toString().padStart(4, '0')}.wav.part")
                        if (!part!!.createNewFile()) throw IOException("Recording already exists")
                        currentFile = part
                        output = RandomAccessFile(part, "rw")
                        size = 0L
                        writeHeader(output!!, 0)
                    }
                    if (singleRecording && size == dataLimit) {
                        markIncomplete("Достигнут максимальный размер WAV")
                        break@recording
                    }
                    val amount = minOf((pcm.size - offset).toLong(), dataLimit - size).toInt()
                    output!!.seek(44L + size)
                    output!!.write(pcm, offset, amount)
                    size += amount
                    bytesWritten += amount
                    offset += amount
                    // Keep a recoverable header even if the process is killed.
                    writeHeader(output!!, size)
                    if (!singleRecording && size == dataLimit) finalizePart()
                }
            }
            finalizePart()
        } catch (e: Exception) {
            synchronized(stateLock) {
                failure = e.message ?: e.javaClass.simpleName
                accepting = false
            }
            onFailure(failure!!)
        } finally {
            try { output?.close() } catch (e: IOException) {
                failure = failure ?: e.message
            }
            queue.clear()
        }
    }

    private fun writeHeader(out: RandomAccessFile, size: Long) {
        out.seek(0)
        out.write(WavAudioClip.pcmHeader(size))
    }
}
