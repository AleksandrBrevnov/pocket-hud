package com.aleksandr.pockethud

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

internal object LiveBenchmarkReplay {
    private const val BYTES_PER_MILLISECOND = 32

    fun send(
        wav: File,
        info: WavInfo,
        chunkMs: Int,
        tailMs: Int,
        nowNs: () -> Long,
        sleepNs: (Long) -> Unit,
        submit: (ByteArray) -> Unit
    ): ByteArray {
        require(chunkMs > 0 && tailMs >= 0)
        val digest = MessageDigest.getInstance("SHA-256")
        val chunkBytes = chunkMs * BYTES_PER_MILLISECOND
        val startNs = nowNs()
        fun waitUntil(byteOffset: Long) {
            val remaining = startNs + byteOffset * 1_000_000L / BYTES_PER_MILLISECOND - nowNs()
            if (remaining > 0L) sleepNs(remaining)
        }
        RandomAccessFile(wav, "r").use { input ->
            input.seek(info.dataOffset)
            var offset = 0L
            while (offset < info.dataSize) {
                val chunk = ByteArray(minOf(info.dataSize - offset, chunkBytes.toLong()).toInt())
                input.readFully(chunk)
                digest.update(chunk)
                waitUntil(offset)
                submit(chunk)
                offset += chunk.size
            }
        }
        val end = info.dataSize + tailMs * BYTES_PER_MILLISECOND
        var offset = info.dataSize
        while (offset < end) {
            val chunk = ByteArray(minOf(end - offset, chunkBytes.toLong()).toInt())
            waitUntil(offset)
            submit(chunk)
            offset += chunk.size
        }
        waitUntil(end)
        return digest.digest()
    }
}
